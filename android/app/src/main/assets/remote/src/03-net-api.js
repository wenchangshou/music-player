  // --- Network API ---
  async function fetchJson(path, options = {}, timeout = 22000) {
    const account = key;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeout);
    const headers = { ...options.headers };
    if (key && !headers["Authorization"]) {
      headers["Authorization"] = `Bearer ${key}`;
    }
    if ((webPlayerMode || unifiedPage) && webClientId && !headers["X-Client-ID"]) {
      headers["X-Client-ID"] = webClientId;
    }
    try {
      const res = await fetch(path, { ...options, headers, signal: controller.signal });
      const json = await res.json().catch(() => ({}));
      if (res.status === 401) {
        const error = new Error(json.error || "配对链接已过期或未授权");
        error.status = 401;
        if (key === account) requireLanPair(error.message);
        throw error;
      }
      if (!res.ok) {
        const error = new Error(json.error || `请求失败 (HTTP ${res.status})`);
        error.status = res.status;
        throw error;
      }
      if (/^\/api\/(state|control|receipt|devices)(?:\?|$)/.test(path)) {
        await remoteArt.prepare(path, json, headers.Authorization).catch(() => {});
      }
      return json;
    } finally {
      clearTimeout(timer);
    }
  }

  /** 等播放器执行完中转指令并取回结果；服务器每次最多挂起约 5 秒，这里反复等待，最长约 65 秒。 */
  async function cloudReceipt(command, suffix, account = key) {
    if (!command) throw new Error("中转服务器未返回指令编号");
    const deadline = Date.now() + 65000;
    const sep = suffix ? "&" : "?";
    let transientErrors = 0;
    while (Date.now() < deadline) {
      if (account !== key) throw new Error("登录已切换，已停止等待原设备");
      let res;
      try {
        res = await fetchJson(`/api/receipt${suffix}${sep}command=${encodeURIComponent(command)}&wait=1`, {}, 15000);
        transientErrors = 0;
      } catch (err) {
        if (err && (err.status === 401 || err.status === 404 || err.status === 400)) throw err;
        transientErrors++;
        if (transientErrors >= 6 || Date.now() + 600 >= deadline) throw err;
        await new Promise(r => setTimeout(r, 500 * transientErrors));
        continue;
      }
      if (res && res.result !== undefined) {
        const payload = res.result || {};
        if (payload.error) throw new Error(payload.error);
        return payload;
      }
      if (!res || !res.held) await new Promise(r => setTimeout(r, 400));
    }
    throw new Error("播放器响应超时，请确认它在线");
  }

  const SLIM_CONTROL_OPS = new Set([
    "toggle", "pause", "resume", "next", "previous", "seek", "shuffle", "repeat",
    "play", "remove", "move", "volume", "clear", "clear-upcoming", "quality"
  ]);

  // =========================================================================
  // 版本一致性双层缓存（Memory + IndexedDB）
  // 只请求一次并持久化缓存；后续直接从缓存读取，仅当设备上报的 revision / filesRevision
  // 不一致或本端执行了写操作时精准失效对应分组，消除云端重复 /api/receipt 长轮询。
  // =========================================================================
  const CACHE_DB_NAME = "tidal_remote_cache_v4";
  const CACHE_STORE = "entries";
  const CACHE_REVS_KEY = "tidal_remote_revs_v1";
  const ONLINE_TTL_MS = 30 * 60 * 1000;
  const CONFIG_TTL_MS = 10 * 60 * 1000;
  const LOCAL_READ_LIBRARY_ACTIONS = new Set([
    "local", "classical", "recent", "lyrics", "lyrics-missing", "album-notes"
  ]);
  const ONLINE_READ_LIBRARY_ACTIONS = new Set([
    "tidal-search", "qobuz-search", "netease-search",
    "tidal-collections", "qobuz-collections", "netease-collections",
    "tidal-collection", "qobuz-collection", "netease-collection",
    "tidal-artist-albums", "qobuz-artist-albums", "netease-artist-albums",
    "tidal-favorites", "netease-recommended", "tidal-audio-spec", "tidal-radio"
  ]);
  const MUTATING_LIBRARY_ACTIONS = new Set([
    "create", "delete", "delete-tracks", "delete-album", "playlist-add", "playlist-remove",
    "local-favorite", "personal-preference", "personal-tuning", "preferred-version", "genre-update", "lyrics-save", "lyrics-fill", "classical-prefer", "classical-recording-note", "classical-bookmarks", "local-bookmarks"
  ]);

  const remoteCacheMem = new Map();
  const remoteInflight = new Map();
  let remoteCacheDbPromise = null;
  let remoteSavedRevs = {};
  try {
    remoteSavedRevs = JSON.parse(localStorage.getItem(CACHE_REVS_KEY) || "{}") || {};
  } catch {
    remoteSavedRevs = {};
  }

  function cloneCacheValue(val) {
    if (val == null || typeof val !== "object") return val;
    if (typeof structuredClone === "function") {
      try { return structuredClone(val); } catch {}
    }
    return JSON.parse(JSON.stringify(val));
  }

  function stableCacheKey(obj) {
    if (obj === null || typeof obj !== "object") return JSON.stringify(obj);
    if (Array.isArray(obj)) return "[" + obj.map(stableCacheKey).join(",") + "]";
    const keys = Object.keys(obj).filter(k => obj[k] !== undefined).sort();
    return "{" + keys.map(k => JSON.stringify(k) + ":" + stableCacheKey(obj[k])).join(",") + "}";
  }

  function remoteCacheNs() {
    if (central || webPlayerMode) {
      const account = central
        ? (typeof cloudAccountUsername === "string" && cloudAccountUsername)
        : (typeof webAuthUsername === "string" && webAuthUsername);
      const scope = encodeURIComponent(account || "");
      if (central) return device ? "cloud:" + scope + ":" + device : "";
      return "web:" + (location.host || "local") + ":" + scope;
    }
    return "lan:" + (location.host || "local");
  }

  function currentKnownRevs(ns) {
    const saved = (ns && remoteSavedRevs[ns]) || {};
    const queueRev = lastState && (lastState.revision ?? lastState.queueRevision) !== undefined
      ? String(lastState.revision ?? lastState.queueRevision)
      : (saved.queueRev || null);
    const filesRev = lastState && lastState.filesRevision
      ? String(lastState.filesRevision)
      : (saved.filesRev || null);
    return { queueRev, filesRev };
  }

  function saveKnownRevs(ns, queueRev, filesRev, downloadsRev, downloadsActive) {
    if (!ns) return;
    remoteSavedRevs[ns] = { queueRev, filesRev, downloadsRev, downloadsActive };
    try { localStorage.setItem(CACHE_REVS_KEY, JSON.stringify(remoteSavedRevs)); } catch {}
  }

  function openRemoteCacheDb() {
    if (remoteCacheDbPromise) return remoteCacheDbPromise;
    if (typeof indexedDB === "undefined") return Promise.resolve(null);
    remoteCacheDbPromise = new Promise(resolve => {
      try {
        const req = indexedDB.open(CACHE_DB_NAME, 1);
        req.onupgradeneeded = () => {
          const db = req.result;
          if (!db.objectStoreNames.contains(CACHE_STORE)) {
            const store = db.createObjectStore(CACHE_STORE, { keyPath: "k" });
            store.createIndex("ns_group", ["ns", "group"], { unique: false });
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
      } catch {
        resolve(null);
      }
    });
    return remoteCacheDbPromise;
  }

  async function readRemoteCacheEntry(fullKey, expectedRev) {
    const now = Date.now();
    const memHit = remoteCacheMem.get(fullKey);
    if (memHit) {
      if (memHit.rev === expectedRev && (!memHit.expires || memHit.expires > now)) {
        // Refresh LRU order
        remoteCacheMem.delete(fullKey);
        remoteCacheMem.set(fullKey, memHit);
        return cloneCacheValue(memHit.value);
      }
      remoteCacheMem.delete(fullKey);
    }
    const db = await openRemoteCacheDb();
    if (!db) return undefined;
    return new Promise(resolve => {
      try {
        const tx = db.transaction(CACHE_STORE, "readonly");
        const req = tx.objectStore(CACHE_STORE).get(fullKey);
        req.onsuccess = () => {
          const rec = req.result;
          if (rec && rec.rev === expectedRev && (!rec.expires || rec.expires > now)) {
            setRemoteCacheMem(fullKey, { rev: rec.rev, expires: rec.expires || 0, value: rec.value });
            resolve(cloneCacheValue(rec.value));
          } else {
            resolve(undefined);
          }
        };
        req.onerror = () => resolve(undefined);
      } catch {
        resolve(undefined);
      }
    });
  }

  function setRemoteCacheMem(fullKey, entry) {
    if (remoteCacheMem.has(fullKey)) remoteCacheMem.delete(fullKey);
    remoteCacheMem.set(fullKey, entry);
    while (remoteCacheMem.size > 600) {
      const oldest = remoteCacheMem.keys().next().value;
      remoteCacheMem.delete(oldest);
    }
  }

  async function writeRemoteCacheEntry(ns, group, fullKey, rev, value, ttlMs = 0) {
    const expires = ttlMs > 0 ? Date.now() + ttlMs : 0;
    const stored = cloneCacheValue(value);
    setRemoteCacheMem(fullKey, { rev, expires, value: stored });
    const db = await openRemoteCacheDb();
    if (!db) return;
    try {
      const tx = db.transaction(CACHE_STORE, "readwrite");
      tx.objectStore(CACHE_STORE).put({ k: fullKey, ns, group, rev, expires, t: Date.now(), value: stored });
    } catch {}
  }

  function invalidateRemoteCacheGroup(group, targetNs = remoteCacheNs()) {
    if (!targetNs) return;
    const prefix = `${targetNs}|${group}|`;
    for (const k of Array.from(remoteCacheMem.keys())) {
      if (k.startsWith(prefix)) remoteCacheMem.delete(k);
    }
    openRemoteCacheDb().then(db => {
      if (!db) return;
      try {
        const tx = db.transaction(CACHE_STORE, "readwrite");
        const store = tx.objectStore(CACHE_STORE);
        const idx = store.index("ns_group");
        const req = idx.openKeyCursor(IDBKeyRange.only([targetNs, group]));
        req.onsuccess = () => {
          const cursor = req.result;
          if (cursor) {
            store.delete(cursor.primaryKey);
            cursor.continue();
          }
        };
      } catch {}
    });
  }

  function reconcileRemoteCache(state) {
    const ns = remoteCacheNs();
    if (!ns || !state) return;
    const prev = remoteSavedRevs[ns] || {};
    const nextQueueRev = (state.revision ?? state.queueRevision) !== undefined
      ? String(state.revision ?? state.queueRevision)
      : (prev.queueRev || null);
    const nextFilesRev = state.filesRevision ? String(state.filesRevision) : (prev.filesRev || null);
    const nextDlRev = state.downloadsRevision !== undefined ? String(state.downloadsRevision) : (prev.downloadsRev || null);
    const nextDlActive = Boolean(state.downloadsActive);
    const queueChanged = Boolean(prev.queueRev && nextQueueRev && prev.queueRev !== nextQueueRev);
    const filesChanged = Boolean(prev.filesRev && nextFilesRev && prev.filesRev !== nextFilesRev);
    const dlChanged = Boolean(
      (prev.downloadsRev && nextDlRev && prev.downloadsRev !== nextDlRev) ||
      (prev.downloadsActive !== undefined && prev.downloadsActive !== nextDlActive)
    );
    saveKnownRevs(ns, nextQueueRev, nextFilesRev, nextDlRev, nextDlActive);
    if (queueChanged) {
      invalidateRemoteCacheGroup("queue", ns);
    }
    if (filesChanged || dlChanged) {
      if (filesChanged) invalidateRemoteCacheGroup("files", ns);
      invalidateRemoteCacheGroup("downloads", ns);
      setTimeout(() => {
        if (typeof loadDownloads === "function") loadDownloads();
        if (filesChanged && !state.downloadsActive && activeView === "files" && typeof fileCurrentRoot !== "undefined" && fileCurrentRoot && typeof loadCurrentDirectory === "function") {
          loadCurrentDirectory();
        }
      }, 0);
    } else if (state.downloadsActive && typeof scheduleDownloads === "function") {
      scheduleDownloads();
    }
  }

  function classifyRemoteCache(op, fields) {
    const ns = remoteCacheNs();
    if (!ns) return null;
    const { queueRev, filesRev } = currentKnownRevs(ns);
    if (op === "queue") {
      if (!queueRev) return null;
      const aroundBucket = fields.aroundCurrent ? Math.floor(Math.max(0, lastState?.rawIndex ?? 0) / 50) : null;
      return {
        ns, group: "queue", rev: queueRev, ttl: 0,
        key: `${ns}|queue|${stableCacheKey({ client: webPlayerMode ? webClientId : undefined, offset: fields.offset || 0, limit: fields.limit || 100, aroundBucket })}`,
        validateHit(hit) {
          if (hit.revision != null && String(hit.revision) !== queueRev) return false;
          if (!fields.aroundCurrent) return true;
          const idx = lastState?.rawIndex ?? -1;
          return idx < 0 || !hit.total || (idx >= (hit.offset || 0) && idx < (hit.offset || 0) + (hit.items?.length || 0));
        }
      };
    }
    if (op === "downloads" && fields.action === "list") {
      if (webPlayerMode || !filesRev || lastState?.downloadsActive) return null;
      return {
        ns, group: "downloads", rev: filesRev, ttl: 0,
        key: `${ns}|downloads|${stableCacheKey({ limit: fields.limit || 300 })}`,
        shouldStore(res) {
          return !(res?.jobs || []).some(j => j.state === "queued" || j.state === "preparing" || j.state === "transferring" || j.state === "waiting");
        }
      };
    }
    if (op === "files" || op === "file-directory") {
      if (!filesRev) return null;
      return { ns, group: "files", rev: filesRev, ttl: 0, key: `${ns}|files|${op}|${stableCacheKey(fields)}` };
    }
    if (op === "library") {
      const action = fields.action || "";
      // Per-account likes and listening activity can change on another player
      // without changing the library's file revision.
      if (webPlayerMode && (action === "recent" ||
          (action === "local" && (!fields.category || fields.group || fields.sort === "most_played" || fields.playedFilter)))) return null;
      if (LOCAL_READ_LIBRARY_ACTIONS.has(action)) {
        if (!filesRev) return null;
        let rev = filesRev;
        if (webPlayerMode && action === "local") {
          if (typeof webAuthUsername !== "string" || !webAuthUsername || !lastState?.personalRevision) return null;
          rev += "|" + lastState.personalRevision;
        }
        const libPrefix = action === "classical" ? "classical-v24|" : (fields.category === 1 ? "album-v8|" : "");
        return {
          ns, group: "files", rev, ttl: 0,
          key: `${ns}|files|lib|${libPrefix}${stableCacheKey(fields)}`,
          shouldStore(res) {
            if (action === "local" && fields.group && (!Array.isArray(res?.tracks) || res.tracks.length === 0)) {
              return false;
            }
            return true;
          }
        };
      }
      if (action === "listening-guide" && !fields.generate && !fields.job) {
        if (!filesRev) return null;
        return {
          ns, group: "files", rev: filesRev, ttl: 0,
          key: `${ns}|files|guide|${stableCacheKey(fields)}`,
          shouldStore(res) { return Boolean(res && !res.pending && !res.job); }
        };
      }
      if (ONLINE_READ_LIBRARY_ACTIONS.has(action)) {
        return { ns, group: "online", rev: "v1", ttl: ONLINE_TTL_MS, key: `${ns}|online|lib|${stableCacheKey(fields)}` };
      }
    }
    if (op === "ai-config" && !fields.save) {
      return { ns, group: "config", rev: "v1", ttl: CONFIG_TTL_MS, key: `${ns}|config|ai-config` };
    }
    return null;
  }

  function invalidateCacheAfterMutation(op, fields) {
    if (op === "download") {
      invalidateRemoteCacheGroup("downloads");
      return;
    }
    if (op === "downloads" && fields.action && fields.action !== "list" && fields.action !== "preview" && fields.action !== "album-check") {
      invalidateRemoteCacheGroup("downloads");
      if (fields.action === "album-repair") invalidateRemoteCacheGroup("files");
      return;
    }
    if (op.startsWith("file-") && op !== "file-directory" && op !== "file-upload-check") {
      invalidateRemoteCacheGroup("files");
      return;
    }
    if (op === "library-scan") {
      invalidateRemoteCacheGroup("files");
      return;
    }
    if (op === "library") {
      const action = fields.action || "";
      if (MUTATING_LIBRARY_ACTIONS.has(action) || (action === "listening-guide" && fields.generate)) {
        invalidateRemoteCacheGroup("files");
        if (action === "classical-prefer" || action === "classical-recording-note" || action === "classical-bookmarks" || action === "local-bookmarks" || action === "delete-tracks" || action === "delete-album") {
          remoteCacheMem.clear();
        }
      }
      if (action === "tidal-favorite") {
        invalidateRemoteCacheGroup("online");
      }
      if (action === "play-list" || action === "song") {
        invalidateRemoteCacheGroup("queue");
      }
      return;
    }
    if (op === "ai-config" && fields.save) {
      invalidateRemoteCacheGroup("config");
      return;
    }
    if (op === "add" || op === "remove" || op === "move" || op === "clear" || op === "clear-upcoming" || op === "shuffle" || op === "tracks") {
      invalidateRemoteCacheGroup("queue");
    }
  }

  // Serialize mutations from the transport, keyboard, playlist and desktop
  // bridge. Reads and receiver heartbeats must not wait on a relay receipt.
  let playbackCommand = null;
  async function callNetwork(op, fields) {
    const mutation = SLIM_CONTROL_OPS.has(op) || op === "add" || op === "tracks" ||
      (op === "library" && ["song", "play-list", "autodj"].includes(fields.action));
    if (!mutation) return requestControl(op, fields);
    return withPlaybackCommand(() => requestControl(op, fields));
  }

  async function withPlaybackCommand(send) {
    if (central && !ready) throw new Error("播放设备未连接，请重新选择或等待重连");
    const account = key, target = device;
    const previous = playbackCommand;
    const current = (async () => {
      if (previous && previous.account === account && previous.target === target) {
        await previous.promise.catch(() => {});
        if (key !== account || device !== target || (central && !ready)) throw new Error("播放设备已切换或离线");
      }
      return send();
    })();
    playbackCommand = { account, target, promise: current };
    try { return await current; }
    finally { if (playbackCommand?.promise === current) playbackCommand = null; }
  }

  async function requestControl(op, fields) {
    const target = device, account = key;
    // Capture before the request, confirm only on a successful transition.
    // Device transfers, unrelated state polls and an ended deck never vote.
    const confirmSkip = !central && webPlayerMode && typeof prepareWebSkip === "function"
      ? prepareWebSkip(op, fields) : null;
    const headers = { "Content-Type": "application/json" };
    const suffix = central && device ? "?device=" + encodeURIComponent(device) : "";
    const payload = SLIM_CONTROL_OPS.has(op) && fields.slim === undefined
      ? { op, slim: true, ...fields }
      : { op, ...fields };
    let res;
    if (!central) {
      res = await fetchJson("/api/control", { method: "POST", headers, body: JSON.stringify(payload) });
    } else {
      if (!device) throw new Error("请先选择要遥控的终端");
      // 中转服务器若已从云端镜像直接返回 result，则跳过 /api/receipt 长轮询。
      const queued = await fetchJson("/api/control" + suffix, { method: "POST", headers, body: JSON.stringify(payload) });
      if (target !== device || account !== key) throw new Error("已切换播放设备");
      if (queued?.ok === false || queued?.error) throw new Error(queued.error || "设备未接受操作");
      res = queued?.result !== undefined ? queued.result : await cloudReceipt(queued?.command || queued?.id, suffix, account);
    }
    if (account !== key || target !== device) throw new Error("已切换播放设备");
    if (res?.ok === false || (res?.error && !res.slim && !Array.isArray(res.queue))) {
      throw new Error(res.error || "设备未确认操作");
    }
    if (res && (res.slim || Array.isArray(res.queue))) {
      if (confirmSkip) confirmSkip(res);
      renderPlayback(res);
    }
    return res;
  }

  // ─── Cloud library while remote-controlling a device ─────────────────────
  // Songs of the cloud library live on this server: read them here instead of asking the device,
  // which would only fetch them from the same server and send them back through the relay.
  const CLOUD_READ_LIBRARY_ACTIONS = new Set([
    "local", "classical", "lyrics", "album-notes",
    "classical-insights", "classical-bookmarks", "classical-prefer", "classical-recording-note",
    "classical-guide-introductions", "album-booklets", "classical-notes-list",
    "classical-compare-ai", "classical-radio", "local-bookmarks",
    "home-discover", "smart-playlists", "smart-playlist-tracks",
    "quick-search", "history-insights", "local-tags",
    "album-credits", "credit-works", "album-versions"
  ]);
  const SERVER_ONLY_LIBRARY_ACTIONS = new Set([
    "personal-home", "personal-preference", "personal-tuning", "personal-profile", "personal-seen", "personal-radio",
    "track-versions", "preferred-version",
    "classical-insights", "classical-bookmarks", "classical-prefer", "classical-recording-note",
    "classical-guide-introductions", "album-booklets", "classical-notes-list",
    "classical-compare-ai", "classical-radio", "local-bookmarks",
    "home-discover", "smart-playlists", "smart-playlist-tracks",
    "quick-search", "history-insights", "local-tags",
    "album-credits", "credit-works", "album-versions"
  ]);
  const SERVER_ONLY_CONTROL_OPS = new Set([
    "dlna", "share-link", "handoff", "zones"
  ]);
  const LIBRARY_SCOPE_KEY = "listening_room_library_scope";
  let libraryScope = (() => {
    try { return localStorage.getItem(LIBRARY_SCOPE_KEY) === "cloud" ? "cloud" : "device"; } catch { return "device"; }
  })();

  function cloudScopeActive() {
    return unifiedPage && central && libraryScope === "cloud";
  }

  function setLibraryScope(scope) {
    libraryScope = scope === "cloud" ? "cloud" : "device";
    try { localStorage.setItem(LIBRARY_SCOPE_KEY, libraryScope); } catch {}
  }

  /** Marks songs read from the server so playing them on the device streams them from the cloud. */
  function tagCloudTracks(node) {
    if (Array.isArray(node)) {
      node.forEach(tagCloudTracks);
    } else if (node && typeof node === "object") {
      if (node.id !== undefined && node.title !== undefined) node.fromCloud = true;
      Object.values(node).forEach(v => { if (v && typeof v === "object") tagCloudTracks(v); });
    }
    return node;
  }

  /** A read of the server's own library (the cloud library), regardless of the chosen output. */
  async function callCloud(op, fields = {}) {
    const account = key;
    const res = await fetchJson("/api/control", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ op, ...fields })
    }, op === "zones" && fields.action === "transfer" ? 45000 : 22000);
    if (key !== account) throw new Error("已切换登录账号");
    const result = res && res.result !== undefined && res.ok !== undefined ? res.result : res;
    return op === "zones" ? result : tagCloudTracks(result);
  }

  // A cloud-library song playing on a remote device: its lyrics, listening guide and AI work
  // live on this server; the device only keeps a synced copy of the catalogue.
  function onServerFor(track) {
    return Boolean(central && track && (track.cloudId || track.fromCloud));
  }

  function trackCall(track, op, fields = {}) {
    if (onServerFor(track)) return callCloud(op, { ...fields, id: track.cloudId || track.id });
    return call(op, fields);
  }

  async function call(op, fields = {}) {
    if (unifiedPage && SERVER_ONLY_CONTROL_OPS.has(op)) {
      return callCloud(op, fields);
    }
    if (op === "library" && (
      (cloudScopeActive() && CLOUD_READ_LIBRARY_ACTIONS.has(fields.action)) ||
      (unifiedPage && SERVER_ONLY_LIBRARY_ACTIONS.has(fields.action))
    )) {
      const result = await callCloud(op, fields);
      invalidateCacheAfterMutation(op, fields);
      return result;
    }
    let spec = classifyRemoteCache(op, fields);
    if (!spec && !lastState && typeof waitInitialState === "function"
        && (op === "queue" || op === "downloads" || op === "files" || op === "file-directory" || op === "library")) {
      await waitInitialState(2000);
      spec = classifyRemoteCache(op, fields);
    }
    if (spec) {
      const hit = await readRemoteCacheEntry(spec.key, spec.rev);
      if (spec.ns !== remoteCacheNs()) throw new Error("已切换登录账号或设备");
      if (hit !== undefined && (!spec.validateHit || spec.validateHit(hit))) {
        return hit;
      }
      const inflightKey = `${spec.key}@${spec.rev}`;
      if (remoteInflight.has(inflightKey)) {
        return cloneCacheValue(await remoteInflight.get(inflightKey));
      }
      const reqPromise = (async () => {
        const res = await callNetwork(op, fields);
        if (res && (!spec.shouldStore || spec.shouldStore(res))) {
          const latest = classifyRemoteCache(op, fields);
          if (latest?.key === spec.key && latest.rev === spec.rev) {
            await writeRemoteCacheEntry(spec.ns, spec.group, spec.key, spec.rev, res, spec.ttl);
          }
        }
        return res;
      })();
      remoteInflight.set(inflightKey, reqPromise);
      try {
        return cloneCacheValue(await reqPromise);
      } finally {
        remoteInflight.delete(inflightKey);
      }
    }
    const res = await callNetwork(op, fields);
    invalidateCacheAfterMutation(op, fields);
    return res;
  }

