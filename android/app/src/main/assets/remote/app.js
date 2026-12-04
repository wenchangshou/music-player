(() => {
  "use strict";

  const $ = id => document.getElementById(id);

  // --- State & Session ---
  const hashVal = location.hash.slice(1);
  let sharedCode = /^[0-9]{6}$/.test(hashVal) ? hashVal : "";
  // The unified page (/remote) plays either in this browser or on a device of the account.
  // Which one is chosen in the "播放到" switcher and kept here; switching reloads the page.
  const unifiedPage = document.documentElement.dataset.unified === "1";
  const OUTPUT_KEY = "listening_room_output";
  const savedOutput = (() => {
    try { return localStorage.getItem(OUTPUT_KEY) || ""; } catch { return ""; }
  })();
  const central = unifiedPage
    ? Boolean(savedOutput) && savedOutput !== "browser"
    : document.documentElement.dataset.central === "1";
  let webPlayerMode = unifiedPage ? !central : document.documentElement.dataset.webPlayer === "1";
  if (unifiedPage) {
    if (central) document.documentElement.dataset.central = "1";
    else document.documentElement.dataset.webPlayer = "1";
  }
  let key = (!webPlayerMode && !sharedCode && !hashVal.startsWith("/") && hashVal.length > 10) ? hashVal : "";
  const sessionKey = "tidal-lan-pair";
  const webAuthStorageKey = "listening_room_web_auth";
  const webClientIdStorageKey = "listening_room_client_id";
  const webClientId = (() => {
    const gen = () => "cli_" + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-6);
    try {
      let cid = sessionStorage.getItem(webClientIdStorageKey);
      if (!cid || !/^[A-Za-z0-9_.:-]{6,64}$/.test(cid)) {
        cid = gen();
        sessionStorage.setItem(webClientIdStorageKey, cid);
      }
      return cid;
    } catch {
      return gen();
    }
  })();
  function isStreamingServerMode() {
    return webPlayerMode || Boolean(lastState?.streamingStatus) || lastState?.version === "web-2.0";
  }
  let device = "";
  const adminSessionKey = "tidal-central-admin";
  const accountSessionKey = "tidal-player-account";
  let ready = false;
  let lastState = null;
  let pollActive = false;
  let seeking = false;
  let currentVolume = 80;
  let volumeDragging = false;
  let volumeDebounceTimer = null;
  let lastVolumeUserActionTime = 0;
  let activeView = "player";
  let libraryTab = "local";
  let currentLyrics = [];
  let currentLyricsTrackId = null;
  let activeLyricIndex = -1;
  let isLyricsViewFs = false;
  let currentSearchSource = "local";
  let searchDebounceTimer = null;
  let libraryRevision = 0;
  let currentPlaylist = "";
  let currentCollection = null;
  let currentGroup = null;
  let localSubCat = "songs";
  let detailStack = [];
  let currentDetail = null;
  let currentDetailTracks = [];
  let libraryOffset = 0;
  let libraryNext = -1;
  let autoDjEnabled = true; // 以手机上报的状态为准
  let libraryHasMore = false;
  let localPlaylistsCache = [];

  function readLanPair() {
    try {
      // Both outputs of the unified page share one account session.
      if (webPlayerMode || unifiedPage) return localStorage.getItem(webAuthStorageKey) || "";
      return localStorage.getItem(sessionKey) || sessionStorage.getItem(sessionKey) || "";
    } catch { return ""; }
  }
  function saveLanPair(val) {
    try {
      if (webPlayerMode || unifiedPage) {
        if (val) localStorage.setItem(webAuthStorageKey, val);
        else localStorage.removeItem(webAuthStorageKey);
        return;
      }
      if (val) localStorage.setItem(sessionKey, val);
      else localStorage.removeItem(sessionKey);
      if (val) sessionStorage.setItem(sessionKey, val);
      else sessionStorage.removeItem(sessionKey);
    } catch {}
  }
  if (!key) key = readLanPair();
  if (key && !sharedCode) saveLanPair(key);

  function showPairPanel(message) {
    ready = false;
    $("status").textContent = message || "请先在手机配对";
    $("status").classList.remove("ok");
    $("pairPanel").hidden = false;
    if (sharedCode) $("pairCode").value = sharedCode;
  }

  // 手机没有要求配对码时（默认），页面自己完成配对，无需输入；要求配对码时才显示输入框。
  let autoPairing = null;
  function autoPair() {
    if (central || webPlayerMode) return Promise.resolve(false);
    if (autoPairing) return autoPairing;
    autoPairing = (async () => {
      try {
        const res = await fetch("/api/pair", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ code: "" })
        });
        const json = res.ok ? await res.json().catch(() => ({})) : {};
        if (!json.key) return false;
        key = json.key;
        saveLanPair(key);
        $("pairPanel").hidden = true;
        pollState();
        loadDownloads();
        applyRouteFromHash(location.hash);
        return true;
      } catch {
        return false;
      }
    })();
    autoPairing.then(ok => {
      // Allow another try later (e.g. after the phone restarts or the key changes).
      setTimeout(() => { autoPairing = null; }, ok ? 0 : 5000);
    });
    return autoPairing;
  }

  function requireLanPair(message) {
    ready = false;
    if (central) {
      cloudRequireLogin(message);
      return;
    }
    if (webPlayerMode) {
      if (typeof webRequireLogin === "function") webRequireLogin(message);
      return;
    }
    if (sharedCode) {
      showPairPanel(message);
      return;
    }
    $("status").textContent = "正在连接播放器…";
    autoPair().then(ok => { if (!ok) showPairPanel(message); });
  }

  async function pair(code) {
    if (!code || !/^[0-9]{6}$/.test(code.trim())) {
      toast("请输入 6 位数字配对码", "i-trash");
      return;
    }
    const cleanCode = code.trim();
    const btn = $("pairForm").querySelector("button");
    btn.disabled = true;
    $("pairCode").disabled = true;
    $("status").textContent = "正在验证配对码…";
    try {
      const res = await fetchJson("/api/pair", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code: cleanCode })
      }, 8000);
      if (!res.key) throw new Error("配对失败，未收到密钥");
      key = res.key;
      saveLanPair(key);
      sharedCode = "";
      $("pairCode").value = "";
      $("pairPanel").hidden = true;
      toast("设备配对成功！", "i-music");
      pollState();
      loadDownloads();
      applyRouteFromHash("");
    } catch (err) {
      toast(err.message, "i-trash");
      $("status").textContent = err.message;
    } finally {
      btn.disabled = false;
      $("pairCode").disabled = false;
    }
  }

  $("pairForm").addEventListener("submit", e => {
    e.preventDefault();
    pair($("pairCode").value);
  });

  $("btnDevices").addEventListener("click", () => {
    if (unifiedPage && key) {
      openOutputSwitcher();
      return;
    }
    if (webPlayerMode) {
      if (!key && typeof webRequireLogin === "function") {
        webRequireLogin();
      } else {
        const who = (typeof webAuthUsername === "string" && webAuthUsername) ? webAuthUsername : (lastState?.username || "");
        toast(who ? `当前账号：${who} · 独立无损播放端` : "当前为本机独立无损播放端", "i-music");
      }
      return;
    }
    if (central) {
      if (!key) cloudRequireLogin();
      else if ($("adminPanel").hidden || $("cloudDeviceBox").hidden) openCloudDevices();
      else if (device) $("adminPanel").hidden = true;
    } else {
      $("pairPanel").hidden = !$("pairPanel").hidden;
      if (!$("pairPanel").hidden) $("pairCode").focus();
    }
  });


  // --- Floating Toasts ---
  function toast(message, icon = "i-music") {
    const container = $("toastContainer");
    if (!container) return;
    const t = document.createElement("div");
    t.className = "toast";
    t.innerHTML = `<svg class="icon" style="width:18px;height:18px;"><use href="#${icon}"/></svg><span></span>`;
    // 消息里常带曲名、专辑名和 AI 生成的文字，只作为纯文本插入。
    t.querySelector("span").textContent = message;
    container.appendChild(t);
    setTimeout(() => {
      t.style.opacity = "0";
      t.style.transform = "translateY(-10px) scale(0.95)";
      t.style.transition = "all 0.25s ease";
      setTimeout(() => t.remove(), 250);
    }, 2400);
  }

  // --- Custom Modal Dialogs ---
  let modalCallback = null;
  function openCustomModal(title, lead, initialValue, onConfirm) {
    $("customModalTitle").textContent = title;
    $("customModalLead").textContent = lead;
    $("customModalInput").style.display = "";
    $("customModalInput").value = initialValue || "";
    $("customModalOverlay").classList.add("active");
    $("customModalInput").focus();
    modalCallback = onConfirm;
  }
  function openConfirmModal(title, lead, onConfirm) {
    $("customModalTitle").textContent = title;
    $("customModalLead").textContent = lead;
    $("customModalInput").style.display = "none";
    $("customModalOverlay").classList.add("active");
    modalCallback = () => {
      $("customModalInput").style.display = "";
      if (onConfirm) onConfirm();
    };
  }
  function closeCustomModal() {
    $("customModalOverlay").classList.remove("active");
    $("customModalInput").style.display = "";
    modalCallback = null;
  }
  $("btnCustomModalCancel").addEventListener("click", closeCustomModal);
  $("btnCustomModalConfirm").addEventListener("click", () => {
    const val = $("customModalInput").value.trim();
    if (modalCallback) modalCallback(val);
    closeCustomModal();
  });
  $("customModalOverlay").addEventListener("click", e => {
    if (e.target === $("customModalOverlay")) closeCustomModal();
  });


  // --- Network API ---
  async function fetchJson(path, options = {}, timeout = 22000) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeout);
    const headers = { ...options.headers };
    if (key && !headers["Authorization"]) {
      headers["Authorization"] = `Bearer ${key}`;
    }
    if (webPlayerMode && webClientId && !headers["X-Client-ID"]) {
      headers["X-Client-ID"] = webClientId;
    }
    try {
      const res = await fetch(path, { ...options, headers, signal: controller.signal });
      const json = await res.json().catch(() => ({}));
      if (res.status === 401) {
        const error = new Error(json.error || "配对链接已过期或未授权");
        error.status = 401;
        requireLanPair(error.message);
        throw error;
      }
      if (!res.ok) {
        const error = new Error(json.error || `请求失败 (HTTP ${res.status})`);
        error.status = res.status;
        throw error;
      }
      return json;
    } finally {
      clearTimeout(timer);
    }
  }

  /** 等播放器执行完中转指令并取回结果；服务器每次最多挂起约 5 秒，这里反复等待，最长约 65 秒。 */
  async function cloudReceipt(command, suffix) {
    if (!command) throw new Error("中转服务器未返回指令编号");
    const deadline = Date.now() + 65000;
    const sep = suffix ? "&" : "?";
    let transientErrors = 0;
    while (Date.now() < deadline) {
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
    "toggle", "next", "previous", "seek", "shuffle", "repeat",
    "play", "remove", "move", "volume", "clear", "quality"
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
    "create", "delete", "playlist-add", "playlist-remove",
    "local-favorite", "genre-update", "lyrics-save", "lyrics-fill", "classical-prefer", "classical-bookmarks", "local-bookmarks"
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
    if (central) return device ? "cloud:" + device : "";
    if (webPlayerMode) return "web:" + (location.host || "local") + ":" + webClientId;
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
        key: `${ns}|queue|${stableCacheKey({ offset: fields.offset || 0, limit: fields.limit || 100, aroundBucket })}`,
        validateHit(hit) {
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
      if (LOCAL_READ_LIBRARY_ACTIONS.has(action)) {
        if (!filesRev) return null;
        const libPrefix = action === "classical" ? "classical-v23|" : (fields.category === 1 ? "album-v7|" : "");
        return { ns, group: "files", rev: filesRev, ttl: 0, key: `${ns}|files|lib|${libPrefix}${stableCacheKey(fields)}` };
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
        if (action === "classical-prefer" || action === "classical-bookmarks" || action === "local-bookmarks") {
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
    if (op === "add" || op === "remove" || op === "move" || op === "clear" || op === "shuffle" || op === "tracks") {
      invalidateRemoteCacheGroup("queue");
    }
  }

  async function callNetwork(op, fields) {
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
      res = queued && queued.result !== undefined ? queued.result : await cloudReceipt(queued.command, suffix);
    }
    if (res && (res.slim || Array.isArray(res.queue))) {
      renderPlayback(res);
    }
    return res;
  }

  // ─── Cloud library while remote-controlling a device ─────────────────────
  // Songs of the cloud library live on this server: read them here instead of asking the device,
  // which would only fetch them from the same server and send them back through the relay.
  const CLOUD_READ_LIBRARY_ACTIONS = new Set([
    "local", "classical", "lyrics", "album-notes",
    "classical-insights", "classical-bookmarks", "classical-prefer",
    "classical-compare-ai", "classical-radio", "local-bookmarks"
  ]);
  const SERVER_ONLY_LIBRARY_ACTIONS = new Set([
    "classical-insights", "classical-bookmarks", "classical-prefer",
    "classical-compare-ai", "classical-radio", "local-bookmarks"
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
    const res = await fetchJson("/api/control", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ op, ...fields })
    });
    return tagCloudTracks(res && res.result !== undefined && res.ok !== undefined ? res.result : res);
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
    if (op === "library" && (
      (cloudScopeActive() && CLOUD_READ_LIBRARY_ACTIONS.has(fields.action)) ||
      (unifiedPage && SERVER_ONLY_LIBRARY_ACTIONS.has(fields.action))
    )) {
      return callCloud(op, fields);
    }
    let spec = classifyRemoteCache(op, fields);
    if (!spec && !lastState && typeof waitInitialState === "function"
        && (op === "queue" || op === "downloads" || op === "files" || op === "file-directory" || op === "library")) {
      await waitInitialState(2000);
      spec = classifyRemoteCache(op, fields);
    }
    if (spec) {
      const hit = await readRemoteCacheEntry(spec.key, spec.rev);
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


  // --- Router & Location State Persistence System ---
  const STATE_STORAGE_KEY = "tidal-spa-location-state";
  let isRestoringState = false;
  let ignoreNextHashChange = false;

  function getStoredState() {
    try {
      const raw = localStorage.getItem(STATE_STORAGE_KEY);
      return raw ? JSON.parse(raw) : {};
    } catch { return {}; }
  }

  function saveStoredState(patch) {
    try {
      const cur = getStoredState();
      const updated = { ...cur, ...patch };
      localStorage.setItem(STATE_STORAGE_KEY, JSON.stringify(updated));
    } catch {}
  }

  function saveSpaSnapshot() {
    const cur = getStoredState();
    const data = {
      ...cur,
      view: activeView,
      player: { mode: isLyricsViewStage ? "lyrics" : "cover" },
      library: {
        tab: libraryTab,
        sub: libraryTab === "classical" && typeof classicalWebState !== "undefined" ? classicalWebState.tab : localSubCat,
        playlist: currentPlaylist
      },
      files: { root: fileCurrentRoot, path: fileCurrentPath },
      downloads: { filter: dlFilter, grouped: dlGrouped },
      scrolls: { ...(cur.scrolls || {}) }
    };
    if (activeView) {
      data.scrolls[activeView] = window.scrollY || document.documentElement.scrollTop || 0;
    }
    saveStoredState(data);
  }

  const scrollPosMap = new Map();
  function recordCurrentScroll() {
    if (activeView && !isRestoringState) {
      const pos = window.scrollY || document.documentElement.scrollTop || 0;
      scrollPosMap.set(activeView, pos);
      saveSpaSnapshot();
    }
  }

  let scrollThrottleTimer = null;
  window.addEventListener("scroll", () => {
    if (scrollThrottleTimer) return;
    scrollThrottleTimer = setTimeout(() => {
      scrollThrottleTimer = null;
      recordCurrentScroll();
    }, 120);
  }, { passive: true });

  function restoreScrollForView(viewId) {
    const state = getStoredState();
    const pos = scrollPosMap.get(viewId) ?? state.scrolls?.[viewId] ?? 0;
    if (pos > 0) {
      isRestoringState = true;
      requestAnimationFrame(() => {
        window.scrollTo({ top: pos, behavior: "instant" });
        setTimeout(() => {
          window.scrollTo({ top: pos, behavior: "instant" });
          isRestoringState = false;
        }, 150);
      });
    }
  }

  function buildRouteHash(viewId) {
    if (viewId === "player") {
      return isLyricsViewStage ? "#/player?mode=lyrics" : "#/player";
    }
    if (viewId === "library") {
      const p = new URLSearchParams();
      if (libraryTab) p.set("tab", libraryTab);
      if (libraryTab === "classical") {
        if (typeof classicalWebState !== "undefined" && classicalWebState.tab && classicalWebState.tab !== "composers") {
          p.set("sub", classicalWebState.tab);
        }
        if (typeof classicalWebState !== "undefined" && classicalWebState.era) {
          p.set("era", classicalWebState.era);
        }
        if (typeof classicalWebState !== "undefined" && classicalWebState.form) {
          p.set("form", classicalWebState.form);
        }
        if (typeof classicalWebState !== "undefined" && classicalWebState.label) {
          p.set("label", classicalWebState.label);
        }
        if (typeof classicalWebState !== "undefined" && classicalWebState.hiRes) {
          p.set("hires", "1");
        }
        if (typeof classicalWebState !== "undefined" && classicalWebState.multiOnly) {
          p.set("multi", "1");
        }
      } else {
        if (localSubCat && localSubCat !== "songs") p.set("sub", localSubCat);
        if (currentPlaylist) p.set("playlist", currentPlaylist);
      }
      const qs = p.toString();
      return qs ? `#/library?${qs}` : "#/library";
    }
    if (viewId === "files") {
      const p = new URLSearchParams();
      if (fileCurrentRoot) p.set("root", fileCurrentRoot);
      if (fileCurrentPath) p.set("path", fileCurrentPath);
      const qs = p.toString();
      return qs ? `#/files?${qs}` : "#/files";
    }
    if (viewId === "downloads") {
      const p = new URLSearchParams();
      if (dlFilter && dlFilter !== "all") p.set("filter", dlFilter);
      if (!dlGrouped) p.set("grouped", "0");
      const qs = p.toString();
      return qs ? `#/downloads?${qs}` : "#/downloads";
    }
    if (viewId === "search") {
      const q = $("globalSearchInput")?.value?.trim();
      const p = new URLSearchParams();
      if (q) p.set("q", q);
      if (currentSearchSource && currentSearchSource !== "local") p.set("src", currentSearchSource);
      if (currentSearchKind !== "TRACK") p.set("kind", currentSearchKind);
      const qs = p.toString();
      return qs ? `#/search?${qs}` : "#/search";
    }
    return `#/${viewId}`;
  }

  function syncRouteToHash(replace = false) {
    if (sharedCode) return;
    const target = buildRouteHash(activeView);
    if (location.hash !== target) {
      if (replace) {
        history.replaceState(null, "", target);
      } else {
        ignoreNextHashChange = true;
        location.hash = target;
      }
    }
    saveSpaSnapshot();
  }

  function applyRouteFromHash(rawHash) {
    if (!rawHash || !rawHash.startsWith("#/")) {
      const snapshot = getStoredState();
      if (snapshot.view && ["player", "library", "search", "files", "downloads"].includes(snapshot.view)) {
        restoreFromSnapshot(snapshot);
      } else {
        showView("player", false);
        syncRouteToHash(true);
      }
      return;
    }

    const clean = rawHash.slice(2);
    const [viewPart, queryPart] = clean.split("?");
    const viewId = viewPart || "player";
    const params = new URLSearchParams(queryPart || "");

    if (viewId === "player") {
      const mode = params.get("mode");
      showView("player", false);
      switchStageMode(mode === "lyrics");
    } else if (viewId === "library") {
      const tab = params.get("tab") || "local";
      const sub = params.get("sub") || "";
      const pl = params.get("playlist") || "";
      libraryTab = tab;
      if (tab === "classical") {
        if (typeof classicalWebState !== "undefined" && ["composers", "albums", "works", "performers"].includes(sub)) {
          classicalWebState.tab = sub;
        }
        if (typeof classicalWebState !== "undefined") {
          classicalWebState.era = params.get("era") || "";
          classicalWebState.form = params.get("form") || "";
          classicalWebState.label = params.get("label") || "";
          classicalWebState.hiRes = params.get("hires") === "1";
          classicalWebState.multiOnly = params.get("multi") === "1";
        }
      } else {
        localSubCat = sub || "songs";
        currentPlaylist = pl;
        document.querySelectorAll("[data-local-cat]").forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === localSubCat)));
      }
      document.querySelectorAll("[data-lib]").forEach(b => b.setAttribute("aria-current", String(b.dataset.lib === tab)));
      showView("library", false);
    } else if (viewId === "files") {
      const root = params.get("root");
      const path = params.get("path") || "";
      if (root) fileCurrentRoot = root;
      fileCurrentPath = path;
      showView("files", false);
    } else if (viewId === "downloads") {
      const filter = params.get("filter") || "all";
      const grouped = params.get("grouped") !== "0";
      dlFilter = filter;
      dlGrouped = grouped;
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", String(b.dataset.dlFilter === filter)));
      showView("downloads", false);
    } else if (viewId === "search") {
      const q = params.get("q") || "";
      const src = params.get("src") || "local";
      const requestedKind = params.get("kind");
      const kind = Object.prototype.hasOwnProperty.call(KIND_NAMES, requestedKind) ? requestedKind : "TRACK";
      if (q !== $("globalSearchInput").value.trim() || src !== currentSearchSource || kind !== currentSearchKind) clearSearchResults();
      $("globalSearchInput").value = q;
      currentSearchSource = src;
      currentSearchKind = kind;
      document.querySelectorAll("[data-search-kind]").forEach(button =>
        button.setAttribute("aria-current", String(button.dataset.searchKind === kind)));
      syncSearchSourceControls();
      showView("search", false);
    } else {
      showView(viewId, false);
    }

    saveSpaSnapshot();
  }

  function restoreFromSnapshot(snapshot) {
    if (!snapshot || !snapshot.view) {
      showView("player", false);
      syncRouteToHash(true);
      return;
    }
    const viewId = snapshot.view;
    if (snapshot.player?.mode) {
      isLyricsViewStage = (snapshot.player.mode === "lyrics");
    }
    if (snapshot.library) {
      libraryTab = snapshot.library.tab || "local";
      if (libraryTab === "classical" && typeof classicalWebState !== "undefined"
          && ["composers", "albums", "works", "performers"].includes(snapshot.library.sub)) {
        classicalWebState.tab = snapshot.library.sub;
      } else {
        localSubCat = snapshot.library.sub || "songs";
      }
      currentPlaylist = snapshot.library.playlist || "";
      document.querySelectorAll("[data-lib]").forEach(b => b.setAttribute("aria-current", String(b.dataset.lib === libraryTab)));
      document.querySelectorAll("[data-local-cat]").forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === localSubCat)));
    }
    if (snapshot.files) {
      if (snapshot.files.root) fileCurrentRoot = snapshot.files.root;
      fileCurrentPath = snapshot.files.path || "";
    }
    if (snapshot.downloads) {
      dlFilter = snapshot.downloads.filter || "all";
      dlGrouped = (snapshot.downloads.grouped !== false);
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", String(b.dataset.dlFilter === dlFilter)));
    }
    showView(viewId, false);
    if (viewId === "player") {
      switchStageMode(isLyricsViewStage);
    }
    syncRouteToHash(true);
  }

  window.addEventListener("hashchange", () => {
    if (ignoreNextHashChange) {
      ignoreNextHashChange = false;
      return;
    }
    applyRouteFromHash(location.hash);
  });

  // --- Navigation & View Switching ---
  function syncNavSelection(viewId = activeView) {
    $("tabNavPlayer")?.setAttribute("aria-current", String(viewId === "player"));
    $("tabNavSearch")?.setAttribute("aria-current", String(viewId === "search"));
    $("tabNavFiles")?.setAttribute("aria-current", String(viewId === "files"));
    $("tabNavDownloads")?.setAttribute("aria-current", String(viewId === "downloads"));

    document.querySelectorAll(".app-sidebar [data-lib]").forEach(btn => {
      btn.setAttribute("aria-current", String(viewId === "library" && btn.dataset.lib === libraryTab));
    });
    document.querySelectorAll("#mobileLibSources [data-lib]").forEach(btn => {
      btn.setAttribute("aria-current", String(btn.dataset.lib === libraryTab));
    });
    document.querySelectorAll("[data-mob-nav]").forEach(btn => {
      const target = btn.dataset.mobNav;
      const active =
        (target === "local" && viewId === "library" && libraryTab !== "classical") ||
        (target === "classical" && viewId === "library" && libraryTab === "classical") ||
        (target === "search" && viewId === "search") ||
        (target === "downloads" && viewId === "downloads") ||
        (target === "files" && viewId === "files");
      btn.setAttribute("aria-current", String(active));
    });
  }

  function showView(viewId, updateHash = true, skipLoad = false) {
    if (webPlayerMode) {
      if (viewId === "files") viewId = "library";
      if (viewId === "downloads" && (typeof webAuthPerms !== "object" || !webAuthPerms?.allowDownload)) {
        viewId = "library";
      }
      if (viewId === "library" && typeof isWebLibraryTabAllowed === "function" && !isWebLibraryTabAllowed(libraryTab)) {
        libraryTab = "local";
      }
    }
    if (activeView && activeView !== viewId) {
      recordCurrentScroll();
    }
    activeView = viewId;
    document.body.dataset.view = viewId;
    $("viewPlayer").hidden = viewId !== "player";
    $("viewLibrary").hidden = viewId !== "library";
    $("viewSearch").hidden = viewId !== "search";
    $("viewFiles").hidden = viewId !== "files";
    $("viewDownloads").hidden = viewId !== "downloads";

    syncNavSelection(viewId);

    if (updateHash) {
      syncRouteToHash();
    }

    if (viewId === "library" && !skipLoad) {
      loadLibrary();
      if (!webPlayerMode) pollFill();
      renderAiMoodRadioChips("aiMoodRadioChipsLib");
    }
    if (viewId === "search") {
      renderAiMoodRadioChips("aiMoodRadioChipsSearch");
    }
    if (viewId === "files") loadFiles();
    if (viewId === "downloads") loadDownloads();
    if (viewId === "player") {
      if (typeof syncStageViewportLayout === "function") syncStageViewportLayout();
      const curTrack = lastState?.nowPlaying || lastState?.queue?.[lastState.index];
      if (curTrack && (isLyricsViewStage || window.innerWidth >= 960)) {
        fetchAndRenderLyrics(curTrack);
      }
      restoreScrollForView("player");
    }
  }

  $("tabNavPlayer").addEventListener("click", () => showView("player"));
  $("tabNavSearch").addEventListener("click", () => {
    showView("search");
    setTimeout(() => $("globalSearchInput").focus(), 100);
  });
  $("tabNavFiles").addEventListener("click", () => showView("files"));

  document.querySelectorAll("[data-mob-nav]").forEach(btn => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.mobNav;
      if (target === "local") {
        if (libraryTab === "classical") libraryTab = "local";
        detailStack = [];
        currentCollection = null;
        showView("library");
      } else if (target === "classical") {
        libraryTab = "classical";
        classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "", era: "", form: "", label: "", hiRes: false, multiOnly: false, focusOpen: false };
        detailStack = [];
        currentCollection = null;
        $("librarySearchInput").value = "";
        showView("library");
      } else if (target === "search") {
        showView("search");
        setTimeout(() => $("globalSearchInput").focus(), 100);
      } else {
        showView(target);
      }
    });
  });


  // --- Stage Mode & Right Inspector Drawer ---
  let isLyricsViewStage = false;
  let activeRightTab = "queue";

  function syncDrawerTriggerButtons() {
    const isOpen = document.body.classList.contains("right-drawer-open");
    $("miniBtnQueue")?.classList.toggle("active", isOpen && activeRightTab === "queue");
    $("miniBtnLyrics")?.classList.toggle("active", isOpen && activeRightTab === "lyrics");
    $("btnOpenNotes")?.classList.toggle("active", isOpen && activeRightTab === "notes");
    if ($("rightDrawerBackdrop")) {
      $("rightDrawerBackdrop").hidden = !(isOpen && window.innerWidth <= 1220);
    }
  }

  function openRightDrawer(tab = "queue") {
    activeRightTab = tab;
    document.body.classList.add("right-drawer-open");
    switchSideTab(tab);
    syncDrawerTriggerButtons();
  }

  function closeRightDrawer() {
    document.body.classList.remove("right-drawer-open");
    syncDrawerTriggerButtons();
  }

  function toggleRightDrawer(tab = "queue") {
    const isOpen = document.body.classList.contains("right-drawer-open");
    if (isOpen && activeRightTab === tab) {
      closeRightDrawer();
    } else {
      openRightDrawer(tab);
    }
  }

  function syncStageViewportLayout() {
    const desktop = window.innerWidth >= 960;
    const rightCol = $("stageRightCol");
    if (desktop) {
      $("artworkBox").hidden = false;
      if (rightCol) rightCol.hidden = false;
      $("stageLyricsWrap").hidden = false;
    } else {
      $("artworkBox").hidden = isLyricsViewStage;
      if (rightCol) rightCol.hidden = !isLyricsViewStage;
      $("stageLyricsWrap").hidden = !isLyricsViewStage;
    }
  }

  function switchStageMode(showLyrics) {
    isLyricsViewStage = showLyrics;
    $("stageSwitchArtwork").classList.toggle("active", !showLyrics);
    $("stageSwitchLyrics").classList.toggle("active", showLyrics);
    $("stageSwitchArtwork").setAttribute("aria-selected", String(!showLyrics));
    $("stageSwitchLyrics").setAttribute("aria-selected", String(showLyrics));
    $("btnOpenLyrics")?.classList.toggle("active", showLyrics);
    syncStageViewportLayout();

    if ((showLyrics || window.innerWidth >= 960) && lastState) {
      const track = lastState.nowPlaying || lastState.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
      const pos = (lastState.position || 0) / 1000;
      activeLyricIndex = -1;
      syncLyricsPosition(pos);
    }
    if (activeView === "player") syncRouteToHash();
  }

  window.addEventListener("resize", () => {
    syncStageViewportLayout();
    syncDrawerTriggerButtons();
  });

  $("stageSwitchArtwork").addEventListener("click", () => switchStageMode(false));
  $("stageSwitchLyrics").addEventListener("click", () => switchStageMode(true));
  $("artworkBox").addEventListener("click", () => {
    if (window.innerWidth < 960) switchStageMode(true);
    else openFullscreen(false);
  });
  $("btnOpenLyrics")?.addEventListener("click", () => switchStageMode(!isLyricsViewStage));

  $("btnStageQueueMobile")?.addEventListener("click", () => toggleRightDrawer("queue"));
  $("miniBtnQueue")?.addEventListener("click", () => toggleRightDrawer("queue"));
  $("miniBtnQueueMob")?.addEventListener("click", e => {
    e.stopPropagation();
    toggleRightDrawer("queue");
  });
  $("btnStageNotes")?.addEventListener("click", () => openRightDrawer("notes"));
  $("btnCloseRightDrawer")?.addEventListener("click", closeRightDrawer);
  $("rightDrawerBackdrop")?.addEventListener("click", closeRightDrawer);

  $("btnStageFs").addEventListener("click", () => openFullscreen(isLyricsViewStage));
  $("btnStageFsMobile")?.addEventListener("click", () => openFullscreen(isLyricsViewStage));
  $("btnExpandFs")?.addEventListener("click", () => openFullscreen(false));
  $("btnStageLyricsDownload").addEventListener("click", () => {
    if (lyricsTrack) openLyricsPicker(lyricsTrack);
  });

  // --- Fullscreen Cinema Player Modal (CloudDrive2-inspired Two-Column Stage) ---
  let fullscreenOpener;
  let fullscreenQueueKey = "";
  let fsActiveTab = "queue"; // "queue" | "lyrics" | "info"
  let fsPanelVisible = true;
  let fsShowRemaining = true;
  let fsPlaybackRate = 1;
  let fsSleepMode = 0; // 0=off, >0=minutes, -1=end of track
  let fsSleepEndsAt = 0;
  let fsSleepTrackId = null;
  let fsSleepTicker = null;
  let fsPaletteUrl = "";

  function applyFsPaletteRgb(bgRgb, accentRgb) {
    const el = $("fullscreenPlayer");
    if (!el) return;
    el.style.setProperty("--fs-bg-rgb", bgRgb.join(", "));
    el.style.setProperty("--fs-accent-rgb", accentRgb.join(", "));
  }

  function hslToRgbTuple(h, s, l) {
    const c = (1 - Math.abs(2 * l - 1)) * s;
    const x = c * (1 - Math.abs(((h / 60) % 2) - 1));
    const m = l - c / 2;
    let r = 0, g = 0, b = 0;
    if (h < 60) [r, g, b] = [c, x, 0];
    else if (h < 120) [r, g, b] = [x, c, 0];
    else if (h < 180) [r, g, b] = [0, c, x];
    else if (h < 240) [r, g, b] = [0, x, c];
    else if (h < 300) [r, g, b] = [x, 0, c];
    else [r, g, b] = [c, 0, x];
    return [Math.round((r + m) * 255), Math.round((g + m) * 255), Math.round((b + m) * 255)];
  }

  function extractFsPaletteFromImg(img, fallbackSeed = "") {
    const src = img?.currentSrc || img?.src || "";
    if (src && src === fsPaletteUrl) return;
    if (src && img && img.complete && img.naturalWidth > 0) {
      try {
        const cv = document.createElement("canvas");
        cv.width = 16;
        cv.height = 16;
        const ctx = cv.getContext("2d", { willReadFrequently: true });
        if (ctx) {
          ctx.drawImage(img, 0, 0, 16, 16);
          const data = ctx.getImageData(0, 0, 16, 16).data;
          let rSum = 0, gSum = 0, bSum = 0, wSum = 0;
          for (let i = 0; i < data.length; i += 4) {
            const r = data[i], g = data[i + 1], b = data[i + 2];
            const mx = Math.max(r, g, b), mn = Math.min(r, g, b);
            const sat = mx > 0 ? (mx - mn) / mx : 0;
            const w = 1 + sat * 2.5;
            rSum += r * w;
            gSum += g * w;
            bSum += b * w;
            wSum += w;
          }
          if (wSum > 0) {
            const r = rSum / wSum, g = gSum / wSum, b = bSum / wSum;
            // Deep cinema backdrop tint (~10-14% lightness) + soft warm accent highlight (~72% lightness)
            const bg = [
              Math.max(12, Math.min(44, Math.round(r * 0.24 + 8))),
              Math.max(11, Math.min(40, Math.round(g * 0.24 + 8))),
              Math.max(14, Math.min(46, Math.round(b * 0.24 + 10))),
            ];
            const lum = Math.max(1, (r + g + b) / 3);
            const boost = Math.min(2.2, 185 / lum);
            const acc = [
              Math.max(145, Math.min(238, Math.round(r * boost * 0.72 + 56))),
              Math.max(135, Math.min(226, Math.round(g * boost * 0.72 + 52))),
              Math.max(140, Math.min(234, Math.round(b * boost * 0.72 + 54))),
            ];
            fsPaletteUrl = src;
            applyFsPaletteRgb(bg, acc);
            return;
          }
        }
      } catch (_) {}
    }
    const hue = typeof hueOf === "function" ? hueOf(fallbackSeed || "ListeningRoom") : 220;
    applyFsPaletteRgb(hslToRgbTuple(hue, 0.22, 0.09), hslToRgbTuple(hue, 0.34, 0.72));
  }

  $("fsArtworkImg")?.addEventListener("load", () => {
    const tr = lastState?.nowPlaying || lastState?.queue?.[lastState?.index];
    extractFsPaletteFromImg($("fsArtworkImg"), tr?.album || tr?.title || "");
  });

  function formatFsTotalDuration(pos, dur) {
    const el = $("fsTotalDuration");
    if (!el) return;
    if (!Number.isFinite(dur) || dur <= 0) {
      el.textContent = "0:00";
      return;
    }
    if (fsShowRemaining) {
      const rem = Math.max(0, dur - pos);
      el.textContent = `-${formatTime(rem)}`;
    } else {
      el.textContent = formatTime(dur);
    }
  }

  $("fsTotalDuration")?.addEventListener("click", () => {
    fsShowRemaining = !fsShowRemaining;
    if (lastState) {
      const live = (webPlayerMode && typeof getWebAudioProgress === "function") ? getWebAudioProgress() : null;
      const pos = live ? live.pos : ((lastState.position || 0) / 1000);
      const dur = live && live.dur > 0 ? live.dur : ((lastState.duration || 0) / 1000);
      formatFsTotalDuration(pos, dur);
    }
  });

  function updateFsSignalInfo(state) {
    const track = state?.nowPlaying || state?.queue?.[state?.index] || null;
    const rawIdx = typeof state?.rawIndex === "number" ? state.rawIndex : (state?.index ?? -1);
    const total = state?.queueTotal || (state?.queue?.length || 0);
    const posEl = $("fsTrackPos");
    if (posEl) {
      if (track && total > 0 && rawIdx >= 0) {
        posEl.textContent = `第 ${rawIdx + 1} / ${total} 首`;
        posEl.hidden = false;
      } else {
        posEl.hidden = true;
      }
    }

    const fmt = (track?.audioFormat || (track?.lossless === false ? "AAC" : "FLAC")).toUpperCase();
    const rawSpec = state?.audioSummary || track?.audioSummary || track?.audioBadge || state?.actualLevel || (track?.lossless ? "无损" : "标准流媒体");
    const cleanSpec = String(rawSpec || "").replace(new RegExp(`^${fmt}\\s*[·•\\-:]?\\s*`, "i"), "").trim() || rawSpec;
    const srcName = track?.source || (track?.isLocal ? "本地曲库" : "网络流媒体");
    const qVal = (webPlayerMode && typeof getWebStreamQuality === "function") ? getWebStreamQuality() : String(state?.quality ?? "3");

    let transport = "远端播放器原生解码";
    let output = state?.deviceName || "远端音频输出";
    if (webPlayerMode) {
      if (qVal === "1") transport = "320k AAC 省流转码";
      else if (qVal === "0") transport = "48kHz FLAC 稳流重采样";
      else transport = "原盘直通 · 302 网盘直连";
      output = "本机浏览器无损解码输出";
    }

    const codecBadge = track ? (qVal === "1" && webPlayerMode ? "AAC" : fmt) : "IDLE";
    if ($("fsSignalCodec")) $("fsSignalCodec").textContent = codecBadge;
    if ($("fsSignalChain")) {
      $("fsSignalChain").textContent = track
        ? `${cleanSpec ? cleanSpec + " → " : ""}${transport} → ${webPlayerMode ? "浏览器输出" : "设备输出"}`
        : "选择任意曲目开始无损聆听";
    }
    if ($("fsInfoSource")) $("fsInfoSource").textContent = track ? srcName : "—";
    if ($("fsInfoSpec")) $("fsInfoSpec").textContent = track ? (cleanSpec && cleanSpec !== fmt ? `${fmt} · ${cleanSpec}` : fmt) : "—";
    if ($("fsInfoTransport")) $("fsInfoTransport").textContent = track ? transport : "—";
    if ($("fsInfoOutput")) $("fsInfoOutput").textContent = output;

    if ($("fsQualityCard")) $("fsQualityCard").hidden = !webPlayerMode;
    if ($("fsSpeedCard")) $("fsSpeedCard").hidden = !webPlayerMode;
    document.querySelectorAll("[data-fs-q]").forEach(btn => {
      btn.classList.toggle("active", btn.dataset.fsQ === qVal);
    });
    document.querySelectorAll("[data-fs-speed]").forEach(btn => {
      btn.classList.toggle("active", Number(btn.dataset.fsSpeed) === fsPlaybackRate);
    });
    if ($("fsRepeatOneBadge")) $("fsRepeatOneBadge").hidden = state?.repeat !== 2;

    // Sleep-after-current-track trigger check
    if (fsSleepMode === -1 && fsSleepTrackId != null && track?.id && track.id !== fsSleepTrackId) {
      setFsSleepTimer(0);
      if (state?.playing) {
        if (webPlayerMode && typeof toggleWebAudioImmediate === "function") toggleWebAudioImmediate();
        call("toggle");
        toast("睡眠定时：本首已播完，自动暂停播放", "i-moon");
      }
    }
  }

  function syncFsRightColumnUI() {
    const player = $("fullscreenPlayer");
    if (!player) return;
    const isMobile = window.innerWidth < 860;
    player.classList.toggle("panel-collapsed", !fsPanelVisible);
    player.classList.toggle("mobile-panel-open", isMobile && fsPanelVisible);

    const showQueue = fsPanelVisible && fsActiveTab === "queue";
    const showLyrics = fsPanelVisible && fsActiveTab === "lyrics";
    const showInfo = fsPanelVisible && fsActiveTab === "info";

    isLyricsViewFs = showLyrics && player.classList.contains("active");
    player.dataset.mode = showLyrics ? "lyrics" : "artwork";

    if ($("fsQueuePanel")) $("fsQueuePanel").hidden = !showQueue;
    if ($("fsLyricsSection")) $("fsLyricsSection").hidden = !showLyrics;
    if ($("fsInfoSection")) $("fsInfoSection").hidden = !showInfo;

    $("fsSwitchArtwork")?.classList.toggle("active", showQueue);
    $("fsSwitchArtwork")?.setAttribute("aria-selected", String(showQueue));
    $("fsSwitchLyrics")?.classList.toggle("active", showLyrics);
    $("fsSwitchLyrics")?.setAttribute("aria-selected", String(showLyrics));
    $("fsSwitchInfo")?.classList.toggle("active", showInfo);
    $("fsSwitchInfo")?.setAttribute("aria-selected", String(showInfo));

    $("fsBtnQueue")?.classList.toggle("active", showQueue);
    $("fsBtnQueue")?.setAttribute("aria-expanded", String(showQueue));
    $("fsBtnLyricsToggle")?.classList.toggle("active", showLyrics);
    $("fsBtnMore")?.classList.toggle("active", showInfo);
    $("btnFsInfo")?.classList.toggle("active", showInfo);

    if (showQueue && lastState) updateFullscreenQueue(lastState);
    if (showLyrics && lastState) {
      const track = lastState.nowPlaying || lastState.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
      const live = (webPlayerMode && typeof getWebAudioProgress === "function") ? getWebAudioProgress() : null;
      const pos = live ? live.pos : ((lastState.position || 0) / 1000);
      activeLyricIndex = -1;
      syncLyricsPosition(pos);
    }
    if (showInfo && lastState) updateFsSignalInfo(lastState);
  }

  function setFsPanelTab(tab, allowToggleCollapse = false) {
    if (allowToggleCollapse && fsPanelVisible && fsActiveTab === tab) {
      fsPanelVisible = false;
    } else {
      fsActiveTab = tab;
      fsPanelVisible = true;
    }
    syncFsRightColumnUI();
  }

  function openFullscreen(showLyrics = false) {
    const player = $("fullscreenPlayer");
    if (!player.classList.contains("active")) fullscreenOpener = document.activeElement;
    player.inert = false;
    player.classList.add("active");
    fsActiveTab = showLyrics ? "lyrics" : "queue";
    fsPanelVisible = window.innerWidth >= 860 ? true : showLyrics;
    syncFsRightColumnUI();
    if (lastState) {
      updateFsSignalInfo(lastState);
      const tr = lastState.nowPlaying || lastState.queue?.[lastState.index];
      extractFsPaletteFromImg($("fsArtworkImg"), tr?.album || tr?.title || "");
    }
    $("btnCloseFullscreen").focus({ preventScroll: true });
  }

  function closeFullscreen() {
    const player = $("fullscreenPlayer");
    if (document.fullscreenElement) {
      document.exitFullscreen().catch(() => {});
    }
    player.classList.remove("active");
    player.inert = true;
    isLyricsViewFs = false;
    fullscreenOpener?.focus({ preventScroll: true });
  }

  function toggleFullscreenQueue(open) {
    if (open) {
      fsActiveTab = "queue";
      fsPanelVisible = true;
    } else if (fsActiveTab === "queue") {
      fsPanelVisible = false;
    }
    syncFsRightColumnUI();
  }

  function updateFullscreenQueue(state) {
    if (!$("fsQueuePanel") || $("fsQueuePanel").hidden) return;
    const queue = state?.queue || [];
    const index = state?.index ?? -1;
    const total = state?.queueTotal || queue.length;
    const key = JSON.stringify([index, state?.queueOffset || 0, total, state?.revision ?? state?.queueRevision ?? queue.map(track => [track.id, track.title, track.artist])]);
    if (key === fullscreenQueueKey) return;
    fullscreenQueueKey = key;
    const list = $("fsQueueList");
    const top = list.scrollTop;
    const totalSec = queue.reduce((acc, t) => acc + (Number(t?.duration) || 0), 0);
    const durLabel = totalSec > 0 ? ` · ${formatTime(totalSec)}` : "";
    $("fsQueueTitle").textContent = total ? `${total} 首歌曲${durLabel}` : "队列空闲";
    renderQueue(queue, index, list, state);
    list.scrollTop = top;
  }

  function toggleNativeBrowserFullscreen() {
    const target = $("fullscreenPlayer") || document.documentElement;
    if (!document.fullscreenElement) {
      target.requestFullscreen?.().catch(() => {
        toast("当前浏览器环境不支持原生全屏");
      });
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  }

  document.addEventListener("fullscreenchange", () => {
    const isNative = Boolean(document.fullscreenElement);
    $("fsBtnNativeFs")?.classList.toggle("active", isNative);
    $("fsNativeIcon")?.setAttribute("href", isNative ? "#i-fs-exit" : "#i-fs-enter");
  });

  function setFsSleepTimer(minutes) {
    if (fsSleepTicker) {
      clearInterval(fsSleepTicker);
      fsSleepTicker = null;
    }
    fsSleepMode = Number(minutes) || 0;
    fsSleepEndsAt = fsSleepMode > 0 ? Date.now() + fsSleepMode * 60 * 1000 : 0;
    fsSleepTrackId = fsSleepMode === -1 ? (lastState?.nowPlaying?.id ?? null) : null;
    document.querySelectorAll("[data-fs-sleep]").forEach(btn => {
      btn.classList.toggle("active", Number(btn.dataset.fsSleep) === fsSleepMode);
    });
    const statusEl = $("fsSleepStatus");
    if (fsSleepMode === 0) {
      if (statusEl) statusEl.textContent = "";
      return;
    }
    if (fsSleepMode === -1) {
      if (statusEl) statusEl.textContent = "本首播完后自动暂停";
      toast("睡眠定时：当前曲目播完后自动暂停", "i-moon");
      return;
    }
    const tick = () => {
      const leftMs = fsSleepEndsAt - Date.now();
      if (leftMs <= 0) {
        setFsSleepTimer(0);
        if (lastState?.playing) {
          if (webPlayerMode && typeof toggleWebAudioImmediate === "function") toggleWebAudioImmediate();
          call("toggle");
        }
        toast("睡眠定时时间到，已自动暂停播放", "i-moon");
        return;
      }
      if (statusEl) statusEl.textContent = `剩余 ${formatTime(leftMs / 1000)}`;
    };
    tick();
    fsSleepTicker = setInterval(tick, 1000);
    toast(`睡眠定时已设为 ${fsSleepMode} 分钟`, "i-moon");
  }

  // Bind all Fullscreen buttons & pill tabs
  $("fsSwitchArtwork")?.addEventListener("click", () => setFsPanelTab("queue", false));
  $("fsSwitchLyrics")?.addEventListener("click", () => setFsPanelTab("lyrics", false));
  $("fsSwitchInfo")?.addEventListener("click", () => setFsPanelTab("info", false));
  $("fsBtnQueue")?.addEventListener("click", () => setFsPanelTab("queue", true));
  $("fsBtnLyricsToggle")?.addEventListener("click", () => setFsPanelTab("lyrics", true));
  $("fsBtnMore")?.addEventListener("click", () => setFsPanelTab("info", true));
  $("btnFsInfo")?.addEventListener("click", () => setFsPanelTab("info", true));
  $("fsSignalPill")?.addEventListener("click", () => setFsPanelTab("info", true));
  $("btnFsNativeFs")?.addEventListener("click", toggleNativeBrowserFullscreen);
  $("fsBtnNativeFs")?.addEventListener("click", toggleNativeBrowserFullscreen);
  $("btnFsStop")?.addEventListener("click", closeFullscreen);
  $("fsQueueClose")?.addEventListener("click", () => toggleFullscreenQueue(false));
  $("btnFsClearQueue")?.addEventListener("click", () => {
    call("clear");
    toast("已清空后续队列");
  });

  document.querySelectorAll("[data-fs-q]").forEach(btn => {
    btn.addEventListener("click", () => {
      if (webPlayerMode && typeof setWebStreamQuality === "function") {
        setWebStreamQuality(btn.dataset.fsQ);
        if (lastState) updateFsSignalInfo(lastState);
      }
    });
  });
  document.querySelectorAll("[data-fs-speed]").forEach(btn => {
    btn.addEventListener("click", () => {
      const rate = Number(btn.dataset.fsSpeed) || 1;
      fsPlaybackRate = rate;
      const aud = $("webLosslessAudio");
      if (aud) aud.playbackRate = rate;
      document.querySelectorAll("[data-fs-speed]").forEach(b => b.classList.toggle("active", Number(b.dataset.fsSpeed) === rate));
      toast(`播放倍速：${rate}×`);
    });
  });
  document.querySelectorAll("[data-fs-sleep]").forEach(btn => {
    btn.addEventListener("click", () => setFsSleepTimer(Number(btn.dataset.fsSleep) || 0));
  });

  $("fullscreenPlayer").addEventListener("keydown", event => {
    const tag = document.activeElement?.tagName;
    if (tag === "INPUT" && document.activeElement?.type !== "range") return;
    const keyLow = event.key.toLowerCase();
    if (event.key === "Escape") {
      event.preventDefault();
      closeFullscreen();
      return;
    }
    if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
      if (tag === "INPUT") return;
      event.preventDefault();
      const delta = (event.shiftKey ? 10 : 5) * (event.key === "ArrowRight" ? 1 : -1);
      const live = (webPlayerMode && typeof getWebAudioProgress === "function") ? getWebAudioProgress() : null;
      const curSec = live ? live.pos : ((lastState?.position || 0) / 1000);
      const durSec = live && live.dur > 0 ? live.dur : ((lastState?.duration || 0) / 1000);
      const nextMs = Math.max(0, Math.min(durSec > 0 ? durSec : curSec + 60, curSec + delta)) * 1000;
      if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(nextMs);
      call("seek", { ms: Math.round(nextMs) });
      return;
    }
    if (keyLow === "n") { event.preventDefault(); call("next"); return; }
    if (keyLow === "p") { event.preventDefault(); call("previous"); return; }
    if (keyLow === "m") { event.preventDefault(); $("fsBtnMute")?.click(); return; }
    if (keyLow === "q") { event.preventDefault(); setFsPanelTab("queue", true); return; }
    if (keyLow === "y") { event.preventDefault(); setFsPanelTab("lyrics", true); return; }
    if (keyLow === "i") { event.preventDefault(); setFsPanelTab("info", true); return; }
    if (keyLow === "f") { event.preventDefault(); toggleNativeBrowserFullscreen(); return; }
    if (event.key !== "Tab") return;
    const controls = [...$("fullscreenPlayer").querySelectorAll("button:not(:disabled), input:not(:disabled), [tabindex=\"0\"]")].filter(el => el.getClientRects().length);
    const first = controls[0];
    const last = controls[controls.length - 1];
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last?.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first?.focus();
    }
  });
  $("miniPlayerOpen").addEventListener("click", () => openFullscreen(isLyricsViewStage));
  $("miniBtnLyrics").addEventListener("click", () => {
    if (window.innerWidth >= 960) toggleRightDrawer("lyrics");
    else openFullscreen(true);
  });
  $("btnCloseFullscreen").addEventListener("click", closeFullscreen);

  function searchPlayingCredit(kind) {
    const track = lastState?.nowPlaying || lastState?.queue?.[lastState?.index];
    const query = (kind === "ALBUM" ? track?.album : track?.artist)?.trim();
    if (!query) return;
    if ($("fullscreenPlayer").classList.contains("active")) closeFullscreen();
    currentSearchSource = ["tidal", "qobuz", "netease"].includes(track.kind) ? track.kind : "local";
    currentSearchKind = kind;
    $("globalSearchInput").value = query;
    syncSearchSourceControls();
    document.querySelectorAll("[data-search-kind]").forEach(button =>
      button.setAttribute("aria-current", String(button.dataset.searchKind === kind)));
    showView("search");
    executeGlobalSearch();
  }

  for (const id of ["trackArtist", "fsTrackArtist"]) {
    $(id).addEventListener("click", () => searchPlayingCredit("ARTIST"));
  }
  for (const id of ["trackAlbum", "fsTrackAlbum"]) {
    $(id).addEventListener("click", () => searchPlayingCredit("ALBUM"));
  }

  function switchFullscreenMode(showLyrics) {
    setFsPanelTab(showLyrics ? "lyrics" : "queue", false);
  }


  // --- Formatter & Utilities ---
  function formatTime(seconds) {
    if (isNaN(seconds) || seconds < 0) return "0:00";
    const m = Math.floor(seconds / 60);
    const s = Math.floor(seconds % 60);
    return `${m}:${s < 10 ? "0" : ""}${s}`;
  }

  const tidalImage = /^https:\/\/resources\.tidal\.com\/images\/[a-f0-9/]+\/\d+x\d+\.jpg$/i;
  function maybeProxyOverseasArt(url) {
    if (!url || !webPlayerMode) return url;
    if (url.startsWith("https://resources.tidal.com/") || url.startsWith("https://static.qobuz.com/") || url.startsWith("http://static.qobuz.com/")) {
      return `/api/artwork/ext?u=${encodeURIComponent(url)}`;
    }
    return url;
  }
  function getArtworkUrl(item, size = 640) {
    if (!item) return "";
    let cover = "";
    if (typeof item === "string") {
      cover = item;
    } else {
      if (item.coverUrl) return maybeProxyOverseasArt(item.coverUrl);
      cover = item.cover || item.picture || item.image || "";
      if (!cover && item.id && (item.isLocal || item.source === "本地音乐" || item.id < 0)) {
        return `/api/artwork/${item.id}`;
      }
    }
    if (!cover) return "";
    if (tidalImage.test(cover)) {
      return maybeProxyOverseasArt(cover.replace(/\/\d+x\d+\.jpg$/i, `/${size}x${size}.jpg`));
    }
    if (/^[0-9a-fA-F-]{36}$/.test(cover)) {
      return maybeProxyOverseasArt(`https://resources.tidal.com/images/${cover.replace(/-/g, "/")}/${size}x${size}.jpg`);
    }
    if (cover.includes("music.126.net") && !cover.includes("param=")) {
      return `${cover}${cover.includes("?") ? "&" : "?"}param=${size}y${size}`;
    }
    return maybeProxyOverseasArt(cover);
  }

  function letterOf(title) {
    const name = (title || "").trim().replace(/\.(flac|wav|mp3|m4a|aac|ogg|oga|opus|ape|wv|aiff?|alac|wma)$/i, "");
    return name ? [...name][0].toUpperCase() : "♪";
  }

  function hueOf(text) {
    let hash = 0;
    for (const char of text || "") hash = (hash * 31 + char.codePointAt(0)) | 0;
    return Math.abs(hash * 37) % 360;
  }

  function artworkHref(url) {
    if (!url) return "";
    try { return new URL(url, location.href).href; }
    catch { return url; }
  }

  function applyArtwork(container, img, url, title) {
    const name = title || "";
    const letter = letterOf(name);
    const hue = hueOf(name);
    if (container) {
      container.dataset.letter = letter;
      container.style.setProperty("--art-hue", hue);
      container.style.setProperty("--hue", hue);
    }
    if (!img) return;
    const wanted = artworkHref(url);
    const current = img.getAttribute("src") ? artworkHref(img.src) : "";
    const showing = !img.hidden && img.complete && img.naturalWidth > 0;
    // Already on screen: leave it so seek and volume do not reload the file.
    if (current === wanted && showing) return;
    // Hidden player covers must not use lazy loading, or the browser never fetches them.
    const eager = img.hidden || !showing;
    if (current === wanted && eager && img.loading === "eager" && !img.complete) return;
    img.loading = eager ? "eager" : "lazy";
    img.decoding = "async";
    if (!url) {
      img.hidden = true;
      img.removeAttribute("src");
      if (container) {
        container.classList.remove("art-loaded");
        container.classList.add("art-failed");
      }
      return;
    }
    img.onload = () => {
      img.hidden = false;
      if (container) {
        container.classList.remove("art-failed");
        container.classList.add("art-loaded");
      }
    };
    img.onerror = () => {
      img.hidden = true;
      if (container) {
        container.classList.remove("art-loaded");
        container.classList.add("art-failed");
      }
    };
    if (current === wanted) img.removeAttribute("src");
    img.src = url;
    if (img.complete && img.naturalWidth > 0) {
      img.hidden = false;
      if (container) {
        container.classList.remove("art-failed");
        container.classList.add("art-loaded");
      }
    }
  }


  // --- Lyrics Parser & Engine ---
  function parseLrc(text) {
    if (!text) return [];
    const lines = text.split("\n");
    const result = [];
    const timeRegex = /\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
    for (const raw of lines) {
      let match;
      const times = [];
      let lastIndex = 0;
      timeRegex.lastIndex = 0;
      while ((match = timeRegex.exec(raw)) !== null) {
        const min = parseInt(match[1], 10);
        const sec = parseInt(match[2], 10);
        const ms = match[3] ? parseFloat("0." + match[3]) : 0;
        times.push(min * 60 + sec + ms);
        lastIndex = timeRegex.lastIndex;
      }
      const content = raw.slice(lastIndex).trim();
      if (content && times.length > 0) {
        for (const t of times) result.push({ time: t, text: content });
      }
    }
    result.sort((a, b) => a.time - b.time);
    const folded = [];
    for (const line of result) {
      const prev = folded[folded.length - 1];
      if (prev && Math.abs(prev.time - line.time) < 0.001 && !prev.translation && prev.text !== line.text) {
        prev.translation = line.text;
      } else folded.push(line);
    }
    return folded;
  }

  function buildLyricsFragment(lyrics) {
    const frag = document.createDocumentFragment();
    lyrics.forEach((item, idx) => {
      const div = document.createElement("div");
      div.className = "lyric-line";
      div.dataset.index = idx;
      const orig = document.createElement("span");
      orig.className = "lyric-orig";
      orig.textContent = item.text;
      div.appendChild(orig);
      if (item.translation) {
        const translation = document.createElement("span");
        translation.className = "lyric-tr";
        translation.textContent = item.translation;
        div.appendChild(translation);
      }
      div.addEventListener("click", () => {
        call("seek", { ms: Math.round(item.time * 1000) });
      });
      frag.appendChild(div);
    });
    return frag;
  }

  let guideMode = false;
  let lyricsRequest = 0;
  let guideBusy = false;
  let guideAvailable = false;
  let aiTranslateBusy = false;
  let currentRawLyricsText = "";
  let currentLyricsHasTr = false;
  let currentLyricsTrSource = "";
  let showLyricTranslation = true;
  try {
    const savedTr = localStorage.getItem("lr_show_lyric_tr");
    if (savedTr === "0") showLyricTranslation = false;
  } catch (_) {}

  function applyLyricTranslationVisibility() {
    document.body.classList.toggle("hide-lyric-tr", !showLyricTranslation);
    document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(btn => {
      btn.textContent = showLyricTranslation ? "译文: 开" : "译文: 关";
      btn.setAttribute("aria-pressed", String(showLyricTranslation));
      btn.style.opacity = showLyricTranslation ? "1" : "0.62";
    });
  }
  applyLyricTranslationVisibility();

  function updateGuideControls() {
    document.querySelectorAll("[data-guide-toggle]").forEach(button => {
      button.textContent = guideMode ? "返回歌词" : "聆听指南";
      button.setAttribute("aria-pressed", String(guideMode));
    });
    document.querySelectorAll("[data-guide-generate]").forEach(button => {
      button.hidden = !guideMode || !guideAvailable;
      button.disabled = guideBusy;
      button.textContent = guideBusy ? "正在生成…" : currentLyrics.length ? "重新生成" : "生成指南";
    });
    const hasLyrics = !guideMode && currentLyrics.length > 0;
    const canReplace = !guideMode && !!lyricsTrack && (lyricsTrack.kind === "local" || Number(lyricsTrack.id) < 0);
    document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(button => {
      button.hidden = !hasLyrics || !currentLyricsHasTr;
    });
    document.querySelectorAll("[data-lyrics-ai-translate]").forEach(button => {
      button.hidden = !hasLyrics;
      button.disabled = aiTranslateBusy;
      button.textContent = aiTranslateBusy
        ? "AI 翻译中…"
        : currentLyricsTrSource === "ai"
          ? "✨ 重译"
          : "✨ AI 翻译";
    });
    document.querySelectorAll("[data-lyrics-replace]").forEach(button => {
      button.hidden = !canReplace;
      button.textContent = currentLyrics.length ? "更换歌词" : "匹配歌词";
    });
    applyLyricTranslationVisibility();
  }

  function renderCurrentLyricsToAllPanes() {
    const emptyHidden = currentLyrics.length > 0;
    $("fsLyricsEmpty").hidden = emptyHidden;
    $("stageLyricsEmpty").hidden = emptyHidden;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = emptyHidden;
    $("fsLyricsList").replaceChildren();
    $("stageLyricsList").replaceChildren();
    if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();
    if (!currentLyrics.length) return;
    $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    if ($("sideLyricsList")) $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    activeLyricIndex = -1;
    if (lastState) {
      syncLyricsPosition((lastState.position || 0) / 1000);
    }
  }

  document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(button => {
    button.addEventListener("click", () => {
      showLyricTranslation = !showLyricTranslation;
      try { localStorage.setItem("lr_show_lyric_tr", showLyricTranslation ? "1" : "0"); } catch (_) {}
      applyLyricTranslationVisibility();
      toast(showLyricTranslation ? "已开启双语译文显示" : "已隐藏歌词译文（仅显示原文）", "i-lyrics");
    });
  });

  document.querySelectorAll("[data-lyrics-replace]").forEach(button => {
    button.addEventListener("click", () => {
      if (lyricsTrack) openLyricsPicker(lyricsTrack);
    });
  });

  document.querySelectorAll("[data-lyrics-ai-translate]").forEach(button => {
    button.addEventListener("click", async () => {
      if (guideMode || aiTranslateBusy || !lyricsTrack || !currentRawLyricsText) return;
      const track = lyricsTrack;
      const revision = lyricsRequest;
      const force = currentLyricsTrSource === "ai";
      aiTranslateBusy = true;
      updateGuideControls();
      toast(force ? "正在使用 AI 重新翻译歌词…" : "正在使用 AI 逐行翻译歌词，请稍候…", "i-sparkles");
      try {
        // Players have no translation of their own; the server translates (and caches) any lyrics.
        const res = await (central ? callCloud : call)("library", {
          action: "lyrics-translate",
          id: track.id,
          lyrics: currentRawLyricsText,
          force,
        });
        if (revision !== lyricsRequest) return;
        const merged = res.subtitles || res.lyrics || "";
        if (!merged) throw new Error("未返回译文");
        currentRawLyricsText = merged;
        currentLyrics = parseLrc(merged);
        currentLyricsHasTr = currentLyrics.some(l => Boolean(l.translation));
        currentLyricsTrSource = res.translationSource || "ai";
        if (!showLyricTranslation) {
          showLyricTranslation = true;
          try { localStorage.setItem("lr_show_lyric_tr", "1"); } catch (_) {}
        }
        renderCurrentLyricsToAllPanes();
        toast(
          res.cached
            ? "已加载缓存的 AI 双语译文"
            : `AI 歌词翻译完成（共 ${res.translatedCount || currentLyrics.filter(l => l.translation).length} 行，已云端缓存）`,
          "i-sparkles"
        );
      } catch (err) {
        if (revision === lyricsRequest) toast(`AI 翻译失败：${err.message}`, "i-trash");
      } finally {
        if (revision === lyricsRequest) {
          aiTranslateBusy = false;
          updateGuideControls();
        }
      }
    });
  });

  function renderGuideMessage(message) {
    for (const prefix of ["fs", "stage", "side"]) {
      $(`${prefix}LyricsEmpty`).textContent = message;
      $(`${prefix}LyricsEmpty`).hidden = false;
    }
  }

  document.querySelectorAll("[data-guide-toggle]").forEach(button => {
    button.addEventListener("click", () => {
      guideMode = !guideMode;
      guideAvailable = false;
      guideBusy = false;
      currentLyricsTrackId = null;
      updateGuideControls();
      const track = lastState?.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
    });
  });

  document.querySelectorAll("[data-guide-generate]").forEach(button => {
    button.addEventListener("click", async () => {
      if (!guideMode || !guideAvailable || guideBusy || !lyricsTrack) return;
      const track = lyricsTrack;
      const revision = lyricsRequest;
      guideBusy = true;
      updateGuideControls();
      try {
        const reply = await trackCall(track, "library", { action: "listening-guide", id: track.id, generate: true });
        if (!reply.job) throw new Error("播放器未返回生成任务");
        const deadline = Date.now() + 120000;
        while (revision === lyricsRequest && Date.now() < deadline) {
          await new Promise(resolve => setTimeout(resolve, 1500));
          if (revision !== lyricsRequest) return;
          const result = await trackCall(track, "library", { action: "listening-guide", id: track.id, job: reply.job });
          if (result.pending) continue;
          if (revision !== lyricsRequest) return;
          if (!result.lyrics) throw new Error("未返回聆听指南");
          currentLyricsTrackId = null;
          await fetchAndRenderLyrics(track);
          return;
        }
        if (revision === lyricsRequest) throw new Error("等待生成超时");
      } catch (error) {
        if (revision === lyricsRequest) toast(`聆听指南生成失败：${error.message}`, "i-trash");
      } finally {
        if (revision === lyricsRequest) { guideBusy = false; updateGuideControls(); }
      }
    });
  });

  async function fetchAndRenderLyrics(track, forceFetch = false) {
    if (!track) {
      if (currentLyricsTrackId !== null || currentLyrics.length) {
        currentLyricsTrackId = null;
        lyricsTrack = null;
        currentLyrics = [];
        currentRawLyricsText = "";
        currentLyricsHasTr = false;
        currentLyricsTrSource = "";
        activeLyricIndex = -1;
        updateGuideControls();
        $("fsLyricsList").replaceChildren();
        $("stageLyricsList").replaceChildren();
        if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();
        renderGuideMessage("暂无播放曲目");
        $("btnFsLyricsDownload").hidden = true;
        $("btnStageLyricsDownload").hidden = true;
        if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = true;
      }
      return;
    }
    if (!forceFetch && currentLyricsTrackId === track.id) {
      if (currentLyrics.length && !$("stageLyricsList").hasChildNodes()) {
        $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("stageLyricsEmpty").hidden = true;
      }
      if (currentLyrics.length && $("sideLyricsList") && !$("sideLyricsList").hasChildNodes()) {
        $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("sideLyricsEmpty").hidden = true;
      }
      if (currentLyrics.length && !$("fsLyricsList").hasChildNodes()) {
        $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("fsLyricsEmpty").hidden = true;
      }
      return;
    }
    currentLyricsTrackId = track.id;
    lyricsTrack = track;
    activeLyricIndex = -1;

    const revision = ++lyricsRequest;
    currentLyrics = [];
    currentRawLyricsText = "";
    currentLyricsHasTr = false;
    currentLyricsTrSource = "";
    aiTranslateBusy = false;
    guideAvailable = false;
    guideBusy = false;
    updateGuideControls();
    const loadingText = guideMode ? "正在读取已保存的聆听指南…" : "正在读取动态歌词…";
    $("btnFsLyricsDownload").hidden = true;
    $("btnStageLyricsDownload").hidden = true;
    if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = true;
    $("fsLyricsEmpty").textContent = loadingText;
    $("stageLyricsEmpty").textContent = loadingText;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = loadingText;
    $("fsLyricsEmpty").hidden = false;
    $("stageLyricsEmpty").hidden = false;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
    $("fsLyricsList").replaceChildren();
    $("stageLyricsList").replaceChildren();
    if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();

    // Local tracks already report lyrics status ("none" / "missing" / "saved") in /api/state:
    // skip the round-trip when there is definitely no local lyrics file yet (unless forceFetch after save).
    if (!forceFetch && !guideMode && track.kind === "local" && (track.lyrics === "none" || track.lyrics === "missing")) {
      const noFileText = "这首歌还没有歌词文件";
      $("fsLyricsEmpty").textContent = noFileText;
      $("stageLyricsEmpty").textContent = noFileText;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = noFileText;
      $("fsLyricsEmpty").hidden = false;
      $("stageLyricsEmpty").hidden = false;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
      $("btnFsLyricsDownload").hidden = false;
      $("btnStageLyricsDownload").hidden = false;
      if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = false;
      return;
    }

    try {
      // A cloud library song playing on a device: its lyrics are on this server already.
      const res = await trackCall(track, "library", { action: guideMode ? "listening-guide" : "lyrics", id: track.id });
      if (revision !== lyricsRequest) return;
      guideAvailable = guideMode && res.canGenerate === true;
      const lrcText = res.subtitles || res.lyrics || "";
      if (lrcText && !guideMode) track.lyrics = "synced";
      currentRawLyricsText = lrcText;
      currentLyrics = parseLrc(lrcText);
      currentLyricsHasTr = !guideMode && (Boolean(res.hasTranslation) || currentLyrics.some(l => Boolean(l.translation)));
      currentLyricsTrSource = !guideMode ? (res.translationSource || (currentLyricsHasTr ? "lrc" : "")) : "";
      updateGuideControls();
      if (!currentLyrics.length) {
        if (guideMode) { renderGuideMessage(lrcText || "这首歌暂无已保存的聆听指南"); return; }
        const emptyText = lrcText ? lrcText : "暂无动态歌词，轻触屏幕欣赏音乐";
        $("fsLyricsEmpty").textContent = emptyText;
        $("stageLyricsEmpty").textContent = emptyText;
        if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = emptyText;
        $("fsLyricsEmpty").hidden = false;
        $("stageLyricsEmpty").hidden = false;
        if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
        const canDownload = track.kind === "local";
        $("btnFsLyricsDownload").hidden = !canDownload;
        $("btnStageLyricsDownload").hidden = !canDownload;
        if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = !canDownload;
        return;
      }
      $("fsLyricsEmpty").hidden = true;
      $("stageLyricsEmpty").hidden = true;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = true;
      $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
      $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
      if ($("sideLyricsList")) $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));

      if (lastState) {
        let pos = (lastState.position || 0) / 1000;
        syncLyricsPosition(pos);
      }
    } catch (error) {
      if (revision !== lyricsRequest) return;
      if (guideMode) { renderGuideMessage(`未能读取聆听指南：${error.message}`); return; }
      // Keep currentLyricsTrackId set to track.id so the 1.8s state poll does not loop forever
      // re-fetching lyrics for a song that has none.
      const errText = track.kind === "local" ? "这首歌还没有歌词文件" : "未能获取歌词";
      $("fsLyricsEmpty").textContent = errText;
      $("stageLyricsEmpty").textContent = errText;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = errText;
      $("fsLyricsEmpty").hidden = false;
      $("stageLyricsEmpty").hidden = false;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
      const canDownload = track.kind === "local";
      $("btnFsLyricsDownload").hidden = !canDownload;
      $("btnStageLyricsDownload").hidden = !canDownload;
      if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = !canDownload;
    }
  }

  let lyricsTrack = null;
  $("btnFsLyricsDownload").addEventListener("click", () => {
    if (lyricsTrack) openLyricsPicker(lyricsTrack);
  });

  function isStageLyricsVisible() {
    return activeView === "player" && (isLyricsViewStage || window.innerWidth >= 960);
  }

  function syncLyricsPosition(currentTime) {
    if (!currentLyrics.length) return;
    const isSideVisible = document.body.classList.contains("right-drawer-open") && $("sideLyricsContent") && !$("sideLyricsContent").hidden;
    const stageVisible = isStageLyricsVisible();
    if (!stageVisible && !isLyricsViewFs && !isSideVisible) return;
    let newIndex = -1;
    for (let i = 0; i < currentLyrics.length; i++) {
      if (currentLyrics[i].time <= currentTime + 0.25) newIndex = i;
      else break;
    }
    // Asymmetric hysteresis: prevent jittering back to previous line due to small network jitter or polling latency.
    // Only allow stepping backward if currentTime rewound significantly (> 0.45s before active line's start).
    if (activeLyricIndex >= 0 && newIndex < activeLyricIndex) {
      const activeLineTime = currentLyrics[activeLyricIndex]?.time ?? 0;
      if (currentTime + 0.25 >= activeLineTime - 0.45) {
        return;
      }
    }
    if (newIndex === activeLyricIndex) return;
    activeLyricIndex = newIndex;

    function highlightContainer(container, scroller) {
      if (!container || !scroller || !scroller.getClientRects().length) return;
      const lines = container.children;
      for (let i = 0; i < lines.length; i++) {
        const isActive = i === activeLyricIndex;
        lines[i].classList.toggle("active", isActive);
        if (isActive) {
          const line = lines[i].getBoundingClientRect();
          const pane = scroller.getBoundingClientRect();
          scroller.scrollTo({
            top: scroller.scrollTop + line.top - pane.top - (scroller.clientHeight - line.height) / 2,
            behavior: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth"
          });
        }
      }
    }

    if (stageVisible) highlightContainer($("stageLyricsList"), $("stageLyricsWrap"));
    if (isSideVisible) highlightContainer($("sideLyricsList"), $("sideLyricsContent"));
    if (isLyricsViewFs) highlightContainer($("fsLyricsList"), $("fsLyricsScroll"));
  }


  // --- Playback State Rendering ---
  function renderPlayback(state) {
    reconcileRemoteCache(state);
    hydrateQueueState(state);
    if (lastState && lastState.playing && state.playing && lastState.index === state.index) {
      // Calculate continuous local progress
      const prevEst = ((lastState.position || 0) / 1000) + (lastState.time ? ((Date.now() - lastState.time) / 1000) * (lastState.speed || 1) : 0);
      const newPos = (state.position || 0) / 1000;
      // If polling returns a slightly stale position within 1.5s due to network transit, smooth it instead of jumping backwards
      if (prevEst > newPos && prevEst - newPos < 1.5) {
        state.time = Date.now() - ((prevEst - newPos) * 1000);
      } else {
        state.time = Date.now();
      }
    } else {
      state.time = Date.now();
    }
    lastState = state;
    updateAiNowPlayingSeed();
    if (typeof state.autoDj === "boolean" && state.autoDj !== autoDjEnabled) {
      autoDjEnabled = state.autoDj;
      $("btnToggleAutoDj")?.classList.toggle("active", autoDjEnabled);
    }
    maybeRefreshSideNotes(state);
    ready = true;
    if (state.webPlayer) webPlayerMode = true;
    $("status").textContent = state.webPlayer
      ? (state.scanStatus?.active ? `扫描中 · ${state.scanStatus.discovered || 0}首` : (state.username ? `👤 ${state.username} · 独立播放端` : "💻 本机无损 · 独立播放端"))
      : (central && cloudDeviceName ? `已连接 · ${cloudDeviceName}` : "已连接设备");
    $("status").classList.add("ok");
    if (typeof syncWebPlayerAudio === "function" && state.webPlayer) syncWebPlayerAudio(state);
    if (typeof syncStreamingServerRemoteUI === "function" && !state.webPlayer) syncStreamingServerRemoteUI(state);

    const track = state.nowPlaying || state.queue?.[state.index] || null;
    const isPlaying = state.playing && !state.loading;
    const trackName = track ? (track.album || track.title || "") : "";

    // Seek and volume receipts often carry a different address for the same cover
    // (/api/artwork/id instead of the relay thumbnail). Keep the image already showing.
    const coverUrl = getArtworkUrl(track, 640);
    if (!keepShownCover(track, coverUrl)) {
      applyArtwork($("artworkBox"), $("artworkImg"), coverUrl, trackName);
      applyArtwork($("miniThumbBox"), $("miniThumbImg"), getArtworkUrl(track, 160), trackName);
      applyArtwork($("fsArtworkBox"), $("fsArtworkImg"), coverUrl, trackName);
      paintCoverBackdrop(coverUrl);
      shownPiece = pieceKey(track);
      shownCover = coverUrl || "";
    }

    // Dynamic Ambient Glow (Restrained Hi-Fi warm atmosphere)
    const hue = hueOf(trackName);
    document.documentElement.style.setProperty("--ambient-color", `hsla(${hue}, 32%, 44%, 0.14)`);

    // Titles & Info
    const title = track?.title || "未播放";
    $("trackTitle").textContent = title;

    $("miniTrackTitle").textContent = title;
    $("miniTrackArtist").textContent = track?.artist || "听音室 · Hi-Res 播放";
    $("fsTrackTitle").textContent = title;
    for (const id of ["trackArtist", "fsTrackArtist"]) {
      const artist = $(id);
      artist.textContent = track?.artist || (track ? "未知艺人" : "请选择曲目");
      artist.disabled = !track?.artist;
      artist.title = track?.artist ? "搜索歌手或表演家" : "";
    }
    for (const id of ["trackAlbum", "fsTrackAlbum"]) {
      const album = $(id);
      album.textContent = track?.album || "";
      album.hidden = !track?.album;
      album.title = track?.album ? "搜索这张专辑" : "";
    }
    if ($("fsMetaDot")) $("fsMetaDot").hidden = !(track?.artist && track?.album);
    $("fullscreenPlayer")?.classList.toggle("is-paused", !isPlaying);
    if (typeof updateFsSignalInfo === "function") updateFsSignalInfo(state);

    // Badges & Audio Chain
    const source = track?.source || (track?.isLocal ? "本地音乐" : track?.isNetease ? "网易云" : "TIDAL");
    $("sourceBadge").textContent = source;
    $("fsSource").textContent = track ? source : "";
    $("fsSource").hidden = !track;
    const baseQualityText = track
      ? (state.audioSummary || track.audioSummary || state.actualLevel || track.audioBadge || track.qualityLabel || state.requestedQuality || "")
      : (state.audioSummary || state.actualLevel || state.requestedQuality || "");
    const lc = track?.losslessCheck;
    const lcSuffix = lc && lc.label
      ? ` · ${lc.verdict === "hires_verified" || lc.verdict === "cd_verified" ? "✓" : lc.verdict === "soft_natural" ? "🎼" : "⚠"} ${lc.label}${typeof lc.dr === "number" ? ` · DR ${lc.dr}` : ""}`
      : "";
    const qualityText = baseQualityText ? `${baseQualityText}${lcSuffix}` : lcSuffix.replace(/^ · /, "");
    $("fsQuality").textContent = track ? qualityText : "";
    $("fsQuality").hidden = !(track && qualityText);
    if (qualityText) {
      $("qualityBadge").textContent = qualityText;
      $("qualityBadge").hidden = false;
      if (webPlayerMode && track && Number(track.id) < 0) {
        $("qualityBadge").style.cursor = "pointer";
        $("qualityBadge").title = lc
          ? `${lc.label}${lc.cutoffKhz ? ` · 有效带宽 ~${lc.cutoffKhz}kHz` : ""}${typeof lc.lufs === "number" ? ` · ${lc.lufs} LUFS` : ""}（点击重新频谱验真）`
          : "点击进行 FFmpeg 真假无损频谱验真与响度分析";
      } else {
        $("qualityBadge").style.cursor = "";
        $("qualityBadge").title = "";
      }
      if ($("miniQualityTag")) {
        $("miniQualityTag").textContent = baseQualityText || qualityText;
        $("miniQualityTag").hidden = false;
      }
    } else {
      $("qualityBadge").hidden = true;
      if ($("miniQualityTag")) $("miniQualityTag").hidden = true;
    }

    // Hero / Mini Play/Pause Icons
    const playIconHref = isPlaying ? "#i-pause" : "#i-play";
    $("heroPlayIcon").setAttribute("href", playIconHref);
    $("miniPlayIcon").setAttribute("href", playIconHref);
    $("fsHeroPlayIcon").setAttribute("href", playIconHref);
    $("fsBtnPlay").setAttribute("aria-label", isPlaying ? "暂停" : "播放");

    // Modes: Shuffle & Repeat
    $("btnShuffle").classList.toggle("on", Boolean(state.shuffle));
    $("fsBtnShuffle").classList.toggle("on", Boolean(state.shuffle));
    $("btnRepeat").classList.toggle("on", state.repeat > 0);
    $("fsBtnRepeat").classList.toggle("on", state.repeat > 0);
    $("repeatDot").hidden = state.repeat === 0;

    // Quality Selector
    if (webPlayerMode && typeof getWebStreamQuality === "function") {
      const wq = getWebStreamQuality();
      if ($("qualitySelect").value !== wq) $("qualitySelect").value = wq;
    } else if (state.quality !== undefined) {
      $("qualitySelect").value = String(state.quality);
    }

    // Volume: Echo and oscillation suppression (lock window of 1200ms after user adjustment)
    const isRecentVolumeAction = volumeDragging || (Date.now() - lastVolumeUserActionTime < 1200);
    if (state.volume !== undefined && !isRecentVolumeAction) {
      const incomingVol = Math.round(state.volume);
      if (Math.abs(incomingVol - currentVolume) >= 1) {
        currentVolume = incomingVol;
        $("volumeSlider").value = String(currentVolume);
        $("fsVolumeSlider").value = String(currentVolume);
        $("fsVolumeSlider").style.setProperty("--pct", `${currentVolume}%`);
        $("miniVolumeSlider").value = String(currentVolume);
        updateVolumeIcon(currentVolume);
      }
    }

    // Radio availability
    $("btnOpenRadio").disabled = !(track?.id > 0 && !track?.isLocal);

    // Queue list rendering
    renderQueue(state.queue || [], state.index ?? -1, $("queueList"), state);
    updateFullscreenQueue(state);

    const sideLyricsOpen = document.body.classList.contains("right-drawer-open") && $("sideLyricsContent") && !$("sideLyricsContent").hidden;
    if (isStageLyricsVisible() || isLyricsViewFs || sideLyricsOpen) fetchAndRenderLyrics(track);
  }

  let shownCover = null;
  let shownPiece = "";

  function pieceKey(track) {
    if (!track) return "";
    if (track.id != null && track.id !== "") return String(track.id);
    return `${track.title || ""}\n${track.album || ""}`;
  }

  function coverIsOnScreen() {
    const img = $("artworkImg");
    return !!(img && !img.hidden && img.complete && img.naturalWidth > 0);
  }

  function keepShownCover(track, coverUrl) {
    if (!coverIsOnScreen() || !shownCover || pieceKey(track) !== shownPiece) return false;
    if (!coverUrl || coverUrl === shownCover) return true;
    // A control receipt must not replace the relay thumbnail already on screen.
    return coverUrl.startsWith("/api/artwork/") && /^https?:/i.test(shownCover);
  }

  function paintCoverBackdrop(url) {
    const next = url || "";
    if (next === shownCover) return;
    shownCover = next;
    const image = next ? `url('${next}')` : "none";
    const stage = $("stageBackdrop");
    const fs = $("fsBackdrop");
    if (stage) stage.style.backgroundImage = image;
    if (fs) fs.style.backgroundImage = image;
  }

  function updateVolumeIcon(vol) {
    const isMuted = vol <= 0;
    const href = isMuted ? "#i-volume-mute" : "#i-volume";
    $("volIcon").setAttribute("href", href);
    $("fsVolIcon").setAttribute("href", href);
  }

  // --- Real-time Progress Animation Loop ---
  let lastMonotonicPos = 0;
  let lastRenderedPct = -1;
  let lastRenderedCurTime = "";
  let lastRenderedDurTime = "";
  function startProgressTicker() {
    setInterval(() => {
      if (!lastState || seeking) return;
      let pos = (lastState.position || 0) / 1000;
      let dur = (lastState.duration || 0) / 1000;
      if (webPlayerMode && typeof getWebAudioProgress === "function") {
        const live = getWebAudioProgress();
        if (live) {
          pos = live.pos;
          if (live.dur > 0) dur = live.dur;
        }
      } else if (lastState.playing && !lastState.loading && lastState.time) {
        const delta = (Date.now() - lastState.time) / 1000;
        pos += delta * (lastState.speed || 1);
      }
      pos = dur > 0 ? Math.min(pos, dur) : Math.max(0, pos);

      // Monotonic smoothing: clamp against micro-stutters during normal playback
      if (lastState.playing && !lastState.loading) {
        if (pos < lastMonotonicPos && lastMonotonicPos - pos < 1.2) {
          pos = lastMonotonicPos;
        } else {
          lastMonotonicPos = pos;
        }
      } else {
        lastMonotonicPos = pos;
      }

      const pct = dur > 0 ? Math.min(1, Math.max(0, pos / dur)) : 0;

      // Update Sliders only when movement is perceptible (avoids 8Hz GPU style thrashing)
      if (Math.abs(pct - lastRenderedPct) >= 0.0004) {
        lastRenderedPct = pct;
        const pctStr = `${(pct * 100).toFixed(2)}%`;
        $("seekSlider").value = pct;
        $("seekSlider").style.setProperty("--pct", pctStr);
        $("fsSeekSlider").value = pct;
        $("fsSeekSlider").style.setProperty("--pct", pctStr);
        $("miniProgressFill").style.width = pctStr;
      }

      // Update Labels only when formatted second changes
      const curFormatted = formatTime(pos);
      if (curFormatted !== lastRenderedCurTime) {
        lastRenderedCurTime = curFormatted;
        $("currentTime").textContent = curFormatted;
        $("fsCurrentTime").textContent = curFormatted;
        if (typeof formatFsTotalDuration === "function") formatFsTotalDuration(pos, dur);
      }
      const durFormatted = formatTime(dur);
      if (durFormatted !== lastRenderedDurTime) {
        lastRenderedDurTime = durFormatted;
        $("totalDuration").textContent = durFormatted;
        if (typeof formatFsTotalDuration === "function") formatFsTotalDuration(pos, dur);
        else $("fsTotalDuration").textContent = durFormatted;
      }

      // Sync Lyrics
      syncLyricsPosition(pos);
    }, 125);
  }

  // --- Transport Controls Event Bindings ---
  const togglePlay = () => {
    if (webPlayerMode && typeof toggleWebAudioImmediate === "function") toggleWebAudioImmediate();
    call("toggle");
  };
  $("btnPlayHero").addEventListener("click", togglePlay);
  $("miniBtnPlay").addEventListener("click", togglePlay);
  $("fsBtnPlay").addEventListener("click", togglePlay);

  const prevTrack = () => call("previous");
  $("btnPrev").addEventListener("click", prevTrack);
  $("miniBtnPrev").addEventListener("click", prevTrack);
  $("fsBtnPrev").addEventListener("click", prevTrack);

  const nextTrack = () => call("next");
  $("btnNext").addEventListener("click", nextTrack);
  $("miniBtnNext").addEventListener("click", nextTrack);
  $("fsBtnNext").addEventListener("click", nextTrack);

  const toggleShuffle = () => call("shuffle");
  $("btnShuffle").addEventListener("click", toggleShuffle);
  $("fsBtnShuffle").addEventListener("click", toggleShuffle);

  const cycleRepeat = () => call("repeat");
  $("btnRepeat").addEventListener("click", cycleRepeat);
  $("fsBtnRepeat").addEventListener("click", cycleRepeat);

  // Volume
  function sendVolume(v) {
    const val = Math.max(0, Math.min(100, Math.round(v)));
    if (webPlayerMode && typeof setWebAudioVolume === "function") setWebAudioVolume(val);
    call("volume", { value: val });
  }

  function handleVolumeInput(v) {
    volumeDragging = true;
    lastVolumeUserActionTime = Date.now();
    currentVolume = Math.max(0, Math.min(100, Math.round(v)));
    $("volumeSlider").value = String(currentVolume);
    $("fsVolumeSlider").value = String(currentVolume);
    $("fsVolumeSlider").style.setProperty("--pct", `${currentVolume}%`);
    $("miniVolumeSlider").value = String(currentVolume);
    updateVolumeIcon(currentVolume);

    clearTimeout(volumeDebounceTimer);
    volumeDebounceTimer = setTimeout(() => {
      sendVolume(currentVolume);
    }, 60);
  }

  function handleVolumeChange(v) {
    clearTimeout(volumeDebounceTimer);
    lastVolumeUserActionTime = Date.now();
    currentVolume = Math.max(0, Math.min(100, Math.round(v)));
    $("volumeSlider").value = String(currentVolume);
    $("fsVolumeSlider").value = String(currentVolume);
    $("fsVolumeSlider").style.setProperty("--pct", `${currentVolume}%`);
    $("miniVolumeSlider").value = String(currentVolume);
    updateVolumeIcon(currentVolume);
    sendVolume(currentVolume);
    setTimeout(() => {
      volumeDragging = false;
    }, 800);
  }

  ["volumeSlider", "fsVolumeSlider", "miniVolumeSlider"].forEach(id => {
    const el = $(id);
    if (!el) return;
    el.addEventListener("input", e => handleVolumeInput(parseFloat(e.target.value)));
    el.addEventListener("change", e => handleVolumeChange(parseFloat(e.target.value)));
  });

  let savedVolBeforeMute = 80;
  const toggleMute = () => {
    if (currentVolume > 0) {
      savedVolBeforeMute = currentVolume;
      handleVolumeChange(0);
    } else {
      handleVolumeChange(savedVolBeforeMute || 80);
    }
  };
  $("btnMute").addEventListener("click", toggleMute);
  $("fsBtnMute").addEventListener("click", toggleMute);

  // Seeking
  function handleSeek(slider) {
    slider.addEventListener("input", () => { seeking = true; });
    slider.addEventListener("change", () => {
      seeking = false;
      const effDur = (webPlayerMode && typeof getWebAudioDurationMs === "function" && getWebAudioDurationMs() > 0)
        ? getWebAudioDurationMs()
        : (lastState?.duration || 0);
      if (!effDur) return;
      const pct = parseFloat(slider.value);
      const ms = Math.round(pct * effDur);
      if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(ms);
      call("seek", { ms });
    });
  }
  handleSeek($("seekSlider"));
  handleSeek($("fsSeekSlider"));

  // Quality
  $("qualitySelect").addEventListener("change", e => {
    if (webPlayerMode && typeof setWebStreamQuality === "function") {
      setWebStreamQuality(e.target.value);
      return;
    }
    call("quality", { value: e.target.value });
    toast("音质档位已切换");
  });

  // Radio
  $("btnOpenRadio").addEventListener("click", () => {
    const track = lastState?.queue?.[lastState.index];
    if (!track?.id) return;
    showView("library");
    loadRadio(track.id, track.title);
  });


  // --- Paginated Queue Store & Rendering ---
  const QUEUE_PAGE_SIZE = 100;
  const queueStore = {
    revision: -1,
    offset: 0,
    total: 0,
    hasPrev: false,
    hasMore: false,
    items: [],
    loading: false,
    token: 0
  };

  function resetQueueStore() {
    queueStore.revision = -1;
    queueStore.offset = 0;
    queueStore.total = 0;
    queueStore.hasPrev = false;
    queueStore.hasMore = false;
    queueStore.items = [];
    queueStore.loading = false;
    queueStore.token++;
  }

  function hydrateQueueState(state) {
    const rev = state.revision ?? state.queueRevision ?? 0;
    if (Array.isArray(state.queue) && !state.slim) {
      const offset = state.queueOffset || 0;
      const total = state.queueTotal ?? state.queue.length;
      queueStore.revision = rev;
      queueStore.offset = offset;
      queueStore.total = total;
      queueStore.items = state.queue;
      queueStore.hasPrev = offset > 0;
      queueStore.hasMore = offset + state.queue.length < total;
      return;
    }
    const rawIdx = typeof state.rawIndex === "number"
      ? state.rawIndex
      : (typeof state.index === "number" ? state.index : -1);
    state.rawIndex = rawIdx;
    const total = state.queueTotal ?? 0;
    state.queueTotal = total;
    if (total === 0) {
      queueStore.revision = rev;
      queueStore.offset = 0;
      queueStore.total = 0;
      queueStore.hasPrev = false;
      queueStore.hasMore = false;
      queueStore.items = [];
      state.queue = [];
      state.queueOffset = 0;
      state.index = -1;
      return;
    }
    if (queueStore.revision === rev && queueStore.items.length > 0
        && (rawIdx < 0 || (rawIdx >= queueStore.offset && rawIdx < queueStore.offset + queueStore.items.length))) {
      state.queue = queueStore.items;
      state.queueOffset = queueStore.offset;
      state.index = rawIdx >= 0 ? rawIdx - queueStore.offset : -1;
      if (state.nowPlaying && state.index >= 0 && state.queue[state.index]) {
        state.queue[state.index] = state.nowPlaying;
      }
      return;
    }
    // Temporary 1-item view of nowPlaying while the 100-item page around rawIdx loads asynchronously.
    state.queue = state.nowPlaying ? [state.nowPlaying] : [];
    state.queueOffset = Math.max(0, rawIdx);
    state.index = state.nowPlaying ? 0 : -1;
    scheduleQueueSync(rev, rawIdx, total);
  }

  function scheduleQueueSync(rev, rawIdx, total) {
    if (queueStore.loading || total <= 0) return;
    if (queueStore.revision === rev && queueStore.items.length > 0
        && (rawIdx < 0 || (rawIdx >= queueStore.offset && rawIdx < queueStore.offset + queueStore.items.length))) {
      return;
    }
    loadQueuePage({ aroundCurrent: true, mode: "replace" });
  }

  async function loadQueuePage({ offset = 0, aroundCurrent = false, mode = "replace" } = {}) {
    if (queueStore.loading) return;
    queueStore.loading = true;
    const reqToken = ++queueStore.token;
    try {
      const page = await call("queue", { offset, limit: QUEUE_PAGE_SIZE, aroundCurrent });
      if (reqToken !== queueStore.token || !page || !Array.isArray(page.items)) return;
      const rev = page.revision ?? 0;
      if (mode === "prepend" && queueStore.revision === rev && page.offset < queueStore.offset) {
        const take = Math.min(page.items.length, queueStore.offset - page.offset);
        queueStore.items = page.items.slice(0, take).concat(queueStore.items);
        queueStore.offset = page.offset;
        queueStore.hasPrev = Boolean(page.hasPrev);
      } else if (mode === "append" && queueStore.revision === rev && page.offset === queueStore.offset + queueStore.items.length) {
        queueStore.items = queueStore.items.concat(page.items);
        queueStore.hasMore = Boolean(page.hasMore);
      } else {
        queueStore.revision = rev;
        queueStore.offset = page.offset || 0;
        queueStore.items = page.items;
        queueStore.hasPrev = Boolean(page.hasPrev);
        queueStore.hasMore = Boolean(page.hasMore);
      }
      queueStore.total = page.total ?? queueStore.items.length;
      if (lastState && (lastState.revision ?? lastState.queueRevision) === rev) {
        const rawIdx = typeof lastState.rawIndex === "number" ? lastState.rawIndex : (page.index ?? -1);
        lastState.queue = queueStore.items;
        lastState.queueOffset = queueStore.offset;
        lastState.queueTotal = queueStore.total;
        lastState.index = rawIdx >= queueStore.offset && rawIdx < queueStore.offset + queueStore.items.length
          ? rawIdx - queueStore.offset
          : -1;
        renderQueue(lastState.queue, lastState.index, $("queueList"), lastState);
        updateFullscreenQueue(lastState);
      }
    } catch {
      // Next state poll or user interaction will retry if needed.
    } finally {
      if (reqToken === queueStore.token) queueStore.loading = false;
    }
  }

  function renderQueue(queue, currentIndex, list = $("queueList"), state = lastState) {
    const queueOffset = state?.queueOffset || 0;
    const queueTotal = state?.queueTotal ?? queue.length;
    const rev = state?.revision ?? state?.queueRevision ?? "";
    const hasPrev = queueStore.revision === rev && queueStore.hasPrev && queue === queueStore.items;
    const hasMore = queueStore.revision === rev && queueStore.hasMore && queue === queueStore.items;
    const firstId = queue.length ? (queue[0]?.id ?? "") : "";
    const sig = `${rev}:${queueOffset}:${queue.length}:${queueTotal}:${currentIndex}:${firstId}:${hasPrev}:${hasMore}`;
    if (list._queueSig === sig) return;
    list._queueSig = sig;

    if (list === $("queueList")) {
      $("queueCountNum").textContent = queueTotal;
      if ($("miniQueueCount")) {
        $("miniQueueCount").hidden = queueTotal <= 0;
        $("miniQueueCount").textContent = queueTotal > 99 ? "99+" : String(queueTotal);
      }
      $("queueSummaryText").textContent = queueTotal
        ? (queueTotal > queue.length
          ? `共 ${queueTotal} 首（当前显示第 ${queueOffset + 1}–${queueOffset + queue.length} 首）`
          : `共 ${queueTotal} 首歌曲`)
        : "队列空闲";
    }
    const scrollTop = list.scrollTop;
    list.replaceChildren();

    if (!queueTotal && !queue.length) {
      list.innerHTML = `<li style="text-align:center; padding:30px 10px; color:var(--muted);">队列为空，快去曲库添加吧</li>`;
      return;
    }

    const frag = document.createDocumentFragment();
    if (hasPrev) {
      const prevLi = document.createElement("li");
      prevLi.style.cssText = "text-align:center; padding:8px;";
      const prevCount = Math.min(QUEUE_PAGE_SIZE, queueOffset);
      prevLi.innerHTML = `<button type="button" class="ghost" style="width:100%; font-size:12.5px;">↑ 加载前面 ${prevCount} 首（第 ${queueOffset - prevCount + 1}–${queueOffset} 首）</button>`;
      prevLi.querySelector("button").addEventListener("click", () => {
        loadQueuePage({ offset: Math.max(0, queueOffset - QUEUE_PAGE_SIZE), mode: "prepend" });
      });
      frag.appendChild(prevLi);
    }
    const workKeyOf = item => {
      if (!item) return "";
      const w = String(item.workTitle || item.work || "").trim();
      return w;
    };

    // Detect contiguous multi-movement / classical work runs for Roon-style queue grouping
    const groupInfo = new Array(queue.length).fill(null);
    let hasClassicalWork = false;
    for (let i = 0; i < queue.length; ) {
      const wName = workKeyOf(queue[i]);
      if (!wName) {
        i++;
        continue;
      }
      let j = i + 1;
      while (j < queue.length && workKeyOf(queue[j]) === wName) j++;
      const runLen = j - i;
      const isWorkGroup = runLen >= 2 || Boolean(queue[i].classical || queue[i].workTitle || queue[i].part || queue[i].movementLabel);
      if (isWorkGroup) {
        hasClassicalWork = true;
        const activeInRun = currentIndex >= i && currentIndex < j;
        for (let k = i; k < j; k++) {
          groupInfo[k] = {
            isHead: k === i,
            workName: wName,
            composer: (queue[i].composer || "").split(" · ")[0],
            count: runLen,
            active: activeInRun,
            indented: runLen >= 2
          };
        }
      }
      i = j;
    }

    if (list === $("queueList") && $("btnNextWork")) {
      $("btnNextWork").hidden = !hasClassicalWork || queue.length === 0;
    }

    queue.forEach((item, index) => {
      const realIndex = queueOffset + index;
      const gi = groupInfo[index];
      if (gi && gi.isHead) {
        const headLi = document.createElement("li");
        headLi.className = "queue-work-group-head" + (gi.active ? " active" : "");
        const titleSpan = document.createElement("span");
        titleSpan.className = "queue-work-group-title";
        titleSpan.textContent = gi.workName;
        titleSpan.title = gi.composer ? `${gi.composer} · ${gi.workName}` : gi.workName;
        const metaSpan = document.createElement("span");
        metaSpan.className = "queue-work-group-meta";
        metaSpan.textContent = [gi.composer, gi.count > 1 ? `${gi.count} 乐章` : ""].filter(Boolean).join(" · ");
        headLi.append(titleSpan, metaSpan);
        frag.appendChild(headLi);
      }

      const li = document.createElement("li");
      li.className = `track-row ${index === currentIndex ? "active" : ""}${gi && gi.indented ? " queue-movement-row" : ""}`;
      const isFsQueue = list === $("fsQueueList");
      const cover = getArtworkUrl(item, 160);
      const numCell = (isFsQueue && index === currentIndex)
        ? `<div class="track-num" aria-label="正在播放"><span class="fs-eq-bars"><i></i><i></i><i></i></span></div>`
        : `<div class="track-num" aria-label="队列第 ${realIndex + 1} 首">${realIndex + 1}</div>`;
      const displayTitle = (gi && (item.movementLabel || item.part))
        ? (item.movementLabel || item.part)
        : (item.title || "");
      const subText = isFsQueue && item.album
        ? `${item.artist || "未知艺人"} · ${item.album}`
        : (item.artist || "未知艺人");
      li.innerHTML = `
        ${numCell}
        <div class="track-thumb">
          <img alt="" loading="lazy">
        </div>
        <div class="track-info">
          <div class="track-title">${escapeHtml(displayTitle)}</div>
          <div class="track-subtitle">${escapeHtml(subText)}</div>
        </div>
        ${(!isFsQueue && index === currentIndex) ? `<div class="eq-wave"><span></span><span></span><span></span></div>` : ""}
        <div class="track-actions">
          <button type="button" class="icon-btn hover-only btn-remove" title="从队列移除"><svg class="icon"><use href="#i-trash"/></svg></button>
        </div>
      `;
      applyArtwork(li.querySelector(".track-thumb"), li.querySelector(".track-thumb img"), cover, item.title);
      li.addEventListener("click", async e => {
        if (e.target.closest(".btn-remove")) {
          e.stopPropagation();
          const curRev = lastState ? (lastState.revision ?? lastState.queueRevision) : null;
          try {
            const res = await call("remove", curRev != null ? { index: realIndex, revision: curRev } : { index: realIndex });
            if (res && (res.slim || res.queue)) renderPlayback(res);
            toast(`已移出队列：${item.title}`);
          } catch (err) {
            toast(`移除失败：${err.message}`, "i-trash");
          }
          return;
        }
        const curRev = lastState ? (lastState.revision ?? lastState.queueRevision) : null;
        try {
          const res = await call("play", curRev != null ? { index: realIndex, revision: curRev } : { index: realIndex });
          if (res && (res.slim || res.queue)) renderPlayback(res);
          toast(`切换播放：${item.title}`);
        } catch (err) {
          toast(`切换歌曲失败：${err.message}`, "i-trash");
        }
      });
      if (list === $("fsQueueList")) {
        li.tabIndex = 0;
        li.addEventListener("keydown", event => {
          if (event.target === li && (event.key === "Enter" || event.key === " ")) {
            event.preventDefault();
            li.click();
          }
        });
      }
      frag.appendChild(li);
    });
    if (hasMore) {
      const remaining = Math.max(0, queueTotal - (queueOffset + queue.length));
      const nextCount = Math.min(QUEUE_PAGE_SIZE, remaining);
      const moreLi = document.createElement("li");
      moreLi.style.cssText = "text-align:center; padding:8px;";
      moreLi.innerHTML = `<button type="button" class="ghost" style="width:100%; font-size:12.5px;">↓ 加载后续 ${nextCount} 首（剩余 ${remaining} 首）</button>`;
      moreLi.querySelector("button").addEventListener("click", () => {
        loadQueuePage({ offset: queueOffset + queue.length, mode: "append" });
      });
      frag.appendChild(moreLi);
    }
    list.appendChild(frag);
    list.scrollTop = scrollTop;
  }

  $("btnClearQueue").addEventListener("click", () => {
    call("clear");
    toast("已清空后续队列");
  });

  // Skip directly to the next complete work in queue (or invoke Classical Radio when at the last work)
  if ($("btnNextWork")) {
    $("btnNextWork").addEventListener("click", async () => {
      const q = lastState?.queue || [];
      const curIdx = Number(lastState?.index ?? -1);
      const offset = Number(lastState?.queueOffset || 0);
      const curItem = curIdx >= 0 && curIdx < q.length ? q[curIdx] : null;
      const curWork = String(curItem?.workTitle || curItem?.work || "").trim();
      let targetLocal = -1;
      for (let i = Math.max(0, curIdx + 1); i < q.length; i++) {
        const w = String(q[i]?.workTitle || q[i]?.work || "").trim();
        if (!curWork || w !== curWork) {
          targetLocal = i;
          break;
        }
      }
      if (targetLocal >= 0) {
        const curRev = lastState ? (lastState.revision ?? lastState.queueRevision) : null;
        try {
          const res = await call("play", curRev != null ? { index: offset + targetLocal, revision: curRev } : { index: offset + targetLocal });
          if (res && (res.slim || res.queue)) renderPlayback(res);
          const targetWork = String(q[targetLocal]?.workTitle || q[targetLocal]?.work || q[targetLocal]?.title || "").trim();
          toast(`切换至下一部作品：${targetWork}`);
        } catch (err) {
          toast(`切换失败：${err.message}`, "i-trash");
        }
        return;
      }
      // Already on the last work in queue -> Classical Radio picks & starts the next complete work
      try {
        const playOnServer = webPlayerMode || !central;
        const res = await call("library", { action: "classical-radio", play: playOnServer });
        if (playOnServer && res?.state) renderPlayback(res.state);
        else if (Array.isArray(res?.tracks) && res.tracks.length) await playTracks(res.tracks, false, 0);
        toast(`📻 古典电台续播：${[res.composer?.split(" · ")[0], res.workTitle].filter(Boolean).join(" · ")}`, "i-sparkles");
      } catch (err) {
        toast(`古典电台续播失败：${err.message}`, "i-trash");
      }
    });
  }

  // Roon-Style Signal Path Modal
  function openSignalPathModal() {
    const modal = $("signalPathModal");
    if (!modal) return;
    const state = lastState || {};
    const track = state.nowPlaying || (typeof loadedWebTrackObj !== "undefined" ? loadedWebTrackObj : null) || state.queue?.[state.index];
    if (!track) {
      toast("当前没有正在播放的曲目");
      return;
    }
    const fmt = (track.audioFormat || "").toUpperCase() || (track.lossless ? "FLAC" : "STREAM");
    const isDsd = fmt === "DSF" || fmt === "DFF" || fmt.includes("DSD");
    const bit = Number(track.bitDepth || 0);
    const sr = Number(track.sampleRate || 0);
    const br = Number(track.bitrate || 0);
    const isLossless = Boolean(track.lossless || isDsd || fmt === "FLAC" || fmt === "ALAC" || fmt === "WAV" || fmt === "APE" || fmt === "WV");
    const peqOn = Boolean(typeof peqProfile !== "undefined" && peqProfile?.enabled);
    const rgInfo = typeof computeReplayGainInfo === "function" ? computeReplayGainInfo(track) : { active: false, db: null };
    const rgOn = Boolean(typeof replayGainMode !== "undefined" && replayGainMode !== "off" && rgInfo.active);
    const dspActive = peqOn || rgOn;

    const grade = !isLossless ? "highquality" : (dspActive ? "enhanced" : "lossless");
    const gradeTitle = grade === "lossless" ? "无损直通" : (grade === "enhanced" ? "无损增强（DSP）" : "高质流媒体");
    const gradeSub = grade === "lossless"
      ? "Lossless Signal Path · 未经有损重采样"
      : (grade === "enhanced" ? "Enhanced Signal Path · 64-bit WebAudio DSP" : "High Quality Stream");

    $("spGradeDot").className = `signal-dot ${grade}`;
    $("spGradeTitle").textContent = gradeTitle;
    $("spGradeSub").textContent = gradeSub;

    const srLabel = sr >= 1000 ? `${(sr / 1000).toFixed(sr % 1000 === 0 ? 0 : 1)} kHz` : (sr > 0 ? `${sr} Hz` : "");
    const specParts = [
      fmt,
      bit > 0 ? `${bit}-bit` : "",
      srLabel,
      br > 0 ? `${br} kbps` : ""
    ].filter(Boolean);
    const sourceDetail = [
      specParts.join(" · ") || track.audioSummary || track.audioBadge || "标准音频流",
      track.label ? `厂牌：${track.label}` : "",
      track.source ? `音源：${track.source}` : ""
    ].filter(Boolean).join(" | ");

    const nodes = [
      {
        cls: isLossless ? "lossless" : "highquality",
        title: "源介质（Source）",
        detail: sourceDetail
      },
      {
        cls: isLossless ? "lossless" : "highquality",
        title: "服务端传输（Listening Room Engine）",
        detail: [
          isLossless ? "HTTP Range 无损直通流" : "自适应流媒体传输",
          (typeof gaplessEnabled !== "undefined" && gaplessEnabled) ? "双缓冲无缝衔接（Gapless 已开）" : "常规缓冲切换"
        ].join(" · ")
      }
    ];

    if (peqOn) {
      const presetName = typeof peqFindPresetName === "function" ? (peqFindPresetName(peqProfile.presetId) || "自定义") : "已开启";
      const activeBands = (peqProfile.bands || []).filter(b => Math.abs(Number(b.gainDb || 0)) >= 0.05).length;
      nodes.push({
        cls: "enhanced",
        title: "10 段参数均衡器（PEQ）",
        detail: `预设：${presetName} · ${activeBands} 个生效频段 · 前级 ${Number(peqProfile.preampDb || 0).toFixed(1)} dB`
      });
    }
    if (rgOn) {
      const modeName = replayGainMode === "album" ? "专辑模式" : "单曲模式";
      nodes.push({
        cls: "enhanced",
        title: "响度均衡（ReplayGain）",
        detail: `${modeName} · 实时增益 ${rgInfo.db > 0 ? "+" : ""}${rgInfo.db} dB（防削波保护）`
      });
    }
    if (!dspActive) {
      nodes.push({
        cls: isLossless ? "lossless" : "highquality",
        title: "音频 DSP 引擎",
        detail: "Bypass · PEQ 与响度均衡已旁路直通"
      });
    }

    const ctxRate = (typeof peqAudioCtx !== "undefined" && peqAudioCtx && peqAudioCtx.sampleRate)
      ? `${(peqAudioCtx.sampleRate / 1000).toFixed(peqAudioCtx.sampleRate % 1000 === 0 ? 0 : 1)} kHz`
      : "";
    const remoteDirect = !webPlayerMode && state.directOutput && typeof state.directOutput === "object" ? state.directOutput : null;
    const remoteOutRate = Number(state.outputSampleRate || 0);
    const remoteOutRateLabel = remoteOutRate >= 1000
      ? `${(remoteOutRate / 1000).toFixed(remoteOutRate % 1000 === 0 ? 0 : 1)} kHz`
      : "";
    let outTitle = webPlayerMode ? "Web 播放端输出（Browser Audio）" : "远端播放器输出";
    let outDetailParts;
    if (webPlayerMode) {
      outDetailParts = [
        ctxRate ? `WebAudio 引擎 · 输出采样率 ${ctxRate}` : "原生 HTML5 无损音频管线",
        state.playing ? "正在播放" : "已暂停"
      ];
    } else if (remoteDirect && remoteDirect.active) {
      outTitle = `USB DAC 源码直通（${remoteDirect.deviceName || "USB DAC"}）`;
      outDetailParts = [
        remoteDirect.detail || "Bit-Perfect 源码直通 · 已绕过 Android SRC",
        state.playing ? "正在播放" : "已暂停"
      ];
    } else {
      outDetailParts = [
        remoteDirect && remoteDirect.enabled ? `直通状态：${remoteDirect.headline}` : "设备原生硬解输出",
        remoteOutRateLabel ? `音轨采样率 ${remoteOutRateLabel}` : "",
        state.playing ? "正在播放" : "已暂停"
      ];
    }
    nodes.push({
      cls: remoteDirect && remoteDirect.active ? "lossless" : grade,
      title: outTitle,
      detail: outDetailParts.filter(Boolean).join(" · ")
    });

    const host = $("spNodes");
    host.replaceChildren();
    nodes.forEach(n => {
      const el = document.createElement("div");
      el.className = "signal-node";
      el.innerHTML = `
        <div class="signal-node-rail">
          <span class="signal-node-pin ${n.cls}"></span>
          <span class="signal-node-line"></span>
        </div>
        <div>
          <div class="signal-node-title">${escapeHtml(n.title)}</div>
          <div class="signal-node-detail">${escapeHtml(n.detail)}</div>
        </div>
      `;
      host.appendChild(el);
    });
    modal.hidden = false;
  }

  ["miniQualityTag", "qualityBadge"].forEach(id => {
    const el = $(id);
    if (el) {
      el.title = "点击查看 Signal Path 音频信号路径";
      el.addEventListener("click", e => {
        e.stopPropagation();
        openSignalPathModal();
      });
    }
  });
  if ($("btnCloseSignalPath")) {
    $("btnCloseSignalPath").addEventListener("click", () => { $("signalPathModal").hidden = true; });
  }
  if ($("signalPathModal")) {
    $("signalPathModal").addEventListener("click", e => {
      if (e.target === $("signalPathModal")) $("signalPathModal").hidden = true;
    });
  }
  document.addEventListener("keydown", e => {
    if (e.key === "Escape" && $("signalPathModal") && !$("signalPathModal").hidden) {
      $("signalPathModal").hidden = true;
    }
  });

  const btnAutoDj = $("btnToggleAutoDj");
  if (btnAutoDj) {
    btnAutoDj.classList.toggle("active", autoDjEnabled);
    btnAutoDj.addEventListener("click", async () => {
      const enabled = !autoDjEnabled;
      try {
        const res = await call("library", { action: "autodj", enabled });
        if (res && (res.slim || res.queue)) renderPlayback(res);
        else {
          autoDjEnabled = enabled;
          btnAutoDj.classList.toggle("active", enabled);
        }
        toast(enabled ? "✨ 已开启智能续播：古典作品播完将自动整曲续播下一部" : "已关闭智能续播", "i-sparkles");
      } catch (err) {
        toast(`设置失败：${err.message}`, "i-trash");
      }
    });
  }

  // --- Side Queue / Side Lyrics / Side Notes / Side Search Tab Switching ---
  function switchSideTab(tab) {
    activeRightTab = tab;
    $("tabSideQueue").setAttribute("aria-current", String(tab === "queue"));
    $("tabSideLyrics").setAttribute("aria-current", String(tab === "lyrics"));
    if ($("tabSideNotes")) $("tabSideNotes").setAttribute("aria-current", String(tab === "notes"));
    $("tabSideSearch").setAttribute("aria-current", String(tab === "search"));
    $("sideQueueContent").hidden = tab !== "queue";
    $("sideLyricsContent").hidden = tab !== "lyrics";
    if ($("sideNotesContent")) $("sideNotesContent").hidden = tab !== "notes";
    $("sideSearchContent").hidden = tab !== "search";
    if (typeof syncDrawerTriggerButtons === "function") syncDrawerTriggerButtons();
    if (tab === "lyrics" && lastState) {
      const track = lastState.nowPlaying || lastState.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
      let pos = (lastState.position || 0) / 1000;
      activeLyricIndex = -1;
      syncLyricsPosition(pos);
    }
    if (tab === "notes") {
      renderSideNotes();
    }
    if (activeView === "player") syncRouteToHash();
    if (tab === "search") {
      $("sideSearchInput").focus();
    }
  }

  $("tabSideQueue").addEventListener("click", () => switchSideTab("queue"));
  $("tabSideLyrics").addEventListener("click", () => switchSideTab("lyrics"));
  if ($("tabSideNotes")) $("tabSideNotes").addEventListener("click", () => switchSideTab("notes"));
  if ($("btnOpenNotes")) $("btnOpenNotes").addEventListener("click", () => toggleRightDrawer("notes"));
  $("tabSideSearch").addEventListener("click", () => switchSideTab("search"));
  if ($("btnSideLyricsDownload")) {
    $("btnSideLyricsDownload").addEventListener("click", () => {
      if (lyricsTrack) openLyricsPicker(lyricsTrack);
    });
  }

  $("sideSearchForm").addEventListener("submit", async e => {
    e.preventDefault();
    const q = $("sideSearchInput").value.trim();
    if (!q) return;
    const res = await call("search", { query: q });
    const list = $("sideSearchResults");
    list.replaceChildren();
    for (const track of res.tracks || []) {
      const li = createTrackRow(track, () => {
        call("add", { id: track.id, next: true });
        toast(`已加入下一首播放：${track.title}`);
      });
      list.appendChild(li);
    }
  });


  // --- Music Library System ---
  function formatTotalDuration(seconds) {
    if (!seconds || seconds <= 0) return "";
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    if (h > 0) return `${h} 小时 ${m} 分钟`;
    return `${m} 分钟`;
  }

  const libNavButtons = document.querySelectorAll("[data-lib]");
  libNavButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      libraryTab = btn.dataset.lib;
      currentCollection = null;
      currentGroup = null;
      currentPlaylist = "";
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      if (libraryTab === "classical") {
        classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "", era: "", form: "", label: "", hiRes: false, multiOnly: false, focusOpen: false };
        $("librarySearchInput").value = "";
      }
      if (activeView !== "library") {
        showView("library", false, true);
      } else {
        syncNavSelection("library");
      }
      syncRouteToHash();
      loadLibrary();
    });
  });

  const localSubnavButtons = document.querySelectorAll("[data-local-cat]");
  localSubnavButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      localSubCat = btn.dataset.localCat;
      $("localCategorySelect").value = "";
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      currentPlaylist = "";
      syncRouteToHash();
      loadLibrary();
    });
  });

  $("localCategorySelect").addEventListener("change", e => {
    const val = e.target.value;
    if (!val) return;
    localSubnavButtons.forEach(b => b.setAttribute("aria-current", "false"));
    localSubCat = val;
    detailStack = [];
    currentDetail = null;
    currentDetailTracks = [];
    currentPlaylist = "";
    syncRouteToHash();
    loadLibrary();
  });

  async function playTracks(tracks, shuffle = false, index = 0) {
    if (!tracks || !tracks.length) return;
    try {
      const items = tracks.map(t => ({
        id: t.id,
        // Cloud library songs are found in the device's synced cloud catalogue, not its files.
        kind: central && t.fromCloud ? "cloud" : t.kind,
        source: t.source,
        title: t.title,
        artist: t.artist,
        album: t.album,
        cover: t.cover,
        duration: t.duration,
        lossless: t.lossless,
        qualityLabel: t.qualityLabel,
        bitDepth: t.bitDepth,
        sampleRate: t.sampleRate,
      }));
      const res = await call("library", { action: "play-list", tracks: items, shuffle, index });
      if (res && res.queue) renderPlayback(res);
      const title = tracks[index]?.title || tracks[0]?.title;
      toast(shuffle ? "已开始随机播放" : `开始播放「${title}」`);
    } catch (err) {
      toast(`播放失败：${err.message}`, "i-trash");
    }
  }

  function renderStreamingSignInPrompt(platformLabel, errMsg) {
    const box = $("libraryCardsView");
    const list = $("libraryTrackList");
    list.hidden = true;
    box.hidden = false;
    box.replaceChildren();
    const wrap = document.createElement("div");
    wrap.style.cssText = "grid-column:1/-1; max-width:460px; margin:32px auto; padding:26px 24px; border-radius:14px; background:var(--surface); border:1px solid var(--border); text-align:center;";
    wrap.innerHTML = `
      <div style="font-size:16px; font-weight:700; margin-bottom:8px;">连接 ${platformLabel} 无损流媒体</div>
      <p style="font-size:13px; color:var(--muted); line-height:1.6; margin-bottom:16px;"></p>
      <button type="button" class="primary" style="padding:8px 18px;">🌐 配置海外代理与流媒体账号</button>
    `;
    wrap.querySelector("p").textContent = errMsg || `登录 ${platformLabel} 账号后即可在线浏览、无损直放，并一键归档下载至本地目录、WebDAV 或 Samba。`;
    wrap.querySelector("button").addEventListener("click", () => {
      if (typeof openStreamingModal === "function") openStreamingModal();
    });
    box.appendChild(wrap);
  }

  let lastRenderedLibraryKey = "";
  let localFilters = { genre: "", country: "", artist: "", decade: "", hiRes: false };
  let localFacetsCache = null;
  let localBookmarksCache = [];
  let openFacetField = "";

  const FACET_META = {
    genre: { key: "genres", prefix: "流派", allLabel: "全部流派", useAlbums: true },
    country: { key: "countries", prefix: "国家/地区", allLabel: "全部国家/地区", useAlbums: true },
    artist: { key: "artists", prefix: "歌手", allLabel: "全部歌手", useAlbums: false },
    decade: { key: "decades", prefix: "年代", allLabel: "全部年代", useAlbums: false },
  };

  function hasActiveLocalFilters() {
    return Boolean(localFilters.genre || localFilters.country || localFilters.artist || localFilters.decade || localFilters.hiRes);
  }

  function localFilterSignature() {
    return `${localFilters.genre}|${localFilters.country}|${localFilters.artist}|${localFilters.decade}|${localFilters.hiRes ? 1 : 0}`;
  }

  function facetDisplayValue(field, val) {
    if (!val) return "全部";
    if (val === "__empty__") return "未分类流派";
    const meta = FACET_META[field];
    const items = (localFacetsCache && meta && localFacetsCache[meta.key]) || [];
    const hit = items.find(it => String(it.value || "") === val);
    return (hit && hit.label) ? hit.label : val;
  }

  function closeAllFacetPopovers() {
    openFacetField = "";
    document.querySelectorAll("#facetComboRow .facet-combo").forEach(box => {
      const btn = box.querySelector(".facet-combo-trigger");
      const pop = box.querySelector(".facet-popover");
      if (btn) btn.setAttribute("aria-expanded", "false");
      if (pop) pop.hidden = true;
    });
  }

  function renderFacetPopoverList(field, keyword = "") {
    const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
    if (!box) return;
    const listEl = box.querySelector(".facet-popover-list");
    if (!listEl) return;
    const meta = FACET_META[field];
    const items = (localFacetsCache && meta && localFacetsCache[meta.key]) || [];
    const q = String(keyword || "").trim().toLowerCase();
    const useAlbums = Boolean(meta && meta.useAlbums && localSubCat === "albums");
    const curVal = localFilters[field] || "";

    const frag = document.createDocumentFragment();
    if (!q) {
      const allOpt = document.createElement("button");
      allOpt.type = "button";
      allOpt.className = "facet-popover-opt";
      allOpt.dataset.optValue = "";
      allOpt.setAttribute("aria-selected", String(!curVal));
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = meta ? meta.allLabel : "全部";
      allOpt.appendChild(n);
      frag.appendChild(allOpt);
    }

    const matched = items.filter(it => {
      if (!q) return true;
      const hay = `${it.label || ""} ${it.value || ""} ${it.search || ""}`.toLowerCase();
      return hay.includes(q);
    });

    for (const it of matched.slice(0, 120)) {
      const val = String(it.value ?? "");
      if (!val) continue;
      const opt = document.createElement("button");
      opt.type = "button";
      opt.className = "facet-popover-opt";
      opt.dataset.optValue = val;
      opt.setAttribute("aria-selected", String(val === curVal));
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = String(it.label || val);
      opt.appendChild(n);
      const cnt = useAlbums && it.albums > 0 ? it.albums : it.count;
      if (cnt > 0) {
        const c = document.createElement("span");
        c.className = "facet-popover-opt-cnt";
        c.textContent = String(cnt);
        opt.appendChild(c);
      }
      frag.appendChild(opt);
    }

    if (q && !matched.length) {
      const customBtn = document.createElement("button");
      customBtn.type = "button";
      customBtn.className = "facet-popover-opt";
      customBtn.dataset.optValue = keyword.trim();
      customBtn.setAttribute("aria-selected", "false");
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = `按「${keyword.trim()}」筛选`;
      customBtn.appendChild(n);
      frag.appendChild(customBtn);
    }

    listEl.replaceChildren(frag);
  }

  function openFacetPopover(field) {
    const wasOpen = openFacetField === field;
    closeAllFacetPopovers();
    if (wasOpen) return;
    const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
    if (!box) return;
    openFacetField = field;
    const btn = box.querySelector(".facet-combo-trigger");
    const pop = box.querySelector(".facet-popover");
    const input = box.querySelector(".facet-popover-search");
    if (btn) btn.setAttribute("aria-expanded", "true");
    if (pop) pop.hidden = false;
    if (input) input.value = "";
    renderFacetPopoverList(field, "");
    if (input && window.matchMedia && !window.matchMedia("(pointer: coarse)").matches) {
      setTimeout(() => input.focus(), 10);
    }
  }

  function syncLocalFacetBar() {
    const bar = $("localFacetBar");
    if (!bar) return;
    const detailOpen = Boolean($("libraryDetailView") && !$("libraryDetailView").hidden);
    const inSupportedLocal = libraryTab === "local" && !lyricsMissingOnly && (localSubCat === "albums" || localSubCat === "songs") && !detailOpen;
    const hasData = Boolean(localFacetsCache || hasActiveLocalFilters());
    bar.hidden = !(inSupportedLocal && hasData);
    if (bar.hidden) closeAllFacetPopovers();

    for (const field of Object.keys(FACET_META)) {
      const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
      if (!box) continue;
      const val = localFilters[field] || "";
      const trigger = box.querySelector(".facet-combo-trigger");
      const labelEl = box.querySelector(".facet-combo-label");
      const clearEl = box.querySelector(".facet-combo-clear");
      if (trigger) trigger.classList.toggle("active-filter", Boolean(val));
      if (labelEl) labelEl.textContent = `${FACET_META[field].prefix}：${facetDisplayValue(field, val)}`;
      if (clearEl) clearEl.hidden = !val;
    }
    const hiResBtn = $("btnFacetHiRes");
    if (hiResBtn) {
      const hrCnt = Number(localFacetsCache?.hiResCount || 0);
      hiResBtn.hidden = hrCnt === 0 && !localFilters.hiRes;
      hiResBtn.classList.toggle("active", Boolean(localFilters.hiRes));
      hiResBtn.setAttribute("aria-pressed", String(Boolean(localFilters.hiRes)));
      hiResBtn.textContent = hrCnt > 0 ? `Hi-Res / DSD (${hrCnt})` : "Hi-Res / DSD";
    }
    const saveBmBtn = $("btnSaveLocalBookmark");
    if (saveBmBtn) saveBmBtn.hidden = !hasActiveLocalFilters();
    const resetBtn = $("btnResetLibFilters");
    if (resetBtn) resetBtn.hidden = !hasActiveLocalFilters();

    renderLocalBookmarkStrip();

    const chips = $("libGenreChips");
    if (chips) {
      chips.querySelectorAll(".facet-chip").forEach(btn => {
        btn.setAttribute("aria-pressed", String((btn.dataset.genreValue || "") === localFilters.genre));
      });
    }
  }

  function renderLocalBookmarkStrip() {
    const strip = $("localBookmarkStrip");
    if (!strip) return;
    if (!Array.isArray(localBookmarksCache) || !localBookmarksCache.length) {
      strip.hidden = true;
      strip.replaceChildren();
      return;
    }
    strip.hidden = false;
    strip.replaceChildren();
    const lbl = document.createElement("span");
    lbl.className = "bookmark-strip-label";
    lbl.textContent = "书签";
    strip.appendChild(lbl);
    localBookmarksCache.forEach(bm => {
      const pill = document.createElement("div");
      pill.className = "bookmark-pill";
      const nameSpan = document.createElement("span");
      nameSpan.textContent = `★ ${bm.name}`;
      nameSpan.onclick = () => {
        localFilters = {
          genre: bm.genre || "",
          country: bm.country || "",
          artist: bm.artist || "",
          decade: bm.decade || "",
          hiRes: Boolean(bm.hiRes)
        };
        if (bm.sub && (bm.sub === "albums" || bm.sub === "songs") && localSubCat !== bm.sub) {
          localSubCat = bm.sub;
          localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === bm.sub)));
        }
        closeAllFacetPopovers();
        syncLocalFacetBar();
        loadLibrary();
      };
      const delSpan = document.createElement("span");
      delSpan.className = "bookmark-pill-del";
      delSpan.textContent = "✕";
      delSpan.title = "删除书签";
      delSpan.onclick = async e => {
        e.stopPropagation();
        try {
          const r = await call("library", { action: "local-bookmarks", op: "delete", id: bm.id });
          localBookmarksCache = r.bookmarks || [];
          renderLocalBookmarkStrip();
          toast(`已删除书签：${bm.name}`);
        } catch (err) {
          toast(err.message, "i-trash");
        }
      };
      pill.append(nameSpan, delSpan);
      strip.appendChild(pill);
    });
  }

  function populateLocalFacets(facets) {
    if (!facets || typeof facets !== "object") return;
    localFacetsCache = facets;
    const useAlbums = localSubCat === "albums";
    if (openFacetField) {
      const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${openFacetField}"]`);
      const q = box?.querySelector(".facet-popover-search")?.value || "";
      renderFacetPopoverList(openFacetField, q);
    }

    const chips = $("libGenreChips");
    if (chips) {
      const realGenres = (facets.genres || []).filter(g => g.value && g.value !== "__empty__").slice(0, 14);
      const frag = document.createDocumentFragment();
      if (realGenres.length > 0) {
        const allBtn = document.createElement("button");
        allBtn.type = "button";
        allBtn.className = "facet-chip";
        allBtn.dataset.genreValue = "";
        allBtn.setAttribute("aria-pressed", String(!localFilters.genre));
        allBtn.textContent = "全部流派";
        frag.appendChild(allBtn);
        for (const g of realGenres) {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "facet-chip";
          btn.dataset.genreValue = g.value;
          btn.setAttribute("aria-pressed", String(localFilters.genre === g.value));
          const cnt = useAlbums && g.albums > 0 ? g.albums : g.count;
          btn.textContent = g.label || g.value;
          if (cnt > 0) {
            const cspan = document.createElement("span");
            cspan.className = "chip-count";
            cspan.textContent = String(cnt);
            btn.appendChild(cspan);
          }
          frag.appendChild(btn);
        }
      }
      chips.replaceChildren(frag);
      chips.hidden = !realGenres.length;
    }
  }

  function applyLocalQuickFilter(field, value, targetSubCat = "") {
    if (!["genre", "country", "artist", "decade"].includes(field)) return;
    const val = String(value || "").trim();
    localFilters[field] = localFilters[field] === val ? "" : val;
    closeAllFacetPopovers();
    if (libraryTab !== "local") libraryTab = "local";
    if (targetSubCat && localSubCat !== targetSubCat) {
      localSubCat = targetSubCat;
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === targetSubCat)));
    } else if (localSubCat !== "albums" && localSubCat !== "songs") {
      localSubCat = "albums";
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === "albums")));
    }
    if (detailStack.length > 0) {
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      $("libraryDetailView").hidden = true;
    }
    if (activeView !== "library") showView("library", false, true);
    syncLocalFacetBar();
    loadLibrary();
  }

  async function loadLibrary(append = false) {
    if (typeof syncLibraryScopeToggle === "function") syncLibraryScopeToggle();
    const rev = ++libraryRevision;
    const nextViewKey = libraryTab === "local"
      ? `local:${localSubCat}:${lyricsMissingOnly ? 1 : 0}:${localFilterSignature()}`
      : libraryTab;
    const switchingTab = !append && Boolean(lastRenderedLibraryKey) && lastRenderedLibraryKey !== nextViewKey;
    if (switchingTab) {
      applyAlbumView($("libraryCardsView"), false);
      $("libraryCardsView").replaceChildren();
      $("libraryTrackList").replaceChildren();
      if ($("libraryCountText")) $("libraryCountText").textContent = "加载中…";
    }
    lastRenderedLibraryKey = nextViewKey;
    syncNavSelection(activeView);
    document.querySelector(".library-header").hidden = false;
    const subnavBar = $("librarySubnavBar") || document.querySelector(".library-subnav-bar");
    subnavBar.hidden = !(libraryTab === "local" || libraryTab === "tidal-collections" || libraryTab === "qobuz");
    syncLocalFacetBar();
    if ($("mobileLibSources")) $("mobileLibSources").hidden = libraryTab === "classical";
    if ($("libToolsWrap")) $("libToolsWrap").hidden = libraryTab !== "local";
    if ($("libToolsMenu")) $("libToolsMenu").hidden = true;
    $("libraryDetailView").hidden = true;
    $("btnLibBack").hidden = !currentCollection && !detailStack.length;
    $("btnDownloadAlbum").hidden = true;
    if ($("btnManageSourcesLib")) $("btnManageSourcesLib").hidden = !isStreamingServerMode() || (libraryTab !== "local" && libraryTab !== "classical");
    if ($("btnStreamingHubLib")) $("btnStreamingHubLib").hidden = !isStreamingServerMode() || !["tidal-favorites", "tidal-collections", "qobuz", "netease"].includes(libraryTab);
    if ($("btnManageSourcesMenu")) $("btnManageSourcesMenu").hidden = !isStreamingServerMode();
    $("localControls").hidden = libraryTab !== "local";
    $("localSubnavPills").hidden = libraryTab !== "local";
    $("btnScanLibrary").hidden = libraryTab !== "local";
    $("tidalControls").hidden = !(libraryTab === "tidal-collections" || libraryTab === "qobuz");
    const showQuickPlayAll = libraryTab !== "classical" && (
      libraryTab === "recent" ||
      libraryTab === "tidal-favorites" ||
      (libraryTab === "local" && (localSubCat === "songs" || lyricsMissingOnly))
    );
    $("btnPlayAllLib").hidden = !showQuickPlayAll;
    $("btnShuffleAllLib").hidden = !showQuickPlayAll;
    if ($("librarySearchInput")) {
      $("librarySearchInput").placeholder = libraryTab === "classical"
        ? "筛选作曲家、作品、指挥或乐团…"
        : "搜索曲目、专辑、艺人、流派或国家…";
    }
    if (libraryTab !== "classical") {
      $("libraryCardsView").style.display = "";
      $("libraryCardsView").classList.remove("shelf-host");
    }

    const previousNext = libraryNext;
    libraryNext = -1;
    $("btnLibMore").hidden = !append;
    $("btnLibMore").disabled = true;
    const libraryMain = document.querySelector(".library-main");
    if (!append) {
      hideLibraryAiBanner();
      libraryOffset = 0;
      libraryMain?.classList.add("is-loading");
    }

    try {
      if (libraryTab === "local" && lyricsMissingOnly) {
        $("libraryTitle").textContent = "缺少歌词的歌曲";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", {
          action: "lyrics-missing",
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset
        });
        if (rev !== libraryRevision) return;
        $("libraryCountText").textContent = `${res.total || 0} 首没有 .lrc 歌词文件`;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        libraryNext = res.next ?? -1;
      }
      else if (libraryTab === "local") {
        $("localSort").hidden = localSubCat !== "songs";
        $("playlistSelect").hidden = localSubCat !== "songs" && localSubCat !== "playlists";
        $("btnNewPlaylist").hidden = localSubCat !== "playlists";
        $("btnDeletePlaylist").hidden = !currentPlaylist || localSubCat !== "songs";

        if (localSubCat === "songs") {
          $("libraryTitle").textContent = currentPlaylist ? `歌单 · ${currentPlaylist}` : "本地歌曲";
          $("libraryTrackList").hidden = false;
          $("libraryCardsView").hidden = true;
          const req = {
            action: "local",
            query: $("librarySearchInput").value.trim(),
            playlist: currentPlaylist,
            sort: $("localSort").value,
            offset: libraryOffset
          };
          if (localFilters.genre) req.genre = localFilters.genre;
          if (localFilters.country) req.country = localFilters.country;
          if (localFilters.artist) req.artist = localFilters.artist;
          if (localFilters.decade) req.decade = localFilters.decade;
          if (localFilters.hiRes) req.hiRes = true;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;
          if (Array.isArray(res.localBookmarks)) localBookmarksCache = res.localBookmarks;
          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          } else {
            renderLocalBookmarkStrip();
          }

          if (res.playlists) {
            localPlaylistsCache = res.playlists;
            const sel = $("playlistSelect");
            sel.innerHTML = `<option value="">全部歌曲</option>` + res.playlists.map(p => `<option value="${p}">${p}</option>`).join("");
            sel.value = currentPlaylist;
          }

          if (res.total !== undefined) {
            $("libraryCountText").textContent = hasActiveLocalFilters() ? `筛选结果 ${res.total} 首` : `共 ${res.total} 首`;
          }
          renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
          libraryNext = res.next ?? -1;
          if (!append && !currentPlaylist && !hasActiveLocalFilters()) {
            updateLibraryAiSearch($("librarySearchInput").value.trim(), res.total ?? (res.tracks || []).length, rev);
          }
        }
        else if (localSubCat === "albums") {
          $("libraryTitle").textContent = "本地专辑";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const req = {
            action: "local",
            category: 1,
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          };
          if (localFilters.genre) req.genre = localFilters.genre;
          if (localFilters.country) req.country = localFilters.country;
          if (localFilters.artist) req.artist = localFilters.artist;
          if (localFilters.decade) req.decade = localFilters.decade;
          if (localFilters.hiRes) req.hiRes = true;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;
          if (Array.isArray(res.localBookmarks)) localBookmarksCache = res.localBookmarks;
          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          } else {
            renderLocalBookmarkStrip();
          }
          if (res.total !== undefined) {
            $("libraryCountText").textContent = hasActiveLocalFilters() ? `筛选结果 ${res.total} 张专辑` : `共 ${res.total} 张专辑`;
          }
          renderAlbumGridCards(res.groups || [], $("libraryCardsView"), undefined, append);
          libraryNext = res.next ?? -1;
        }
        else if (localSubCat === "artists") {
          $("libraryTitle").textContent = "本地艺人";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", {
            action: "local",
            category: 3,
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          });
          if (rev !== libraryRevision) return;
          if (res.total !== undefined) {
            $("libraryCountText").textContent = `共 ${res.total} 位艺人`;
          }
          renderArtistGridCards(res.groups || [], $("libraryCardsView"), undefined, append);
          libraryNext = res.next ?? -1;
        }
        else if (localSubCat === "playlists") {
          $("libraryTitle").textContent = "本地歌单";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", { action: "local", offset: 0 });
          if (rev !== libraryRevision) return;
          if (res.playlists) localPlaylistsCache = res.playlists;
          renderPlaylistGridCards(localPlaylistsCache, $("libraryCardsView"));
        }
        else if (localSubCat === "ai-recommend") {
          $("libraryTitle").textContent = "✨ 猜你喜欢 · 个性化推荐";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          await executeAiCuratedLibrary(rev);
        }
        else if (localSubCat === "4" || localSubCat === "5" || localSubCat === "6") {
          const catMap = { "4": "专辑艺人", "5": "音乐流派", "6": "发行年份" };
          const name = catMap[localSubCat] || "分类";
          $("libraryTitle").textContent = `本地 · ${name}`;
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", {
            action: "local",
            category: parseInt(localSubCat),
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          });
          if (rev !== libraryRevision) return;
          let groups = res.groups || [];
          if (localSubCat === "5") {
            groups = enrichGenreGroups(groups);
          }
          if (res.total !== undefined) {
            $("libraryCountText").textContent = `共 ${groups.length} 个${name}`;
          }
          renderGeneralGroupCards(groups, name, $("libraryCardsView"), append);
          libraryNext = res.next ?? -1;
        }
      }
      else if (libraryTab === "classical") {
        $("libraryTitle").textContent = "古典音乐馆";
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;
        await renderClassicalWebZone(rev);
      }
      else if (libraryTab === "recent") {
        $("libraryTitle").textContent = "最近播放";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", { action: "recent" });
        if (rev !== libraryRevision) return;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), false);
      }
      else if (libraryTab === "tidal-favorites") {
        $("libraryTitle").textContent = "TIDAL 收藏歌曲";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", { action: "tidal-favorites", offset: libraryOffset });
        if (rev !== libraryRevision) return;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        libraryNext = res.next ?? -1;
      }
      else if (libraryTab === "tidal-collections") {
        const kind = $("tidalCollectionKind").value;
        const kindNames = { ALBUM: "精选专辑", ARTIST: "热门艺人", PLAYLIST: "官方歌单" };
        $("libraryTitle").textContent = `TIDAL · ${kindNames[kind] || "唱片集"}`;
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;

        const res = await call("library", {
          action: "tidal-collections",
          kind,
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset
        });
        if (rev !== libraryRevision) return;
        renderCollectionCards(res.collections || [], kind, $("libraryCardsView"));
      }
      else if (libraryTab === "qobuz") {
        const kind = $("tidalCollectionKind").value;
        const kindNames = { ALBUM: "Hi-Res 臻选新碟", ARTIST: "热门艺人", PLAYLIST: "官方歌单" };
        $("libraryTitle").textContent = `Qobuz · ${kindNames[kind] || "唱片集"}`;
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;
        const res = await call("library", {
          action: "qobuz-collections",
          kind,
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset,
        });
        if (rev !== libraryRevision) return;
        renderCollectionCards(res.collections || [], kind, $("libraryCardsView"));
      }
      else if (libraryTab === "netease") {
        $("libraryTitle").textContent = "网易云音乐 · 推荐与搜索";
        const q = $("librarySearchInput").value.trim();
        if (q) {
          $("libraryTrackList").hidden = false;
          $("libraryCardsView").hidden = true;
          const res = await call("library", { action: "netease-search", query: q, offset: libraryOffset });
          if (rev !== libraryRevision) return;
          renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        } else {
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", { action: "netease-recommended" }).catch(() => ({ collections: [] }));
          if (rev !== libraryRevision) return;
          renderCollectionCards(res.collections || [], "PLAYLIST", $("libraryCardsView"));
        }
      }
    } catch (err) {
      if (rev !== libraryRevision) return;
      if (append) libraryNext = previousNext;
      if (webPlayerMode && ["tidal-favorites", "tidal-collections", "qobuz"].includes(libraryTab)) {
        const pName = libraryTab === "qobuz" ? "Qobuz" : "TIDAL";
        renderStreamingSignInPrompt(pName, err.message);
      } else {
        toast(err.message, "i-trash");
      }
    }
    if (rev === libraryRevision) {
      $("btnLibMore").disabled = false;
      $("btnLibMore").hidden = libraryNext < 0;
      document.querySelector(".library-main")?.classList.remove("is-loading");
      if (!append) restoreScrollForView("library");
    }
  }

  $("btnLibMore").addEventListener("click", () => {
    if (libraryNext < 0) return;
    libraryOffset = libraryNext;
    loadLibrary(true);
  });
  let libraryFilterTimer = null;
  $("librarySearchInput").addEventListener("input", () => {
    clearTimeout(libraryFilterTimer);
    libraryFilterTimer = setTimeout(() => {
      if (!currentCollection && !detailStack.length) loadLibrary();
    }, 350);
  });

  // The device plays its own copy of a song, found by id; only NetEase songs, which it cannot
  // look up by id, carry their title, artist and cover.
  function songRequest(track, mode) {
    const request = { action: "song", id: track.id, mode };
    const fromCloud = central && track.fromCloud;
    if (fromCloud || track.kind === "netease" || track.kind === "qobuz" || (webPlayerMode && track.id > 0)) {
      request.track = {
        id: track.id,
        kind: fromCloud ? "cloud" : track.kind,
        source: track.source,
        title: track.title,
        artist: track.artist,
        album: track.album,
        cover: track.cover,
        duration: track.duration,
        lossless: track.lossless,
        qualityLabel: track.qualityLabel,
      };
    }
    return request;
  }

  function renderTrackRows(tracks, container, append = false, queue = tracks) {
    if (!append) container.replaceChildren();
    if (!tracks.length && !append) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }
    const frag = document.createDocumentFragment();
    const firstIndex = queue.length - tracks.length;
    tracks.forEach((track, idx) => {
      const li = createTrackRow(track, () => {
        if (queue.length > 1) {
          playTracks(queue, false, firstIndex + idx);
        } else {
          call("library", songRequest(track, "play"))
            .then(res => {
              if (res && res.queue) renderPlayback(res);
              toast(`开始播放「${track.title}」`);
            })
            .catch(err => toast(`播放失败：${err.message}`, "i-trash"));
        }
      });
      frag.appendChild(li);
    });
    container.appendChild(frag);
  }

  function createTrackRow(track, onPlay, options = {}) {
    const li = document.createElement("li");
    li.className = "track-row";
    const isAlbum = !!options.isAlbumView;
    const trackNum = options.trackIndex ?? track.trackNumber;

    li.innerHTML = `
      <div class="track-num" ${!isAlbum ? "hidden" : ""}></div>
      <div class="track-thumb" ${isAlbum ? "hidden" : ""}><img alt=""></div>
      <div class="track-info">
        <div class="track-title-wrap"><span class="track-title"></span></div>
        <div class="track-subtitle"></div>
      </div>
      <div class="track-duration"></div>
      <div class="track-actions">
        <button type="button" class="icon-btn btn-dl-track hover-only" title="下载到手机" hidden><svg class="icon"><use href="#i-download"/></svg></button>
        <button type="button" class="icon-btn btn-lyrics hover-only" title="歌词" hidden><svg class="icon"><use href="#i-lyrics"/></svg></button>
        <button type="button" class="icon-btn btn-add-next hover-only" title="下一首播放"><svg class="icon"><use href="#i-next"/></svg></button>
        <button type="button" class="icon-btn btn-add-fav hover-only" title="喜欢"><svg class="icon"><use href="#i-heart"/></svg></button>
        <button type="button" class="icon-btn btn-add-playlist hover-only" title="加入歌单"><svg class="icon"><use href="#i-plus"/></svg></button>
        <button type="button" class="icon-btn btn-more-actions" title="更多操作" aria-expanded="false">⋯</button>
      </div>
    `;

    if (isAlbum) {
      li.querySelector(".track-num").textContent = trackNum || "";
    } else {
      const cover = getArtworkUrl(track, 160);
      applyArtwork(li.querySelector(".track-thumb"), li.querySelector(".track-thumb img"), cover, track.title);
    }

    const titleWrap = li.querySelector(".track-title-wrap");
    if (track.searchSourceName) titleWrap.prepend(searchSourceBadge(track.searchSourceName));
    li.querySelector(".track-title").textContent = track.title || "未知曲目";
    const regInfo = formatRegionInfo(track);
    if (regInfo) {
      const rb = document.createElement("span");
      rb.className = "badge-tag";
      rb.textContent = regInfo.label;
      rb.title = regInfo.tooltip;
      titleWrap.appendChild(rb);
    }

    const spec = (depth, rate) => depth > 0 && rate > 0 ? `${depth} bit / ${rate / 1000} kHz` : "";
    const tidal = track.kind === "tidal";
    const exact = tidal ? spec(track.bitDepth, track.sampleRate) : "";
    const quality = track.kind === "qobuz" && track.bitDepth
      ? (track.bitDepth > 16 ? `Hi-Res ${track.bitDepth}/${+(track.sampleRate / 1000).toFixed(1)}` : "CD")
      : exact || track.qualityLabel;
    if (tidal && !exact && (isAlbum || quality)) {
      const badge = document.createElement("button");
      badge.type = "button";
      badge.className = "badge-tag";
      badge.textContent = quality || "音质";
      badge.title = "查询 TIDAL 最高可用流的实际位深和采样率";
      badge.addEventListener("click", async event => {
        event.stopPropagation();
        badge.disabled = true;
        badge.textContent = "查询中…";
        try {
          const result = await call("library", { action: "tidal-audio-spec", id: track.id });
          const value = spec(result.bitDepth, result.sampleRate);
          if (!value) {
            toast("TIDAL 未返回这首歌曲的完整音频规格");
            badge.textContent = quality || "音质";
            badge.disabled = false;
            return;
          }
          track.bitDepth = result.bitDepth;
          track.sampleRate = result.sampleRate;
          const label = document.createElement("span");
          label.className = "badge-tag";
          label.textContent = value;
          badge.replaceWith(label);
        } catch (error) {
          badge.textContent = quality || "音质";
          badge.disabled = false;
          toast(`查询音质失败：${error.message}`);
        }
      });
      titleWrap.appendChild(badge);
    } else if (quality) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = quality;
      titleWrap.appendChild(badge);
    }

    const localSpec = (() => {
      if (track.kind !== "local" && !track.audioBadge && !track.audioSummary) return "";
      const parts = [];
      if (track.audioFormat === "DSD" && track.sampleRate > 0) {
        parts.push(`${+(track.sampleRate / 1e6).toFixed(2)} MHz`);
      } else if (track.bitDepth > 0 && track.sampleRate > 0) {
        parts.push(`${track.bitDepth} bit / ${+(track.sampleRate / 1000).toFixed(1)} kHz`);
      } else if (track.sampleRate > 0) {
        parts.push(`${+(track.sampleRate / 1000).toFixed(1)} kHz`);
      }
      if (track.bitrate >= 1000) {
        parts.push(`${Math.round(track.bitrate / 1000)} kbps`);
      }
      return parts.join(" · ");
    })();

    if (track.audioBadge) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = track.audioBadge;
      if (track.audioSummary) badge.title = track.audioSummary;
      titleWrap.appendChild(badge);
    } else if (localSpec) {
      const specBadge = document.createElement("span");
      specBadge.className = "badge-tag";
      specBadge.textContent = localSpec;
      if (track.audioSummary) specBadge.title = track.audioSummary;
      titleWrap.appendChild(specBadge);
    } else if (track.lossless) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = "无损";
      titleWrap.appendChild(badge);
    }

    const subtitleEl = li.querySelector(".track-subtitle");
    let subText = "";
    if (isAlbum) {
      subText = track.artist || "";
    } else {
      subText = `${track.artist || "未知艺人"}${track.album ? " · " + track.album : ""}`;
    }
    subtitleEl.textContent = subText;

    if (track.genre) {
      const gTag = document.createElement("span");
      gTag.className = "track-genre-tag";
      gTag.textContent = track.genre;
      gTag.title = `按流派「${track.genre}」筛选`;
      if (track.kind === "local") {
        gTag.addEventListener("click", e => {
          e.stopPropagation();
          applyLocalQuickFilter("genre", track.genre, "songs");
        });
      }
      subtitleEl.appendChild(gTag);
    }
    if (!isAlbum && track.country && track.kind === "local") {
      const rTag = document.createElement("span");
      rTag.className = "track-region-tag";
      rTag.textContent = track.country;
      rTag.title = `按地区「${track.country}」筛选`;
      rTag.addEventListener("click", e => {
        e.stopPropagation();
        applyLocalQuickFilter("country", track.country, "songs");
      });
      subtitleEl.appendChild(rTag);
    }

    if (track.kind === "local" && track.lyrics && track.lyrics !== "saved") {
      const state = document.createElement("span");
      state.className = `lyrics-state ${track.lyrics}`;
      state.textContent = track.lyrics === "missing" ? " · 缺歌词" : " · 无歌词";
      subtitleEl.appendChild(state);
    }

    if (track.duration && track.duration > 0) {
      li.querySelector(".track-duration").textContent = formatTime(track.duration);
    }

    // Online tracks enqueue to server/phone downloader; local/cloud-library tracks download original file directly.
    const canDownloadOnline = !track.isLocal && track.id > 0 && track.kind !== "local"
      && track.kind !== "webdav" && track.kind !== "smb";
    const canDownloadLocal = isStreamingServerMode()
      && (track.isLocal || track.kind === "local")
      && Number(track.id) < 0
      && (!webPlayerMode || webAuthIsAdmin || webAuthPerms.allowDownload);
    if (canDownloadOnline || canDownloadLocal) {
      const btnDl = li.querySelector(".btn-dl-track");
      btnDl.hidden = false;
      btnDl.title = canDownloadLocal
        ? "下载原盘音频到本机"
        : (webPlayerMode ? "下载无损音源至存储目录" : "下载到手机");
      btnDl.addEventListener("click", () => {
        if (canDownloadLocal) {
          downloadLocalTrackFile(track);
          return;
        }
        toast("正在发送下载请求…");
        const request = track.kind === "netease" ? { netease: [track], quality: "BEST" }
          : track.kind === "qobuz" ? { source: "qobuz", ids: [track.id], quality: "BEST" }
          : { ids: [track.id], quality: "BEST" };
        call("download", request)
          .then(res => {
            const dst = webPlayerMode ? "媒体库下载队列" : "手机下载队列";
            toast(`已将「${track.title}」加入${dst}`, "i-music");
            if (res && res.jobs && typeof loadDownloads === "function") loadDownloads(res);
          })
          .catch(err => toast(`下载失败：${err.message}`, "i-trash"));
      });
    }

    if (track.kind === "local") {
      const btnLyrics = li.querySelector(".btn-lyrics");
      btnLyrics.hidden = false;
      if (track.lyrics !== "saved") {
        btnLyrics.classList.add("needed");
        btnLyrics.classList.remove("hover-only");
      }
      btnLyrics.title = track.lyrics === "saved" ? "更换歌词" : "下载歌词";
      btnLyrics.addEventListener("click", () => openLyricsPicker(track));
    }

    li.querySelector(".btn-add-next").addEventListener("click", () => {
      call("library", songRequest(track, "next"));
      toast(`已设为下一首播放：${track.title}`);
    });

    if (track.kind === "qobuz" || track.kind === "netease") li.querySelector(".btn-add-fav").hidden = true;
    li.querySelector(".btn-add-fav").addEventListener("click", () => {
      if (track.isLocal) {
        call("library", { action: "local-favorite", id: track.id });
        toast("已更新本地喜欢");
      } else {
        call("library", { action: "tidal-favorite", id: track.id, enabled: true });
        toast("已收藏到 TIDAL");
      }
    });

    li.querySelector(".btn-add-playlist").addEventListener("click", () => {
      openCustomModal("加入歌单", `将「${track.title}」添加到歌单：`, currentPlaylist || "我的最爱", playlistName => {
        if (!playlistName) return;
        call("library", { action: "playlist-add", id: track.id, playlist: playlistName });
        toast(`已添加到歌单：${playlistName}`);
      });
    });

    // Phones fold the less used actions behind ⋯ so the title keeps the width.
    const more = li.querySelector(".btn-more-actions");
    more.addEventListener("click", () => {
      const open = li.classList.toggle("actions-open");
      more.setAttribute("aria-expanded", String(open));
    });

    li.addEventListener("click", e => {
      if (e.target.closest(".track-actions")) return;
      onPlay();
    });

    return li;
  }

  function albumTrackOrder(tracks) {
    const number = (value, fallback) => {
      const parsed = Number(String(value ?? "").split("/")[0].trim());
      return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
    };
    return tracks.map((track, index) => ({
      track, index, disc: number(track.discNumber, 1), position: number(track.trackNumber, Infinity)
    })).sort((a, b) => a.disc - b.disc || a.position - b.position || a.index - b.index)
      .map(entry => entry.track);
  }

  function renderAlbumTracks(tracks, container) {
    container.replaceChildren();
    if (!tracks.length) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }

    const discSet = new Set(tracks.map(t => t.discNumber || 1));
    const hasMultipleDiscs = discSet.size > 1;

    let currentDisc = null;
    const frag = document.createDocumentFragment();

    tracks.forEach((track, index) => {
      const discNum = track.discNumber || 1;
      if (hasMultipleDiscs && discNum !== currentDisc) {
        currentDisc = discNum;
        const discLi = document.createElement("li");
        discLi.className = "disc-divider";
        discLi.innerHTML = `<svg class="icon"><use href="#i-music"/></svg> <span></span>`;
        discLi.querySelector("span").textContent = `光盘 ${discNum}`;
        frag.appendChild(discLi);
      }

      const row = createTrackRow(track, () => {
        playTracks(tracks, false, index);
      }, { isAlbumView: true, trackIndex: track.trackNumber || index + 1 });

      frag.appendChild(row);
    });

    container.appendChild(frag);
  }

  function renderAlbumGridCards(albums, container, onOpen, append = false) {
    if (append && !albums.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!albums.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无专辑</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    albums.forEach(album => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play" title="播放专辑"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      card.querySelector(".card-title").textContent = album.title || "未知专辑";
      const subParts = [];
      if (album.detail || album.artist) subParts.push(album.detail || album.artist);
      if (album.audioBadge) subParts.push(album.audioBadge);
      if (album.year) subParts.push(album.year);
      if (album.count) subParts.push(`${album.count}首`);
      card.querySelector(".card-subtitle").textContent = subParts.join(" · ");

      if (album.genre || album.country) {
        const tagsWrap = document.createElement("div");
        tagsWrap.className = "card-tags";
        const isLocalAlbum = album.isLocal !== false && album.kind !== "tidal" && album.kind !== "qobuz" && album.kind !== "netease" && !album.classicalKey;
        if (album.genre) {
          const g = document.createElement("span");
          g.className = "card-tag genre";
          g.textContent = album.genre;
          if (isLocalAlbum) {
            g.title = `按流派「${album.genre}」筛选专辑`;
            g.addEventListener("click", e => {
              e.stopPropagation();
              applyLocalQuickFilter("genre", album.genre, "albums");
            });
          }
          tagsWrap.appendChild(g);
        }
        if (album.country) {
          const c = document.createElement("span");
          c.className = "card-tag region";
          c.textContent = album.country;
          if (isLocalAlbum) {
            c.title = `按地区「${album.country}」筛选专辑`;
            c.addEventListener("click", e => {
              e.stopPropagation();
              applyLocalQuickFilter("country", album.country, "albums");
            });
          }
          tagsWrap.appendChild(c);
        }
        card.appendChild(tagsWrap);
      }

      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(album, 320), album.title);

      const playBtn = card.querySelector(".btn-card-play");
      playBtn.addEventListener("click", async e => {
        e.stopPropagation();
        toast(`正在播放「${album.title}」…`);
        try {
          if (album.classicalKey) {
            if (Array.isArray(album.tracks) && album.tracks.length) {
              playTracks(albumTrackOrder(album.tracks), false, 0);
            } else {
              const res = await call("library", { action: "classical", albumKey: album.classicalKey });
              playTracks(albumTrackOrder(res.tracks || []), false, 0);
            }
          } else if (album.isLocal !== false && album.kind !== "tidal" && album.kind !== "netease") {
            const res = await call("library", { action: "local", category: 1, group: album.id, limit: 500 });
            playTracks(res.tracks || [], false);
          } else {
            const action = album.kind === "netease" ? "netease-collection" : "tidal-collection";
            const res = await call("library", { action, kind: "ALBUM", collection: String(album.id || album.uuid) });
            playTracks(res.tracks || [], false);
          }
        } catch (err) {
          toast(`播放失败：${err.message}`, "i-trash");
        }
      });

      card.addEventListener("click", () => {
        if (onOpen) onOpen(album);
        else openAlbumDetail(album);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
    updateSlideCounter(container);
  }

  function renderArtistGridCards(artists, container, onOpen, append = false) {
    if (append && !artists.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!artists.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无艺人</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    artists.forEach(artist => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork artist">
          <img alt="">
        </div>
        <div class="card-title" style="text-align:center;"></div>
        <div class="card-subtitle" style="text-align:center;"></div>
      `;
      const name = artist.title || artist.name || "未知艺人";
      card.querySelector(".card-title").textContent = name;
      card.querySelector(".card-subtitle").textContent = artist.count ? `${artist.count} 首歌曲` : "艺人";

      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(artist, 320), name);

      card.addEventListener("click", () => {
        if (onOpen) onOpen(artist);
        else openArtistDetail(artist);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
  }

  function renderPlaylistGridCards(playlists, container) {
    container.replaceChildren();
    const frag = document.createDocumentFragment();

    const allCard = document.createElement("div");
    allCard.className = "card-item";
    allCard.innerHTML = `
      <div class="card-artwork">
        <div class="card-play-overlay">
          <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
        </div>
      </div>
      <div class="card-title">全部歌曲</div>
      <div class="card-subtitle">本地曲库完整列表</div>
    `;
    allCard.querySelector(".card-artwork").dataset.letter = "♪";
    allCard.addEventListener("click", () => {
      localSubCat = "songs";
      currentPlaylist = "";
      document.querySelectorAll("[data-local-cat]").forEach(b => {
        b.setAttribute("aria-current", String(b.dataset.localCat === "songs"));
      });
      syncRouteToHash();
      loadLibrary();
    });
    frag.appendChild(allCard);

    (playlists || []).forEach(name => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle" style="display:flex; justify-content:space-between; align-items:center;">
          <span>歌单</span>
          <button type="button" class="icon-btn btn-del-p hover-only" style="width:24px; height:24px; color:var(--danger);" title="删除歌单"><svg class="icon"><use href="#i-trash"/></svg></button>
        </div>
      `;
      card.querySelector(".card-title").textContent = name;
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), "", name);

      card.querySelector(".btn-del-p").addEventListener("click", e => {
        e.stopPropagation();
        openCustomModal("删除歌单", `确定要删除歌单「${name}」吗？输入 YES 确认：`, "", async val => {
          if (val === "YES") {
            await call("library", { action: "delete", playlist: name, confirmed: true });
            toast(`已删除歌单「${name}」`);
            loadLibrary();
          }
        });
      });

      card.addEventListener("click", () => {
        localSubCat = "songs";
        currentPlaylist = name;
        document.querySelectorAll("[data-local-cat]").forEach(b => {
          b.setAttribute("aria-current", String(b.dataset.localCat === "songs"));
        });
        syncRouteToHash();
        loadLibrary();
      });

      frag.appendChild(card);
    });

    container.appendChild(frag);
  }

  function renderGeneralGroupCards(groups, categoryName, container, append = false) {
    if (append && !groups.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!groups.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无内容</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    groups.forEach(g => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="" loading="lazy" decoding="async">
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      card.querySelector(".card-title").textContent = g.title || "未知";
      card.querySelector(".card-subtitle").textContent = `${g.count} 首 · ${categoryName}`;
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(g, 320), g.title);

      card.addEventListener("click", async () => {
        detailStack.push({ type: "group", data: g, categoryName });
        currentDetail = { type: "group", data: g, categoryName };

        $("libraryDetailView").hidden = false;
        $("libraryCardsView").hidden = true;
        $("libraryTrackList").hidden = true;
        $("btnLibMore").hidden = true;
        $("btnLibBack").hidden = false;
        $("artistAlbumsSection").hidden = true;
        $("detailTracksTitle").hidden = false;
        $("detailTracksTitle").textContent = `${categoryName} · ${g.title}`;

        const heroArt = $("albumHeroArtwork");
        heroArt.classList.remove("artist");
        applyArtwork(heroArt, heroArt.querySelector("img"), getArtworkUrl(g, 640), g.title);
        $("albumHeroTag").textContent = categoryName;
        $("albumHeroTitle").textContent = g.title;
        $("albumHeroSubtitle").textContent = "";
        $("albumHeroMeta").textContent = `${g.count} 首歌曲`;
        $("btnDetailDownload").hidden = true;

        const res = await call("library", {
          action: "local",
          category: parseInt(localSubCat),
          group: g.id,
          limit: 500
        });
        currentDetailTracks = res.tracks || [];
        renderTrackRows(currentDetailTracks, $("detailTrackList"), false);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
  }

  const REGION_LABELS = {
    US: "美区", JP: "日区", GB: "英区", UK: "英区", FR: "法区", DE: "德区",
    AU: "澳区", CA: "加区", NZ: "新西兰区", NL: "荷区", BE: "比区", CH: "瑞区",
    IT: "意区", ES: "西区", SE: "瑞典区", NO: "挪威区", DK: "丹麦区", FI: "芬兰区",
    AT: "奥区", IE: "爱尔兰区", BR: "巴西区", MX: "墨区", AR: "阿区", CL: "智利区",
    CO: "哥区", HK: "港区", TW: "台区", SG: "新坡区", KR: "韩区"
  };

  function formatRegionInfo(item) {
    if (!item) return null;
    const raw = Array.isArray(item.regions) && item.regions.length
      ? item.regions
      : (item.region ? [item.region] : []);
    const list = [...new Set(raw.map(r => String(r || "").trim().toUpperCase()).filter(Boolean))];
    if (!list.length) return null;
    const label = list.length === 1
      ? (REGION_LABELS[list[0]] ? `${REGION_LABELS[list[0]]} ${list[0]}` : `${list[0]}区`)
      : `${list.join("/")}区`;
    const tooltip = "可用地区：" + list.map(c => REGION_LABELS[c] ? `${REGION_LABELS[c]} (${c})` : c).join(" · ");
    return { label, tooltip, list };
  }

  function localTrackFilename(track, contentType) {
    const clean = s => String(s || "").replace(/[\\/:*?"<>|\r\n]+/g, "_").trim();
    const base = [clean(track?.artist), clean(track?.title)].filter(Boolean).join(" - ") || `track_${Math.abs(Number(track?.id || 0))}`;
    const ct = String(contentType || "").toLowerCase();
    const fmt = String(track?.audioFormat || "").toLowerCase();
    const ext = ct.includes("flac") || fmt.includes("flac") ? ".flac"
      : ct.includes("mp4") || ct.includes("m4a") || ct.includes("aac") ? ".m4a"
      : ct.includes("mpeg") || ct.includes("mp3") ? ".mp3"
      : ct.includes("wav") ? ".wav"
      : ct.includes("ogg") ? ".ogg"
      : ct.includes("dsf") || fmt.includes("dsd") ? ".dsf"
      : ".flac";
    return base.toLowerCase().endsWith(ext) ? base : base + ext;
  }

  async function downloadLocalTrackFile(track) {
    const tid = Number(track?.id || 0);
    if (!tid) return;
    const url = `/api/stream/${tid}?raw=1&download=1`;
    toast(`正在准备下载「${track.title || "曲目"}」…`);
    try {
      const headRes = await fetch(url, { method: "HEAD", credentials: "same-origin" });
      if (headRes.ok) {
        const a = document.createElement("a");
        a.href = url;
        a.download = localTrackFilename(track, headRes.headers.get("content-type"));
        a.style.display = "none";
        document.body.appendChild(a);
        a.click();
        a.remove();
        toast(`已开始下载「${track.title || "曲目"}」`, "i-music");
        return;
      }
      if (headRes.status === 403) {
        toast("当前账号未获下载授权，请联系管理员开启", "i-trash");
        return;
      }
      if (headRes.status === 401 && key) {
        const res = await fetch(url, { headers: { Authorization: `Bearer ${key}` } });
        if (res.status === 403) {
          toast("当前账号未获下载授权，请联系管理员开启", "i-trash");
          return;
        }
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const blob = await res.blob();
        const blobUrl = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = blobUrl;
        a.download = localTrackFilename(track, res.headers.get("content-type") || blob.type);
        a.style.display = "none";
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(blobUrl), 60000);
        toast(`已下载「${track.title || "曲目"}」`, "i-music");
        return;
      }
      throw new Error(`HTTP ${headRes.status}`);
    } catch (err) {
      toast(`下载失败：${err.message || err}`, "i-trash");
    }
  }

  function searchSourceBadge(name) {
    const badge = document.createElement("span");
    badge.className = "search-result-source";
    badge.textContent = name;
    return badge;
  }

  function renderCollectionCards(collections, kind, container, onOpen, append = false) {
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!collections.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无内容</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    collections.forEach(item => {
      const card = document.createElement("div");
      card.className = "card-item";
      const isArtist = kind === "ARTIST";
      const cover = getArtworkUrl(item, 320);
      card.innerHTML = `
        <div class="card-artwork ${isArtist ? "artist" : ""}">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      const title = card.querySelector(".card-title");
      title.textContent = item.title || item.name || "";
      if (item.searchSourceName) title.before(searchSourceBadge(item.searchSourceName));
      const kindName = isArtist ? "艺人" : kind === "PLAYLIST" ? "歌单" : "专辑";
      card.querySelector(".card-subtitle").textContent =
        (item.sourceName && !item.searchSourceName ? item.sourceName + " · " : "") + (item.subtitle || kindName);
      const regInfo = formatRegionInfo(item);
      if ((!isArtist && (item.genre || item.country)) || regInfo) {
        const tagsWrap = document.createElement("div");
        tagsWrap.className = "card-tags";
        if (regInfo) {
          const rTag = document.createElement("span");
          rTag.className = "card-tag region";
          rTag.textContent = regInfo.label;
          rTag.title = regInfo.tooltip;
          tagsWrap.appendChild(rTag);
        }
        if (!isArtist && item.genre) {
          const g = document.createElement("span");
          g.className = "card-tag genre";
          g.textContent = item.genre;
          tagsWrap.appendChild(g);
        }
        if (!isArtist && item.country) {
          const c = document.createElement("span");
          c.className = "card-tag region";
          c.textContent = item.country;
          tagsWrap.appendChild(c);
        }
        card.appendChild(tagsWrap);
      }
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), cover, item.title || item.name);
      card.addEventListener("click", () => {
        if (onOpen) return onOpen(item);
        if (kind === "ALBUM") {
          openAlbumDetail({ ...item, isLocal: false });
        } else if (kind === "ARTIST") {
          openArtistDetail({ ...item, isLocal: false });
        } else {
          currentCollection = item;
          openCollectionTracks(item, kind);
        }
      });
      frag.appendChild(card);
    });
    container.appendChild(frag);
    updateSlideCounter(container);
  }

  async function openAlbumDetail(album) {
    const rev = ++libraryRevision;
    detailStack.push({ type: "album", data: album });
    currentDetail = { type: "album", data: album };

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
    $("detailTracksTitle").hidden = true;
    $("detailTrackList").replaceChildren();

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.remove("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(album, 640), album.title);

    const source = album.source || (album.kind && album.kind !== "local" ? album.kind : (album.isLocal === false ? "tidal" : "local"));
    const isLocal = source === "local";
    const sourceLabel = album.sourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : "TIDAL");
    $("albumHeroTag").textContent = isLocal ? "专辑 · 本地音乐" : `专辑 · ${sourceLabel}`;
    $("albumHeroTitle").textContent = album.title || "未知专辑";

    const artistWrap = $("albumHeroSubtitle");
    artistWrap.replaceChildren();
    const artistName = album.artist || album.detail || "未知艺人";
    if (artistName && artistName !== "未知艺人") {
      const artistLink = document.createElement("a");
      artistLink.textContent = artistName;
      artistLink.addEventListener("click", e => {
        e.preventDefault();
        openArtistDetail({ id: album.artist_id || 0, title: artistName, isLocal, source, kind: source, sourceName: sourceLabel });
      });
      artistWrap.appendChild(artistLink);
    } else {
      artistWrap.textContent = artistName;
    }

    $("albumHeroMeta").textContent = "正在加载曲目…";
    const canDownloadAlbum = !isLocal && Boolean(album.id || album.uuid);
    $("btnDetailDownload").hidden = !canDownloadAlbum;
    if (canDownloadAlbum) {
      $("btnDetailDownload").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> ${webPlayerMode ? "整张专辑归档下载" : "下载整张专辑到手机"}`;
    }

    try {
      let tracks = [];
      if (isLocal) {
        const res = await call("library", {
          action: "local",
          category: 1,
          group: album.id,
          limit: 500
        });
        if (rev !== libraryRevision) return;
        tracks = res.tracks || [];
      } else {
        const action = `${source}-collection`;
        const res = await call("library", {
          action,
          kind: "ALBUM",
          collection: String(album.id || album.uuid)
        });
        if (rev !== libraryRevision) return;
        tracks = res.tracks || [];
      }
      tracks = albumTrackOrder(tracks);
      currentDetailTracks = tracks;

      let totalDuration = 0;
      for (const t of tracks) if (t.duration) totalDuration += t.duration;
      const durStr = formatTotalDuration(totalDuration);
      const albumGenre = album.genre || tracks.find(t => t.genre)?.genre || "";
      const albumCountry = album.country || tracks.find(t => t.country)?.country || "";
      const metaParts = [];
      if (album.year) metaParts.push(`${album.year}年`);
      metaParts.push(`${tracks.length} 首歌曲`);
      if (durStr) metaParts.push(durStr);
      const heroMeta = $("albumHeroMeta");
      heroMeta.replaceChildren();
      heroMeta.appendChild(document.createTextNode(metaParts.join(" · ")));
      if (isLocal && (albumGenre || albumCountry || album.year)) {
        const links = document.createElement("div");
        links.className = "album-credit-links";
        if (albumGenre) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(albumGenre)}</span><span class="pill-sub">流派</span>`;
          b.onclick = () => { localFilters = { genre: albumGenre, country: "", artist: "", decade: "", hiRes: false }; applyLocalQuickFilter("genre", ""); localFilters.genre = albumGenre; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        if (albumCountry) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(albumCountry)}</span><span class="pill-sub">地区</span>`;
          b.onclick = () => { localFilters = { genre: "", country: albumCountry, artist: "", decade: "", hiRes: false }; applyLocalQuickFilter("country", ""); localFilters.country = albumCountry; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        const yrNum = parseInt(String(album.year || "").slice(0, 4), 10);
        if (Number.isFinite(yrNum) && yrNum >= 1900 && yrNum <= 2030) {
          const dec = yrNum < 1970 ? "1960s及以前" : `${Math.floor(yrNum / 10) * 10}s`;
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(dec)}</span><span class="pill-sub">年代</span>`;
          b.onclick = () => { localFilters = { genre: "", country: "", artist: "", decade: dec, hiRes: false }; applyLocalQuickFilter("decade", ""); localFilters.decade = dec; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        heroMeta.appendChild(links);
      }

      renderAlbumTracks(tracks, $("detailTrackList"));
      if (typeof renderAlbumDetailCurator === "function") {
        renderAlbumDetailCurator(album, tracks, "album", () => rev === libraryRevision);
      }
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  function renderClassicalAlbumTracks(tracks, container, albumTitle = "") {
    container.replaceChildren();
    if (!tracks.length) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }

    const discSet = new Set(tracks.map(t => t.discNumber || 1));
    const hasMultipleDiscs = discSet.size > 1;
    const workTitles = [...new Set(tracks.map(t => (t.workTitle || "").trim()).filter(Boolean))];
    const showWorkHeaders = workTitles.length > 1 || (
      workTitles.length === 1 &&
      workTitles[0].toLowerCase() !== String(albumTitle || "").trim().toLowerCase() &&
      tracks.length > 1
    );

    let currentDisc = null;
    let currentWork = null;
    const frag = document.createDocumentFragment();

    tracks.forEach((track, index) => {
      const discNum = track.discNumber || 1;
      if (hasMultipleDiscs && discNum !== currentDisc) {
        currentDisc = discNum;
        currentWork = null;
        const discLi = document.createElement("li");
        discLi.className = "disc-divider";
        discLi.innerHTML = `<svg class="icon"><use href="#i-music"/></svg> <span></span>`;
        discLi.querySelector("span").textContent = `光盘 ${discNum}`;
        frag.appendChild(discLi);
      }

      const workName = (track.workTitle || "").trim();
      if (showWorkHeaders && workName && workName !== currentWork) {
        currentWork = workName;
        const workLi = document.createElement("li");
        workLi.className = "work-group-divider";
        const titleSpan = document.createElement("span");
        titleSpan.className = "work-group-title";
        titleSpan.textContent = workName;
        workLi.appendChild(titleSpan);
        if (track.workKey) {
          const linkBtn = document.createElement("button");
          linkBtn.type = "button";
          linkBtn.className = "work-group-link";
          linkBtn.textContent = "作品版本 ›";
          linkBtn.addEventListener("click", () => {
            detailStack = [];
            currentDetail = null;
            currentDetailTracks = [];
            $("libraryDetailView").hidden = true;
            if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
            classicalWebState.workKey = track.workKey;
            loadLibrary();
          });
          workLi.appendChild(linkBtn);
        }
        frag.appendChild(workLi);
      }

      const displayTrack = (showWorkHeaders && track.movementLabel)
        ? { ...track, title: track.movementLabel }
        : track;
      const row = createTrackRow(displayTrack, () => {
        playTracks(tracks, false, index);
      }, { isAlbumView: true, trackIndex: track.trackNumber || index + 1 });

      frag.appendChild(row);
    });

    container.appendChild(frag);
  }

  async function openClassicalAlbumDetail(album) {
    const rev = ++libraryRevision;
    const entry = { type: "classical-album", data: album };
    detailStack.push(entry);
    currentDetail = entry;

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
    $("detailTracksTitle").hidden = true;
    $("detailTrackList").replaceChildren();
    $("btnDetailDownload").hidden = true;
    window.scrollTo({ top: 0 });

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.remove("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(album, 640), album.title);

    $("albumHeroTag").textContent = "专辑 · 古典音乐馆";
    $("albumHeroTitle").textContent = album.title || "未知专辑";

    const exitDetailToClassical = patch => {
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      $("libraryDetailView").hidden = true;
      if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
      libraryTab = "classical";
      classicalWebState = {
        tab: "works",
        composerKey: "",
        performerKey: "",
        workKey: "",
        albumKey: "",
        alpha: "",
        role: "",
        era: "",
        form: "",
        label: "",
        hiRes: false,
        multiOnly: false,
        focusOpen: false,
        ...patch
      };
      syncRouteToHash(true);
      loadLibrary();
    };

    const renderClassicalSubtitle = (compText, compKey, perfLine, detailObj) => {
      const subWrap = $("albumHeroSubtitle");
      subWrap.replaceChildren();
      const composersArr = Array.isArray(detailObj?.composers) && detailObj.composers.length
        ? detailObj.composers
        : (compText ? [{ key: compKey || "", name: compText }] : []);
      composersArr.forEach((c, i) => {
        if (i > 0) subWrap.appendChild(document.createTextNode(" / "));
        if (c.key) {
          const link = document.createElement("a");
          link.textContent = c.name;
          link.addEventListener("click", e => {
            e.preventDefault();
            exitDetailToClassical({ tab: "works", composerKey: c.key });
          });
          subWrap.appendChild(link);
        } else {
          subWrap.appendChild(document.createTextNode(c.name));
        }
      });
      if (perfLine && !(Array.isArray(detailObj?.credits) && detailObj.credits.length)) {
        if (composersArr.length) subWrap.appendChild(document.createTextNode(" · "));
        const perfSpan = document.createElement("span");
        perfSpan.style.color = "var(--muted)";
        perfSpan.style.fontWeight = "500";
        perfSpan.textContent = perfLine;
        subWrap.appendChild(perfSpan);
      }
      if (!composersArr.length && !perfLine) {
        subWrap.textContent = "古典唱片";
      }
      const credits = Array.isArray(detailObj?.credits) ? detailObj.credits : [];
      const extraEra = detailObj?.era || "";
      const extraLabel = detailObj?.label || "";
      if (credits.length || extraEra || extraLabel) {
        const linksRow = document.createElement("div");
        linksRow.className = "album-credit-links";
        credits.slice(0, 8).forEach(cr => {
          const pill = document.createElement("button");
          pill.type = "button";
          pill.className = "ed-link-pill";
          pill.innerHTML = `<span>${escapeHtml(cr.name)}</span>` + (cr.role ? `<span class="pill-sub">${escapeHtml(cr.role)}</span>` : "");
          pill.onclick = () => exitDetailToClassical({ tab: "works", performerKey: cr.key });
          linksRow.appendChild(pill);
        });
        if (extraLabel) {
          const lbPill = document.createElement("button");
          lbPill.type = "button";
          lbPill.className = "ed-link-pill";
          lbPill.innerHTML = `<span>${escapeHtml(extraLabel)}</span><span class="pill-sub">厂牌</span>`;
          lbPill.onclick = () => exitDetailToClassical({ tab: "albums", label: extraLabel, focusOpen: true });
          linksRow.appendChild(lbPill);
        }
        if (extraEra) {
          const eraPill = document.createElement("button");
          eraPill.type = "button";
          eraPill.className = "ed-link-pill";
          eraPill.innerHTML = `<span>${escapeHtml(extraEra)}</span><span class="pill-sub">时期</span>`;
          eraPill.onclick = () => exitDetailToClassical({ tab: "albums", era: extraEra });
          linksRow.appendChild(eraPill);
        }
        subWrap.appendChild(linksRow);
      }
    };

    renderClassicalSubtitle(album.composer || "", album.composerKey || "", album.performerLine || "", album);
    $("albumHeroMeta").textContent = "正在加载曲目…";

    try {
      let detail = album;
      if (!Array.isArray(album.tracks) || !album.tracks.length) {
        detail = await call("library", {
          action: "classical",
          albumKey: album.classicalKey || album.key || album.title
        });
        if (rev !== libraryRevision) return;
      }
      const tracks = albumTrackOrder(detail.tracks || []);
      currentDetailTracks = tracks;

      const finalTitle = detail.title && detail.title !== "未找到专辑" ? detail.title : (album.title || "未知专辑");
      $("albumHeroTitle").textContent = finalTitle;
      const finalComp = detail.composer || album.composer || "";
      const finalCompKey = detail.composerKey || album.composerKey || "";
      const finalPerf = detail.performerLine || album.performerLine || "";
      renderClassicalSubtitle(finalComp, finalCompKey, finalPerf, detail);

      const bestCover = detail.cover || album.cover || getArtworkUrl(tracks[0], 640);
      if (bestCover) applyArtwork(heroArt, heroImg, bestCover, finalTitle);

      let totalDuration = detail.duration || 0;
      if (!totalDuration) {
        for (const t of tracks) if (t.duration) totalDuration += t.duration;
      }
      const durStr = formatTotalDuration(totalDuration);
      const year = detail.year || album.year || "";
      const workCount = detail.workCount || album.workCount || 0;
      const badge = detail.audioBadge || album.audioBadge || "";
      const metaParts = [];
      if (year) metaParts.push(`${year}年`);
      if (workCount > 1) metaParts.push(`${workCount} 部作品`);
      metaParts.push(`${tracks.length} 首曲目`);
      if (durStr) metaParts.push(durStr);
      if (badge) metaParts.push(badge);
      $("albumHeroMeta").textContent = metaParts.join(" · ");

      renderClassicalAlbumTracks(tracks, $("detailTrackList"), finalTitle);
      if (typeof renderAlbumDetailCurator === "function") {
        const curatorAlbum = {
          ...album,
          title: finalTitle,
          artist: [finalComp, finalPerf].filter(Boolean).join(" · ") || "古典音乐"
        };
        renderAlbumDetailCurator(curatorAlbum, tracks, "album", () => rev === libraryRevision);
      }
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  async function openArtistDetail(artist, options = {}) {
    const rev = ++libraryRevision;
    const fromSearch = Boolean(options.fromSearch || (detailStack.length > 0 && detailStack[0].fromSearch));
    const entry = { type: "artist", data: artist, fromSearch: Boolean(options.fromSearch) };
    detailStack.push(entry);
    currentDetail = entry;

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;

    const source = artist.source || (artist.kind && artist.kind !== "local" ? artist.kind : (artist.isLocal === false ? "tidal" : "local"));
    const isLocal = source === "local";
    const sourceLabel = artist.sourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : "TIDAL");

    $("detailTracksTitle").hidden = false;
    $("detailTracksTitle").textContent = isLocal ? "全部歌曲" : "热门歌曲";
    $("detailTrackList").replaceChildren();
    $("artistAlbumsGrid").replaceChildren();

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.add("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(artist, 640), artist.title || artist.name);

    $("albumHeroTag").textContent = isLocal ? "艺人 · 本地音乐" : `艺人 · ${sourceLabel}`;
    $("albumHeroTitle").textContent = artist.title || artist.name || "未知艺人";
    $("albumHeroSubtitle").replaceChildren();
    $("albumHeroMeta").textContent = "正在加载专辑与歌曲…";
    $("btnDetailDownload").hidden = true;
    window.scrollTo({ top: 0 });

    try {
      let albums = [];
      let tracks = [];
      if (isLocal) {
        const artistName = artist.title || artist.name || "";
        const [albumRes, trackRes] = await Promise.all([
          call("library", { action: "local", category: 1, artist: artistName, limit: 100 }),
          call("library", { action: "local", artist: artistName, limit: 500 })
        ]);
        if (rev !== libraryRevision) return;
        albums = (albumRes.groups || []).map(g => ({
          ...g,
          artist: artistName,
          isLocal: true,
          source: "local"
        }));
        tracks = trackRes.tracks || [];
      } else {
        const id = String(artist.id || artist.uuid);
        const [albumRes, trackRes] = await Promise.all([
          call("library", { action: `${source}-artist-albums`, collection: id }).catch(() => ({ collections: [] })),
          call("library", { action: `${source}-collection`, kind: "ARTIST", collection: id })
        ]);
        if (rev !== libraryRevision) return;
        albums = (albumRes.collections || []).map(c => ({ ...c, kind: source, source, sourceName: sourceLabel, isLocal: false }));
        tracks = trackRes.tracks || [];
      }
      currentDetailTracks = tracks;
      entry.albums = albums;
      entry.source = source;

      $("albumHeroMeta").textContent = `${albums.length} 张专辑 · ${tracks.length} 首歌曲`;
      if (!isLocal && albums.length > 0) {
        $("btnDetailDownload").hidden = false;
        $("btnDetailDownload").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> 下载该艺人的专辑到手机`;
      }

      if (albums.length > 0) {
        $("artistAlbumsSection").hidden = false;
        renderAlbumGridCards(albums, $("artistAlbumsGrid"), album => openAlbumDetail(album));
      }

      $("detailTracksTitle").hidden = !tracks.length;
      renderTrackRows(tracks, $("detailTrackList"), false);
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  function goBackDetail() {
    if (detailStack.length > 1) {
      detailStack.pop();
      const prev = detailStack.pop();
      if (prev.type === "album") openAlbumDetail(prev.data);
      else if (prev.type === "classical-album") openClassicalAlbumDetail(prev.data);
      else if (prev.type === "artist") openArtistDetail(prev.data, { fromSearch: prev.fromSearch });
    } else {
      const root = detailStack[0];
      const returnToSearch = Boolean(root && root.fromSearch);
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      document.querySelector(".library-header").hidden = false;
      document.querySelector(".library-subnav-bar").hidden = !(libraryTab === "local" || libraryTab === "tidal-collections" || libraryTab === "qobuz");
      $("libraryDetailView").hidden = true;
      if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
      $("btnLibBack").hidden = true;
      if (returnToSearch) {
        showView("search", false);
        restoreScrollForView("search");
      } else {
        loadLibrary();
      }
    }
  }

  async function openCollectionTracks(collection, kind) {
    $("libraryTitle").textContent = collection.title || collection.name;
    $("libraryTrackList").hidden = false;
    $("libraryCardsView").hidden = true;
    $("btnLibBack").hidden = false;
    $("btnDownloadAlbum").hidden = !(kind === "ALBUM" || (kind === "PLAYLIST" && (libraryTab === "netease" || webPlayerMode)));
    currentCollectionKind = kind;

    const action = libraryTab === "netease" ? "netease-collection" : libraryTab === "qobuz" ? "qobuz-collection" : "tidal-collection";
    const res = await call("library", { action, kind, collection: collection.id || collection.uuid });
    const tracks = res.tracks || [];
    if (kind === "ALBUM") renderAlbumTracks(albumTrackOrder(tracks), $("libraryTrackList"));
    else renderTrackRows(tracks, $("libraryTrackList"), false);
  }

  let currentCollectionKind = "";
  $("btnDownloadAlbum").addEventListener("click", () => {
    if (!currentCollection) return;
    const id = String(currentCollection.id || currentCollection.uuid);
    const name = currentCollection.title || currentCollection.name || "";
    const extra = libraryTab === "netease" ? { source: "netease", title: name }
      : libraryTab === "qobuz" ? { source: "qobuz" } : {};
    if (currentCollectionKind === "PLAYLIST") previewAndDownload(`歌单「${name}」`, { playlist: id, ...extra });
    else previewAndDownload(`专辑「${name}」`, { album: id, ...extra });
  });

  $("btnDetailPlayAll").addEventListener("click", () => playTracks(currentDetailTracks, false));
  $("btnDetailShuffle").addEventListener("click", () => playTracks(currentDetailTracks, true));
  $("btnDetailBack").addEventListener("click", goBackDetail);
  $("btnLibBack").addEventListener("click", () => {
    if (detailStack.length > 0) goBackDetail();
    else if (currentCollection) {
      currentCollection = null;
      loadLibrary();
    }
  });

  $("btnDetailDownload").addEventListener("click", () => {
    if (!currentDetail || !currentDetail.data) return;
    const item = currentDetail.data;
    const name = item.title || item.name || "";
    const src = currentDetail.source || item.source || (item.kind && item.kind !== "local" ? item.kind : "tidal");
    const extra = src === "netease" ? { source: "netease", title: name }
      : src === "qobuz" ? { source: "qobuz" } : {};
    if (currentDetail.type === "artist") {
      const ids = (currentDetail.albums || []).map(a => String(a.id || a.uuid)).filter(Boolean);
      if (!ids.length) {
        toast("还没有读到该艺人的专辑，请稍后再试");
        return;
      }
      const chosen = ids.slice(0, 20);
      const more = ids.length > chosen.length ? `（共 ${ids.length} 张，每次最多下载前 20 张）` : "";
      previewAndDownload(`「${name}」的 ${chosen.length} 张专辑${more}`,
        { albums: chosen, ...(src === "netease" || src === "qobuz" ? { source: src } : {}) });
      return;
    }
    previewAndDownload(`专辑「${name}」`, { album: String(item.id || item.uuid), ...extra });
  });

  $("btnScanLibrary").addEventListener("click", async () => {
    const btn = $("btnScanLibrary");
    btn.disabled = true;
    toast("正在重新扫描音乐库…");
    try {
      let res = await call("library-scan", {});
      // 手机在后台扫描（大曲库可能要几分钟），这里每 2 秒问一次进度。
      const deadline = Date.now() + 15 * 60 * 1000;
      while (res.running && Date.now() < deadline) {
        await new Promise(r => setTimeout(r, 2000));
        res = await call("library-scan", { status: true });
      }
      if (res.running) throw new Error("扫描仍在进行，请稍后刷新曲库");
      if (res.error) throw new Error(res.error);
      toast(`扫描完成，共 ${res.scanned || 0} 首歌曲`, "i-music");
      loadLibrary();
    } catch (err) {
      toast(`扫描失败：${err.message}`, "i-trash");
    } finally {
      btn.disabled = false;
    }
  });

  $("playlistSelect").addEventListener("change", e => {
    currentPlaylist = e.target.value;
    syncRouteToHash();
    loadLibrary();
  });
  $("localSort").addEventListener("change", () => loadLibrary());
  $("tidalCollectionKind").addEventListener("change", () => loadLibrary());

  document.querySelectorAll("#facetComboRow .facet-combo").forEach(box => {
    const field = box.dataset.facetField;
    const trigger = box.querySelector(".facet-combo-trigger");
    const searchInput = box.querySelector(".facet-popover-search");
    const listEl = box.querySelector(".facet-popover-list");

    if (trigger) {
      trigger.addEventListener("click", e => {
        const clearBtn = e.target.closest("[data-clear-facet]");
        if (clearBtn) {
          e.stopPropagation();
          localFilters[field] = "";
          closeAllFacetPopovers();
          syncLocalFacetBar();
          loadLibrary();
          return;
        }
        openFacetPopover(field);
      });
    }

    if (searchInput) {
      searchInput.addEventListener("input", () => {
        renderFacetPopoverList(field, searchInput.value);
      });
      searchInput.addEventListener("keydown", e => {
        if (e.key === "Escape") {
          e.preventDefault();
          closeAllFacetPopovers();
          return;
        }
        if (e.key === "Enter") {
          e.preventDefault();
          const firstOpt = listEl?.querySelector(".facet-popover-opt");
          const val = firstOpt ? (firstOpt.dataset.optValue || "") : searchInput.value.trim();
          localFilters[field] = val;
          closeAllFacetPopovers();
          syncLocalFacetBar();
          loadLibrary();
        }
      });
    }

    if (listEl) {
      listEl.addEventListener("click", e => {
        const opt = e.target.closest(".facet-popover-opt");
        if (!opt) return;
        localFilters[field] = opt.dataset.optValue || "";
        closeAllFacetPopovers();
        syncLocalFacetBar();
        loadLibrary();
      });
    }
  });

  document.addEventListener("click", e => {
    if (openFacetField && !e.target.closest("#facetComboRow .facet-combo")) {
      closeAllFacetPopovers();
    }
  });

  if ($("btnFacetHiRes")) {
    $("btnFacetHiRes").addEventListener("click", () => {
      localFilters.hiRes = !localFilters.hiRes;
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  if ($("btnSaveLocalBookmark")) {
    $("btnSaveLocalBookmark").addEventListener("click", async () => {
      const parts = [
        localFilters.genre,
        localFilters.country,
        localFilters.artist,
        localFilters.decade,
        localFilters.hiRes ? "Hi-Res" : ""
      ].filter(Boolean);
      const suggested = parts.join(" · ") || "我的曲库筛选";
      const name = window.prompt("保存当前标准库 Focus 筛选为书签：", suggested);
      if (!name || !name.trim()) return;
      try {
        const r = await call("library", {
          action: "local-bookmarks",
          op: "save",
          name: name.trim(),
          sub: localSubCat,
          genre: localFilters.genre || "",
          country: localFilters.country || "",
          artist: localFilters.artist || "",
          decade: localFilters.decade || "",
          hiRes: Boolean(localFilters.hiRes)
        });
        localBookmarksCache = r.bookmarks || [];
        renderLocalBookmarkStrip();
        toast(`已保存标准库书签：${name.trim()}`, "i-star");
      } catch (err) {
        toast(err.message || "保存书签失败", "i-trash");
      }
    });
  }

  if ($("btnResetLibFilters")) {
    $("btnResetLibFilters").addEventListener("click", () => {
      localFilters = { genre: "", country: "", artist: "", decade: "", hiRes: false };
      closeAllFacetPopovers();
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  if ($("libGenreChips")) {
    $("libGenreChips").addEventListener("click", e => {
      const chip = e.target.closest(".facet-chip");
      if (!chip) return;
      const val = chip.dataset.genreValue || "";
      localFilters.genre = localFilters.genre === val ? "" : val;
      closeAllFacetPopovers();
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  $("btnNewPlaylist").addEventListener("click", () => {
    openCustomModal("新建本地歌单", "请输入新歌单名称：", "", async name => {
      if (!name) return;
      await call("library", { action: "create", playlist: name });
      toast(`已创建歌单「${name}」`);
      currentPlaylist = name;
      localSubCat = "songs";
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === "songs")));
      loadLibrary();
    });
  });

  $("btnDeletePlaylist").addEventListener("click", () => {
    if (!currentPlaylist) return;
    openCustomModal("删除歌单", `确定要删除歌单「${currentPlaylist}」吗？输入 YES 确认：`, "", async val => {
      if (val === "YES") {
        await call("library", { action: "delete", playlist: currentPlaylist, confirmed: true });
        toast(`已删除歌单「${currentPlaylist}」`);
        currentPlaylist = "";
        loadLibrary();
      }
    });
  });

  $("btnPlayAllLib").addEventListener("click", () => {
    if (!$("libraryDetailView").hidden) {
      $("btnDetailPlayAll").click();
      return;
    }
    const items = Array.from($("libraryTrackList").children);
    if (items.length > 0) items[0].click();
  });

  $("btnShuffleAllLib").addEventListener("click", () => {
    if (!$("libraryDetailView").hidden) {
      $("btnDetailShuffle").click();
      return;
    }
    const rows = Array.from($("libraryTrackList").children);
    if (rows.length > 0) {
      const randomIndex = Math.floor(Math.random() * rows.length);
      rows[randomIndex].click();
    }
  });

  async function loadRadio(trackId, title) {
    libraryTab = "tidal-radio";
    $("libraryTitle").textContent = `歌曲电台 · ${title}`;
    $("libraryTrackList").hidden = false;
    $("libraryCardsView").hidden = true;
    const res = await call("library", { action: "tidal-radio", id: trackId });
    renderTrackRows(res.tracks || [], $("libraryTrackList"), false);
  }

  let classicalWebState = {
    tab: "composers",
    composerKey: "",
    performerKey: "",
    workKey: "",
    albumKey: "",
    alpha: "",
    role: "",
    era: "",
    form: "",
    label: "",
    hiRes: false,
    multiOnly: false,
    focusOpen: false
  };
  let shelfPaint = 0;

  function paintShelf(parent, items, rev, render) {
    const token = ++shelfPaint;
    let index = 0;
    const step = () => {
      if (token !== shelfPaint || rev !== libraryRevision) return;
      const frag = document.createDocumentFragment();
      const end = Math.min(index + 48, items.length);
      for (; index < end; index++) frag.appendChild(render(items[index], index));
      parent.appendChild(frag);
      if (index < items.length) requestAnimationFrame(step);
    };
    step();
  }

  function shelfCover(url, title, round) {
    const artBox = document.createElement("div");
    artBox.className = round ? "card-artwork artist shelf-cover" : "card-artwork shelf-cover";
    const img = document.createElement("img");
    img.alt = "";
    artBox.appendChild(img);
    applyArtwork(artBox, img, url || "", title);
    return artBox;
  }

  function clock(seconds) {
    if (!seconds) return "";
    return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
  }

  function splitBilingualName(raw) {
    const text = String(raw || "").trim();
    if (!text) return { primary: "未知", secondary: "" };
    const cjkLatin = /^([\u4e00-\u9fff·•、，\s]+?)\s*[·•]\s*([A-Za-z\u00C0-\u024F0-9.\-'\s,&]+)$/.exec(text);
    if (cjkLatin) {
      return {
        primary: cjkLatin[1].trim().replace(/\s*[·•]\s*/g, "·"),
        secondary: cjkLatin[2].trim()
      };
    }
    const paren = /^(.+?)\s*[（(]([^）)]+)[）)]$/.exec(text);
    if (paren) {
      return { primary: paren[1].trim(), secondary: paren[2].trim() };
    }
    if (text.includes(" · ")) {
      const idx = text.lastIndexOf(" · ");
      return { primary: text.slice(0, idx).trim(), secondary: text.slice(idx + 3).trim() };
    }
    return { primary: text, secondary: "" };
  }

  function composerSurnameInitial(raw) {
    const { primary, secondary } = splitBilingualName(raw);
    const latinSource = secondary || primary;
    const words = latinSource
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .match(/[A-Za-z]{2,}/g);
    if (words && words.length > 0) {
      return words[words.length - 1][0].toUpperCase();
    }
    if (/[\u4e00-\u9fff]/.test(primary)) return "华";
    const ch = latinSource.trim()[0]?.toUpperCase() || "#";
    return /[A-Z]/.test(ch) ? ch : "#";
  }

  const ENSEMBLE_NOISE = /\b(symphony|orchestra|philharmonic|chorale|choir|quartet|ensemble|trio|academy|sinfonietta|consort|camerata)\b/i;

  function isCanonicalMaster(comp) {
    const text = String(comp?.name || "");
    if (!text || ENSEMBLE_NOISE.test(text) || /^traditional$/i.test(text)) return false;
    return text.includes("·") || /[\u4e00-\u9fff]/.test(text);
  }

  function deriveClassicalAlbumsFromWorks(works) {
    const map = new Map();
    for (const w of works || []) {
      const tracks = w.primaryTracks || [];
      for (const t of tracks) {
        const albumTitle = (t.album || "").trim();
        if (!albumTitle) continue;
        let entry = map.get(albumTitle);
        if (!entry) {
          entry = {
            key: albumTitle,
            title: albumTitle,
            composer: (w.composer || "").split(" · ")[0],
            performerLine: w.performerLine || t.artist || "",
            year: t.year || "",
            audioBadge: t.audioBadge || "",
            cover: t.cover || w.cover || "",
            workKeys: new Set(),
            tracks: []
          };
          map.set(albumTitle, entry);
        }
        entry.workKeys.add(w.key);
        if (!entry.tracks.some(x => x.id === t.id)) entry.tracks.push(t);
      }
    }
    return [...map.values()].map(a => ({
      ...a,
      workCount: a.workKeys.size,
      trackCount: a.tracks.length
    }));
  }

  async function renderClassicalWebZone(rev) {
    const container = $("libraryCardsView");
    // Wipe any stale standard-library album cards BEFORE switching container to .shelf-host (display:block)
    if (container.querySelector(":scope > .card-item")) {
      container.replaceChildren();
    }
    applyAlbumView(container, false);
    container.classList.add("shelf-host");
    if (!container.childElementCount) {
      const loadingEl = document.createElement("div");
      loadingEl.style.cssText = "padding:48px 16px;text-align:center;color:var(--muted);font-size:13px;";
      loadingEl.textContent = "正在载入古典音乐馆…";
      container.appendChild(loadingEl);
    }
    const query = $("librarySearchInput").value.trim();

    const navToClassical = patch => {
      classicalWebState = {
        ...classicalWebState,
        composerKey: "",
        performerKey: "",
        workKey: "",
        alpha: "",
        role: "",
        era: "",
        form: "",
        label: "",
        hiRes: false,
        multiOnly: false,
        focusOpen: false,
        ...patch
      };
      syncRouteToHash(true);
      loadLibrary();
    };

    // 1. Work Multi-Recording Comparison View (Roon Compositions / Versions Style)
    if (classicalWebState.workKey) {
      const work = await call("library", { action: "classical", workKey: classicalWebState.workKey, query });
      if (rev !== libraryRevision) return;
      container.replaceChildren();
      const perfs = work.performances || [];
      $("libraryTitle").textContent = work.title || "古典作品";
      $("libraryCountText").textContent = `${work.composer || ""} · ${perfs.length} 个录音版本`;

      const backBar = document.createElement("div");
      backBar.className = "shelf-nav";
      const backBtn = document.createElement("button");
      backBtn.className = "subtle";
      backBtn.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-back"/></svg> 返回作品目录`;
      backBtn.onclick = () => { classicalWebState.workKey = ""; loadLibrary(); };
      backBar.appendChild(backBtn);
      container.appendChild(backBar);

      // Editorial Work Summary Header (Clickable Composer + Era/Form + Duration Spread)
      const workHead = document.createElement("div");
      workHead.className = "work-editorial-header";
      const wEyebrow = document.createElement("div");
      wEyebrow.className = "ed-eyebrow";
      if (work.composer) {
        const compPill = document.createElement("button");
        compPill.type = "button";
        compPill.className = "ed-link-pill active";
        compPill.textContent = work.composer;
        if (work.composerKey) {
          compPill.onclick = () => navToClassical({ tab: "works", composerKey: work.composerKey });
        }
        wEyebrow.appendChild(compPill);
      }
      if (work.era) {
        const eraPill = document.createElement("button");
        eraPill.type = "button";
        eraPill.className = "ed-link-pill";
        eraPill.textContent = work.era;
        eraPill.onclick = () => navToClassical({ tab: "works", era: work.era });
        wEyebrow.appendChild(eraPill);
      }
      if (work.form) {
        const formPill = document.createElement("button");
        formPill.type = "button";
        formPill.className = "ed-link-pill";
        formPill.textContent = work.form;
        formPill.onclick = () => navToClassical({ tab: "works", form: work.form, focusOpen: true });
        wEyebrow.appendChild(formPill);
      }
      const wTitle = document.createElement("h2");
      wTitle.className = "ed-title";
      wTitle.textContent = work.title || "古典作品";
      const wStats = document.createElement("div");
      wStats.className = "ed-stats";
      const durs = perfs.map(p => Number(p.duration || 0)).filter(d => d > 0);
      const statLine = [`共 ${perfs.length} 个馆藏录音`];
      if (durs.length >= 2) {
        const minD = Math.min(...durs);
        const maxD = Math.max(...durs);
        statLine.push(minD === maxD ? `时长 ${clock(minD)}` : `演奏时长区间 ${clock(minD)} – ${clock(maxD)}`);
      } else if (durs.length === 1) {
        statLine.push(`总时长 ${clock(durs[0])}`);
      }
      wStats.textContent = statLine.join(" · ");
      workHead.append(wEyebrow, wTitle, wStats);
      container.appendChild(workHead);

      // Route H: AI Multi-Version Comparison Review (when >= 2 recordings in collection)
      if (perfs.length >= 2) {
        const aiCard = document.createElement("section");
        aiCard.className = "ai-compare-card";
        const aiHead = document.createElement("div");
        aiHead.className = "ai-compare-head";
        const aiTitle = document.createElement("div");
        aiTitle.className = "ai-compare-title";
        aiTitle.textContent = `✨ AI 馆藏版本横向对比点评（${perfs.length} 版）`;
        const aiBtns = document.createElement("div");
        aiBtns.style.cssText = "display:flex; gap:8px; align-items:center;";
        const aiRunBtn = document.createElement("button");
        aiRunBtn.type = "button";
        aiRunBtn.className = "subtle";
        aiRunBtn.textContent = "生成版本对比";
        const aiRegenBtn = document.createElement("button");
        aiRegenBtn.type = "button";
        aiRegenBtn.className = "ghost";
        aiRegenBtn.style.fontSize = "12px";
        aiRegenBtn.textContent = "重新生成";
        aiRegenBtn.hidden = true;
        aiBtns.append(aiRunBtn, aiRegenBtn);
        aiHead.append(aiTitle, aiBtns);
        const aiBody = document.createElement("div");
        aiBody.className = "ai-compare-body";
        aiBody.hidden = true;
        aiCard.append(aiHead, aiBody);

        const formatAiCompare = txt => {
          const safe = escapeHtml(String(txt || "").trim());
          return safe
            .replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>")
            .replace(/^###\s*(.+)$/gm, "<strong>$1</strong>");
        };

        const runAiCompare = async (force = false) => {
          aiRunBtn.disabled = true;
          aiRegenBtn.disabled = true;
          aiBody.hidden = false;
          aiBody.textContent = "正在分析馆藏各录音版本的指挥、乐团、厂牌与演奏时长差异…";
          try {
            let r = await call("library", { action: "classical-compare-ai", workKey: work.key, force });
            if (rev !== libraryRevision) return;
            if (r.job) {
              for (let tries = 0; tries < 75; tries++) {
                await new Promise(ok => setTimeout(ok, 900));
                if (rev !== libraryRevision) return;
                r = await call("library", { action: "classical-compare-ai", job: r.job });
                if (r.done || r.content || r.error) break;
              }
            }
            if (r.error) throw new Error(r.error);
            const text = r.content || r.reply || "";
            if (!text) throw new Error("AI 返回内容为空");
            aiBody.innerHTML = formatAiCompare(text);
            aiRunBtn.hidden = true;
            aiRegenBtn.hidden = false;
          } catch (err) {
            aiBody.textContent = `生成失败：${err.message}`;
          } finally {
            aiRunBtn.disabled = false;
            aiRegenBtn.disabled = false;
          }
        };
        aiRunBtn.onclick = () => runAiCompare(false);
        aiRegenBtn.onclick = () => runAiCompare(true);
        container.appendChild(aiCard);
      }

      perfs.forEach((perf, idx) => {
        const card = document.createElement("section");
        card.className = "shelf-score" + (perf.preferred ? " is-preferred" : "");
        const header = document.createElement("header");
        header.appendChild(shelfCover(perf.cover, perf.performerLine || perf.album || work.title, false));
        const meta = document.createElement("div");
        meta.style.minWidth = "0";
        const titleEl = document.createElement("div");
        titleEl.className = "shelf-title";
        if (perf.preferred) {
          const prefTag = document.createElement("span");
          prefTag.className = "ver-badge-pref";
          prefTag.textContent = "★ 首选版本";
          titleEl.appendChild(prefTag);
        }
        const version = perfs.length > 1 ? `录音 ${idx + 1} · ` : "";
        titleEl.appendChild(document.createTextNode(version + (perf.performerLine || perf.album || "未知演绎")));
        meta.appendChild(titleEl);

        // Structured Comparison Spec Row (Duration + Year + Clickable Label + Audio Spec)
        const specRow = document.createElement("div");
        specRow.className = "ver-spec-row";
        if (perf.duration > 0) {
          const durChip = document.createElement("span");
          durChip.className = "ver-dur-chip";
          durChip.textContent = clock(perf.duration);
          specRow.appendChild(durChip);
        }
        if (perf.year) {
          const yr = document.createElement("span");
          yr.textContent = `${perf.year}年`;
          specRow.appendChild(yr);
        }
        if (perf.label) {
          const lbBtn = document.createElement("button");
          lbBtn.type = "button";
          lbBtn.className = "ed-link-pill";
          lbBtn.textContent = perf.label;
          lbBtn.onclick = () => navToClassical({ tab: "albums", label: perf.label, focusOpen: true });
          specRow.appendChild(lbBtn);
        }
        if (perf.audioBadge) {
          const ab = document.createElement("span");
          ab.className = "comp-era-pill";
          ab.style.marginTop = "0";
          ab.textContent = perf.audioBadge;
          specRow.appendChild(ab);
        }
        if (perf.album && perf.album !== "未知专辑") {
          const al = document.createElement("span");
          al.textContent = perf.album;
          specRow.appendChild(al);
        }
        meta.appendChild(specRow);

        // Hyperlinked Credits Row (Conductors / Soloists / Ensembles)
        if (Array.isArray(perf.credits) && perf.credits.length > 0) {
          const credRow = document.createElement("div");
          credRow.className = "ver-credits-row";
          perf.credits.slice(0, 6).forEach(cr => {
            const pill = document.createElement("button");
            pill.type = "button";
            pill.className = "ed-link-pill";
            pill.innerHTML = `<span>${escapeHtml(cr.name)}</span>` + (cr.role ? `<span class="pill-sub">${escapeHtml(cr.role)}</span>` : "");
            pill.onclick = () => navToClassical({ tab: "works", performerKey: cr.key });
            credRow.appendChild(pill);
          });
          meta.appendChild(credRow);
        }

        const actionsWrap = document.createElement("div");
        actionsWrap.style.cssText = "display:flex; gap:8px; align-items:center; flex-wrap:wrap;";
        if (perfs.length > 1 && perf.albumKey) {
          const prefBtn = document.createElement("button");
          prefBtn.type = "button";
          prefBtn.className = "subtle ver-pref-btn" + (perf.preferred ? " active" : "");
          prefBtn.textContent = perf.preferred ? "★ 已设首选" : "☆ 设为首选";
          prefBtn.onclick = async () => {
            try {
              await call("library", {
                action: "classical-prefer",
                workKey: work.key,
                albumKey: perf.preferred ? "" : perf.albumKey
              });
              toast(perf.preferred ? "已取消首选版本" : "已设为该作品首选版本", "i-star");
              loadLibrary();
            } catch (e) {
              toast(e.message || "设置失败", "i-trash");
            }
          };
          actionsWrap.appendChild(prefBtn);
        }
        if (perf.album && perf.album !== "未知专辑") {
          const albBtn = document.createElement("button");
          albBtn.type = "button";
          albBtn.className = "subtle";
          albBtn.textContent = "查看专辑";
          albBtn.onclick = () => openClassicalAlbumDetail({
            classicalKey: perf.albumKey || perf.album,
            title: perf.album,
            composer: (work.composer || "").split(" · ")[0],
            composerKey: work.composerKey || "",
            performerLine: perf.performerLine || "",
            cover: perf.cover || ""
          });
          actionsWrap.appendChild(albBtn);
        }
        const playBtn = document.createElement("button");
        playBtn.className = "primary";
        playBtn.innerHTML = `<svg class="icon"><use href="#i-play"/></svg> 整曲连播`;
        playBtn.onclick = () => playTracks(perf.tracks || [], false, 0);
        actionsWrap.appendChild(playBtn);
        header.append(meta, actionsWrap);
        card.appendChild(header);
        (perf.tracks || []).forEach((t, mIdx) => {
          const row = document.createElement("button");
          row.type = "button";
          row.className = "shelf-move";
          const left = document.createElement("span");
          left.textContent = `${String(mIdx + 1).padStart(2, "0")}  ${t.movementLabel || t.title}`;
          const right = document.createElement("small");
          right.textContent = clock(t.duration);
          row.append(left, right);
          row.onclick = () => playTracks(perf.tracks || [], false, mIdx);
          card.appendChild(row);
        });
        container.appendChild(card);
      });

      // Route D: Cross-Source Streaming Versions (Qobuz / TIDAL)
      const svPlats = ["qobuz", "tidal"].filter(p => typeof isSearchPlatformAllowed !== "function" || isSearchPlatformAllowed(p));
      if (svPlats.length > 0) {
        const svBox = document.createElement("section");
        svBox.className = "streaming-versions-section";
        const svHead = document.createElement("div");
        svHead.className = "sv-head";
        const svLeft = document.createElement("div");
        svLeft.innerHTML = `<div class="sv-title">流媒体更多录音版本（Qobuz / TIDAL）</div><div class="sv-sub">与本地馆藏互补，点击唱片可直接试听或一键加入下载入库</div>`;
        const svCtrls = document.createElement("div");
        svCtrls.className = "sv-controls";
        const svInput = document.createElement("input");
        svInput.type = "search";
        svInput.className = "sv-query-input";
        svInput.value = work.streamingQuery || work.title || "";
        svInput.placeholder = "输入作曲家与作品编号…";
        const svBtn = document.createElement("button");
        svBtn.type = "button";
        svBtn.className = "primary";
        svBtn.textContent = "检索名版";
        svCtrls.append(svInput, svBtn);
        svHead.append(svLeft, svCtrls);
        const svStatus = document.createElement("div");
        svStatus.className = "sv-sub";
        svStatus.style.marginTop = "10px";
        const svGrid = document.createElement("div");
        svGrid.className = "sv-grid";
        svGrid.hidden = true;
        svBox.append(svHead, svStatus, svGrid);

        const runSvSearch = async () => {
          const qText = svInput.value.trim();
          if (!qText) return;
          svBtn.disabled = true;
          svBtn.textContent = "检索中…";
          svStatus.textContent = `正在并行检索 ${svPlats.map(p => p.toUpperCase()).join(" / ")}：“${qText}”…`;
          svGrid.replaceChildren();
          svGrid.hidden = true;
          try {
            const results = await Promise.allSettled(
              svPlats.map(p => call("library", { action: `${p}-collections`, kind: "ALBUM", query: qText }).then(r => ({ plat: p, items: r.collections || [] })))
            );
            const merged = [];
            results.forEach(r => {
              if (r.status === "fulfilled") {
                r.value.items.slice(0, 8).forEach(it => merged.push({ ...it, _plat: r.value.plat, source: r.value.plat, kind: r.value.plat, isLocal: false }));
              }
            });
            if (!merged.length) {
              svStatus.textContent = "未检索到匹配的流媒体专辑，可尝试微调关键词（如改用英文作曲家姓氏 + 作品号）。";
            } else {
              svStatus.textContent = `找到 ${merged.length} 张流媒体录音唱片：`;
              svGrid.hidden = false;
              merged.forEach(item => {
                const card = document.createElement("button");
                card.type = "button";
                card.className = "sv-card";
                card.appendChild(shelfCover(getArtworkUrl(item, 320), item.title, false));
                const info = document.createElement("div");
                info.style.minWidth = "0";
                info.innerHTML = `
                  <div class="sv-card-title">${escapeHtml(item.title || "")}</div>
                  <div class="sv-card-meta">${escapeHtml(item.artist || item.subtitle || "")}</div>
                  <span class="sv-plat-tag">${item._plat === "qobuz" ? "Qobuz" : "TIDAL"}</span>
                `;
                card.appendChild(info);
                card.onclick = () => openAlbumDetail(item);
                svGrid.appendChild(card);
              });
            }
          } catch (err) {
            svStatus.textContent = `检索失败：${err.message}`;
          } finally {
            svBtn.disabled = false;
            svBtn.textContent = "检索名版";
          }
        };
        svBtn.onclick = runSvSearch;
        svInput.addEventListener("keydown", e => { if (e.key === "Enter") { e.preventDefault(); runSvSearch(); } });
        container.appendChild(svBox);
      }
      return;
    }

    // 2. Main 4-Tab Classical Hall (作曲家 / 专辑 / 作品目录 / 指挥与乐团)
    const currentTab = classicalWebState.tab || "composers";
    const allowFocus = !classicalWebState.composerKey && !classicalWebState.performerKey && currentTab !== "performers";
    const activeEra = allowFocus ? (classicalWebState.era || "") : "";
    const activeForm = (allowFocus || Boolean(classicalWebState.composerKey)) ? (classicalWebState.form || "") : "";
    const activeLabel = allowFocus ? (classicalWebState.label || "") : "";
    const activeHiRes = allowFocus ? Boolean(classicalWebState.hiRes) : false;
    const activeMultiOnly = ((allowFocus && currentTab === "works") || Boolean(classicalWebState.composerKey))
      ? Boolean(classicalWebState.multiOnly)
      : false;
    const res = await call("library", {
      action: "classical",
      tab: currentTab,
      composerKey: classicalWebState.composerKey,
      performerKey: classicalWebState.performerKey,
      era: activeEra,
      form: activeForm,
      label: activeLabel,
      hiRes: activeHiRes,
      multiOnly: activeMultiOnly,
      query
    });
    if (rev !== libraryRevision) return;
    container.replaceChildren();
    const stats = res.stats || {};
    const statParts = [
      `${stats.works || 0} 部作品`,
      stats.albums ? `${stats.albums} 张专辑` : "",
      `${stats.composers || 0} 位作曲家`,
      `${stats.tracks || 0} 个乐章`
    ].filter(Boolean);
    $("libraryCountText").textContent = statParts.join(" · ");

    const activeTab = res.filterTitle && currentTab !== "albums" ? "works" : currentTab;

    const hasFocusFilters = () => Boolean(
      classicalWebState.era || classicalWebState.form || classicalWebState.label || classicalWebState.hiRes || (activeTab === "works" && classicalWebState.multiOnly)
    );

    const renderClassicalEraBar = bucketKey => {
      if (res.filterTitle) return;
      const order = Array.isArray(res.eraOrder) && res.eraOrder.length
        ? res.eraOrder
        : ["巴洛克", "古典主义", "浪漫主义", "印象与现代"];
      const counts = (res.eraCounts && res.eraCounts[bucketKey]) || {};
      const total = (res.eraTotals && typeof res.eraTotals[bucketKey] === "number")
        ? res.eraTotals[bucketKey]
        : 0;
      const eraChips = [];
      for (const e of order) {
        const n = Number(counts[e] || 0);
        if (n > 0 || classicalWebState.era === e) eraChips.push([e, e, n]);
      }

      const formOrder = Array.isArray(res.formOrder) ? res.formOrder : [];
      const formCounts = (res.formCounts && res.formCounts[bucketKey]) || {};
      const formChips = [];
      for (const f of formOrder) {
        const n = Number(formCounts[f] || 0);
        if (n > 0 || classicalWebState.form === f) formChips.push([f, f, n]);
      }

      const labelList = Array.isArray(res.labelCounts && res.labelCounts[bucketKey])
        ? res.labelCounts[bucketKey]
        : [];
      const hiResCount = Number(res.focusCounts?.hiRes?.[bucketKey] || 0);
      const multiCount = Number(res.focusCounts?.multiOnly?.works || 0);

      const extraCount = (classicalWebState.form ? 1 : 0)
        + (classicalWebState.label ? 1 : 0)
        + (classicalWebState.hiRes ? 1 : 0)
        + (bucketKey === "works" && classicalWebState.multiOnly ? 1 : 0);

      if (!eraChips.length && !formChips.length && !labelList.length && !hiResCount && !multiCount) return;

      const wrap = document.createElement("div");
      wrap.className = "classical-focus-wrap";

      // Route E: Roon Focus Bookmarks Strip
      const savedBookmarks = Array.isArray(res.bookmarks) ? res.bookmarks : [];
      if (savedBookmarks.length > 0) {
        const bmStrip = document.createElement("div");
        bmStrip.className = "bookmark-strip";
        const bmLbl = document.createElement("span");
        bmLbl.className = "bookmark-strip-label";
        bmLbl.textContent = "书签";
        bmStrip.appendChild(bmLbl);
        savedBookmarks.forEach(bm => {
          const pill = document.createElement("div");
          pill.className = "bookmark-pill";
          const nameSpan = document.createElement("span");
          nameSpan.textContent = `★ ${bm.name}`;
          nameSpan.onclick = () => navToClassical({
            tab: bm.tab || currentTab,
            era: bm.era || "",
            form: bm.form || "",
            label: bm.label || "",
            hiRes: Boolean(bm.hiRes),
            multiOnly: Boolean(bm.multiOnly),
            focusOpen: Boolean(bm.form || bm.label || bm.hiRes || bm.multiOnly)
          });
          const delSpan = document.createElement("span");
          delSpan.className = "bookmark-pill-del";
          delSpan.textContent = "✕";
          delSpan.title = "删除书签";
          delSpan.onclick = async e => {
            e.stopPropagation();
            try {
              await call("library", { action: "classical-bookmarks", op: "delete", id: bm.id });
              toast(`已删除书签：${bm.name}`);
              loadLibrary();
            } catch (err) {
              toast(err.message, "i-trash");
            }
          };
          pill.append(nameSpan, delSpan);
          bmStrip.appendChild(pill);
        });
        wrap.appendChild(bmStrip);
      }

      const saveCurrentBookmark = async () => {
        const parts = [
          classicalWebState.era,
          classicalWebState.form,
          classicalWebState.label,
          classicalWebState.hiRes ? "Hi-Res" : "",
          classicalWebState.multiOnly ? "多版本" : ""
        ].filter(Boolean);
        const suggested = parts.join(" · ") || "古典精选";
        const name = window.prompt("保存当前 Focus 筛选为书签名称：", suggested);
        if (!name || !name.trim()) return;
        try {
          await call("library", {
            action: "classical-bookmarks",
            op: "save",
            name: name.trim(),
            tab: activeTab,
            era: classicalWebState.era || "",
            form: classicalWebState.form || "",
            label: classicalWebState.label || "",
            hiRes: Boolean(classicalWebState.hiRes),
            multiOnly: Boolean(classicalWebState.multiOnly)
          });
          toast(`已保存 Focus 书签：${name.trim()}`, "i-star");
          loadLibrary();
        } catch (err) {
          toast(err.message || "保存书签失败", "i-trash");
        }
      };

      const bar = document.createElement("div");
      bar.className = "classical-era-bar";
      bar.setAttribute("role", "tablist");
      bar.setAttribute("aria-label", "按历史时期与 Focus 筛选");
      [["", "全部时期", total], ...eraChips].forEach(([val, label, count]) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = (classicalWebState.era || "") === val ? "active" : "";
        const txt = document.createElement("span");
        txt.textContent = label;
        btn.appendChild(txt);
        if (count > 0) {
          const cnt = document.createElement("span");
          cnt.className = "era-count";
          cnt.textContent = String(count);
          btn.appendChild(cnt);
        }
        btn.onclick = () => {
          classicalWebState.era = val;
          classicalWebState.alpha = "";
          syncRouteToHash(true);
          loadLibrary();
        };
        bar.appendChild(btn);
      });

      const hasDrawer = formChips.length > 0 || labelList.length > 0 || hiResCount > 0 || (bucketKey === "works" && multiCount > 0);
      if (hasDrawer) {
        const toggle = document.createElement("button");
        toggle.type = "button";
        toggle.className = "focus-toggle-btn" + (classicalWebState.focusOpen || extraCount > 0 ? " active" : "");
        toggle.innerHTML = `<span>Focus 筛选</span>`
          + (extraCount > 0 ? `<span class="focus-toggle-badge">${extraCount}</span>` : "")
          + `<span style="font-size:10px;opacity:0.75;">${classicalWebState.focusOpen ? "▲" : "▼"}</span>`;
        toggle.onclick = () => {
          classicalWebState.focusOpen = !classicalWebState.focusOpen;
          loadLibrary();
        };
        bar.appendChild(toggle);
      }
      wrap.appendChild(bar);

      // Active Focus removable chips (shown cleanly when drawer is collapsed)
      if (extraCount > 0 && !classicalWebState.focusOpen) {
        const activeStrip = document.createElement("div");
        activeStrip.className = "focus-active-strip";
        const addActiveChip = (text, onRemove) => {
          const c = document.createElement("button");
          c.type = "button";
          c.className = "focus-active-chip";
          c.textContent = `${text} ✕`;
          c.onclick = () => {
            onRemove();
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          };
          activeStrip.appendChild(c);
        };
        if (classicalWebState.form) addActiveChip(`体裁：${classicalWebState.form}`, () => { classicalWebState.form = ""; });
        if (classicalWebState.label) addActiveChip(`厂牌：${classicalWebState.label}`, () => { classicalWebState.label = ""; });
        if (classicalWebState.hiRes) addActiveChip("Hi-Res / DSD", () => { classicalWebState.hiRes = false; });
        if (bucketKey === "works" && classicalWebState.multiOnly) addActiveChip("多版本作品", () => { classicalWebState.multiOnly = false; });
        if (extraCount + (classicalWebState.era ? 1 : 0) > 1) {
          const resetBtn = document.createElement("button");
          resetBtn.type = "button";
          resetBtn.className = "focus-reset-btn";
          resetBtn.textContent = "重置全部";
          resetBtn.onclick = () => {
            classicalWebState.era = "";
            classicalWebState.form = "";
            classicalWebState.label = "";
            classicalWebState.hiRes = false;
            classicalWebState.multiOnly = false;
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          };
          activeStrip.appendChild(resetBtn);
        }
        wrap.appendChild(activeStrip);
      }

      // Expandable Roon Focus Panel
      if (hasDrawer && classicalWebState.focusOpen) {
        const panel = document.createElement("div");
        panel.className = "classical-focus-panel";

        const makeChip = (label, count, active, onClick) => {
          const btn = document.createElement("button");
          btn.type = "button";
          if (active) btn.className = "active";
          const txt = document.createElement("span");
          txt.textContent = label;
          btn.appendChild(txt);
          if (typeof count === "number" && count > 0) {
            const cnt = document.createElement("span");
            cnt.className = "era-count";
            cnt.textContent = String(count);
            btn.appendChild(cnt);
          }
          btn.onclick = onClick;
          return btn;
        };

        if (formChips.length > 0) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "体裁";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          chips.appendChild(makeChip("全部", null, !classicalWebState.form, () => {
            classicalWebState.form = "";
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          }));
          formChips.forEach(([val, label, count]) => {
            chips.appendChild(makeChip(label, count, classicalWebState.form === val, () => {
              classicalWebState.form = classicalWebState.form === val ? "" : val;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          });
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        if (labelList.length > 0 || classicalWebState.label) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "厂牌";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          chips.appendChild(makeChip("全部", null, !classicalWebState.label, () => {
            classicalWebState.label = "";
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          }));
          const shownLabels = [...labelList];
          if (classicalWebState.label && !shownLabels.some(x => x.name === classicalWebState.label)) {
            shownLabels.unshift({ name: classicalWebState.label, count: 0 });
          }
          shownLabels.slice(0, 14).forEach(item => {
            chips.appendChild(makeChip(item.name, item.count, classicalWebState.label === item.name, () => {
              classicalWebState.label = classicalWebState.label === item.name ? "" : item.name;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          });
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        if (hiResCount > 0 || classicalWebState.hiRes || (bucketKey === "works" && (multiCount > 0 || classicalWebState.multiOnly)) || hasFocusFilters()) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "品质";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          if (hiResCount > 0 || classicalWebState.hiRes) {
            chips.appendChild(makeChip("Hi-Res / DSD", hiResCount, Boolean(classicalWebState.hiRes), () => {
              classicalWebState.hiRes = !classicalWebState.hiRes;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          }
          if (bucketKey === "works" && (multiCount > 0 || classicalWebState.multiOnly)) {
            chips.appendChild(makeChip("仅看多版本作品", multiCount, Boolean(classicalWebState.multiOnly), () => {
              classicalWebState.multiOnly = !classicalWebState.multiOnly;
              syncRouteToHash(true);
              loadLibrary();
            }));
          }
          if (hasFocusFilters()) {
            const bmSaveBtn = document.createElement("button");
            bmSaveBtn.type = "button";
            bmSaveBtn.className = "focus-reset-btn";
            bmSaveBtn.style.color = "var(--accent)";
            bmSaveBtn.textContent = "☆ 存为书签";
            bmSaveBtn.onclick = saveCurrentBookmark;
            chips.appendChild(bmSaveBtn);

            const resetBtn = document.createElement("button");
            resetBtn.type = "button";
            resetBtn.className = "focus-reset-btn";
            resetBtn.textContent = "✕ 重置 Focus";
            resetBtn.onclick = () => {
              classicalWebState.era = "";
              classicalWebState.form = "";
              classicalWebState.label = "";
              classicalWebState.hiRes = false;
              classicalWebState.multiOnly = false;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            };
            chips.appendChild(resetBtn);
          }
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        wrap.appendChild(panel);
      }

      container.appendChild(wrap);
    };

    const nav = document.createElement("div");
    nav.className = "shelf-nav";
    [
      ["composers", "作曲家"],
      ["albums", "专辑"],
      ["works", "作品目录"],
      ["performers", "指挥与乐团"]
    ].forEach(([id, label]) => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "classical-tab-btn" + (!res.filterTitle && activeTab === id ? " active" : "");
      b.textContent = label;
      b.onclick = () => {
        classicalWebState = {
          tab: id,
          composerKey: "",
          performerKey: "",
          workKey: "",
          alpha: "",
          role: "",
          era: id === "performers" ? "" : (classicalWebState.era || ""),
          form: id === "performers" ? "" : (classicalWebState.form || ""),
          label: id === "performers" ? "" : (classicalWebState.label || ""),
          hiRes: id === "performers" ? false : Boolean(classicalWebState.hiRes),
          multiOnly: id === "works" ? Boolean(classicalWebState.multiOnly) : false,
          focusOpen: id === "performers" ? false : Boolean(classicalWebState.focusOpen)
        };
        syncRouteToHash(true);
        loadLibrary();
      };
      nav.appendChild(b);
    });

    const rightControls = document.createElement("div");
    rightControls.className = "shelf-nav-right";
    const insightsBtn = document.createElement("button");
    insightsBtn.type = "button";
    insightsBtn.className = "subtle";
    insightsBtn.textContent = "聆听画像";
    insightsBtn.title = "查看古典聆听时长、常听作曲家与时期/体裁分布";
    insightsBtn.onclick = () => openClassicalInsightsModal(navToClassical);
    rightControls.appendChild(insightsBtn);
    const radioBtn = document.createElement("button");
    radioBtn.type = "button";
    radioBtn.className = "subtle";
    radioBtn.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-sparkles"/></svg> 古典电台`;
    radioBtn.title = "基于当前聆听脉络，挑选一部完整的关联古典作品入队播放";
    radioBtn.onclick = async () => {
      try {
        const playOnServer = webPlayerMode || !central;
        const rr = await call("library", { action: "classical-radio", play: playOnServer });
        if (playOnServer && rr?.state) renderPlayback(rr.state);
        else if (Array.isArray(rr?.tracks) && rr.tracks.length) await playTracks(rr.tracks, false, 0);
        toast(`📻 古典电台：${[rr.composer?.split(" · ")[0], rr.workTitle].filter(Boolean).join(" · ")}`, "i-sparkles");
      } catch (err) {
        toast(`古典电台启动失败：${err.message}`, "i-trash");
      }
    };
    rightControls.appendChild(radioBtn);
    if ((res.shuffledTracks || []).length > 0) {
      const shuf = document.createElement("button");
      shuf.type = "button";
      shuf.className = "subtle";
      shuf.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-shuffle"/></svg> 随机一部作品`;
      shuf.onclick = () => playTracks(res.shuffledTracks, false, 0);
      rightControls.appendChild(shuf);
    }
    nav.appendChild(rightControls);
    container.appendChild(nav);

    if (res.composerProfile && res.composerProfile.key) {
      const cp = res.composerProfile;
      const { primary, secondary } = splitBilingualName(cp.name);
      const hero = document.createElement("section");
      hero.className = "classical-editorial-hero";
      hero.appendChild(shelfCover(cp.cover, primary, false));

      const body = document.createElement("div");
      body.className = "ed-body";

      const topRow = document.createElement("div");
      topRow.className = "ed-top-row";
      const headLeft = document.createElement("div");
      const eye = document.createElement("div");
      eye.className = "ed-eyebrow";
      eye.appendChild(document.createTextNode("作曲家档案"));
      if (cp.era) {
        const eraPill = document.createElement("button");
        eraPill.type = "button";
        eraPill.className = "ed-link-pill active";
        eraPill.textContent = cp.years ? `${cp.era} · ${cp.years}` : cp.era;
        eraPill.onclick = () => navToClassical({ tab: "composers", era: cp.era });
        eye.appendChild(eraPill);
      }
      const h2 = document.createElement("h2");
      h2.className = "ed-title";
      h2.textContent = primary;
      headLeft.append(eye, h2);
      if (secondary) {
        const orig = document.createElement("div");
        orig.className = "ed-orig";
        orig.textContent = secondary;
        headLeft.appendChild(orig);
      }

      const backBtn = document.createElement("button");
      backBtn.type = "button";
      backBtn.className = "ghost";
      backBtn.style.cssText = "font-size:12.5px; color:var(--accent);";
      backBtn.textContent = "✕ 返回全部馆藏";
      backBtn.onclick = () => navToClassical({ tab: "composers" });
      topRow.append(headLeft, backBtn);
      body.appendChild(topRow);

      const statLine = document.createElement("div");
      statLine.className = "ed-stats";
      statLine.textContent = [
        `${cp.workCount || 0} 部作品`,
        `${cp.albumCount || 0} 张专辑`,
        `${cp.trackCount || 0} 个乐章`,
        cp.multiVersionCount ? `${cp.multiVersionCount} 部多版本` : "",
        cp.hiResCount ? `${cp.hiResCount} 部 Hi-Res` : ""
      ].filter(Boolean).join(" · ");
      body.appendChild(statLine);

      // Actions: 作品 / 专辑 + 多版本开关
      const actions = document.createElement("div");
      actions.className = "ed-actions";
      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.cssText = "padding:4px 12px; font-size:12.5px;";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(pill);
      });
      if (cp.multiVersionCount > 0) {
        const multiBtn = document.createElement("button");
        multiBtn.type = "button";
        multiBtn.className = "ed-link-pill" + (classicalWebState.multiOnly ? " active" : "");
        multiBtn.textContent = `仅看多版本 (${cp.multiVersionCount})`;
        multiBtn.onclick = () => {
          classicalWebState.multiOnly = !classicalWebState.multiOnly;
          classicalWebState.tab = "works";
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(multiBtn);
      }
      if (cp.streamingQuery) {
        const streamBtn = document.createElement("button");
        streamBtn.type = "button";
        streamBtn.className = "ed-link-pill";
        streamBtn.textContent = "Qobuz / TIDAL 探索 ↗";
        streamBtn.onclick = () => {
          currentSearchSource = "qobuz,tidal";
          currentSearchKind = "ALBUM";
          $("globalSearchInput").value = cp.streamingQuery;
          syncSearchSourceControls();
          document.querySelectorAll("[data-search-kind]").forEach(b => b.setAttribute("aria-current", String(b.dataset.searchKind === "ALBUM")));
          showView("search");
          executeGlobalSearch();
        };
        actions.appendChild(streamBtn);
      }
      body.appendChild(actions);

      // Composer Forms quick filter
      if (Array.isArray(cp.forms) && cp.forms.length > 1) {
        const fRow = document.createElement("div");
        fRow.className = "ed-link-row";
        const fl = document.createElement("span");
        fl.className = "ed-link-label";
        fl.textContent = "作品体裁";
        fRow.appendChild(fl);
        const allF = document.createElement("button");
        allF.type = "button";
        allF.className = "ed-link-pill" + (!classicalWebState.form ? " active" : "");
        allF.textContent = "全部";
        allF.onclick = () => { classicalWebState.form = ""; syncRouteToHash(true); loadLibrary(); };
        fRow.appendChild(allF);
        cp.forms.forEach(f => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill" + (classicalWebState.form === f.name ? " active" : "");
          btn.innerHTML = `<span>${escapeHtml(f.name)}</span><span class="pill-sub">${f.count}</span>`;
          btn.onclick = () => {
            classicalWebState.form = classicalWebState.form === f.name ? "" : f.name;
            classicalWebState.tab = "works";
            syncRouteToHash(true);
            loadLibrary();
          };
          fRow.appendChild(btn);
        });
        body.appendChild(fRow);
      }

      // Hyperlinked Top Performers
      if (Array.isArray(cp.topPerformers) && cp.topPerformers.length > 0) {
        const pRow = document.createElement("div");
        pRow.className = "ed-link-row";
        const pl = document.createElement("span");
        pl.className = "ed-link-label";
        pl.textContent = "代表演绎";
        pRow.appendChild(pl);
        cp.topPerformers.slice(0, 8).forEach(tp => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(tp.name).primary;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span>` + (tp.role ? `<span class="pill-sub">${escapeHtml(tp.role)}</span>` : "");
          btn.onclick = () => navToClassical({ tab: "works", performerKey: tp.key });
          pRow.appendChild(btn);
        });
        body.appendChild(pRow);
      }

      // Hyperlinked Labels
      if (Array.isArray(cp.labels) && cp.labels.length > 0) {
        const lRow = document.createElement("div");
        lRow.className = "ed-link-row";
        const ll = document.createElement("span");
        ll.className = "ed-link-label";
        ll.textContent = "唱片厂牌";
        lRow.appendChild(ll);
        cp.labels.slice(0, 6).forEach(lb => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(lb.name)}</span><span class="pill-sub">${lb.count}</span>`;
          btn.onclick = () => navToClassical({ tab: "albums", label: lb.name, focusOpen: true });
          lRow.appendChild(btn);
        });
        body.appendChild(lRow);
      }

      hero.appendChild(body);
      container.appendChild(hero);
    } else if (res.performerProfile && res.performerProfile.key) {
      const pp = res.performerProfile;
      const { primary, secondary } = splitBilingualName(pp.name);
      const hero = document.createElement("section");
      hero.className = "classical-editorial-hero";
      hero.appendChild(shelfCover(pp.cover, primary, false));

      const body = document.createElement("div");
      body.className = "ed-body";

      const topRow = document.createElement("div");
      topRow.className = "ed-top-row";
      const headLeft = document.createElement("div");
      const eye = document.createElement("div");
      eye.className = "ed-eyebrow";
      eye.textContent = pp.role ? `演绎家档案 · ${pp.role}` : "演绎家档案";
      const h2 = document.createElement("h2");
      h2.className = "ed-title";
      h2.textContent = primary;
      headLeft.append(eye, h2);
      if (secondary) {
        const orig = document.createElement("div");
        orig.className = "ed-orig";
        orig.textContent = secondary;
        headLeft.appendChild(orig);
      }
      const backBtn = document.createElement("button");
      backBtn.type = "button";
      backBtn.className = "ghost";
      backBtn.style.cssText = "font-size:12.5px; color:var(--accent);";
      backBtn.textContent = "✕ 返回全部馆藏";
      backBtn.onclick = () => navToClassical({ tab: "performers" });
      topRow.append(headLeft, backBtn);
      body.appendChild(topRow);

      const statLine = document.createElement("div");
      statLine.className = "ed-stats";
      statLine.textContent = `${pp.workCount || 0} 部作品 · ${pp.albumCount || 0} 张专辑 · ${pp.trackCount || 0} 个乐章`;
      body.appendChild(statLine);

      const actions = document.createElement("div");
      actions.className = "ed-actions";
      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.cssText = "padding:4px 12px; font-size:12.5px;";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(pill);
      });
      body.appendChild(actions);

      if (Array.isArray(pp.topComposers) && pp.topComposers.length > 0) {
        const cRow = document.createElement("div");
        cRow.className = "ed-link-row";
        const cl = document.createElement("span");
        cl.className = "ed-link-label";
        cl.textContent = "常演绎作曲家";
        cRow.appendChild(cl);
        pp.topComposers.slice(0, 8).forEach(tc => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(tc.name).primary;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span><span class="pill-sub">${tc.workCount}</span>`;
          btn.onclick = () => navToClassical({ tab: "works", composerKey: tc.key });
          cRow.appendChild(btn);
        });
        body.appendChild(cRow);
      }

      if (Array.isArray(pp.labels) && pp.labels.length > 0) {
        const lRow = document.createElement("div");
        lRow.className = "ed-link-row";
        const ll = document.createElement("span");
        ll.className = "ed-link-label";
        ll.textContent = "合作厂牌";
        lRow.appendChild(ll);
        pp.labels.slice(0, 6).forEach(lb => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(lb.name)}</span><span class="pill-sub">${lb.count}</span>`;
          btn.onclick = () => navToClassical({ tab: "albums", label: lb.name, focusOpen: true });
          lRow.appendChild(btn);
        });
        body.appendChild(lRow);
      }

      hero.appendChild(body);
      container.appendChild(hero);
    } else if (res.filterTitle) {
      const strip = document.createElement("div");
      strip.className = "status-strip";
      strip.style.marginBottom = "20px";
      const left = document.createElement("div");
      left.style.cssText = "display:flex; align-items:center; gap:10px; flex-wrap:wrap;";
      const label = document.createElement("span");
      label.style.fontWeight = "650";
      label.textContent = `当前筛选：${res.filterTitle}`;
      left.appendChild(label);

      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.padding = "3px 11px";
        pill.style.fontSize = "12px";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        left.appendChild(pill);
      });

      const clearBtn = document.createElement("button");
      clearBtn.type = "button";
      clearBtn.className = "ghost";
      clearBtn.style.fontSize = "12.5px";
      clearBtn.style.color = "var(--accent)";
      clearBtn.textContent = "✕ 查看全部馆藏";
      clearBtn.onclick = () => {
        classicalWebState.composerKey = "";
        classicalWebState.performerKey = "";
        classicalWebState.era = "";
        classicalWebState.form = "";
        classicalWebState.label = "";
        classicalWebState.hiRes = false;
        classicalWebState.multiOnly = false;
        syncRouteToHash(true);
        loadLibrary();
      };
      strip.append(left, clearBtn);
      container.appendChild(strip);
    }

    // Tab A: 作曲家 (Historical Era Bar + Featured Masters Showcase + A-Z Concert Programme Directory)
    if (activeTab === "composers") {
      renderClassicalEraBar("composers");
      const allComposers = res.composers || [];
      if (!allComposers.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = classicalWebState.era ? `「${classicalWebState.era}」时期暂无匹配的作曲家` : "暂无匹配的作曲家";
        container.appendChild(empty);
        return;
      }

      const openComposer = c => {
        classicalWebState.composerKey = c.key;
        classicalWebState.tab = "works";
        loadLibrary();
      };

      // Top Featured Masters (only when not filtering by search query or letter)
      if (!query && !classicalWebState.alpha && allComposers.length > 4) {
        const canonical = allComposers.filter(isCanonicalMaster);
        const featured = (canonical.length >= 4 ? canonical : allComposers).slice(0, 8);

        const featHead = document.createElement("div");
        featHead.className = "classical-section-head";
        const featTitle = classicalWebState.era ? `${classicalWebState.era} · 核心名家` : "核心名家";
        featHead.innerHTML = `<h3>${featTitle}</h3><span>按馆藏作品与乐章规模精选</span>`;
        container.appendChild(featHead);

        const featGrid = document.createElement("div");
        featGrid.className = "composer-featured-grid";
        featured.forEach(c => {
          const { primary, secondary } = splitBilingualName(c.name);
          const card = document.createElement("button");
          card.type = "button";
          card.className = "composer-featured-card";
          card.appendChild(shelfCover(c.cover, primary, false));
          const body = document.createElement("div");
          body.className = "composer-featured-body";
          const cnEl = document.createElement("span");
          cnEl.className = "comp-cn";
          cnEl.textContent = primary;
          body.appendChild(cnEl);
          if (secondary) {
            const origEl = document.createElement("span");
            origEl.className = "comp-orig";
            origEl.textContent = secondary;
            body.appendChild(origEl);
          }
          if (c.era) {
            const eraEl = document.createElement("span");
            eraEl.className = "comp-era-pill";
            eraEl.textContent = c.years ? `${c.era} · ${c.years}` : c.era;
            body.appendChild(eraEl);
          }
          const statEl = document.createElement("span");
          statEl.className = "comp-stat";
          statEl.textContent = `${c.workCount} 部作品 · ${c.trackCount} 个乐章`;
          body.appendChild(statEl);
          card.appendChild(body);
          card.onclick = () => openComposer(c);
          featGrid.appendChild(card);
        });
        container.appendChild(featGrid);
      }

      // Alphabetical Surname Index Bar + Full Directory
      const dirHead = document.createElement("div");
      dirHead.className = "classical-section-head";
      const dirTitle = classicalWebState.era ? `${classicalWebState.era} · 作曲家名录` : "全部名录";
      dirHead.innerHTML = `<h3>${dirTitle}</h3><span>共 ${allComposers.length} 位 · 按姓氏首字母检索</span>`;
      container.appendChild(dirHead);

      const withInitial = allComposers.map(c => ({ ...c, initial: composerSurnameInitial(c.name) }));
      const availableLetters = [...new Set(withInitial.map(c => c.initial))].sort((a, b) => {
        if (a === "华") return 1;
        if (b === "华") return -1;
        if (a === "#") return 1;
        if (b === "#") return -1;
        return a.localeCompare(b);
      });

      if (availableLetters.length > 1) {
        const alphaBar = document.createElement("div");
        alphaBar.className = "composer-alpha-bar";
        [["", "全部"], ...availableLetters.map(l => [l, l])].forEach(([val, label]) => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = (classicalWebState.alpha || "") === val ? "active" : "";
          btn.textContent = label;
          btn.onclick = () => {
            classicalWebState.alpha = val;
            loadLibrary();
          };
          alphaBar.appendChild(btn);
        });
        container.appendChild(alphaBar);
      }

      const filteredComposers = classicalWebState.alpha
        ? withInitial.filter(c => c.initial === classicalWebState.alpha)
        : withInitial;

      const dirGrid = document.createElement("div");
      dirGrid.className = "composer-dir-grid";
      container.appendChild(dirGrid);
      paintShelf(dirGrid, filteredComposers, rev, c => {
        const { primary, secondary } = splitBilingualName(c.name);
        const row = document.createElement("button");
        row.type = "button";
        row.className = "composer-dir-row";
        const names = document.createElement("div");
        names.className = "comp-dir-names";
        const cnEl = document.createElement("span");
        cnEl.className = "comp-dir-cn";
        cnEl.textContent = primary;
        names.appendChild(cnEl);
        if (secondary || c.era) {
          const metaRow = document.createElement("div");
          metaRow.className = "comp-dir-meta-row";
          if (secondary) {
            const origEl = document.createElement("span");
            origEl.className = "comp-dir-orig";
            origEl.textContent = secondary;
            metaRow.appendChild(origEl);
          }
          if (c.era) {
            const eraEl = document.createElement("span");
            eraEl.className = "comp-era-pill";
            eraEl.textContent = c.years ? `${c.era} · ${c.years}` : c.era;
            metaRow.appendChild(eraEl);
          }
          names.appendChild(metaRow);
        }
        const countEl = document.createElement("span");
        countEl.className = "comp-dir-count";
        countEl.textContent = `${c.workCount} 部 · ${c.trackCount} 乐章`;
        row.append(names, countEl);
        row.onclick = () => openComposer(c);
        return row;
      });
    }
    // Tab B: 指挥与乐团 (Role Filter + Clean Directory)
    else if (activeTab === "performers") {
      const allPerformers = res.performers || [];
      const roles = [...new Set(allPerformers.map(p => p.role).filter(Boolean))];
      if (roles.length > 1) {
        const roleBar = document.createElement("div");
        roleBar.className = "performer-role-bar";
        [["", "全部角色"], ...roles.map(r => [r, r])].forEach(([val, label]) => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = (classicalWebState.role || "") === val ? "active" : "";
          btn.textContent = label;
          btn.onclick = () => {
            classicalWebState.role = val;
            loadLibrary();
          };
          roleBar.appendChild(btn);
        });
        container.appendChild(roleBar);
      }

      const visiblePerformers = classicalWebState.role
        ? allPerformers.filter(p => p.role === classicalWebState.role)
        : allPerformers;

      const grid = document.createElement("div");
      grid.className = "performer-dir-grid";
      container.appendChild(grid);
      paintShelf(grid, visiblePerformers, rev, p => {
        const { primary, secondary } = splitBilingualName(p.name);
        const row = document.createElement("button");
        row.type = "button";
        row.className = "performer-dir-row";
        const names = document.createElement("div");
        names.className = "comp-dir-names";
        const role = document.createElement("span");
        role.className = "shelf-kicker";
        role.textContent = p.role || "演绎者";
        const cnEl = document.createElement("span");
        cnEl.className = "comp-dir-cn";
        cnEl.textContent = primary;
        names.append(role, cnEl);
        if (secondary) {
          const origEl = document.createElement("span");
          origEl.className = "comp-dir-orig";
          origEl.textContent = secondary;
          names.appendChild(origEl);
        }
        const countEl = document.createElement("span");
        countEl.className = "comp-dir-count";
        countEl.textContent = `${p.workCount} 部作品`;
        row.append(names, countEl);
        row.onclick = () => {
          classicalWebState.performerKey = p.key;
          classicalWebState.tab = "works";
          loadLibrary();
        };
        return row;
      });
    }
    // Tab C: 专辑 (Matches 本地曲库 -> 专辑: Grid/List/Slides + Frameless Sleeves + Hero Detail)
    else if (activeTab === "albums") {
      renderClassicalEraBar("albums");
      let albums = Array.isArray(res.albums) ? res.albums : null;
      if (!albums) {
        const fallbackWorks = await call("library", {
          action: "classical",
          tab: "works",
          composerKey: classicalWebState.composerKey,
          performerKey: classicalWebState.performerKey,
          era: activeEra,
          form: activeForm,
          label: activeLabel,
          hiRes: activeHiRes,
          query
        });
        if (rev !== libraryRevision) return;
        albums = deriveClassicalAlbumsFromWorks(fallbackWorks.works || []);
      }

      if (!albums.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = hasFocusFilters() ? "当前 Focus 筛选条件下暂无匹配的专辑" : "暂无匹配的专辑";
        container.appendChild(empty);
        return;
      }

      const normalizedAlbums = albums.map(a => ({
        ...a,
        classicalKey: a.key || a.title,
        artist: a.composer || a.performerLine || "古典专辑",
        detail: [a.composer, a.performerLine, a.label].filter(Boolean).join(" · "),
        count: a.trackCount || (Array.isArray(a.tracks) ? a.tracks.length : 0),
        isLocal: true,
        source: "local"
      }));

      const host = document.createElement("div");
      host.className = "classical-album-host";
      const grid = document.createElement("div");
      grid.className = "cards-grid";
      host.appendChild(grid);
      container.appendChild(host);
      renderAlbumGridCards(normalizedAlbums, grid, openClassicalAlbumDetail);
    }
    // Tab D: 作品目录 (Clean Frameless Editorial Rows)
    else {
      renderClassicalEraBar("works");
      const worksList = res.works || [];
      if (!worksList.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = hasFocusFilters() ? "当前 Focus 筛选条件下暂无匹配的作品" : "暂无匹配的作品";
        container.appendChild(empty);
        return;
      }
      const list = document.createElement("div");
      list.className = "shelf-works-list";
      container.appendChild(list);
      paintShelf(list, worksList, rev, w => {
        const row = document.createElement("div");
        row.className = "shelf-row";
        row.appendChild(shelfCover(w.cover, w.title, false));
        const info = document.createElement("div");
        info.style.minWidth = "0";
        const comp = document.createElement("span");
        comp.className = "shelf-kicker";
        comp.textContent = [w.composer, w.era, w.form].filter(Boolean).join(" · ");
        const title = document.createElement("span");
        title.className = "shelf-title";
        title.textContent = w.title;
        const sub = document.createElement("span");
        sub.className = "shelf-meta";
        const parts = [];
        if (w.preferredAlbumKey) parts.push("★ 首选版本");
        if (w.versionCount > 1) parts.push(`${w.versionCount} 个录音版本`);
        parts.push(`${w.movementCount} 乐章`);
        if (w.performerLine && (w.versionCount === 1 || w.preferredAlbumKey)) parts.push(w.performerLine);
        if (w.label && (w.versionCount === 1 || w.preferredAlbumKey)) parts.push(w.label);
        if (w.hiRes) parts.push("Hi-Res");
        sub.textContent = parts.join(" · ");
        info.append(comp, title, sub);
        const playBtn = document.createElement("button");
        playBtn.className = "subtle shelf-play";
        playBtn.innerHTML = `<svg class="icon" style="width:14px;height:14px;"><use href="#i-play"/></svg> 整曲播放`;
        playBtn.onclick = e => {
          e.stopPropagation();
          playTracks(w.primaryTracks || [], false, 0);
        };
        row.append(info, playBtn);
        row.addEventListener("click", () => {
          classicalWebState.workKey = w.key;
          loadLibrary();
        });
        return row;
      });
    }
  }


  async function openClassicalInsightsModal(navFn) {
    const modal = $("classicalInsightsModal");
    const body = $("classicalInsightsBody");
    if (!modal || !body) return;
    body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);font-size:13px;">正在生成古典聆听画像…</div>`;
    modal.hidden = false;
    const jump = patch => {
      modal.hidden = true;
      if (typeof navFn === "function") navFn(patch);
    };
    try {
      const data = await call("library", { action: "classical-insights" });
      body.replaceChildren();
      const col = data.collection || {};
      const hasHistory = Number(data.totalPlays || 0) > 0;

      const kpis = document.createElement("div");
      kpis.className = "insights-kpis";
      const kpiItems = hasHistory
        ? [
            [String(data.totalPlays || 0), "古典播放次数"],
            [`${data.totalMinutes || 0} 分`, "累计古典时长"],
            [String(data.distinctWorks || 0), "已听作品数"],
            [String(col.works || 0), "馆藏作品总数"]
          ]
        : [
            [String(col.composers || 0), "馆藏作曲家"],
            [String(col.albums || 0), "古典专辑数"],
            [String(col.works || 0), "馆藏作品数"],
            [String(col.tracks || 0), "馆藏乐章数"]
          ];
      kpiItems.forEach(([v, l]) => {
        const box = document.createElement("div");
        box.className = "insights-kpi";
        box.innerHTML = `<div class="insights-kpi-val">${escapeHtml(v)}</div><div class="insights-kpi-lbl">${escapeHtml(l)}</div>`;
        kpis.appendChild(box);
      });
      body.appendChild(kpis);

      const renderBars = (title, items, valKey, unit, onPick) => {
        if (!Array.isArray(items) || !items.length) return;
        const sec = document.createElement("div");
        const h = document.createElement("div");
        h.className = "insights-section-title";
        h.textContent = title;
        sec.appendChild(h);
        const maxV = Math.max(1, ...items.map(i => Number(i[valKey] || 0)));
        items.forEach(it => {
          const val = Number(it[valKey] || 0);
          const pct = Math.max(4, Math.round((val / maxV) * 100));
          const row = document.createElement("button");
          row.type = "button";
          row.className = "insights-bar-row";
          row.innerHTML = `
            <span>${escapeHtml(it.name)}</span>
            <div class="insights-bar-track"><div class="insights-bar-fill" style="width:${pct}%"></div></div>
            <span class="insights-bar-val">${val} ${unit}</span>
          `;
          row.onclick = () => onPick(it);
          sec.appendChild(row);
        });
        body.appendChild(sec);
      };

      if (hasHistory && (data.eras || []).length) {
        renderBars("我的历史时期偏好（点击进入）", data.eras, "minutes", "分钟", it => jump({ tab: "composers", era: it.name }));
      } else {
        renderBars("馆藏历史时期分布（点击进入）", col.eras || [], "works", "部作品", it => jump({ tab: "composers", era: it.name }));
      }

      if (hasHistory && (data.forms || []).length) {
        renderBars("我的体裁偏好（点击进入）", data.forms, "minutes", "分钟", it => jump({ tab: "works", form: it.name, focusOpen: true }));
      } else {
        renderBars("馆藏体裁分布（点击进入）", col.forms || [], "works", "部作品", it => jump({ tab: "works", form: it.name, focusOpen: true }));
      }

      const topC = hasHistory && (data.topComposers || []).length ? data.topComposers : (col.topComposers || []);
      if (topC.length) {
        const sec = document.createElement("div");
        sec.innerHTML = `<div class="insights-section-title">${hasHistory ? "常听作曲家" : "馆藏核心作曲家"}</div>`;
        const pills = document.createElement("div");
        pills.style.cssText = "display:flex; flex-wrap:wrap; gap:6px;";
        topC.forEach(c => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(c.name).primary;
          const sub = hasHistory ? `${c.minutes}分` : `${c.workCount}部`;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span><span class="pill-sub">${escapeHtml(sub)}</span>`;
          btn.onclick = () => jump({ tab: "works", composerKey: c.key });
          pills.appendChild(btn);
        });
        sec.appendChild(pills);
        body.appendChild(sec);
      }

      if (Array.isArray(data.recentWorks) && data.recentWorks.length) {
        const sec = document.createElement("div");
        sec.innerHTML = `<div class="insights-section-title">最近聆听的古典作品</div>`;
        const pills = document.createElement("div");
        pills.style.cssText = "display:flex; flex-wrap:wrap; gap:6px;";
        data.recentWorks.forEach(rw => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.textContent = `${(rw.composer || "").split(" · ")[0]} · ${rw.title}`;
          btn.onclick = () => jump({ tab: "works", workKey: rw.workKey });
          pills.appendChild(btn);
        });
        sec.appendChild(pills);
        body.appendChild(sec);
      }
    } catch (err) {
      body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);">加载失败：${escapeHtml(err.message)}</div>`;
    }
  }
  if ($("btnCloseInsights")) {
    $("btnCloseInsights").addEventListener("click", () => { $("classicalInsightsModal").hidden = true; });
  }
  if ($("classicalInsightsModal")) {
    $("classicalInsightsModal").addEventListener("click", e => {
      if (e.target === $("classicalInsightsModal")) $("classicalInsightsModal").hidden = true;
    });
  }

  // --- Global Search System ---
  const searchPlatforms = [...document.querySelectorAll("[data-search-platform]")];
  const aiSearchButton = document.querySelector('[data-search-src="ai"]');

  function isSearchPlatformAllowed(plat) {
    if (!webPlayerMode || plat === "local") return true;
    if (typeof webAuthPerms !== "object" || !webAuthPerms) return true;
    if (plat === "tidal") return Boolean(webAuthPerms.allowTidal);
    if (plat === "qobuz") return Boolean(webAuthPerms.allowQobuz);
    if (plat === "netease") return Boolean(webAuthPerms.allowNetease);
    return true;
  }

  function allowedSearchInputs() {
    return searchPlatforms.filter(input => isSearchPlatformAllowed(input.dataset.searchPlatform));
  }

  function syncSearchSourceControls() {
    const isAi = currentSearchSource === "ai";
    const allowed = allowedSearchInputs();
    const selected = new Set(isAi ? [] : searchSources());
    searchPlatforms.forEach(input => {
      const ok = isSearchPlatformAllowed(input.dataset.searchPlatform);
      input.disabled = !ok;
      input.checked = ok && selected.has(input.dataset.searchPlatform);
    });
    $("searchAllSources").checked = allowed.length > 0 && selected.size === allowed.length;
    $("searchAllSources").indeterminate = selected.size > 0 && selected.size < allowed.length;
    aiSearchButton.setAttribute("aria-current", String(isAi));
    $("aiInspirationChips").hidden = !isAi;
    $("searchKindTabs").hidden = false;
    document.querySelector('[data-search-kind="PLAYLIST"]').hidden = isAi;
    updateSearchPlaceholder();
  }

  function selectSearchPlatforms() {
    const allowed = allowedSearchInputs();
    const selected = allowed.filter(input => input.checked).map(input => input.dataset.searchPlatform);
    currentSearchSource = selected.length === allowed.length ? "all" : selected.join(",") || "none";
    syncSearchSourceControls();
    clearSearchResults();
    syncRouteToHash(true);
  }

  searchPlatforms.forEach(input => input.addEventListener("change", selectSearchPlatforms));
  $("searchAllSources").addEventListener("change", event => {
    allowedSearchInputs().forEach(input => { input.checked = event.target.checked; });
    selectSearchPlatforms();
  });
  aiSearchButton.addEventListener("click", () => {
    currentSearchSource = "ai";
    syncSearchSourceControls();
    renderAiMoodRadioChips("aiMoodRadioChipsSearch");
    updateAiNowPlayingSeed();
    executeGlobalSearch();
  });

  // Like the app: songs, albums, playlists and artists, from TIDAL, NetEase and the local library.
  let currentSearchKind = "TRACK";
  let searchRevision = 0;
  let searchDetail = null;
  const KIND_NAMES = { TRACK: "歌曲", ALBUM: "专辑", PLAYLIST: "歌单", ARTIST: "艺人" };
  const SOURCE_NAMES = { tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云", local: "本地" };
  // 播放器未登录 Qobuz 时，「全部源」静默跳过它，只在单独选 Qobuz 时提示。
  const QOBUZ_SIGNED_OUT = /请先.*(?:登录\s*Qobuz|Qobuz.*登录)/i;

  function updateSearchPlaceholder() {
    const input = $("globalSearchInput");
    if (!input) return;
    const isAi = currentSearchSource === "ai";
    if (isAi) {
      if (currentSearchKind === "TRACK") {
        input.placeholder = "AI 寻歌（单曲）：用自然语言描述曲风、情绪或高光声学细节（如：大提琴松香泛音、低频瞬态试音单曲）…";
      } else if (currentSearchKind === "ARTIST") {
        input.placeholder = "AI 寻艺人：描述大师风范、演奏乐器或艺术流派（如：类似久石让的现代配乐大师、清冷北欧小号手）…";
      } else {
        input.placeholder = "AI 寻唱片（专辑）：描述母带录音、编曲风格或听音场景（如：ECM空间感爵士名盘、80年代模拟磁带录音）…";
      }
    } else {
      input.placeholder = `搜索${KIND_NAMES[currentSearchKind] || "音乐"}（支持流派、国家/地区、年代，如「日本 后摇」）…`;
    }
  }

  const searchKindButtons = document.querySelectorAll("[data-search-kind]");
  searchKindButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      searchKindButtons.forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      currentSearchKind = btn.dataset.searchKind;
      updateSearchPlaceholder();
      executeGlobalSearch();
    });
  });

  $("globalSearchForm").addEventListener("submit", e => {
    e.preventDefault();
    executeGlobalSearch();
  });

  function clearSearchResults() {
    ++searchRevision;
    searchDetail = null;
    resetSearchLayout();
  }

  $("globalSearchInput").addEventListener("input", clearSearchResults);

  function searchSources() {
    const platforms = Object.keys(SOURCE_NAMES).filter(isSearchPlatformAllowed);
    if (currentSearchSource === "all") return platforms;
    const selected = currentSearchSource.split(",");
    const out = platforms.filter(platform => selected.includes(platform));
    return out.length ? out : (currentSearchSource === "none" ? [] : (platforms.includes("local") ? ["local"] : platforms));
  }

  function searchMessage(text, danger = false) {
    const list = $("searchTrackList");
    list.hidden = false;
    list.replaceChildren();
    const li = document.createElement("li");
    li.style.cssText = `text-align:center; padding:30px; color:var(${danger ? "--danger" : "--muted"});`;
    li.textContent = text;
    list.appendChild(li);
  }

  function resetSearchLayout() {
    $("searchSourceStatus").replaceChildren();
    $("searchResultFilter").hidden = true;
    $("searchResultSource").onchange = null;
    $("searchAlbumAiCuratorCard").hidden = true;
    $("searchDetailBar").hidden = !searchDetail;
    $("btnSearchDownloadAlbum").hidden = true;
    $("searchCardsTitle").hidden = true;
    $("searchTracksTitle").hidden = true;
    $("searchCardsGrid").hidden = true;
    $("searchCardsGrid").replaceChildren();
    $("searchTrackList").hidden = false;
    $("searchTrackList").replaceChildren();
    if ($("aiCuratorBanner")) $("aiCuratorBanner").hidden = true;
    if ($("aiTurnBadge")) $("aiTurnBadge").hidden = true;
    if ($("btnAiResetTuning")) $("btnAiResetTuning").hidden = true;
    selectedAiCardIds.clear();
    updateAiSelectedCount();
  }

  // Albums, artists and local playlists of the local library that match the search.
  async function localCollections(kind, q) {
    if (kind === "PLAYLIST") {
      const res = await call("library", { action: "local", query: q, limit: 1 });
      const term = q.toLowerCase();
      return (res.playlists || []).filter(name => name.toLowerCase().includes(term))
        .map(name => ({ id: name, title: name, subtitle: "本地歌单", playlist: name }));
    }
    if (kind === "ALBUM") {
      const res = await call("library", { action: "local", category: 1, query: q, limit: 100 });
      return (res.groups || []).map(g => {
        const subParts = [];
        if (g.detail) subParts.push(g.detail);
        if (g.year) subParts.push(g.year);
        if (g.count) subParts.push(`${g.count}首`);
        return {
          id: g.id,
          groupId: g.id,
          title: g.title,
          artist: g.detail || "",
          subtitle: subParts.join(" · "),
          cover: g.cover,
          artwork_id: g.artwork_id,
          year: g.year || "",
          genre: g.genre || "",
          country: g.country || "",
          count: g.count || 0,
          isLocal: true,
        };
      });
    }
    if (kind === "ARTIST") {
      const res = await call("library", { action: "local", category: 3, query: q, limit: 100 });
      return (res.groups || []).map(g => ({
        id: g.id,
        title: g.title,
        subtitle: `${g.count || 0} 首本地歌曲`,
        cover: g.cover,
        artwork_id: g.artwork_id,
        isLocal: true,
      }));
    }
    return [];
  }

  async function executeGlobalSearch() {
    const q = $("globalSearchInput").value.trim();
    const rev = ++searchRevision;
    searchDetail = null;
    resetSearchLayout();
    if (!q) return;

    if (currentSearchSource === "ai") {
      await executeAiSearch(q, rev);
      return;
    }

    const kind = currentSearchKind;
    const sources = searchSources();
    if (!sources.length) {
      searchMessage("请至少勾选一个搜索平台");
      return;
    }
    const allSources = sources.length > 1;
    const queue = [];
    const batches = new Map();
    const status = $("searchSourceStatus");
    const trackList = $("searchTrackList");
    const cardGrid = $("searchCardsGrid");
    const filter = $("searchResultSource");
    filter.replaceChildren(new Option("全部来源", ""), ...sources.map(source => new Option(SOURCE_NAMES[source], source)));
    $("searchResultFilter").hidden = !allSources;

    function appendResults(items, append) {
      if (kind === "TRACK") {
        queue.push(...items);
        renderTrackRows(items, trackList, append, queue);
      } else {
        trackList.hidden = true;
        cardGrid.hidden = false;
        renderCollectionCards(items, kind, cardGrid, item => openSearchCollection(item, kind), append);
      }
    }

    function renderEmptyIfDone() {
      if (trackList.childElementCount && !trackList.hidden || cardGrid.childElementCount && !cardGrid.hidden) return;
      if (Array.from(status.children).some(row => row.dataset.pending === "true")) return;
      searchMessage(filter.value ? `${SOURCE_NAMES[filter.value]}没有相关${KIND_NAMES[kind]}`
        : `没有找到相关${KIND_NAMES[kind]}`);
    }

    filter.onchange = () => {
      trackList.replaceChildren();
      trackList.hidden = false;
      cardGrid.replaceChildren();
      cardGrid.hidden = true;
      queue.length = 0;
      const visible = filter.value ? (batches.get(filter.value) || []) : [...batches.values()].flat();
      if (visible.length) appendResults(visible, false);
      else renderEmptyIfDone();
    };

    // Each source keeps its own retry control. Completed batches append after the visible rows,
    // so late results cannot move a song under a pointer or reset the current album slide.
    async function loadSource(source, row) {
      if (rev !== searchRevision) return;
      row.dataset.pending = "true";
      row.textContent = `${SOURCE_NAMES[source]} 检索中…`;
      let items;
      try {
        if (kind === "TRACK") {
          const action = source === "local" ? "local" : `${source}-search`;
          items = (await call("library", { action, query: q })).tracks || [];
        } else {
          items = source === "local" ? await localCollections(kind, q)
            : (await call("library", { action: `${source}-collections`, kind, query: q })).collections || [];
        }
      } catch (err) {
        if (rev !== searchRevision) return;
        row.dataset.pending = "false";
        if (source !== "qobuz" || !allSources || !QOBUZ_SIGNED_OUT.test(err.message)) {
          row.textContent = `${SOURCE_NAMES[source]} · ${err.message}`;
          const retry = document.createElement("button");
          retry.type = "button";
          retry.className = "ghost";
          retry.textContent = "重试";
          retry.setAttribute("aria-label", `重试 ${SOURCE_NAMES[source]}`);
          retry.addEventListener("click", () => loadSource(source, row), { once: true });
          row.appendChild(retry);
          return;
        }
        items = [];
      }
      if (rev !== searchRevision) return;
      row.remove();
      const tagged = items.map(item => ({ ...item, searchSourceName: SOURCE_NAMES[source],
        ...(kind === "TRACK" ? {} : { source, sourceName: SOURCE_NAMES[source] }) }));
      batches.set(source, tagged);
      const option = Array.from(filter.options).find(item => item.value === source);
      option.textContent = `${SOURCE_NAMES[source]}（${tagged.length}）`;
      if (tagged.length && (!filter.value || filter.value === source)) {
        const append = kind === "TRACK" ? queue.length > 0 : cardGrid.childElementCount > 0;
        appendResults(tagged, append);
      } else {
        renderEmptyIfDone();
      }
    }

    await Promise.all(sources.map(source => {
      const row = document.createElement("div");
      row.dataset.searchStatus = source;
      status.appendChild(row);
      return loadSource(source, row);
    }));
  }

  async function openSearchCollection(item, kind) {
    if (kind === "ARTIST") {
      const source = item.source || "local";
      const sourceName = item.searchSourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : source === "tidal" ? "TIDAL" : "本地音乐");
      detailStack = [];
      showView("library", false, true);
      openArtistDetail({
        ...item,
        source,
        kind: source,
        sourceName,
        isLocal: source === "local"
      }, { fromSearch: true });
      return;
    }
    const rev = ++searchRevision;
    searchDetail = { item, kind };
    resetSearchLayout();
    if ($("searchAlbumAiCuratorCard")) $("searchAlbumAiCuratorCard").hidden = true;
    $("searchDetailTitle").textContent = `${KIND_NAMES[kind]} · ${item.title || item.name || ""}`;
    // Whole albums (TIDAL, Qobuz and 网易云), 网易云 playlists and an artist's albums download on the device, as in the app.
    const online = item.source === "tidal" || item.source === "netease" || item.source === "qobuz";
    const dstSuffix = webPlayerMode ? "到媒体库" : "到手机";
    const downloadLabel = !online ? ""
      : kind === "ALBUM" ? `下载整张专辑${dstSuffix}`
      : kind === "PLAYLIST" && (item.source === "netease" || webPlayerMode) ? `下载整个歌单${dstSuffix}`
      : kind === "ARTIST" ? `下载该艺人的专辑${dstSuffix}` : "";
    $("btnSearchDownloadAlbum").hidden = !downloadLabel;
    if (downloadLabel) $("btnSearchDownloadAlbum").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> ${downloadLabel}`;
    window.scrollTo({ top: 0 });
    searchMessage("正在加载…");
    try {
      let tracks = [];
      let albums = [];
      if (item.source === "local") {
        if (item.tracks) {
          tracks = item.tracks;
        } else if (kind === "ALBUM" && item.groupId) {
          tracks = (await call("library", { action: "local", category: 1, group: item.groupId, limit: 500 })).tracks || [];
        } else {
          tracks = (await call("library", { action: "local", playlist: item.playlist, query: "" })).tracks || [];
        }
      } else {
        const id = String(item.id || item.uuid);
        const requests = [call("library", { action: `${item.source}-collection`, kind, collection: id })];
        if (kind === "ARTIST") {
          requests.push(call("library", { action: `${item.source}-artist-albums`, collection: id }).catch(() => ({ collections: [] })));
        }
        const [page, releases] = await Promise.all(requests);
        tracks = page.tracks || [];
        albums = ((releases && releases.collections) || []).map(album => ({ ...album, source: item.source }));
      }
      if (rev !== searchRevision) return;
      searchDetail.albums = albums;
      $("searchTrackList").replaceChildren();
      if (albums.length) {
        $("searchCardsTitle").textContent = "专辑";
        $("searchCardsTitle").hidden = false;
        $("searchCardsGrid").hidden = false;
        renderCollectionCards(albums, "ALBUM", $("searchCardsGrid"), album => openSearchCollection(album, "ALBUM"));
      }
      if (kind === "ARTIST" && tracks.length) {
        $("searchTracksTitle").textContent = "热门歌曲";
        $("searchTracksTitle").hidden = false;
      }
      if (kind === "ALBUM") {
        tracks = albumTrackOrder(tracks);
        renderAlbumTracks(tracks, $("searchTrackList"));
      } else if (tracks.length || !albums.length) {
        renderTrackRows(tracks, $("searchTrackList"), false);
      }
      if (kind === "ALBUM" && typeof renderAlbumDetailCurator === "function") {
        renderAlbumDetailCurator(item, tracks, "searchAlbum", () => rev === searchRevision);
      }
    } catch (err) {
      if (rev === searchRevision) searchMessage(err.message, true);
    }
  }

  $("btnSearchBack").addEventListener("click", () => {
    if ($("searchAlbumAiCuratorCard")) $("searchAlbumAiCuratorCard").hidden = true;
    executeGlobalSearch();
  });

  $("btnSearchDownloadAlbum").addEventListener("click", () => {
    if (!searchDetail) return;
    const { item, kind } = searchDetail;
    const name = item.title || item.name || "";
    const source = item.source === "netease" ? { source: "netease", title: name }
      : item.source === "qobuz" ? { source: "qobuz" } : {};
    if (kind === "ALBUM") {
      previewAndDownload(`专辑「${name}」`, { album: String(item.id), ...source });
    } else if (kind === "PLAYLIST") {
      previewAndDownload(`歌单「${name}」`, { playlist: String(item.uuid || item.id), ...source });
    } else if (kind === "ARTIST") {
      const ids = (searchDetail.albums || []).map(album => String(album.id)).filter(Boolean);
      if (!ids.length) {
        toast("还没有读到该艺人的专辑，请稍后再试");
        return;
      }
      const chosen = ids.slice(0, 20);
      const more = ids.length > chosen.length ? `（共 ${ids.length} 张，每次最多下载前 20 张）` : "";
      previewAndDownload(`「${name}」的 ${chosen.length} 张专辑${more}`,
        { albums: chosen, ...(item.source === "netease" || item.source === "qobuz" ? { source: item.source } : {}) });
    }
  });


  // --- Lyrics: fill in .lrc files for local songs, or pick one by hand ---
  let lyricsMissingOnly = false;
  let lyricsSong = null;
  let lyricsChoice = null;
  let lyricsTimer = null;
  let lyricsSearchSeq = 0;

  function lyricsTime(seconds) {
    return seconds > 0 ? `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}` : "";
  }

  function closeLyrics() {
    $("lyricsModal").classList.remove("active");
    lyricsSong = null;
    lyricsChoice = null;
  }

  async function runLyricsCandidatesSearch(track, titleQuery, artistQuery) {
    const seq = ++lyricsSearchSeq;
    const t = String(titleQuery || "").trim();
    const a = String(artistQuery || "").trim();
    if (!t && !a) {
      $("lyricsModalLead").textContent = "请输入歌名或艺人关键词再搜索。";
      $("lyricsSearchTitle")?.focus();
      return;
    }
    const displayQ = a ? `${t} - ${a}` : t;
    $("lyricsModalLead").textContent = `正在网易云、LRCLIB 和 TIDAL 中搜索「${displayQ}」…`;
    $("lyricsCandidates").hidden = false;
    $("lyricsCandidates").replaceChildren();
    $("lyricsPreview").hidden = true;
    $("btnLyricsBack").hidden = true;
    $("btnLyricsSave").hidden = true;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    try {
      const res = await trackCall(track, "library", {
        action: "lyrics-candidates",
        id: track.id,
        title: t,
        artist: a,
        query: [t, a].filter(Boolean).join(" ")
      });
      if (lyricsSong !== track || seq !== lyricsSearchSeq) return;
      const items = res.candidates || [];
      const length = lyricsTime(track.duration);
      $("lyricsModalLead").textContent = items.length
        ? `当前曲目${length ? " " + length : ""} · ${track.artist || "未知艺人"}。✓ 表示歌名、艺人和时长匹配，也可以修改上方歌名重搜。`
        : `未找到「${displayQ}」的歌词，可修改上方歌名（如去掉 Live / 括号）或留空艺人后重新搜索。`;
      if (!items.length) {
        $("lyricsSearchTitle")?.focus();
        return;
      }
      for (const item of items) {
        const li = document.createElement("li");
        li.className = "track-row";
        li.innerHTML = `<div class="track-info"><div class="track-title"></div><div class="track-subtitle"></div></div>`;
        const title = li.querySelector(".track-title");
        if (item.match) {
          const mark = document.createElement("span");
          mark.className = "lyrics-match";
          mark.textContent = "✓ ";
          title.appendChild(mark);
        }
        title.appendChild(document.createTextNode(item.title || ""));
        li.querySelector(".track-subtitle").textContent =
          [item.artist, item.album, lyricsTime(item.duration), item.source].filter(Boolean).join(" · ");
        li.addEventListener("click", () => previewLyrics(item));
        $("lyricsCandidates").appendChild(li);
      }
    } catch (err) {
      if (lyricsSong === track && seq === lyricsSearchSeq) {
        $("lyricsModalLead").textContent = `搜索失败：${err.message}`;
      }
    }
  }

  async function openLyricsPicker(track) {
    lyricsSong = track;
    lyricsChoice = null;
    const initTitle = String(track.title || "").trim();
    const initArtist = String(track.artist || "").trim();
    $("lyricsModalTitle").textContent = `歌词 · ${initTitle || "未知曲目"}`;
    if ($("lyricsSearchTitle")) $("lyricsSearchTitle").value = initTitle;
    if ($("lyricsSearchArtist")) $("lyricsSearchArtist").value = initArtist;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    $("lyricsModal").classList.add("active");
    await runLyricsCandidatesSearch(track, initTitle, initArtist);
  }

  $("lyricsSearchForm")?.addEventListener("submit", e => {
    e.preventDefault();
    if (!lyricsSong) return;
    const t = $("lyricsSearchTitle") ? $("lyricsSearchTitle").value : "";
    const a = $("lyricsSearchArtist") ? $("lyricsSearchArtist").value : "";
    runLyricsCandidatesSearch(lyricsSong, t, a);
  });

  async function previewLyrics(item) {
    const song = lyricsSong;
    $("lyricsModalLead").textContent = `正在读取「${item.title}」（${item.source}）的歌词…`;
    try {
      const words = await trackCall(song, "library", { action: "lyrics-preview", source: item.source, track: item.id });
      if (lyricsSong !== song) return;
      const synced = String(words.synced || words.subtitles || "").trim();
      const plain = String(words.plain || words.lyrics || "").trim();
      const text = synced || plain;
      if (!text) {
        $("lyricsModalLead").textContent = `「${item.title}」（${item.source}）没有歌词，请换一个或修改歌名重搜。`;
        return;
      }
      lyricsChoice = { item, plain: !synced, text };
      $("lyricsModalLead").textContent = synced
        ? `${item.title} · ${item.artist} · ${item.source} · 带时间轴`
        : `${item.title} · ${item.source} · 只有纯文本歌词（没有时间轴，播放时不会滚动）`;
      $("lyricsPreview").textContent = text;
      $("lyricsPreview").hidden = false;
      $("lyricsCandidates").hidden = true;
      if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = true;
      $("btnLyricsBack").hidden = false;
      $("btnLyricsSave").hidden = false;
      $("btnLyricsSave").textContent = synced ? "保存" : "仍然保存";
    } catch (err) {
      if (lyricsSong === song) $("lyricsModalLead").textContent = `读取歌词失败：${err.message}`;
    }
  }

  $("btnLyricsClose").addEventListener("click", closeLyrics);
  $("lyricsModal").addEventListener("click", e => { if (e.target === $("lyricsModal")) closeLyrics(); });
  $("btnLyricsBack").addEventListener("click", () => {
    $("lyricsPreview").hidden = true;
    $("lyricsCandidates").hidden = false;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    $("btnLyricsBack").hidden = true;
    $("btnLyricsSave").hidden = true;
    $("lyricsModalLead").textContent = "选择另一个版本，或修改上方歌名重新搜索。";
  });
  $("btnLyricsSave").addEventListener("click", async () => {
    if (!lyricsSong || !lyricsChoice) return;
    const song = lyricsSong;
    try {
      await trackCall(song, "library", {
        action: "lyrics-save",
        id: song.id,
        source: lyricsChoice.item.source,
        track: lyricsChoice.item.id,
        plain: lyricsChoice.plain,
        lyrics: lyricsChoice.text
      });
      song.lyrics = "synced";
      if (lastState && Array.isArray(lastState.queue)) {
        for (const qt of lastState.queue) {
          if (qt && qt.id === song.id) qt.lyrics = "synced";
        }
      }
      if (typeof invalidateRemoteCacheGroup === "function") invalidateRemoteCacheGroup("files");
      toast(`已保存歌词：${song.title}`, "i-lyrics");
      closeLyrics();
      const playing = lastState && lastState.queue && lastState.index >= 0 ? lastState.queue[lastState.index] : null;
      if (currentLyricsTrackId === song.id || (playing && playing.id === song.id)) {
        currentLyricsTrackId = null;
        currentLyrics = [];
        guideMode = false;
        fetchAndRenderLyrics(playing && playing.id === song.id ? playing : song, true);
      }
      if (activeView === "library") loadLibrary();
    } catch (err) {
      toast(`保存歌词失败：${err.message}`, "i-trash");
    }
  });

  function showFillStatus(status) {
    const line = $("lyricsFillStatus");
    clearTimeout(lyricsTimer);
    if (status.running) {
      line.hidden = false;
      line.textContent = `正在补全歌词：${status.done} / ${status.total} · 已保存 ${status.saved} · 未找到 ${status.missing}`
        + (status.current ? ` · ${status.current}` : "");
      $("btnLyricsFill").textContent = "停止补全";
      lyricsTimer = setTimeout(pollFill, 1500);
    } else {
      $("btnLyricsFill").innerHTML = `<svg class="icon"><use href="#i-lyrics"/></svg> 补全歌词`;
      if (status.total > 0) {
        line.hidden = false;
        line.textContent = `补全完成：已保存 ${status.saved} 首，未找到 ${status.missing} 首。仍有 ${status.without} 首没有歌词，可点歌曲的歌词按钮手动挑选。`;
      }
    }
  }

  async function pollFill() {
    try {
      const status = await call("library", { action: "lyrics-status" });
      const wasRunning = $("btnLyricsFill").textContent === "停止补全";
      showFillStatus(status);
      if (wasRunning && !status.running && activeView === "library") loadLibrary();
    } catch (_) {
      lyricsTimer = setTimeout(pollFill, 4000);
    }
  }

  $("btnLyricsFill").addEventListener("click", async () => {
    if ($("btnLyricsFill").textContent === "停止补全") {
      showFillStatus(await call("library", { action: "lyrics-stop" }));
      return;
    }
    try {
      const status = await call("library", { action: "lyrics-status" });
      if (!status.without) {
        toast("所有歌曲都已有歌词", "i-lyrics");
        return;
      }
      const retry = confirm(`${status.without} 首歌曲没有歌词文件。将在 TIDAL、LRCLIB 和网易云中按歌名、艺人和时长查找，保存为同名 .lrc。\n\n之前没找到的歌曲也再找一次吗？（取消 = 只找新的）`);
      showFillStatus(await call("library", { action: "lyrics-fill", retry }));
    } catch (err) {
      toast(err.message, "i-trash");
    }
  });

  $("btnLyricsMissing").addEventListener("click", () => {
    lyricsMissingOnly = !lyricsMissingOnly;
    $("btnLyricsMissing").setAttribute("aria-pressed", String(lyricsMissingOnly));
    if ($("btnLibTools")) {
      $("btnLibTools").style.borderColor = lyricsMissingOnly ? "var(--accent)" : "";
      $("btnLibTools").style.color = lyricsMissingOnly ? "var(--accent)" : "";
    }
    if ($("libToolsMenu")) $("libToolsMenu").hidden = true;
    loadLibrary();
  });


  // --- Downloads (the device's download tasks) ---
  const DL_ACTIVE = new Set(["queued", "preparing", "transferring", "waiting"]);
  const DL_RUNNING = new Set(["transferring", "preparing"]);
  const DL_LABELS = { queued: "排队中", preparing: "准备中", transferring: "下载中", waiting: "等待网络",
    complete: "已完成", failed: "失败", cancelled: "已取消" };

  function dlJobRank(job) {
    if (job.state === "transferring") return 0;
    if (job.state === "preparing") return 1;
    if (job.state === "queued" || job.state === "waiting") return 2;
    if (job.state === "failed" || job.state === "cancelled") return 3;
    return 4;
  }

  function dlJobPriority(job) {
    return job.state === "queued" ? (Number(job.priority) || 0) : 0;
  }

  function dlGroupRank(members) {
    let best = 4;
    for (const job of members) {
      const rank = dlJobRank(job);
      if (rank < best) best = rank;
      if (best === 0) break;
    }
    return best;
  }

  function dlGroupPriority(members) {
    let best = 0;
    for (const job of members) {
      const pri = dlJobPriority(job);
      if (pri > best) best = pri;
    }
    return best;
  }
  // Why a download failed, as the phone classifies it ("failure"), and the fix each suggests.
  const DL_FAILURES = { quality: "音质不满足", member: "需会员或权限", unavailable: "无版权或不可用", other: "其他原因" };
  let dlFilter = "all";
  let dlLimit = webPlayerMode ? 2000 : 300;
  let dlFlatRenderCap = 250;
  let dlData = null;
  let dlBusy = false;
  let dlPendingReload = false;
  let dlTimer = null;
  const dlSelected = new Set();

  function dlMatches(job) {
    if (dlFilter === "active") return DL_ACTIVE.has(job.state);
    if (dlFilter === "failed") return job.state === "failed" || job.state === "cancelled";
    if (dlFilter === "complete") return job.state === "complete";
    return true;
  }

  function mb(bytes) {
    return (bytes / 1048576).toFixed(1);
  }

  function dlStatus(job) {
    const label = DL_LABELS[job.state] || job.state;
    if (job.state === "transferring" && job.total > 0) {
      return `${label} · ${Math.floor(job.bytes * 100 / job.total)}% · ${mb(job.bytes)} / ${mb(job.total)} MB`;
    }
    if (job.state === "failed") {
      const kind = DL_FAILURES[job.failure];
      return `${label}${kind ? `（${kind}）` : ""}：${job.error || "未知错误"}`;
    }
    if (job.state === "complete") return [label, job.resolution, job.total > 0 ? `${mb(job.total)} MB` : ""].filter(Boolean).join(" · ");
    return job.error && job.state === "waiting" ? `${label}：${job.error}` : label;
  }

  let dlAutoRefresh = true;
  try { dlAutoRefresh = localStorage.getItem("dl-auto-refresh") !== "0"; } catch (_) {}

  function syncDlAutoRefreshBtn() {
    const btn = $("btnDlAutoRefresh");
    if (!btn) return;
    btn.setAttribute("aria-pressed", String(dlAutoRefresh));
    const txt = $("dlAutoRefreshText");
    if (txt) txt.textContent = dlAutoRefresh ? "自动刷新: 开" : "自动刷新: 关";
  }

  function scheduleDownloads() {
    clearTimeout(dlTimer);
    dlTimer = null;
    if (!dlAutoRefresh) return;
    const busy = Boolean(lastState?.downloadsActive) || Boolean(dlData && dlData.jobs.some(job => DL_ACTIVE.has(job.state)));
    if (document.hidden && !busy) return;
    // 进行中任务：在下载管理页 1.2s 高频刷新实时速率与进度条，后台 3.5s 刷新角标；
    // 空闲时若停留在 Web 端下载管理页，每 3.5s 轻量轮询以便实时感知 MCP / 跨端新增任务。
    const watchIdleView = isStreamingServerMode() && activeView === "downloads" && !document.hidden;
    if (!busy && !watchIdleView) return;
    const delay = busy
      ? (activeView === "downloads" ? (isStreamingServerMode() ? 1200 : 2000) : 3500)
      : 3500;
    dlTimer = setTimeout(() => loadDownloads(), delay);
  }

  async function downloadsCall(action, fields = {}) {
    if (Array.isArray(fields.ids) && fields.ids.length > 80) {
      const allIds = fields.ids;
      let lastReply = null;
      let totalSkipped = 0;
      let totalQueued = 0;
      let totalRepaired = 0;
      for (let i = 0; i < allIds.length; i += 80) {
        const chunk = allIds.slice(i, i + 80);
        lastReply = await call("downloads", { action, limit: dlLimit, ...fields, ids: chunk });
        if (lastReply) {
          totalSkipped += lastReply.skipped || 0;
          totalQueued += lastReply.queued || 0;
          totalRepaired += lastReply.repaired || 0;
        }
      }
      return lastReply ? { ...lastReply, skipped: totalSkipped, queued: totalQueued, repaired: totalRepaired } : {};
    }
    return call("downloads", { action, limit: dlLimit, ...fields });
  }

  async function loadDownloads(reply) {
    if (!reply && dlBusy) {
      dlPendingReload = true;
      return;
    }
    try {
      if (!reply) {
        dlBusy = true;
        reply = await downloadsCall("list");
      }
      dlData = { ...reply, jobs: reply.jobs || [] };
      if (reply.settings && typeof syncWebDownloadSettingsUI === "function") {
        syncWebDownloadSettingsUI(reply.settings);
      }
      trackSpeeds(dlData.jobs);
      renderDownloads();
    } catch (err) {
      if (activeView === "downloads") {
        $("dlSummary").textContent = `读取下载任务失败：${err.message}`;
      }
    } finally {
      dlBusy = false;
      if (dlPendingReload) {
        dlPendingReload = false;
        setTimeout(() => loadDownloads(), 150);
      } else {
        scheduleDownloads();
      }
    }
  }

  // Download speed of each running task, from the bytes between two refreshes.
  const dlSpeeds = new Map();
  const dlInfo = new Map();
  const dlExpanded = new Set();
  const dlGroupOpen = new Map();
  let dlGrouped = true;
  try { dlGrouped = localStorage.getItem("dl-grouped") !== "0"; } catch (_) {}

  function trackSpeeds(jobs) {
    const now = performance.now();
    const seen = new Set();
    for (const job of jobs) {
      if (job.state !== "transferring") continue;
      seen.add(job.id);
      const prev = dlSpeeds.get(job.id);
      let rate = null;
      if (prev && job.bytes >= prev.bytes && now - prev.at > 300) {
        const instant = (job.bytes - prev.bytes) / ((now - prev.at) / 1000);
        rate = prev.rate == null ? instant : prev.rate * 0.5 + instant * 0.5;
      } else if (prev) rate = prev.rate;
      dlSpeeds.set(job.id, { bytes: job.bytes, at: now, rate });
    }
    for (const id of [...dlSpeeds.keys()]) if (!seen.has(id)) dlSpeeds.delete(id);
  }

  function speedText(rate) {
    if (rate == null) return "";
    return rate >= 1048576 ? `${(rate / 1048576).toFixed(1)} MB/s` : `${Math.round(rate / 1024)} KB/s`;
  }

  function sizeText(bytes) {
    if (!(bytes > 0)) return "";
    return bytes >= 1073741824 ? `${(bytes / 1073741824).toFixed(2)} GB` : `${mb(bytes)} MB`;
  }

  function durationText(seconds) {
    if (!(seconds > 0)) return "";
    const s = Math.round(seconds);
    return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
  }

  function dlStageLabel(job) {
    if (job.state === "preparing") return "准备解析中";
    if (job.state === "transferring") {
      if (job.stage === "uploading") return "上传入库中";
      if (job.stage === "tagging") return "写入标签中";
      if (job.stage === "remuxing") return "封装无损中";
      return "下载中";
    }
    return DL_LABELS[job.state] || job.state;
  }

  function dlJobSpeed(job) {
    if (job.state !== "transferring") return null;
    if (job.stage && job.stage !== "downloading" && job.stage !== "uploading") return null;
    if (Number(job.speedBps) > 0) return Number(job.speedBps);
    const local = dlSpeeds.get(job.id)?.rate;
    return local != null && local > 0 ? local : null;
  }

  function dlProgressText(job) {
    const rate = dlJobSpeed(job);
    const parts = [];
    if (job.total > 0) {
      parts.push(`${Math.min(100, Math.max(0, Math.round(job.bytes * 100 / job.total)))}%`, `${mb(job.bytes)} / ${mb(job.total)} MB`);
    } else if (job.bytes > 0) parts.push(`已下载 ${mb(job.bytes)} MB`);
    if (rate != null) parts.push(speedText(rate));
    if (rate > 0 && job.total > job.bytes) parts.push(`剩余 ${durationText((job.total - job.bytes) / rate)}`);
    return parts.join(" · ");
  }

  function dlStatusText(job) {
    if (job.state === "transferring") {
      const progress = dlProgressText(job);
      const lbl = dlStageLabel(job);
      return progress ? `${lbl} · ${progress}` : lbl;
    }
    if (job.state === "queued" && Number(job.priority) > 0) return "排队中 · 已置顶";
    return dlStatus(job);
  }

  function dlDetails(job) {
    const info = dlInfo.get(job.id);
    const box = document.createElement("dl");
    box.className = "dl-details";
    const add = (label, value) => {
      if (value === undefined || value === null || value === "") return;
      const dt = document.createElement("dt");
      dt.textContent = label;
      const dd = document.createElement("dd");
      dd.textContent = String(value);
      box.append(dt, dd);
    };
    if (!info) {
      add("详情", "正在读取…");
      return box;
    }
    if (info.error && !info.id) {
      add("详情", info.error);
      return box;
    }
    const ext = (info.name || "").includes(".") ? info.name.split(".").pop().toUpperCase() : "";
    const sample = info.sampleRate ? `${info.bitDepth ? info.bitDepth + " bit / " : ""}${(info.sampleRate / 1000).toFixed(1)} kHz` : "";
    add("版本", info.version);
    add("文件名", info.exists === false ? "文件已不存在" : info.name);
    add("位置", info.path);
    add("保存目录", info.folder);
    add("格式", [ext, info.mime].filter(Boolean).join(" · "));
    add("码率", info.bitrate ? `${Math.round(info.bitrate / 1000)} kbps` : "");
    add("采样", sample);
    add("时长", durationText(info.duration));
    add("大小", sizeText(info.size || (info.total > 0 ? info.total : 0)));
    add("下载音质", [info.resolution, info.verifiedLossless ? "已校验无损" : "", info.adopted ? "使用手机上已有的文件" : ""].filter(Boolean).join(" · "));
    add("专辑", [info.album, info.albumArtist].filter(Boolean).join(" · "));
    add("曲目", info.number ? `${info.volumes > 1 ? `第 ${info.disc} 碟 ` : ""}第 ${info.number} 首` : "");
    add("发行", info.date);
    add("来源", `${info.source} · 曲目 ${info.track}`);
    if (info.error) add("错误", info.error);
    if (info.attempts > 1) add("尝试次数", info.attempts);
    return box;
  }

  async function loadDownloadInfo(id) {
    try {
      const reply = await downloadsCall("info", { ids: [id] });
      dlInfo.set(id, reply.info);
    } catch (err) {
      dlInfo.set(id, { error: err.message });
    }
    renderDownloads();
  }

  const dlTrackDOM = new Map();
  const dlGroupDOM = new Map();

  function createDlTrackRow(job) {
    const li = document.createElement("li");
    li.className = "dl-track-row";
    li.dataset.id = job.id;

    const box = document.createElement("input");
    box.type = "checkbox";
    box.setAttribute("aria-label", "选择曲目");
    box.addEventListener("change", () => {
      if (box.checked) dlSelected.add(job.id); else dlSelected.delete(job.id);
      renderBatchBar();
    });
    li.appendChild(box);

    const thumb = document.createElement("div");
    thumb.className = "dl-track-thumb";
    const img = document.createElement("img");
    img.alt = "";
    img.hidden = true;
    thumb.appendChild(img);
    li.appendChild(thumb);

    const main = document.createElement("div");
    main.className = "dl-track-main";
    main.title = "查看文件技术信息";

    const header = document.createElement("div");
    header.className = "dl-track-header";
    const title = document.createElement("span");
    title.className = "dl-track-title";
    header.appendChild(title);
    const version = document.createElement("span");
    version.className = "dl-version";
    version.hidden = true;
    header.appendChild(version);
    main.appendChild(header);

    const sub = document.createElement("div");
    sub.className = "dl-track-sub";
    const sourcePill = document.createElement("span");
    sourcePill.className = "dl-pill";
    sub.appendChild(sourcePill);
    const qualityPill = document.createElement("span");
    qualityPill.className = "dl-pill";
    qualityPill.hidden = true;
    sub.appendChild(qualityPill);
    const meta = document.createElement("span");
    sub.appendChild(meta);
    main.appendChild(sub);

    const status = document.createElement("div");
    status.className = "dl-status-line";
    main.appendChild(status);

    const streamBar = document.createElement("div");
    streamBar.className = "dl-stream-bar";
    streamBar.hidden = true;
    const streamFill = document.createElement("div");
    streamFill.className = "dl-stream-fill";
    streamBar.appendChild(streamFill);
    main.appendChild(streamBar);

    main.addEventListener("click", () => {
      if (dlExpanded.has(job.id)) dlExpanded.delete(job.id);
      else {
        dlExpanded.add(job.id);
        loadDownloadInfo(job.id);
      }
      renderDownloads();
    });
    li.appendChild(main);

    const actions = document.createElement("div");
    actions.className = "dl-track-actions";
    li.appendChild(actions);

    return { root: li, box, thumb, img, title, version, sourcePill, qualityPill, meta, status, streamBar, streamFill, actions, detailsBox: null, lastState: null };
  }

  function updateDlTrackRow(record, job, isGrouped) {
    if (record.box.checked !== dlSelected.has(job.id)) {
      record.box.checked = dlSelected.has(job.id);
    }
    const displayTitle = job.title || `曲目 ${job.track}`;
    if (record.title.textContent !== displayTitle) record.title.textContent = displayTitle;

    if (job.version && !displayTitle.includes(job.version)) {
      record.version.textContent = ` (${job.version})`;
      record.version.hidden = false;
    } else {
      record.version.hidden = true;
    }

    const coverUrl = job.cover ? getArtworkUrl(job.cover, 120) : (job.track && job.source === "本地音乐" ? `/api/artwork/${job.track}` : "");
    applyArtwork(record.thumb, record.img, coverUrl, job.title || job.artist);

    const srcName = job.source || "TIDAL";
    if (record.sourcePill.textContent !== srcName) {
      record.sourcePill.textContent = srcName;
      record.sourcePill.className = "dl-pill " + (srcName === "网易云" ? "dl-pill-source-netease" : "dl-pill-source-tidal");
    }

    const qual = (job.resolution && job.state !== "complete" ? job.resolution : job.quality) || "";
    if (record.qualityPill.textContent !== qual) {
      record.qualityPill.textContent = qual;
      record.qualityPill.hidden = !qual;
      if (qual.includes("Hi-Res") || qual.includes("HI_RES") || qual.includes("192") || qual.includes("96")) {
        record.qualityPill.className = "dl-pill dl-pill-quality-hires";
      } else if (qual.includes("无损") || qual.includes("LOSSLESS") || qual.includes("FLAC")) {
        record.qualityPill.className = "dl-pill dl-pill-quality-lossless";
      } else {
        record.qualityPill.className = "dl-pill dl-pill-quality-standard";
      }
    }

    const parts = [job.artist, isGrouped ? "" : job.album].filter(Boolean);
    const metaText = parts.join(" · ");
    if (record.meta.textContent !== metaText) record.meta.textContent = metaText;

    const st = dlStatusText(job);
    if (record.status.textContent !== st) record.status.textContent = st;
    const statusCls = "dl-status-line " + (job.state || "");
    if (record.status.className !== statusCls) record.status.className = statusCls;

    if (job.state === "transferring" && job.total > 0) {
      record.streamBar.hidden = false;
      const pct = Math.min(100, Math.max(0, job.bytes * 100 / job.total));
      record.streamFill.style.width = pct + "%";
    } else {
      record.streamBar.hidden = true;
    }

    if (record.lastState !== job.state) {
      record.actions.replaceChildren();
      const btn = (label, action, cls = "ghost") => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = cls;
        b.textContent = label;
        b.addEventListener("click", e => {
          e.stopPropagation();
          downloadAction(action, [job.id]);
        });
        record.actions.appendChild(b);
      };
      if (DL_ACTIVE.has(job.state)) {
        if (job.state === "queued") {
          const pin = document.createElement("button");
          pin.type = "button";
          pin.className = "ghost";
          pin.textContent = "置顶";
          pin.title = "优先下载此曲目";
          pin.addEventListener("click", e => {
            e.stopPropagation();
            prioritizeDownload(job.id, "");
          });
          record.actions.appendChild(pin);
        }
        btn("取消", "cancel");
      } else {
        if (job.state !== "complete") btn("重试", "retry");
        if (job.state !== "complete" && job.canLower) btn("降低音质", "lower");
        if (job.state !== "complete") btn(job.source === "网易云" ? "改用 TIDAL" : "改用网易云", "fallback");
        btn("移除", "remove", "ghost danger-text");
      }
      record.lastState = job.state;
    }

    if (dlExpanded.has(job.id)) {
      if (!record.detailsBox) {
        record.detailsBox = dlDetails(job);
        record.root.appendChild(record.detailsBox);
      }
    } else if (record.detailsBox) {
      record.detailsBox.remove();
      record.detailsBox = null;
    }
  }

  function createDlGroupRow(groupKey) {
    const li = document.createElement("li");
    li.className = "dl-group-card";
    li.dataset.group = groupKey;

    const header = document.createElement("div");
    header.className = "dl-group-header";

    const box = document.createElement("input");
    box.type = "checkbox";
    box.setAttribute("aria-label", "选择整张专辑");
    box.addEventListener("click", e => e.stopPropagation());
    header.appendChild(box);

    const thumb = document.createElement("div");
    thumb.className = "dl-group-thumb";
    const img = document.createElement("img");
    img.alt = "";
    img.hidden = true;
    thumb.appendChild(img);
    header.appendChild(thumb);

    const info = document.createElement("div");
    info.className = "dl-group-info";
    const title = document.createElement("div");
    title.className = "dl-group-title";
    info.appendChild(title);
    const sub = document.createElement("div");
    sub.className = "dl-group-sub";
    info.appendChild(sub);

    const metaBar = document.createElement("div");
    metaBar.className = "dl-group-meta-bar";
    const progressBar = document.createElement("div");
    progressBar.className = "dl-group-progress-bar";
    const progressFill = document.createElement("div");
    progressFill.className = "dl-group-progress-fill";
    progressBar.appendChild(progressFill);
    metaBar.appendChild(progressBar);
    const count = document.createElement("span");
    count.className = "dl-group-count";
    metaBar.appendChild(count);
    info.appendChild(metaBar);
    header.appendChild(info);

    const actions = document.createElement("div");
    actions.className = "dl-group-actions";
    header.appendChild(actions);

    const chevron = document.createElement("div");
    chevron.className = "dl-chevron-btn";
    chevron.innerHTML = `<svg class="icon"><use href="#i-chevron-down"/></svg>`;
    header.appendChild(chevron);

    li.appendChild(header);

    const memberList = document.createElement("ul");
    memberList.className = "dl-group-members";
    li.appendChild(memberList);

    header.addEventListener("click", e => {
      if (e.target.tagName === "INPUT" || e.target.tagName === "BUTTON" || e.target.closest("button")) return;
      const curOpen = !li.classList.contains("closed");
      dlGroupOpen.set(groupKey, !curOpen);
      renderDownloads();
    });

    return { root: li, header, box, thumb, img, title, sub, progressFill, count, actions, chevron, memberList, lastActionSig: "" };
  }

  function updateDlGroupRow(record, groupKey, members, album = members) {
    // Progress counts the whole album, also while a filter shows only some of its songs.
    const done = album.filter(j => j.state === "complete").length;
    const running = album.filter(j => DL_ACTIVE.has(j.state));
    const failed = album.filter(j => j.state === "failed" || j.state === "cancelled");
    const batch = (album[0] && album[0].batch) || "";
    const rate = running.reduce((sum, j) => sum + (dlJobSpeed(j) || 0), 0);
    const open = dlGroupOpen.has(groupKey) ? dlGroupOpen.get(groupKey) : (running.length > 0 || failed.length > 0);

    record.root.classList.toggle("closed", !open);

    const groupTitle = (album[0] && album[0].album) || "单曲集";
    if (record.title.textContent !== groupTitle) record.title.textContent = groupTitle;

    const first = members[0] || {};
    const kinds = {};
    for (const job of failed) if (job.failure) kinds[job.failure] = (kinds[job.failure] || 0) + 1;
    const reasons = Object.entries(kinds).map(([kind, n]) => `${n} 首${DL_FAILURES[kind] || kind}`).join("、");
    const stateKey = `${groupKey}#${done}#${failed.length}`;
    if (batch && !running.length) autoCheckAlbum(batch, stateKey);
    const checked = batch && !running.length ? albumCheckText(dlAlbumChecks.get(stateKey)) : "";
    const subText = [first.artist || "", `${album.length} 首曲目`, reasons ? `未完成：${reasons}` : "", checked].filter(Boolean).join(" · ");
    if (record.sub.textContent !== subText) record.sub.textContent = subText;

    const coverJob = members.find(j => j.cover);
    const coverUrl = coverJob ? getArtworkUrl(coverJob.cover, 160) : "";
    applyArtwork(record.thumb, record.img, coverUrl, groupTitle || first.artist);

    const pct = album.length ? Math.round(done * 100 / album.length) : 0;
    record.progressFill.style.width = pct + "%";

    const metaParts = [`${done} / ${album.length} 完成`, running.length ? `进行中 ${running.length}` : "", failed.length ? `失败 ${failed.length}` : "", rate > 0 ? speedText(rate) : ""].filter(Boolean);
    const countText = metaParts.join(" · ");
    if (record.count.textContent !== countText) record.count.textContent = countText;

    const allChecked = members.length > 0 && members.every(j => dlSelected.has(j.id));
    if (record.box.checked !== allChecked) record.box.checked = allChecked;
    record.box.onchange = () => {
      members.forEach(j => record.box.checked ? dlSelected.add(j.id) : dlSelected.delete(j.id));
      renderBatchBar();
      renderDownloads();
    };

    const queued = album.filter(j => j.state === "queued");
    const lowerable = failed.filter(j => j.failure === "quality" && j.canLower);
    const elsewhere = failed.filter(j => j.failure === "member" || j.failure === "unavailable");
    const sig = `${failed.length}:${running.length}:${queued.length}:${batch}:${done === album.length}:${lowerable.length}:${elsewhere.length}`;
    if (record.lastActionSig !== sig) {
      record.actions.replaceChildren();
      const btn = (label, action, ids, cls = "ghost") => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = cls;
        b.textContent = label;
        b.addEventListener("click", e => {
          e.stopPropagation();
          downloadAction(action, ids);
        });
        record.actions.appendChild(b);
      };
      if (batch && queued.length) {
        const pin = document.createElement("button");
        pin.type = "button";
        pin.className = "ghost";
        pin.textContent = "专辑置顶";
        pin.title = "优先下载此专辑";
        pin.addEventListener("click", e => {
          e.stopPropagation();
          prioritizeDownload("", batch);
        });
        record.actions.appendChild(pin);
      }
      if (failed.length) btn("重试失败", "retry", failed.map(j => j.id));
      if (lowerable.length) btn(`降低音质 ${lowerable.length} 首`, "lower", lowerable.map(j => j.id));
      if (elsewhere.length) btn(`改用其他音源 ${elsewhere.length} 首`, "fallback", elsewhere.map(j => j.id));
      if (running.length) btn("全部取消", "cancel", running.map(j => j.id));
      if (batch && !running.length) {
        const check = document.createElement("button");
        check.type = "button";
        check.className = "ghost";
        check.textContent = "检查";
        check.title = "检查专辑是否完整，并一键修复";
        check.addEventListener("click", e => {
          e.stopPropagation();
          checkAlbumNow(batch, groupTitle);
        });
        record.actions.appendChild(check);
      }
      if (!running.length) btn("移除", "remove", album.map(j => j.id), "ghost danger-text");
      record.lastActionSig = sig;
    }

    if (open) {
      members.sort((a, b) => (a.order ?? 0) - (b.order ?? 0));
      for (let i = 0; i < members.length; i++) {
        const job = members[i];
        let itemRec = dlTrackDOM.get(job.id);
        if (!itemRec) {
          itemRec = createDlTrackRow(job);
          dlTrackDOM.set(job.id, itemRec);
        }
        updateDlTrackRow(itemRec, job, true);
        if (record.memberList.children[i] !== itemRec.root) {
          record.memberList.insertBefore(itemRec.root, record.memberList.children[i] || null);
        }
      }
      while (record.memberList.children.length > members.length) {
        record.memberList.lastElementChild.remove();
      }
    }
  }

  function renderDownloads() {
    if (!dlData) return;
    const jobs = dlData.jobs;
    const cts = dlData.counts || null;
    const active = cts ? cts.active : jobs.filter(job => DL_ACTIVE.has(job.state)).length;
    const failed = cts ? cts.failed : jobs.filter(job => job.state === "failed" || job.state === "cancelled").length;
    const done = cts ? cts.complete : jobs.filter(job => job.state === "complete").length;
    const total = cts ? cts.all : (dlData.total ?? jobs.length);

    $("dlNavBadge").hidden = active === 0;
    $("dlNavBadge").textContent = String(active);
    if ($("dlMobBadge")) {
      $("dlMobBadge").hidden = active === 0;
      $("dlMobBadge").textContent = String(active);
    }
    if (activeView !== "downloads") return;

    const known = new Set(jobs.map(job => job.id));
    for (const id of [...dlSelected]) if (!known.has(id)) dlSelected.delete(id);
    for (const id of [...dlExpanded]) if (!known.has(id)) dlExpanded.delete(id);

    const parallel = $("dlParallel");
    const max = dlData.maxParallel || 5;
    if (parallel.options.length !== max) {
      parallel.innerHTML = Array.from({ length: max }, (_, i) => `<option value="${i + 1}">${i + 1} 首</option>`).join("");
    }
    if (document.activeElement !== parallel) parallel.value = String(dlData.parallel || 1);
    $("btnDlGroup").setAttribute("aria-pressed", String(dlGrouped));
    if ($("dlGroupBtnText")) $("dlGroupBtnText").textContent = dlGrouped ? "专辑分组" : "单曲平铺";

    if ($("dlBadgeAll")) $("dlBadgeAll").textContent = String(total);
    if ($("dlBadgeActive")) $("dlBadgeActive").textContent = String(active);
    if ($("dlBadgeFailed")) $("dlBadgeFailed").textContent = String(failed);
    if ($("dlBadgeComplete")) $("dlBadgeComplete").textContent = String(done);

    if ($("dlOverallCount")) $("dlOverallCount").textContent = `${done} / ${total} 完成`;
    const pct = total > 0 ? Math.round(done * 100 / total) : 0;
    if ($("dlOverallPercent")) $("dlOverallPercent").textContent = `${pct}%`;
    if ($("dlOverallFill")) $("dlOverallFill").style.width = `${pct}%`;

    if ($("btnDlRetryAllFailed")) $("btnDlRetryAllFailed").hidden = failed === 0;

    const hasTransferring = jobs.some(job => job.state === "transferring" || job.state === "preparing");
    const rate = jobs.reduce((sum, job) => sum + (dlJobSpeed(job) || 0), 0) || Number(dlData.speedBps || 0);
    const speedBadge = $("dlSpeedBadge");
    const speedTextEl = $("dlSpeedText");
    if (speedBadge && speedTextEl) {
      if (rate > 0) {
        speedBadge.classList.add("active");
        speedTextEl.textContent = speedText(rate);
      } else if (hasTransferring) {
        speedBadge.classList.add("active");
        speedTextEl.textContent = "正在下载传输…";
      } else if (active > 0) {
        speedBadge.classList.add("active");
        speedTextEl.textContent = "排队准备中";
      } else {
        speedBadge.classList.remove("active");
        speedTextEl.textContent = "空闲";
      }
    }

    const list = $("dlList");
    const shown = jobs.filter(dlMatches);
    $("btnDlMore").hidden = !((total > jobs.length && dlLimit < 5000) || (!dlGrouped && shown.length > dlFlatRenderCap));

    if (!shown.length) {
      list.replaceChildren();
      const li = document.createElement("li");
      li.style.cssText = "text-align:center; padding:40px; color:var(--muted); list-style:none;";
      li.textContent = jobs.length ? "没有符合条件的任务" : "暂无下载任务";
      list.appendChild(li);
      renderBatchBar();
      return;
    }

    // If placeholder is present, clear it
    if (list.firstElementChild && !list.firstElementChild.dataset.id && !list.firstElementChild.dataset.group) {
      list.replaceChildren();
    }

    if (dlGrouped) {
      // Group by album
      // A downloaded album is one group (its "batch"); other songs group by album title.
      const groupKey = job => job.batch ? `b:${job.batch}` : `a:${job.album || ""}`;
      const everyone = new Map();
      for (const job of jobs) {
        const key = groupKey(job);
        if (!everyone.has(key)) everyone.set(key, []);
        everyone.get(key).push(job);
      }
      const groups = new Map();
      for (const job of shown) {
        const key = groupKey(job);
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(job);
      }
      const groupEntries = [...groups.entries()].map(([key, members], order) => ({
        key,
        members: members.map((job, idx) => ({ job, idx }))
          .sort((a, b) => (dlJobRank(a.job) - dlJobRank(b.job))
            || (dlJobPriority(b.job) - dlJobPriority(a.job))
            || (a.idx - b.idx))
          .map(x => x.job),
        rank: dlGroupRank(members),
        priority: dlGroupPriority(members),
        order,
      }));
      groupEntries.sort((a, b) => (a.rank - b.rank) || (b.priority - a.priority) || (a.order - b.order));
      for (let i = 0; i < groupEntries.length; i++) {
        const { key, members } = groupEntries[i];
        let groupRec = dlGroupDOM.get(key);
        if (!groupRec) {
          groupRec = createDlGroupRow(key);
          dlGroupDOM.set(key, groupRec);
        }
        updateDlGroupRow(groupRec, key, members, everyone.get(key) || members);
        if (list.children[i] !== groupRec.root) {
          list.insertBefore(groupRec.root, list.children[i] || null);
        }
      }
      while (list.children.length > groupEntries.length) {
        list.lastElementChild.remove();
      }
    } else {
      const ordered = shown.map((job, idx) => ({ job, idx }))
        .sort((a, b) => (dlJobRank(a.job) - dlJobRank(b.job))
          || (dlJobPriority(b.job) - dlJobPriority(a.job))
          || (a.idx - b.idx))
        .map(x => x.job)
        .slice(0, dlFlatRenderCap);
      for (let i = 0; i < ordered.length; i++) {
        const job = ordered[i];
        let itemRec = dlTrackDOM.get(job.id);
        if (!itemRec) {
          itemRec = createDlTrackRow(job);
          dlTrackDOM.set(job.id, itemRec);
        }
        updateDlTrackRow(itemRec, job, false);
        if (list.children[i] !== itemRec.root) {
          list.insertBefore(itemRec.root, list.children[i] || null);
        }
      }
      while (list.children.length > ordered.length) {
        list.lastElementChild.remove();
      }
    }

    renderBatchBar();
    restoreScrollForView("downloads");
  }

  function renderBatchBar() {
    $("dlBatchBar").hidden = dlSelected.size === 0;
    $("dlSelCount").textContent = `已选 ${dlSelected.size} 项`;
  }

  async function prioritizeDownload(id, batch) {
    try {
      const fields = batch ? { batch } : { ids: [id] };
      const reply = await downloadsCall("prioritize", fields);
      const moved = reply.prioritized || 0;
      toast(moved > 0 ? `已置顶 ${moved} 首，将优先下载` : "没有排队中的下载", "i-download");
      loadDownloads(reply);
    } catch (err) {
      const old = /无效的下载操作/.test(err.message) ? "：手机上的听音室版本较旧，请先更新" : `：${err.message}`;
      toast(`置顶失败${old}`, "i-trash");
    }
  }

  async function downloadAction(action, ids) {
    const names = { cancel: "取消", retry: "重试", remove: "移除", lower: "降低音质重试", fallback: "改用其他音源" };
    const capped = ids.slice(0, action === "fallback" ? 100 : 2000);
    if (action === "fallback") toast(`正在另一音源查找 ${capped.length} 首…`, "i-download");
    try {
      const reply = await downloadsCall(action, { ids: capped });
      if (reply.fallback) {
        toast(reply.fallback.summary, "i-download");
      } else {
        const skipped = reply.skipped ? `，${reply.skipped} 项未处理${action === "lower" ? "（已是最低音质或未连接音源）" : "（正在下载的任务需先取消）"}` : "";
        toast(`已${names[action]} ${capped.length - (reply.skipped || 0)} 项${skipped}`, "i-download");
      }
      if (action === "remove") capped.forEach(id => dlSelected.delete(id));
      loadDownloads(reply);
    } catch (err) {
      const old = /无效的下载操作/.test(err.message) ? "：手机上的听音室版本较旧，请先更新" : `：${err.message}`;
      toast(`${names[action]}失败${old}`, "i-trash");
    }
  }

  // Ask the phone what an album, playlist or artist download would do, then start it.
  async function previewAndDownload(what, fields) {
    toast("正在读取曲目信息…");
    let preview = null;
    try {
      preview = (await call("downloads", { action: "preview", quality: "BEST", ...fields })).preview || null;
    } catch (err) {
      // Phones from before previews download straight away.
      if (!/无效的下载操作/.test(err.message)) {
        toast(`下载失败：${err.message}`, "i-trash");
        return;
      }
    }
    const start = async skipUnavailable => {
      toast(webPlayerMode ? "正在加入无损下载队列…" : "正在向手机发送下载请求…");
      try {
        const res = await call("download", { quality: "BEST", ...fields, ...(skipUnavailable ? { skipUnavailable: true } : {}) });
        const skipped = res.skipped ? `，${res.skipped} 首已在下载队列或已下载` : "";
        toast(`已添加${what}：${res.queued ?? 0} 首${skipped}`, "i-music");
        if (res.jobs) loadDownloads(res);
      } catch (err) {
        toast(`下载失败：${err.message}`, "i-trash");
      }
    };
    if (!preview) return start(false);
    const failing = (preview.unavailable || []).length;
    const lead = $("customModalLead");
    lead.style.whiteSpace = "pre-line";
    const old = document.getElementById("dlPreviewSkip");
    if (old) old.remove();
    let skip = null;
    if (failing > 0 && preview.queue > failing) {
      const label = document.createElement("label");
      label.id = "dlPreviewSkip";
      label.style.cssText = "display:flex; gap:8px; align-items:center; margin-top:12px; cursor:pointer;";
      skip = document.createElement("input");
      skip.type = "checkbox";
      label.append(skip, document.createTextNode(`跳过可能失败的 ${failing} 首`));
      lead.after(label);
    }
    const cleanup = () => { const el = document.getElementById("dlPreviewSkip"); if (el) el.remove(); };
    $("btnCustomModalCancel").addEventListener("click", cleanup, { once: true });
    openConfirmModal(`下载${what}`, preview.summary || "", () => {
      const skipping = !!(skip && skip.checked);
      cleanup();
      start(skipping);
    });
  }

  // Completeness of finished albums, checked once per state on the phone. Keyed like the groups.
  const dlAlbumChecks = new Map();
  const dlAlbumChecking = new Set();

  function albumCheckText(check) {
    if (!check) return "";
    return check.ok ? "✓ 完整，标签与封面齐全" : `需要处理：${(check.summary || "").replace(/\n/g, " · ")}`;
  }

  function autoCheckAlbum(batch, stateKey) {
    if (!batch || dlAlbumChecks.has(stateKey) || dlAlbumChecking.has(stateKey)) return;
    dlAlbumChecking.add(stateKey);
    call("downloads", { action: "album-check", batch })
      .then(res => { dlAlbumChecks.set(stateKey, res.check || null); renderDownloads(); })
      .catch(() => dlAlbumChecks.set(stateKey, null))
      .finally(() => dlAlbumChecking.delete(stateKey));
  }

  async function checkAlbumNow(batch, title) {
    try {
      const { check } = await call("downloads", { action: "album-check", batch });
      if (!check) return;
      if (!check.repairable) {
        openConfirmModal(`检查 · ${title}`, check.summary || "", null);
        return;
      }
      $("customModalLead").style.whiteSpace = "pre-line";
      openConfirmModal(`检查 · ${title}`, `${check.summary}\n\n点「确认」一键修复：重新下载缺失和失败的歌曲，补全标签、封面和歌词。`, async () => {
        try {
          const res = await call("downloads", { action: "album-repair", batch, limit: dlLimit });
          toast(`正在修复 ${res.repaired || 0} 首`, "i-download");
          loadDownloads(res);
        } catch (err) {
          toast(`修复失败：${err.message}`, "i-trash");
        }
      });
    } catch (err) {
      toast(/无效的下载操作/.test(err.message) ? "手机上的听音室版本较旧，请先更新" : `检查失败：${err.message}`, "i-trash");
    }
  }

  $("tabNavDownloads").addEventListener("click", () => showView("downloads"));
  $("btnDlRefresh").addEventListener("click", () => {
    invalidateRemoteCacheGroup("downloads");
    loadDownloads();
    toast("已刷新下载队列", "i-check");
  });
  syncDlAutoRefreshBtn();
  $("btnDlAutoRefresh")?.addEventListener("click", () => {
    dlAutoRefresh = !dlAutoRefresh;
    try { localStorage.setItem("dl-auto-refresh", dlAutoRefresh ? "1" : "0"); } catch (_) {}
    syncDlAutoRefreshBtn();
    if (dlAutoRefresh) {
      invalidateRemoteCacheGroup("downloads");
      loadDownloads();
      toast("已开启下载自动刷新", "i-check");
    } else {
      clearTimeout(dlTimer);
      dlTimer = null;
      toast("已暂停下载自动刷新");
    }
  });
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && dlAutoRefresh && (activeView === "downloads" || lastState?.downloadsActive)) {
      invalidateRemoteCacheGroup("downloads");
      loadDownloads();
    }
  });
  $("btnDlGroup").addEventListener("click", () => {
    dlGrouped = !dlGrouped;
    try { localStorage.setItem("dl-grouped", dlGrouped ? "1" : "0"); } catch (_) {}
    syncRouteToHash();
    renderDownloads();
  });
  $("btnDlMore").addEventListener("click", () => {
    dlFlatRenderCap += 300;
    dlLimit = Math.min(5000, dlLimit + 500);
    loadDownloads();
  });
  document.querySelectorAll("[data-dl-filter]").forEach(btn => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      dlFilter = btn.dataset.dlFilter;
      syncRouteToHash();
      renderDownloads();
    });
  });
  document.querySelectorAll("[data-dl-batch]").forEach(btn => {
    btn.addEventListener("click", () => {
      if (dlSelected.size) downloadAction(btn.dataset.dlBatch, [...dlSelected].slice(0, 2000));
    });
  });
  $("btnDlSelectAll").addEventListener("click", () => {
    (dlData ? dlData.jobs.filter(dlMatches) : []).forEach(job => dlSelected.add(job.id));
    renderDownloads();
  });
  $("btnDlSelNone").addEventListener("click", () => {
    dlSelected.clear();
    renderDownloads();
  });
  $("btnDlClear").addEventListener("click", () => {
    openConfirmModal("清除已结束任务", "从列表中清除所有已完成、失败和已取消的任务？已下载的文件会保留在手机中。", async () => {
      try {
        loadDownloads(await downloadsCall("clear"));
        toast("已清除结束的任务", "i-trash");
      } catch (err) {
        toast(`清除失败：${err.message}`, "i-trash");
      }
    });
  });
  if ($("btnDlRetryAllFailed")) {
    $("btnDlRetryAllFailed").addEventListener("click", () => {
      if (!dlData) return;
      const failedJobs = dlData.jobs.filter(j => j.state === "failed" || j.state === "cancelled");
      if (failedJobs.length) {
        downloadAction("retry", failedJobs.map(j => j.id).slice(0, 2000));
      }
    });
  }
  $("dlParallel").addEventListener("change", async e => {
    try {
      loadDownloads(await downloadsCall("parallel", { count: Number(e.target.value) }));
      toast(`同时下载 ${e.target.value} 首`, "i-download");
    } catch (err) {
      toast(`设置失败：${err.message}`, "i-trash");
    }
  });


  // --- Folder-based Files Explorer System ---
  let fileRoots = [];
  let fileCurrentRoot = null;
  let fileCurrentPath = "";
  let fileCurrentDirectoryData = { directories: [], files: [] };
  let fileCurrentTracks = [];
  let fileDirRevision = 0;

  async function loadFiles() {
    try {
      if (!fileRoots.length || (fileCurrentRoot && !fileRoots.some(r => r.id === fileCurrentRoot))) {
        const res = await call("files", { rootsOnly: true });
        fileRoots = res.folders || [];
      }
      if ((!fileCurrentRoot || !fileRoots.some(r => r.id === fileCurrentRoot)) && fileRoots.length > 0) {
        const pref = fileRoots.find(r => (r.name || "").toLowerCase().includes("external") || (r.id || "").toLowerCase().includes("external"));
        fileCurrentRoot = pref ? pref.id : fileRoots[0].id;
        fileCurrentPath = "";
      }
      renderStorageRoots();
      if (fileCurrentRoot) {
        await loadCurrentDirectory();
      }
    } catch (err) {
      toast(`读取存储根目录失败：${err.message}`, "i-trash");
    }
  }

  function renderStorageRoots() {
    const list = $("storageRootsList");
    list.replaceChildren();
    if (!fileRoots.length) {
      const empty = document.createElement("div");
      empty.className = "folder-empty";
      empty.textContent = "未找到授权存储根目录";
      list.appendChild(empty);
      return;
    }
    fileRoots.forEach(root => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "root-btn" + (root.id === fileCurrentRoot ? " active" : "");

      const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      iconSvg.setAttribute("class", "icon");
      const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
      use.setAttribute("href", "#i-folder");
      iconSvg.appendChild(use);
      btn.appendChild(iconSvg);

      const span = document.createElement("span");
      let displayName = root.name;
      if (displayName.includes("external_sd1")) {
        displayName = "外置 SD 卡 (" + displayName.split(":").pop() + ")";
      } else if (displayName.includes("primary")) {
        displayName = "内置存储 (" + displayName.split(":").pop() + ")";
      }
      span.textContent = displayName;
      btn.appendChild(span);

      btn.addEventListener("click", () => {
        if (fileCurrentRoot === root.id && fileCurrentPath === "") return;
        fileCurrentRoot = root.id;
        fileCurrentPath = "";
        syncRouteToHash();
        renderStorageRoots();
        loadCurrentDirectory();
      });
      list.appendChild(btn);
    });
  }

  function addFilePreview(parent, label, title, fields) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "ghost";
    button.textContent = label;
    const location = { root: fileCurrentRoot, path: fileCurrentPath };
    button.addEventListener("click", event => {
      event.stopPropagation();
      showFilePreview(`${label} · ${title}`, { ...location, ...fields });
    });
    parent.appendChild(button);
  }

  async function showFilePreview(title, fields) {
    const dialog = $("filePreviewDialog");
    const content = $("filePreviewContent");
    $("filePreviewTitle").textContent = title;
    content.textContent = "正在读取文件…";
    if (!dialog.open) dialog.showModal();
    const request = Symbol();
    dialog.previewRequest = request;
    try {
      const result = await call("file-directory", fields);
      if (!dialog.open || dialog.previewRequest !== request) return;
      if (typeof result.image === "string" && /^[A-Za-z0-9+/]+={0,2}$/.test(result.image)) {
        const image = document.createElement("img");
        image.src = "data:image/jpeg;base64," + result.image;
        image.alt = title;
        image.style.cssText = "display:block;max-width:100%;max-height:60vh;margin:auto";
        content.replaceChildren(image);
      } else if (typeof result.text === "string") {
        content.textContent = result.text;
      } else {
        content.textContent = "播放器未返回预览内容，请确认手机已升级。";
      }
    } catch (error) {
      if (dialog.open && dialog.previewRequest === request) content.textContent = `读取失败：${error.message}`;
    }
  }

  async function loadCurrentDirectory() {
    if (!fileCurrentRoot) return;
    const rev = ++fileDirRevision;
    $("fileSummaryText").textContent = "正在读取文件夹内容…";
    $("folderEmptyMessage").hidden = true;
    $("subfoldersGrid").replaceChildren();
    $("filesItemList").replaceChildren();
    $("folderAttachmentsList").replaceChildren();
    $("folderAttachmentsSection").hidden = true;
    $("btnPlayFolder").hidden = true;
    $("btnAddFolderToQueue").hidden = true;

    try {
      const res = await call("file-directory", { root: fileCurrentRoot, path: fileCurrentPath });
      if (rev !== fileDirRevision) return;
      fileCurrentDirectoryData = res;
      renderBreadcrumbs();
      $("subfoldersGrid").replaceChildren();
      $("filesItemList").replaceChildren();
      $("folderAttachmentsList").replaceChildren();

      const dirs = (res.directories || []).sort((a, b) => a.name.localeCompare(b.name, "zh-CN", { numeric: true }));
      const allFiles = res.files || [];
      const musicFiles = [];
      const attachmentFiles = [];

      allFiles.forEach(f => {
        if (f.attachment) attachmentFiles.push(f);
        else musicFiles.push(f);
      });
      musicFiles.sort((a, b) => a.name.localeCompare(b.name, "zh-CN", { numeric: true }));
      attachmentFiles.sort((a, b) => a.name.localeCompare(b.name, "zh-CN", { numeric: true }));
      // 若默认根目录为空且存在其他非空根目录，自动切换至有内容的根目录
      if (fileCurrentPath === "" && dirs.length === 0 && allFiles.length === 0 && fileRoots.length > 1) {
        const other = fileRoots.find(r => r.id !== fileCurrentRoot);
        if (other) {
          fileCurrentRoot = other.id;
          renderStorageRoots();
          return loadCurrentDirectory();
        }
      }

      fileCurrentTracks = musicFiles;

      // 渲染子文件夹
      $("subfoldersCount").textContent = String(dirs.length);
      $("subfoldersSection").hidden = dirs.length === 0;
      if (dirs.length > 0) {
        const fragDirs = document.createDocumentFragment();
        dirs.forEach(dir => {
          const card = document.createElement("div");
          card.className = "folder-card";
          card.title = dir.name;

          const iconDiv = document.createElement("div");
          iconDiv.className = "folder-icon";
          const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          iconSvg.setAttribute("class", "icon");
          const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
          use.setAttribute("href", "#i-folder");
          iconSvg.appendChild(use);
          iconDiv.appendChild(iconSvg);
          card.appendChild(iconDiv);

          const nameSpan = document.createElement("span");
          nameSpan.className = "folder-name";
          nameSpan.textContent = dir.name;
          card.appendChild(nameSpan);

          card.addEventListener("click", () => {
            fileCurrentPath = fileCurrentPath ? `${fileCurrentPath}/${dir.name}` : dir.name;
            syncRouteToHash();
            loadCurrentDirectory();
          });
          fragDirs.appendChild(card);
        });
        $("subfoldersGrid").appendChild(fragDirs);
      }

      // 渲染音乐文件
      $("folderTracksCount").textContent = String(musicFiles.length);
      $("folderTracksSection").hidden = musicFiles.length === 0;
      if (musicFiles.length > 0) {
        $("btnPlayFolder").hidden = false;
        $("btnAddFolderToQueue").hidden = false;
        const fragFiles = document.createDocumentFragment();
        musicFiles.forEach((file, index) => {
          const li = document.createElement("li");
          li.className = "track-row";

          const numSpan = document.createElement("span");
          numSpan.className = "track-num";
          numSpan.textContent = String(index + 1);
          li.appendChild(numSpan);

          const thumbDiv = document.createElement("div");
          thumbDiv.className = "track-thumb art-loaded";
          thumbDiv.style.background = "rgba(var(--accent-rgb, 10, 207, 131), 0.15)";
          thumbDiv.style.color = "var(--accent)";
          thumbDiv.style.display = "grid";
          thumbDiv.style.placeItems = "center";
          const mIcon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          mIcon.setAttribute("class", "icon");
          const mUse = document.createElementNS("http://www.w3.org/2000/svg", "use");
          mUse.setAttribute("href", "#i-music");
          mIcon.appendChild(mUse);
          thumbDiv.appendChild(mIcon);
          li.appendChild(thumbDiv);

          const infoDiv = document.createElement("div");
          infoDiv.className = "track-info";
          const titleDiv = document.createElement("div");
          titleDiv.className = "track-title";
          titleDiv.textContent = file.name;
          infoDiv.appendChild(titleDiv);

          const subDiv = document.createElement("div");
          subDiv.className = "track-subtitle";
          subDiv.textContent = (file.name.split(".").pop() || "").toUpperCase() + " 音频文件";
          infoDiv.appendChild(subDiv);
          li.appendChild(infoDiv);

          const actionsDiv = document.createElement("div");
          actionsDiv.className = "track-actions";

          const btnPlay = document.createElement("button");
          btnPlay.type = "button";
          btnPlay.className = "icon-btn";
          btnPlay.title = "立即播放";
          const pSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          pSvg.setAttribute("class", "icon");
          const pUse = document.createElementNS("http://www.w3.org/2000/svg", "use");
          pUse.setAttribute("href", "#i-play");
          pSvg.appendChild(pUse);
          btnPlay.appendChild(pSvg);
          btnPlay.addEventListener("click", e => {
            e.stopPropagation();
            call("library", { action: "song", id: file.id, mode: "play" }).then(r => {
              if (r && r.queue) renderPlayback(r);
            });
            toast(`正在播放：${file.name}`, "i-play");
          });
          actionsDiv.appendChild(btnPlay);

          const btnAdd = document.createElement("button");
          btnAdd.type = "button";
          btnAdd.className = "icon-btn hover-only";
          btnAdd.title = "加入下一首播放";
          const aSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          aSvg.setAttribute("class", "icon");
          const aUse = document.createElementNS("http://www.w3.org/2000/svg", "use");
          aUse.setAttribute("href", "#i-plus");
          aSvg.appendChild(aUse);
          btnAdd.appendChild(aSvg);
          btnAdd.addEventListener("click", e => {
            e.stopPropagation();
            call("library", { action: "song", id: file.id, mode: "next" }).then(r => {
              if (r && r.queue) renderPlayback(r);
            });
            toast(`已加入下一首播放：${file.name}`);
          });
          actionsDiv.appendChild(btnAdd);

          addFilePreview(actionsDiv, "封面", file.name, { preview: "cover", id: file.id });
          addFilePreview(actionsDiv, "歌词", file.name, { preview: "lyrics", id: file.id });
          if (file.notes) addFilePreview(actionsDiv, "唱片手札", file.name, { preview: "notes", id: file.id });
          if (file.guide) addFilePreview(actionsDiv, "聆听导览", file.name, { preview: "guide", id: file.id });
          li.appendChild(actionsDiv);

          li.addEventListener("click", () => {
            call("library", { action: "song", id: file.id, mode: "play" }).then(r => {
              if (r && r.queue) renderPlayback(r);
            });
            toast(`正在播放：${file.name}`, "i-play");
          });

          fragFiles.appendChild(li);
        });
        $("filesItemList").appendChild(fragFiles);
      }

      // 渲染附件（LRC、JPG 等）
      if (attachmentFiles.length > 0) {
        $("folderAttachmentsCount").textContent = String(attachmentFiles.length);
        $("folderAttachmentsSection").hidden = false;
        const fragAtt = document.createDocumentFragment();
        attachmentFiles.forEach(att => {
          const li = document.createElement("li");
          li.className = "track-row";
          li.style.opacity = "0.75";

          const ext = (att.name.split(".").pop() || "").toLowerCase();
          const isLrc = ext === "lrc";
          const isImg = ["jpg", "jpeg", "png", "webp"].includes(ext);

          const thumbDiv = document.createElement("div");
          thumbDiv.className = "track-thumb art-loaded";
          thumbDiv.style.background = isLrc ? "rgba(10, 132, 255, 0.15)" : "rgba(255, 255, 255, 0.08)";
          thumbDiv.style.color = isLrc ? "var(--accent)" : "var(--muted)";
          thumbDiv.style.display = "grid";
          thumbDiv.style.placeItems = "center";
          const attIcon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          attIcon.setAttribute("class", "icon");
          const attUse = document.createElementNS("http://www.w3.org/2000/svg", "use");
          attUse.setAttribute("href", isLrc ? "#i-lyrics" : isImg ? "#i-music" : "#i-folder");
          attIcon.appendChild(attUse);
          thumbDiv.appendChild(attIcon);
          li.appendChild(thumbDiv);

          const infoDiv = document.createElement("div");
          infoDiv.className = "track-info";
          const titleDiv = document.createElement("div");
          titleDiv.className = "track-title";
          titleDiv.textContent = att.name;
          infoDiv.appendChild(titleDiv);
          const subDiv = document.createElement("div");
          subDiv.className = "track-subtitle";
          subDiv.textContent = isLrc ? "歌词文件 (LRC)" : isImg ? "专辑封面图片" : "附件文件";
          infoDiv.appendChild(subDiv);
          li.appendChild(infoDiv);

          const actions = document.createElement("div");
          actions.className = "track-actions";
          addFilePreview(actions, isImg ? "查看封面" : "查看歌词", att.name, { preview: "attachment", name: att.name });
          li.appendChild(actions);
          fragAtt.appendChild(li);
        });
        $("folderAttachmentsList").appendChild(fragAtt);
      }

      if (dirs.length === 0 && musicFiles.length === 0 && attachmentFiles.length === 0) {
        $("folderEmptyMessage").hidden = false;
      }

      const sumParts = [];
      if (dirs.length) sumParts.push(`${dirs.length} 个文件夹`);
      if (musicFiles.length) sumParts.push(`${musicFiles.length} 首音乐`);
      if (attachmentFiles.length) sumParts.push(`${attachmentFiles.length} 个附件`);
      $("fileSummaryText").textContent = sumParts.length ? sumParts.join(" · ") : "此文件夹为空";
      restoreScrollForView("files");
    } catch (err) {
      if (rev !== fileDirRevision) return;
      toast(`读取目录失败：${err.message}`, "i-trash");
      $("fileSummaryText").textContent = err.message;
    }
  }

  function renderBreadcrumbs() {
    const bar = $("fileBreadcrumbs");
    bar.replaceChildren();

    const rootObj = fileRoots.find(r => r.id === fileCurrentRoot);
    let rootName = "根目录";
    if (rootObj) {
      if (rootObj.name.includes("external")) rootName = "外置SD卡";
      else if (rootObj.name.includes("primary")) rootName = "内置存储";
      else rootName = rootObj.name.split(":").pop();
    }

    const pathSegments = fileCurrentPath ? fileCurrentPath.split("/").filter(Boolean) : [];
    $("btnParentFolder").hidden = pathSegments.length === 0;

    const rootItem = document.createElement("span");
    rootItem.className = "breadcrumb-item" + (pathSegments.length === 0 ? " current" : "");
    rootItem.textContent = rootName;
    rootItem.addEventListener("click", () => {
      if (fileCurrentPath === "") return;
      fileCurrentPath = "";
      syncRouteToHash();
      loadCurrentDirectory();
    });
    bar.appendChild(rootItem);

    let accumulatedPath = "";
    pathSegments.forEach((segment, idx) => {
      const sep = document.createElement("span");
      sep.className = "breadcrumb-sep";
      sep.textContent = "/";
      bar.appendChild(sep);

      accumulatedPath = accumulatedPath ? `${accumulatedPath}/${segment}` : segment;
      const thisPath = accumulatedPath;
      const isLast = idx === pathSegments.length - 1;

      const item = document.createElement("span");
      item.className = "breadcrumb-item" + (isLast ? " current" : "");
      item.textContent = segment;
      if (!isLast) {
        item.addEventListener("click", () => {
          fileCurrentPath = thisPath;
          syncRouteToHash();
          loadCurrentDirectory();
        });
      }
      bar.appendChild(item);
    });
  }

  $("btnParentFolder").addEventListener("click", () => {
    if (!fileCurrentPath) return;
    const parts = fileCurrentPath.split("/").filter(Boolean);
    parts.pop();
    fileCurrentPath = parts.join("/");
    syncRouteToHash();
    loadCurrentDirectory();
  });

  $("btnPlayFolder").addEventListener("click", async () => {
    if (!fileCurrentTracks.length) return;
    try {
      const trackIds = fileCurrentTracks.map(t => ({ id: t.id }));
      const r = await call("library", { action: "play-list", tracks: trackIds });
      if (r && r.queue) renderPlayback(r);
      toast(`开始播放文件夹：${trackIds.length} 首音乐`, "i-play");
    } catch (err) {
      toast(`播放失败：${err.message}`, "i-trash");
    }
  });

  $("btnAddFolderToQueue").addEventListener("click", async () => {
    if (!fileCurrentTracks.length) return;
    try {
      const r = await call("add", { ids: fileCurrentTracks.map(t => t.id), next: false });
      if (r && r.queue) renderPlayback(r);
      toast(`已将 ${fileCurrentTracks.length} 首音乐加入队列`, "i-queue");
    } catch (err) {
      toast(`加入队列失败：${err.message}`, "i-trash");
    }
  });

  // --- Multi-Directory Upload Management System ---
  const AUDIO_EXTS = new Set([
    "flac", "mp3", "wav", "m4a", "aac", "ogg", "aif", "aiff", "dsf", "dff", "ape", "alac", "opus", "wma"
  ]);
  const ATTACHMENT_EXTS = new Set([
    "jpg", "jpeg", "png", "webp", "gif", "lrc"
  ]);

  function getFileExt(filename) {
    const dot = filename.lastIndexOf(".");
    return dot > 0 ? filename.slice(dot + 1).toLowerCase() : "";
  }

  function isAllowedUploadFile(file) {
    if (!file || !file.name || file.name.startsWith(".")) return false;
    const ext = getFileExt(file.name);
    return AUDIO_EXTS.has(ext) || ATTACHMENT_EXTS.has(ext);
  }

  function formatFileSize(bytes) {
    if (!bytes || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB"];
    const i = Math.floor(Math.log(bytes) / Math.log(1024));
    return (bytes / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1) + " " + units[i];
  }

  // 待上传文件夹分组数据
  let uploadFolderGroups = [];
  let uploadAbortController = null;
  let isUploading = false;
  let uploadAnySuccess = false;

  function openUploadFolderModal() {
    $("uploadFolderModal").classList.add("active");
    $("uploadConfigSection").hidden = false;
    $("uploadProgressSection").hidden = true;
    $("uploadSummaryResult").hidden = true;
    $("uploadSummaryResult").replaceChildren();
    $("btnUploadAbort").hidden = false;
    $("btnUploadFinish").hidden = true;

    // 显示目标目录
    let rootName = "当前存储根目录";
    const rootObj = fileRoots.find(r => r.id === fileCurrentRoot);
    if (rootObj) {
      if (rootObj.name.includes("external")) rootName = "外置SD卡 (" + rootObj.name.split(":").pop() + ")";
      else if (rootObj.name.includes("primary")) rootName = "内置存储 (" + rootObj.name.split(":").pop() + ")";
      else rootName = rootObj.name;
    }
    const fullTargetDisplay = fileCurrentPath ? `${rootName} / ${fileCurrentPath}` : rootName;
    $("uploadTargetDirName").textContent = fullTargetDisplay;
    renderUploadFolderGroups();
  }

  function closeUploadFolderModal() {
    if (isUploading) {
      if (!confirm("上传仍在进行中，确定要终止并关闭吗？")) return;
      if (uploadAbortController) {
        uploadAbortController.abort = true;
        if (uploadAbortController.xhr) {
          try { uploadAbortController.xhr.abort(); } catch (_) {}
        }
      }
    }
    $("uploadFolderModal").classList.remove("active");
    if (uploadAnySuccess) {
      uploadAnySuccess = false;
      loadCurrentDirectory();
    }
  }

  // 解析选择的文件集合，智能归纳上级目录与子目录
  function parseAndAppendFiles(fileList) {
    const rawFiles = Array.from(fileList);
    const validFiles = rawFiles.filter(isAllowedUploadFile);

    if (validFiles.length === 0) {
      toast("未找到支持的音频、歌词或封面文件", "i-trash");
      return;
    }

    const map = new Map();
    // 现有 groups 加入 map 索引以支持追加去重
    uploadFolderGroups.forEach(g => map.set(g.key, g));

    validFiles.forEach(file => {
      const relPath = file.webkitRelativePath || file.name;
      const parts = relPath.split("/").filter(Boolean);

      let parentName = "";
      let folderName = "";
      let relSubDir = "";
      let isRootGroup = false;

      if (parts.length <= 1) {
        // 单独文件（无层级）
        parentName = "";
        folderName = "散装文件";
        relSubDir = "";
        isRootGroup = true;
      } else if (parts.length === 2) {
        // 例如：范特西/01.flac
        parentName = parts[0];
        folderName = parts[0];
        relSubDir = "";
        isRootGroup = false;
      } else {
        // parts.length >= 3，例如：周杰伦/范特西/01.flac 或 周杰伦/范特西/CD1/01.flac
        parentName = parts[0];
        folderName = parts[1];
        // 内部相对子目录（例如 CD1）
        relSubDir = parts.slice(2, parts.length - 1).join("/");
        isRootGroup = false;
      }

      const key = `${parentName}:::${folderName}:::${isRootGroup}`;
      let group = map.get(key);
      if (!group) {
        group = {
          key,
          parentName,
          folderName,
          isRootGroup,
          files: [],
          musicCount: 0,
          attachCount: 0,
          totalBytes: 0,
          checked: true
        };
        map.set(key, group);
      }

      // 避免同一文件重复加入
      if (!group.files.some(item => item.file.name === file.name && item.file.size === file.size && item.file.lastModified === file.lastModified)) {
        const ext = getFileExt(file.name);
        const isMusic = AUDIO_EXTS.has(ext);
        group.files.push({
          file,
          parentName,
          folderName,
          relSubDir,
          isRootGroup
        });
        if (isMusic) group.musicCount++;
        else group.attachCount++;
        group.totalBytes += file.size;
      }
    });

    uploadFolderGroups = Array.from(map.values()).sort((a, b) => {
      if (a.parentName !== b.parentName) {
        return a.parentName.localeCompare(b.parentName, "zh-CN", { numeric: true });
      }
      return a.folderName.localeCompare(b.folderName, "zh-CN", { numeric: true });
    });

    openUploadFolderModal();
  }
  window.tidalParseAndAppendFiles = parseAndAppendFiles;

  // 渲染待上传子目录列表
  function renderUploadFolderGroups() {
    const list = $("uploadSubfoldersList");
    list.replaceChildren();

    if (uploadFolderGroups.length === 0) {
      const empty = document.createElement("div");
      empty.className = "folder-empty";
      empty.textContent = "未选择任何文件夹";
      list.appendChild(empty);
      updateUploadSummary();
      return;
    }

    const frag = document.createDocumentFragment();
    uploadFolderGroups.forEach(group => {
      const item = document.createElement("div");
      item.className = "upload-folder-item" + (group.checked ? " selected" : "");

      // 左侧信息
      const info = document.createElement("div");
      info.className = "upload-folder-info";

      const chk = document.createElement("input");
      chk.type = "checkbox";
      chk.checked = group.checked;
      chk.style.marginRight = "6px";
      chk.addEventListener("click", e => e.stopPropagation());
      chk.addEventListener("change", () => {
        group.checked = chk.checked;
        item.classList.toggle("selected", group.checked);
        updateUploadSummary();
      });
      info.appendChild(chk);

      const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      iconSvg.setAttribute("class", "icon");
      iconSvg.style.color = "var(--accent)";
      const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
      use.setAttribute("href", group.isRootGroup ? "#i-music" : "#i-folder");
      iconSvg.appendChild(use);
      info.appendChild(iconSvg);

      const meta = document.createElement("div");
      meta.className = "upload-folder-meta";

      const nameEl = document.createElement("div");
      nameEl.className = "upload-folder-name";
      nameEl.textContent = group.folderName;
      meta.appendChild(nameEl);

      if (group.parentName && group.parentName !== group.folderName) {
        const parentEl = document.createElement("div");
        parentEl.className = "upload-folder-parent";
        parentEl.textContent = `所属上级: ${group.parentName}`;
        meta.appendChild(parentEl);
      }
      info.appendChild(meta);
      item.appendChild(info);

      // 右侧统计
      const stats = document.createElement("div");
      stats.className = "upload-folder-stats";
      const parts = [];
      if (group.musicCount > 0) parts.push(`${group.musicCount} 首音乐`);
      if (group.attachCount > 0) parts.push(`${group.attachCount} 附件`);
      parts.push(formatFileSize(group.totalBytes));
      stats.textContent = parts.join(" · ");
      item.appendChild(stats);

      // 卡片点击反转
      item.addEventListener("click", () => {
        group.checked = !group.checked;
        chk.checked = group.checked;
        item.classList.toggle("selected", group.checked);
        updateUploadSummary();
      });

      frag.appendChild(item);
    });

    list.appendChild(frag);
    updateUploadSummary();
  }

  function updateUploadSummary() {
    const selectedGroups = uploadFolderGroups.filter(g => g.checked);
    $("uploadSelectedFolderCount").textContent = String(selectedGroups.length);
    $("uploadTotalFolderCount").textContent = String(uploadFolderGroups.length);

    let totalFiles = 0;
    let totalBytes = 0;
    selectedGroups.forEach(g => {
      totalFiles += g.files.length;
      totalBytes += g.totalBytes;
    });

    $("uploadSummaryBadge").textContent = `${totalFiles} 个文件 · ${formatFileSize(totalBytes)}`;
    $("btnUploadFolderStart").disabled = totalFiles === 0;
  }

  // 执行批量上传
  async function startBatchUpload() {
    if (cloudUploadBlocked()) return;
    const selectedGroups = uploadFolderGroups.filter(g => g.checked);
    if (selectedGroups.length === 0) {
      toast("请至少勾选一个要上传的子目录", "i-trash");
      return;
    }

    if (!fileCurrentRoot) {
      toast("请先选择授权存储根目录", "i-trash");
      return;
    }

    const keepParent = $("chkKeepParentFolder").checked;
    const policy = document.querySelector('input[name="uploadConflictPolicy"]:checked')?.value || "skip";

    // 收集所有待上传文件条目
    const queue = [];
    selectedGroups.forEach(group => {
      group.files.forEach(item => {
        let dirParts = [];
        // 如果当前在某个子目录内，以当前子目录为前缀
        if (fileCurrentPath) {
          dirParts.push(fileCurrentPath);
        }

        if (keepParent && item.parentName) {
          dirParts.push(item.parentName);
        }

        // 如果不是根目录散装，且 (未保留上级目录 或 folderName 与 parentName 不同)
        if (!item.isRootGroup) {
          if (!keepParent || item.folderName !== item.parentName) {
            dirParts.push(item.folderName);
          }
        }

        if (item.relSubDir) {
          dirParts.push(item.relSubDir);
        }

        const targetDirectory = dirParts.filter(Boolean).join("/");
        queue.push({
          file: item.file,
          targetDirectory,
          displayName: item.file.name,
          size: item.file.size
        });
      });
    });

    if (queue.length === 0) {
      toast("待上传文件列表为空", "i-trash");
      return;
    }

    // 切换至进度视图
    isUploading = true;
    uploadAnySuccess = false;
    $("uploadConfigSection").hidden = true;
    $("uploadProgressSection").hidden = false;
    $("uploadSummaryResult").hidden = true;
    $("btnUploadAbort").hidden = false;
    $("btnUploadFinish").hidden = true;

    uploadAbortController = { abort: false, xhr: null };

    const totalFilesCount = queue.length;
    let totalBytesAll = queue.reduce((sum, item) => sum + item.size, 0);
    let bytesUploadedTotal = 0;
    let successCount = 0;
    let skippedCount = 0;
    let failedCount = 0;
    const logs = [];

    $("uploadProgressStatusText").textContent = `正在上传 (1/${totalFilesCount})…`;
    $("uploadProgressRatioText").textContent = `1 / ${totalFilesCount}`;
    $("uploadProgressFill").style.width = "0%";

    for (let i = 0; i < queue.length; i++) {
      if (uploadAbortController.abort) {
        logs.push(`⚠️ 上传已由用户终止`);
        break;
      }

      const item = queue[i];
      $("uploadProgressStatusText").textContent = `正在上传 (${i + 1}/${totalFilesCount})…`;
      $("uploadProgressRatioText").textContent = `${i + 1} / ${totalFilesCount}`;
      $("uploadCurrentFileName").textContent = item.targetDirectory ? `${item.targetDirectory}/${item.displayName}` : item.displayName;
      $("uploadCurrentFileProgress").textContent = `0 B / ${formatFileSize(item.size)}`;

      let currentFileLoaded = 0;

      try {
        const res = await new Promise((resolve, reject) => {
          const xhr = new XMLHttpRequest();
          uploadAbortController.xhr = xhr;

          xhr.upload.onprogress = (e) => {
            if (e.lengthComputable) {
              currentFileLoaded = e.loaded;
              const overallLoaded = bytesUploadedTotal + currentFileLoaded;
              const percent = Math.min(100, Math.round((overallLoaded / (totalBytesAll || 1)) * 100));
              $("uploadProgressFill").style.width = `${percent}%`;
              $("uploadCurrentFileProgress").textContent = `${formatFileSize(e.loaded)} / ${formatFileSize(e.total)}`;
              $("uploadTotalSizeProgress").textContent = `${formatFileSize(overallLoaded)} / ${formatFileSize(totalBytesAll)} · ${percent}%`;
            }
          };

          xhr.onload = () => {
            if (xhr.status >= 200 && xhr.status < 300) {
              try {
                resolve(JSON.parse(xhr.responseText || "{}"));
              } catch (_) {
                resolve({ status: "ok" });
              }
            } else {
              try {
                const errObj = JSON.parse(xhr.responseText || "{}");
                reject(new Error(errObj.error || `HTTP ${xhr.status}`));
              } catch (_) {
                reject(new Error(`HTTP ${xhr.status}`));
              }
            }
          };

          xhr.onerror = () => reject(new Error("网络传输失败"));
          xhr.ontimeout = () => reject(new Error("上传超时"));
          xhr.onabort = () => reject(new Error("上传已取消"));

          xhr.open("POST", "/api/upload");
          if (key) {
            xhr.setRequestHeader("Authorization", "Bearer " + key);
          }
          xhr.setRequestHeader("Content-Type", "application/octet-stream");
          xhr.setRequestHeader("X-File-Name", encodeURIComponent(item.file.name));
          xhr.setRequestHeader("X-Upload-Folder", encodeURIComponent(fileCurrentRoot));
          xhr.setRequestHeader("X-Upload-Directory", encodeURIComponent(item.targetDirectory));
          xhr.setRequestHeader("X-Upload-Conflict", policy);
          xhr.timeout = 300000;
          xhr.send(item.file);
        });

        bytesUploadedTotal += item.size;
        if (res.status === "skipped") {
          skippedCount++;
          logs.push(`⚪ 已跳过: ${item.displayName} (已存在)`);
        } else {
          successCount++;
          uploadAnySuccess = true;
          logs.push(`✅ 成功: ${item.displayName}`);
        }
      } catch (err) {
        if (uploadAbortController.abort) break;
        failedCount++;
        bytesUploadedTotal += item.size;
        logs.push(`❌ 失败: ${item.displayName} (${err.message})`);
      }
    }

    isUploading = false;
    if (uploadAnySuccess) invalidateRemoteCacheGroup("files");
    $("btnUploadAbort").hidden = true;
    $("btnUploadFinish").hidden = false;
    $("uploadProgressFill").style.width = "100%";

    if (uploadAbortController.abort) {
      $("uploadProgressStatusText").textContent = "上传已中断";
      $("uploadProgressStatusText").style.color = "var(--danger)";
    } else {
      $("uploadProgressStatusText").textContent = "全部上传完成！";
      $("uploadProgressStatusText").style.color = "var(--accent)";
    }

    const summaryResultEl = $("uploadSummaryResult");
    summaryResultEl.hidden = false;
    summaryResultEl.replaceChildren();

    const summaryTitle = document.createElement("div");
    summaryTitle.style.fontWeight = "bold";
    summaryTitle.style.marginBottom = "8px";
    summaryTitle.textContent = `上传统计：成功 ${successCount} 个，跳过 ${skippedCount} 个，失败 ${failedCount} 个`;
    summaryResultEl.appendChild(summaryTitle);

    const logList = document.createElement("div");
    logList.style.display = "flex";
    logList.style.flexDirection = "column";
    logList.style.gap = "4px";
    logs.slice(-20).forEach(msg => {
      const line = document.createElement("div");
      line.style.fontSize = "12px";
      line.style.color = msg.startsWith("❌") ? "var(--danger)" : msg.startsWith("⚪") ? "var(--muted)" : "var(--ink)";
      line.textContent = msg;
      logList.appendChild(line);
    });
    if (logs.length > 20) {
      const more = document.createElement("div");
      more.style.fontSize = "11.5px";
      more.style.color = "var(--muted)";
      more.textContent = `… 以及其他 ${logs.length - 20} 个文件`;
      logList.appendChild(more);
    }
    summaryResultEl.appendChild(logList);

    if (uploadAnySuccess) {
      toast(`成功上传 ${successCount} 个文件`, "i-upload");
    }
  }

  // 绑定文件夹选择与上传相关事件
  // 上传要把文件直接传到手机，只能在局域网里用；云端中转只转发指令。
  function cloudUploadBlocked() {
    if (!central) return false;
    toast("云端只能浏览文件，上传请在和手机同一局域网时打开手机上显示的遥控地址", "i-trash");
    return true;
  }

  $("btnUploadFolder").addEventListener("click", () => {
    if (cloudUploadBlocked()) return;
    uploadFolderGroups = [];
    $("uploadFolderInput").value = "";
    $("uploadFolderInput").click();
  });

  $("uploadFolderInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadAddMoreFolders").addEventListener("click", () => {
    $("uploadMoreFolderInput").value = "";
    $("uploadMoreFolderInput").click();
  });

  $("uploadMoreFolderInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadFiles").addEventListener("click", () => {
    if (cloudUploadBlocked()) return;
    $("uploadFileInput").value = "";
    $("uploadFileInput").click();
  });

  $("uploadFileInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadSelectAll").addEventListener("click", () => {
    uploadFolderGroups.forEach(g => g.checked = true);
    renderUploadFolderGroups();
  });

  $("btnUploadDeselectAll").addEventListener("click", () => {
    uploadFolderGroups.forEach(g => g.checked = false);
    renderUploadFolderGroups();
  });

  $("btnUploadFolderStart").addEventListener("click", startBatchUpload);

  $("btnUploadAbort").addEventListener("click", () => {
    if (confirm("确定要终止正在进行的上传任务吗？")) {
      if (uploadAbortController) {
        uploadAbortController.abort = true;
        if (uploadAbortController.xhr) {
          try { uploadAbortController.xhr.abort(); } catch (_) {}
        }
      }
    }
  });

  $("btnUploadFinish").addEventListener("click", closeUploadFolderModal);
  $("btnUploadFolderModalClose").addEventListener("click", closeUploadFolderModal);
  $("btnUploadFolderCancel").addEventListener("click", closeUploadFolderModal);

  // 支持拖拽上传至文件页面
  const viewFilesEl = $("viewFiles");
  if (viewFilesEl) {
    viewFilesEl.addEventListener("dragover", e => {
      e.preventDefault();
      e.stopPropagation();
    });
    viewFilesEl.addEventListener("drop", e => {
      e.preventDefault();
      e.stopPropagation();
      if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length > 0) {
        parseAndAppendFiles(e.dataTransfer.files);
      }
    });
  }

  $("btnRefreshFiles").addEventListener("click", loadCurrentDirectory);


  // --- Polling & Connection Loop ---
  let pollTimer = null;
  let pollFailures = 0;
  let initialStateWaiters = [];

  function resolveInitialStateWaiters() {
    if (!initialStateWaiters.length) return;
    const list = initialStateWaiters;
    initialStateWaiters = [];
    for (const fn of list) fn();
  }

  function waitInitialState(timeoutMs = 2000) {
    if (lastState) return Promise.resolve();
    return new Promise(resolve => {
      let done = false;
      const finish = () => {
        if (done) return;
        done = true;
        resolve();
      };
      initialStateWaiters.push(finish);
      setTimeout(finish, timeoutMs);
    });
  }

  function schedulePoll(delay) {
    if (pollTimer) clearTimeout(pollTimer);
    pollTimer = setTimeout(() => {
      pollTimer = null;
      pollState();
    }, delay);
  }

  function pollNow() {
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
    if (!pollActive) pollState();
  }

  async function pollState() {
    if (pollActive) return;
    if ((central && (!key || !device)) || (webPlayerMode && !key && !webAuthOk)) {
      schedulePoll(1800);
      return;
    }
    pollActive = true;
    try {
      const params = ["slim=1"];
      if (central && device) params.push("device=" + encodeURIComponent(device));
      const query = "?" + params.join("&");
      const res = await fetchJson("/api/state" + query, {}, 10000);
      pollFailures = 0;
      renderPlayback(res);
      resolveInitialStateWaiters();
      $("pairPanel").hidden = true;
    } catch (err) {
      if (central && err.status === 404) {
        // 终端已被移除（在账号里退出了）：重新选择。
        pollFailures = 0;
        cloudSaveDevice("");
        device = "";
        cloudLock(true);
        $("status").textContent = "所选终端已不在账号中，请重新选择";
        openCloudDevices();
      } else if (err.status === 401) {
        pollFailures = 0;
        requireLanPair((central || webPlayerMode) ? "登录已失效，请重新登录" : "配对已失效，请重新输入配对码");
      } else {
        pollFailures++;
        // 已连接状态下忽略偶发 1~2 次瞬时抖动，避免状态栏频繁闪烁「正在重连…」。
        if (!ready || pollFailures >= 3) {
          const mirrorCount = central && typeof cloudDeviceMirror !== "undefined" && cloudDeviceMirror?.tracks > 0
            ? cloudDeviceMirror.tracks : 0;
          $("status").textContent = central && err.status === 409 && cloudDeviceName
            ? (mirrorCount > 0
              ? `「${cloudDeviceName}」离线 · 可浏览云端曲库（${mirrorCount} 首）`
              : `「${cloudDeviceName}」暂时离线，等待重连…`)
            : "正在重连…";
          $("status").classList.remove("ok");
        }
      }
    } finally {
      pollActive = false;
      const delay = document.hidden
        ? 5000
        : pollFailures === 0
          ? 1800
          : pollFailures === 1
            ? 900
            : pollFailures === 2
              ? 1400
              : Math.min(6000, Math.round(1800 * Math.pow(1.4, pollFailures - 2)));
      schedulePoll(delay);
    }
  }

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && (ready || (central && key && device) || (!central && key))) {
      pollNow();
    }
  });
  window.addEventListener("online", () => {
    if ((central && key && device) || (!central && key)) {
      pollNow();
    }
  });

  function escapeHtml(str) {
    if (!str) return "";
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#039;");
  }


  // =========================================================================
  // AI 底座：服务端代理调用、可用性探测、场景预算、本地缓存与请求去重
  // 密钥只保存在手机（局域网模式）或中转服务器（多端模式），浏览器只发送对话内容。
  // =========================================================================

  const AI_NOTES_PREFIX = "tidal_ai_notes_";
  const AI_GENRES_KEY = "tidal_ai_genres";
  const AI_CACHE_PREFIX = "tidal_ai_c1_";
  const AI_BUDGET_KEY = "tidal_ai_budget";
  // 每个场景每小时最多调用次数，防止自动触发的功能失控消耗额度。
  const AI_BUDGETS = { autodj: 10, bubble: 20, notes: 30, album: 30, search: 20, mood: 20, genre: 80, dlrec: 10, profile: 6, chat: 120, test: 10, default: 30 };

  const PROVIDER_PRESETS = {
    ark: { endpoint: "https://ark.cn-beijing.volces.com/api/v3", model: "deepseek-v4-1-flash-261017" },
    deepseek: { endpoint: "https://api.deepseek.com", model: "deepseek-chat" },
    openai: { endpoint: "https://api.openai.com/v1", model: "gpt-4o-mini" },
    ollama: { endpoint: "", model: "qwen2.5:latest", hint: "http://电脑局域网IP:11434/v1" },
    custom: { endpoint: "", model: "" }
  };

  // 旧版把密钥存在浏览器里，这里清掉。
  try { localStorage.removeItem("tidal_ai_config"); } catch {}

  class AiUnavailableError extends Error {
    constructor(message) {
      super(message);
      this.name = "AiUnavailableError";
    }
  }

  let aiStatus = { loaded: false, configured: false, managed: central, model: "" };
  let aiStatusAt = 0;
  let aiStatusDevice = null;
  let aiStatusPromise = null;

  // 云端：优先用播放器手机上的 AI 配置（经中转调用），手机未配置时退回中转服务器统一提供的 AI。
  async function cloudAiStatus() {
    const [phone, server] = await Promise.all([
      device ? call("ai-config").catch(() => null) : null,
      fetchJson("/api/ai/config", {}, 8000).catch(() => null)
    ]);
    const serverReady = !!(server && server.configured && server.allowed !== false);
    if (phone && (phone.configured || !serverReady)) {
      return { ...phone, managed: false, via: "phone", phone, serverModel: serverReady ? server.model : "", serverAllowed: server ? server.allowed !== false : true };
    }
    if (server) return { ...server, via: "server", phone, serverModel: serverReady ? server.model : "", serverAllowed: server.allowed !== false };
    throw new Error("AI 状态不可用");
  }

  async function refreshAiStatus(force = false) {
    const sameDevice = !central || aiStatusDevice === device;
    if (!force && sameDevice && aiStatus.loaded && Date.now() - aiStatusAt < 60000) return aiStatus;
    if (aiStatusPromise) return aiStatusPromise;
    const forDevice = central ? device : null;
    aiStatusPromise = (central ? cloudAiStatus() : fetchJson("/api/ai/config", {}, 8000))
      .then(res => {
        aiStatus = { ...res, loaded: true };
        aiStatusAt = Date.now();
        aiStatusDevice = forDevice;
        return aiStatus;
      })
      .catch(() => aiStatus)
      .finally(() => { aiStatusPromise = null; });
    return aiStatusPromise;
  }

  // 手机离线（online === false）时，AI 增强功能静默隐藏，不等待超时。
  function aiReady() {
    return aiStatus.loaded && aiStatus.configured && aiStatus.online !== false;
  }

  function aiBudgetTake(scene) {
    const limit = AI_BUDGETS[scene] ?? AI_BUDGETS.default;
    const now = Date.now();
    let book = {};
    try { book = JSON.parse(localStorage.getItem(AI_BUDGET_KEY) || "{}") || {}; } catch {}
    const recent = (Array.isArray(book[scene]) ? book[scene] : []).filter(t => now - t < 3600000);
    if (recent.length >= limit) return false;
    recent.push(now);
    book[scene] = recent;
    try { localStorage.setItem(AI_BUDGET_KEY, JSON.stringify(book)); } catch {}
    return true;
  }

  function extractJson(text) {
    if (!text) return null;
    try { return JSON.parse(text); } catch {}
    const match = text.match(/```(?:json)?\s*([\s\S]*?)\s*```/);
    if (match) {
      try { return JSON.parse(match[1]); } catch {}
    }
    const start = text.indexOf("{");
    const end = text.lastIndexOf("}");
    if (start !== -1 && end > start) {
      try { return JSON.parse(text.slice(start, end + 1)); } catch {}
    }
    return null;
  }

  /**
   * 调用 AI。interactive=true 表示用户主动发起：未配置时打开设置面板；
   * 自动触发的功能传 interactive=false，未配置时静默抛出 AiUnavailableError。
   */
  async function callAiChat({ messages, temperature = 0.7, timeout = 50000, scene = "default", interactive = true, maxTokens }) {
    await refreshAiStatus();
    if (!aiReady()) {
      if (aiStatus.configured && aiStatus.online === false) throw new AiUnavailableError("播放器当前未联网，AI 功能暂不可用");
      if (interactive && !aiStatus.managed) openAiSettingsModal();
      if (aiStatus.managed && aiStatus.allowed === false) {
        throw new AiUnavailableError("当前账号未获云端 AI 授权，请联系管理员开启或在手机端自定义配置");
      }
      throw new AiUnavailableError(aiStatus.managed ? "服务器未配置 AI 服务" : "请先在「AI 音乐助理设置」中配置服务");
    }
    if (!aiBudgetTake(scene)) throw new AiUnavailableError("AI 调用过于频繁，请稍后再试");
    const body = { messages, temperature };
    if (maxTokens) body.max_tokens = maxTokens;
    try {
      const res = central && aiStatus.via === "phone" ? await cloudAiChat(body, timeout) : await fetchJson("/api/ai", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body)
      }, timeout);
      const content = typeof res.content === "string" ? res.content.trim() : "";
      if (!content) throw new Error(res.finish === "length" ? "生成达到长度限制" : "AI 返回内容为空");
      return content;
    } catch (err) {
      if (err.name === "AbortError") throw new Error("AI 请求超时，请稍后重试");
      if (err.status === 503) {
        aiStatus = { ...aiStatus, configured: false };
        throw new AiUnavailableError(err.message);
      }
      throw err;
    }
  }

  /** 手机逐条处理中转指令，AI 回复较慢，所以先让手机在后台开始，再轮询结果。 */
  async function cloudAiChat(body, timeout) {
    const deadline = Date.now() + timeout;
    const { job } = await call("ai", body);
    if (!job) throw new Error("播放器未返回 AI 任务");
    while (Date.now() < deadline) {
      await new Promise(r => setTimeout(r, 1200));
      const res = await call("ai", { job });
      if (!res.pending) return res;
    }
    const error = new Error("AI 请求超时");
    error.name = "AbortError";
    throw error;
  }

  function aiCacheGet(cacheKey) {
    try {
      const raw = localStorage.getItem(AI_CACHE_PREFIX + cacheKey);
      if (!raw) return undefined;
      const entry = JSON.parse(raw);
      if (entry.e && entry.e < Date.now()) {
        localStorage.removeItem(AI_CACHE_PREFIX + cacheKey);
        return undefined;
      }
      return entry.d;
    } catch {
      return undefined;
    }
  }

  function aiCacheEvict() {
    const entries = [];
    try {
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (!k || !k.startsWith(AI_CACHE_PREFIX)) continue;
        let t = 0;
        try { t = JSON.parse(localStorage.getItem(k)).t || 0; } catch {}
        entries.push([k, t]);
      }
      entries.sort((a, b) => a[1] - b[1]);
      entries.slice(0, Math.max(1, Math.ceil(entries.length / 2))).forEach(([k]) => localStorage.removeItem(k));
    } catch {}
  }

  function aiCacheSet(cacheKey, data, ttlDays = 180) {
    const now = Date.now();
    const raw = JSON.stringify({ t: now, e: ttlDays ? now + ttlDays * 86400000 : 0, d: data });
    try {
      localStorage.setItem(AI_CACHE_PREFIX + cacheKey, raw);
    } catch {
      aiCacheEvict();
      try { localStorage.setItem(AI_CACHE_PREFIX + cacheKey, raw); } catch {}
    }
  }

  function aiCacheKey(...parts) {
    return parts.map(p => String(p || "").trim().toLowerCase()).join("|").slice(0, 200);
  }

  const aiInflight = new Map();

  /** 缓存优先：命中缓存直接返回；同一 key 并发只发一次请求；parse 返回 null 视为失败且不缓存。 */
  function aiCached({ cacheKey, ttlDays = 180, parse, refresh = false, ...chat }) {
    if (!refresh) {
      const hit = aiCacheGet(cacheKey);
      if (hit !== undefined) return Promise.resolve(hit);
    }
    if (aiInflight.has(cacheKey)) return aiInflight.get(cacheKey);
    const job = callAiChat(chat)
      .then(text => {
        const data = parse ? parse(text) : text;
        if (data == null) throw new Error("AI 返回格式无效");
        aiCacheSet(cacheKey, data, ttlDays);
        return data;
      })
      .finally(() => aiInflight.delete(cacheKey));
    aiInflight.set(cacheKey, job);
    return job;
  }

  // --- Modal: AI Settings ---
  const aiSettingInputs = ["aiProviderSelect", "aiEndpointInput", "aiApiKeyInput", "aiModelInput"];

  async function openAiSettingsModal() {
    $("aiSettingsModal")?.classList.add("active");
    if ($("aiTestResult")) $("aiTestResult").hidden = true;
    const status = await refreshAiStatus(true);
    // 云端编辑的是所选播放器手机上的配置；只有没选终端时才只读显示服务器的 AI。
    const managed = central ? !status.phone : !!status.managed;
    aiSettingInputs.forEach(id => { if ($(id)) $(id).disabled = managed; });
    if ($("btnAiSave")) $("btnAiSave").hidden = managed;
    if ($("btnAiToggleKey")) $("btnAiToggleKey").hidden = managed;
    const lead = $("aiSettingsLead");
    if (lead && central && status.phone) {
      lead.textContent = status.phone.configured
        ? "配置保存在播放器手机上，云端网页通过手机调用 AI；密钥不会回传到浏览器。"
        : status.serverModel
          ? `手机上还没有配置，当前使用中转服务器提供的 AI（模型：${status.serverModel}）。在此保存后改用手机上的配置。`
          : "配置保存在播放器手机上，云端网页通过手机调用 AI；密钥不会回传到浏览器。";
    } else if (lead) {
      lead.textContent = managed
        ? (status.allowed === false
          ? "当前账号未获云端 AI 授权，请联系管理员在后台开启，或在手机端自行配置自定义模型。"
          : status.configured ? `AI 服务由云端全局统一提供（模型：${status.model}），无需在此配置。` : "云端尚未配置全局 AI 服务，请联系服务器管理员。")
        : "配置大模型服务。密钥只保存在播放器手机上，不会回传到浏览器。";
    }
    if (managed) return;
    const saved = central ? status.phone : status;
    if ($("aiProviderSelect")) $("aiProviderSelect").value = saved.provider || "ark";
    if ($("aiEndpointInput")) $("aiEndpointInput").value = saved.endpoint || PROVIDER_PRESETS.ark.endpoint;
    if ($("aiModelInput")) $("aiModelInput").value = saved.model || PROVIDER_PRESETS.ark.model;
    if ($("aiApiKeyInput")) {
      $("aiApiKeyInput").value = "";
      $("aiApiKeyInput").placeholder = saved.hasKey ? "已保存密钥（留空保持不变）" : "sk-...";
    }
  }

  function closeAiSettingsModal() {
    $("aiSettingsModal")?.classList.remove("active");
  }

  async function saveAiSettings() {
    const settings = {
      provider: $("aiProviderSelect")?.value || "custom",
      endpoint: $("aiEndpointInput")?.value.trim() || "",
      apiKey: $("aiApiKeyInput")?.value.trim() || "",
      model: $("aiModelInput")?.value.trim() || ""
    };
    let res;
    if (central) {
      res = await call("ai-config", { save: settings });
      await refreshAiStatus(true);
    } else {
      res = await fetchJson("/api/ai/config", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(settings)
      }, 8000);
      aiStatus = { ...res, loaded: true };
      aiStatusAt = Date.now();
    }
    if ($("aiApiKeyInput")) {
      $("aiApiKeyInput").value = "";
      $("aiApiKeyInput").placeholder = res.hasKey ? "已保存密钥（留空保持不变）" : "sk-...";
    }
    return res;
  }

  $("btnAiSettings")?.addEventListener("click", openAiSettingsModal);
  $("btnAiSettingsClose")?.addEventListener("click", closeAiSettingsModal);
  $("btnAiCancel")?.addEventListener("click", closeAiSettingsModal);
  $("aiSettingsModal")?.addEventListener("click", e => {
    if (e.target === $("aiSettingsModal")) closeAiSettingsModal();
  });

  $("aiProviderSelect")?.addEventListener("change", e => {
    const p = PROVIDER_PRESETS[e.target.value];
    if (p && e.target.value !== "custom") {
      $("aiEndpointInput").value = p.endpoint;
      $("aiEndpointInput").placeholder = p.hint || "https://...";
      $("aiModelInput").value = p.model;
    }
  });

  $("btnAiToggleKey")?.addEventListener("click", () => {
    const inp = $("aiApiKeyInput");
    if (!inp) return;
    const isPw = inp.type === "password";
    inp.type = isPw ? "text" : "password";
    $("btnAiToggleKey").textContent = isPw ? "隐藏" : "显示";
  });

  $("btnAiSave")?.addEventListener("click", async () => {
    try {
      await saveAiSettings();
      toast("AI 音乐助理设置已保存到播放器");
      closeAiSettingsModal();
    } catch (err) {
      toast(`保存失败：${err.message}`, "i-trash");
    }
  });

  $("btnAiTest")?.addEventListener("click", async () => {
    const btn = $("btnAiTest");
    const resEl = $("aiTestResult");
    if (!btn || !resEl) return;
    resEl.hidden = false;
    resEl.style.color = "var(--muted)";
    resEl.textContent = "正在连接并测试 API…";
    btn.disabled = true;
    try {
      if (!aiStatus.managed) await saveAiSettings();
      const start = Date.now();
      const reply = await callAiChat({
        messages: [{ role: "user", content: "请用不超过10个字回答：连接成功" }],
        timeout: 20000,
        scene: "test",
        interactive: false
      });
      resEl.style.color = "var(--accent)";
      resEl.textContent = `✓ 连接成功 (${Date.now() - start}ms): ${reply.slice(0, 30)}`;
    } catch (err) {
      resEl.style.color = "var(--danger)";
      resEl.textContent = `✕ 测试失败: ${err.message}`;
    } finally {
      btn.disabled = false;
    }
  });

  // --- Feature 2: 深度唱片手札与发烧乐评（严格遵循“点击开启”+ 本地持久化缓存）---
  function getNoteCacheKey(track) {
    if (!track) return null;
    const album = (track.album || track.title || "").trim();
    const artist = (track.artist || "").trim();
    return `${AI_NOTES_PREFIX}${artist}_${album}`.toLowerCase();
  }

  function getNoteRenderKey(track) {
    return track?.kind === "local" ? `local:${track.id}` : getNoteCacheKey(track);
  }

  // Local tracks on the same album can belong to different folders.
  let notesRenderedKey = null;
  let notesRenderVersion = 0;
  const notesInflight = new Map();

  function maybeRefreshSideNotes(state) {
    const pane = $("sideNotesContent");
    if (!pane || pane.hidden) return;
    const key = getNoteRenderKey(state?.queue?.[state.index]);
    if (key !== notesRenderedKey) renderSideNotes();
  }

  async function renderSideNotes() {
    const container = $("sideNotesContainer");
    if (!container) return;
    const track = lastState?.queue?.[lastState.index];
    notesRenderedKey = getNoteRenderKey(track);
    const version = ++notesRenderVersion;

    if (!track) {
      container.innerHTML = `
        <div class="notes-empty-card">
          <svg class="icon" style="width:36px; height:36px; color:var(--muted); margin-bottom:10px;"><use href="#i-sparkles"/></svg>
          <div style="font-weight:600; margin-bottom:6px;">尚未播放唱片</div>
          <p style="font-size:12.5px; color:var(--muted);">请先在曲库或搜索中点播一张唱片。</p>
        </div>`;
      return;
    }

    if (track.kind === "local") {
      container.textContent = "正在读取播放器上的手札…";
      try {
        const saved = await call("library", { action: "album-notes", id: track.id });
        if (notesRenderVersion !== version) return;
        if (saved.text?.trim()) {
          renderCachedNote(track, saved.text, true);
          return;
        }
      } catch {
        if (notesRenderVersion !== version) return;
      }
    }

    const key = getNoteCacheKey(track);
    let cached = null;
    try { cached = localStorage.getItem(key); } catch {}

    if (cached) {
      renderCachedNote(track, cached);
      return;
    }
    await refreshAiStatus();
    if (notesRenderVersion !== version) return;
    if (aiReady()) generateNotesForTrack(track, false);
    else renderNotePromptCard(track);
  }

  function renderNotePromptCard(track) {
    const container = $("sideNotesContainer");
    const albumName = track.album || track.title;
    const qualityTag = track.audioQuality || (track.lossless ? "Hi-Res" : "无损");

    container.innerHTML = `
      <div class="notes-empty-card">
        <svg class="icon" style="width:34px; height:34px; color:var(--gold); margin-bottom:12px;"><use href="#i-sparkles"/></svg>
        <div style="font-size:16px; font-weight:700; margin-bottom:4px; color:var(--ink);">${escapeHtml(albumName)}</div>
        <div style="font-size:13px; color:var(--muted); margin-bottom:12px;">${escapeHtml(track.artist || "未知艺人")}</div>
        <div class="notes-meta-badges" style="justify-content:center; margin-bottom:16px;">
          <span class="notes-badge gold">${escapeHtml(qualityTag)}</span>
          <span class="notes-badge">唱片手札待生成</span>
        </div>
        <p style="font-size:12.5px; color:var(--muted); max-width:320px; margin:0 auto 18px; line-height:1.6;">
          点击下方按钮开启 AI 发烧顾问，深度解析母带录音、声场动态与音乐背景。
        </p>
        <button type="button" id="btnTriggerGenerateNotes" class="primary" style="display:inline-flex; align-items:center; gap:6px; margin:0 auto;">
          <svg class="icon"><use href="#i-sparkles"/></svg> 开启 AI 深度解读
        </button>
      </div>`;

    $("btnTriggerGenerateNotes")?.addEventListener("click", () => generateNotesForTrack(track, true));
  }

  async function generateNotesForTrack(track, interactive = true, refresh = false) {
    const container = $("sideNotesContainer");
    const version = ++notesRenderVersion;
    const key = getNoteCacheKey(track);
    const albumName = track.album || track.title;
    container.innerHTML = `
      <div class="notes-empty-card" style="padding:48px 20px;">
        <div class="ai-thinking-indicator">
          <svg class="icon" style="width:24px; height:24px;"><use href="#i-sparkles"/></svg>
          <span>AI 发烧顾问正在深度剖析母带录音与乐评…</span>
        </div>
        <div style="font-size:12px; color:var(--muted); margin-top:10px;">《${escapeHtml(albumName)}》</div>
      </div>`;

    // Facts the song carries (tags, source); the model may cite these, nothing else specific.
    const noteFacts = [["year", "年份"], ["releaseDate", "发行日期"], ["genre", "流派"], ["albumArtist", "专辑艺人"],
      ["album_artist", "专辑艺人"], ["composer", "作曲"], ["label", "厂牌"], ["copyright", "版权"]]
      .filter(([field]) => track[field] && String(track[field]).trim() && String(track[field]) !== "0")
      .map(([field, name]) => `${name}：${String(track[field]).slice(0, 80)}`).join("；");
    const prompt = `你是一位精通高保真音响工程、母带制作与唱片艺术的高级音乐鉴赏家。
请为专辑《${albumName}》（艺人：${track.artist || "群星"}，当前参考曲目：${track.title || ""}）撰写一份专业的高保真唱片手札。
必须包含以下三部分（条理清晰，使用 Markdown 格式）：
### 📀 唱片档案与制作脉络
- 时代与流派渊源（精准定位其二级发烧流派）
- 录音室与母带制作看点

### 🎧 发烧听音指南与声场表现
- 声场宽度、纵深与空间残响表现
- 三频结像（低频下潜、人声厚度、高频泛音）
- 动态对比度与器乐分离度建议

### 🎵 亮点曲目与鉴赏要点
- 精选 2-3 首高光曲目在 Hi-Fi 设备上的重点品味细节

请以沉稳、专业、富有洞见的行文风格撰写，适合发烧友阅读，避免空洞废话。只用小标题和列表，不要使用表格。
${noteFacts ? `\n已知资料（来自音乐文件标签或音源，可信）：${noteFacts}` : ""}
年份、厂牌、录音师、制作人等具体事实，只能写已知资料里有的或你非常确定的；拿不准的一律不写，改为描述可以听到的声音特点。不要编造获奖、销量或轶事。若对这张专辑不了解，请如实说明。`;

    try {
      if (refresh || !notesInflight.has(key)) {
        notesInflight.set(key, callAiChat({
          messages: [{ role: "user", content: prompt }],
          temperature: 0.4,
          scene: "notes",
          interactive
        }).finally(() => notesInflight.delete(key)));
      }
      const markdown = (await notesInflight.get(key)) + (noteFacts
        ? "\n\n> 资料依据：音乐文件标签 / 音源信息；其余内容由 AI 撰写，仅供参考"
        : "\n\n> 未查到资料，本文由 AI 根据常识撰写，仅供参考");
      try { localStorage.setItem(key, markdown); } catch {}
      // 生成期间已经切到别的专辑，就只缓存不渲染。
      if (notesRenderVersion !== version) return;
      renderCachedNote(track, markdown);
    } catch (err) {
      if (notesRenderVersion !== version) return;
      if (err instanceof AiUnavailableError) {
        renderNotePromptCard(track);
        return;
      }
      container.innerHTML = `
        <div class="notes-empty-card">
          <div style="color:var(--danger); font-weight:600; margin-bottom:8px;">手札生成失败</div>
          <div style="font-size:12.5px; color:var(--muted); margin-bottom:16px;">${escapeHtml(err.message)}</div>
          <button type="button" id="btnRetryNotes" class="ghost">重试</button>
        </div>`;
      $("btnRetryNotes")?.addEventListener("click", () => generateNotesForTrack(track, true));
    }
  }

  /**
   * The model's Markdown as HTML, line by line: headings, lists, quotes and tables (shown as one
   * entry per row, since a wide table does not fit the side panel). Escaped first: the text may
   * repeat song metadata that contains HTML.
   */
  function notesHtml(markdown) {
    const inline = text => escapeHtml(text)
      .replace(/\*\*(.+?)\*\*/g, '<strong style="color:var(--ink);">$1</strong>')
      .replace(/(^|[^*])\*([^*\n]+)\*/g, "$1<em>$2</em>");
    const cells = line => line.trim().replace(/^\|/, "").replace(/\|$/, "").split("|").map(c => c.trim());
    const out = [];
    let header = null;
    let paragraph = [];
    const flush = () => {
      if (paragraph.length) out.push(`<p class="notes-p">${paragraph.join("<br>")}</p>`);
      paragraph = [];
    };
    // Some models put a whole table on one line ("| a | b | |---|---| | c | d |"): split the rows.
    const lines = String(markdown || "").replace(/\|[ \t]+\|(?=[ \t]*[^|\s])/g, "|\n|").split(/\r?\n/);
    for (const raw of lines) {
      const line = raw.trim();
      if (!line) { flush(); header = null; continue; }
      if (/^\|.*\|$/.test(line)) {
        flush();
        const row = cells(line);
        if (row.every(c => /^:?-{2,}:?$/.test(c))) continue;
        if (!header) { header = row; continue; }
        const [first, ...rest] = row;
        const detail = rest.map((c, i) => (rest.length > 1 && header[i + 1]
          ? `<span class="notes-label">${inline(header[i + 1])}：</span>` : "") + inline(c)).join("<br>");
        out.push(`<div class="notes-item"><div class="notes-item-title">${inline(first)}</div><div>${detail}</div></div>`);
        continue;
      }
      header = null;
      let m;
      if ((m = line.match(/^#{1,6}\s*(.+)$/))) { flush(); out.push(`<div class="notes-section-title">${inline(m[1])}</div>`); }
      else if (/^(-{3,}|\*{3,}|_{3,})$/.test(line)) flush();
      else if ((m = line.match(/^(?:[-*·•]|\d+[.、)])\s+(.+)$/))) { flush(); out.push(`<div class="notes-li">${inline(m[1])}</div>`); }
      else if ((m = line.match(/^>\s?(.*)$/))) { flush(); out.push(`<div class="notes-quote">${inline(m[1])}</div>`); }
      else paragraph.push(inline(line));
    }
    flush();
    return out.join("");
  }

  function renderCachedNote(track, markdown, fromPlayer = false) {
    const container = $("sideNotesContainer");
    const albumName = track.album || track.title;
    const qualityTag = track.audioQuality || (track.lossless ? "Hi-Res" : "无损");

    const formattedHtml = notesHtml(markdown);

    container.innerHTML = `
      <div class="notes-content-box">
        <div style="display:flex; justify-content:space-between; align-items:flex-start; margin-bottom:12px; gap:10px;">
          <div>
            <h3 style="font-size:16px; font-weight:750; margin:0 0 4px; color:var(--ink);">${escapeHtml(albumName)}</h3>
            <div style="font-size:13px; color:var(--gold);">${escapeHtml(track.artist || "未知艺人")}</div>
          </div>
          <div style="display:flex; gap:6px;">
            <button type="button" id="btnCopyNote" class="ghost" style="padding:4px 8px; font-size:11.5px;" title="复制文本">复制</button>
            <button type="button" id="btnRegenNote" class="ghost" style="padding:4px 8px; font-size:11.5px;" title="重新生成">重新生成</button>
          </div>
        </div>

        <div class="notes-meta-badges">
          <span class="notes-badge gold">${escapeHtml(qualityTag)}</span>
          <span class="notes-badge accent">${fromPlayer ? "✓ 已读取播放器手札" : "✓ AI 发烧手札已缓存"}</span>
        </div>

        <div class="notes-body">
          ${formattedHtml}
        </div>
      </div>`;

    $("btnCopyNote")?.addEventListener("click", () => {
      navigator.clipboard?.writeText(markdown).then(() => toast("手札文本已复制到剪贴板"));
    });
    $("btnRegenNote")?.addEventListener("click", () => {
      openConfirmModal("重新生成唱片手札", "确定要重新向 AI 请求生成本张唱片的手札吗？", () => {
        generateNotesForTrack(track, true, true);
      });
    });
  }

  // --- 专辑详情页 AI 发烧导赏与声学手札 ---
  function getAlbumCuratorCacheKey(album) {
    if (!album) return null;
    const alb = (album.title || album.name || "").trim().toLowerCase();
    const art = (album.artist || album.detail || "").trim().toLowerCase();
    return `ai_curator_album_${art}_${alb}`.replace(/[^a-z0-9_\u4e00-\u9fa5]/g, "");
  }

  async function renderAlbumDetailCurator(album, tracks, prefix = "album", isCurrent = () => true) {
    const card = $(`${prefix}AiCuratorCard`);
    if (!card || !album || !album.title) return;

    const albTitle = album.title || album.name || "";
    const artName = album.artist || album.detail || "";
    const cacheKey = getAlbumCuratorCacheKey(album);
    const cachedRaw = cacheKey ? localStorage.getItem(cacheKey) : null;

    const tagEl = $(`${prefix}CuratorAcousticTag`);
    const textEl = $(`${prefix}CuratorText`);
    const gearBox = $(`${prefix}CuratorGearBox`);
    const gearText = $(`${prefix}CuratorGearText`);
    const keyTracksEl = $(`${prefix}CuratorKeyTracks`);
    const refreshBtn = $(`btnRefresh${prefix.charAt(0).toUpperCase() + prefix.slice(1)}Curator`);

    const applyCuratorData = (data) => {
      card.hidden = false;
      if (tagEl) tagEl.textContent = data.acoustic_highlight || data.genre || "发烧推荐";
      if (textEl) {
        textEl.textContent = data.review || data.audiophile_review || data.summary || "";
        const note = document.createElement("div");
        note.className = "ai-source-note";
        note.textContent = data.savedFile ? "读取自播放器的已保存手札" : "AI 根据常识撰写，未核对资料，仅供参考";
        textEl.style.whiteSpace = data.savedFile ? "pre-wrap" : "";
        textEl.appendChild(note);
      }
      if (gearBox && gearText) {
        if (data.gear_tip || data.gearTip) {
          gearText.textContent = data.gear_tip || data.gearTip;
          gearBox.hidden = false;
        } else {
          gearBox.hidden = true;
        }
      }
      if (keyTracksEl) {
        keyTracksEl.replaceChildren();
        // Only songs that are really on the album: the model sometimes names ones that are not.
        const onAlbum = name => tracks?.some(t => t.title && (t.title.includes(name) || name.includes(t.title)));
        const keyList = (data.key_tracks || data.keyTracks || [])
          .filter(name => typeof name === "string" && name && (!tracks?.length || onAlbum(name)));
        if (Array.isArray(keyList) && keyList.length > 0) {
          const lbl = document.createElement("span");
          lbl.style.fontSize = "11.5px";
          lbl.style.color = "var(--muted)";
          lbl.textContent = "高光必听：";
          keyTracksEl.appendChild(lbl);

          keyList.forEach(trkTit => {
            const pill = document.createElement("button");
            pill.type = "button";
            pill.className = "ai-curator-key-track-pill";
            pill.innerHTML = `<svg class="icon" style="width:11px;height:11px;"><use href="#i-play"/></svg> <span>${escapeHtml(trkTit)}</span>`;
            pill.addEventListener("click", e => {
              e.stopPropagation();
              const match = tracks?.find(t => t.title && (t.title.includes(trkTit) || trkTit.includes(t.title)));
              if (match) {
                playTracks([match]);
              } else {
                toast(`正在全网检索播放「${artName} - ${trkTit}」…`);
                call("library", { action: "tidal-search", query: `${artName} ${trkTit}` }).then(r => {
                  if (isCurrent() && r.tracks?.length) playTracks(r.tracks);
                });
              }
            });
            keyTracksEl.appendChild(pill);
          });
        }
      }
    };

    card.hidden = false;
    if (refreshBtn) { refreshBtn.onclick = null; refreshBtn.disabled = false; }
    if (tagEl) tagEl.textContent = "唱片手札";
    if (textEl) textEl.textContent = "正在读取已保存的手札…";
    if (gearBox) gearBox.hidden = true;
    if (keyTracksEl) keyTracksEl.replaceChildren();

    let displayed = null;
    const localTrack = tracks?.find(track => track.kind === "local");
    if (localTrack) {
      try {
        const saved = await call("library", { action: "album-notes", id: localTrack.id });
        if (!isCurrent()) return;
        if (saved.text?.trim()) displayed = { review: saved.text, genre: "唱片手札", savedFile: true };
      } catch {
        if (!isCurrent()) return;
      }
    }
    if (!displayed && cachedRaw) {
      try { displayed = JSON.parse(cachedRaw); }
      catch { localStorage.removeItem(cacheKey); }
    }
    if (displayed) applyCuratorData(displayed);
    else if (textEl) textEl.textContent = "暂无已保存的导赏，点击生成。";

    if (refreshBtn) {
      refreshBtn.onclick = (e) => {
        e.stopPropagation();
        if (!isCurrent() || refreshBtn.disabled) return;
        refreshBtn.disabled = true;
        card.hidden = false;
        if (tagEl) tagEl.textContent = "重新分析…";
        if (textEl) textEl.innerHTML = `<span style="color:var(--muted);"><svg class="icon" style="width:14px;height:14px;vertical-align:-2px;"><use href="#i-sparkles"/></svg> 正在重新深度剖析母带与声学表现…</span>`;
        if (gearBox) gearBox.hidden = true;
        if (keyTracksEl) keyTracksEl.replaceChildren();

        generateAndCacheAlbumCurator(album, tracks, cacheKey).then(data => {
          if (!isCurrent()) return;
          if (data) { displayed = data; applyCuratorData(data); }
          toast("发烧导赏已更新！");
        }).catch(err => {
          if (!isCurrent()) return;
          if (displayed) { applyCuratorData(displayed); toast(`生成失败：${err.message}`, "i-trash"); }
          else if (textEl) textEl.textContent = `生成失败: ${err.message}`;
        }).finally(() => { if (isCurrent()) refreshBtn.disabled = false; });
      };
    }
  }

  async function generateAndCacheAlbumCurator(album, tracks, cacheKey) {
    const albTitle = album.title || album.name || "";
    const artName = album.artist || album.detail || "未知艺人";
    const trackNames = (tracks || []).slice(0, 10).map(t => t.title).filter(Boolean).join("、");

    const prompt = `你是一位享誉业界的顶级发烧唱片策展人与母带声学工程师。
请为专辑《${albTitle}》（艺人：${artName}${trackNames ? `，收录代表曲目：${trackNames}` : ""}）撰写一份精练、深度且极富发烧品味的【唱片声学鉴赏导读】。

请以纯 JSON 格式输出，严格符合以下字段：
{
  "genre": "细分发烧流派标签（如：室内融合爵士 / 模拟母带人声 / 德奥交响）",
  "acoustic_highlight": "声学亮点精炼标签（如：大提琴松香感、30Hz极低频下潜、极高频空气感）",
  "review": "发烧深度点评（约 80-140 字，点评录音质感、母带声场纵深、器乐结像层次与情感张力）",
  "gear_tip": "回放器材建议（约 20-35 字，如：适合高阻动圈驱动以展现饱满中频，或平板耳机以还原极致细节）",
  "key_tracks": ["真实收录于该专辑中的最具代表性的高光单曲1", "高光单曲2"]
}`;

    const reply = await callAiChat({
      messages: [{ role: "user", content: prompt }],
      temperature: 0.4,
      scene: "album",
      interactive: false
    });

    const parsed = extractJson(reply);
    if (!parsed || !parsed.review) {
      throw new Error("未能生成有效导读数据");
    }

    if (cacheKey) {
      try {
        localStorage.setItem(cacheKey, JSON.stringify(parsed));
      } catch {}
    }
    return parsed;
  }


  // --- Feature 1: AI 发烧心境电台（深度唤醒机内曲库，免打字沉浸秒播） ---
  const AI_MOOD_PRESETS = [
    {
      id: "strings",
      title: "🎻 室内乐·松香泛音",
      icon: "🎻",
      query: "极具松香摩擦质感与高频空气感的小提琴、大提琴室内乐与弦乐协奏曲名盘",
      keywords: ["violin", "concerto", "mozart", "paganini", "chua", "chloe", "小提琴", "协奏曲", "室内乐", "弦乐", "提琴", "大提琴", "bach", "brahms"],
      quickGuide: "着重品味弦乐擦弦的松香泛音细节与空气感，琴体木质共鸣醇厚自然，考验耳机的极高频延展与微动态响应。"
    },
    {
      id: "piano",
      title: "🎹 肖邦夜曲·琴键微光",
      icon: "🎹",
      query: "琴键颗粒感通透、深夜静谧空间残响与微弱触键泛音的古典钢琴名盘",
      keywords: ["chopin", "nocturne", "piano", "hicks", "肖邦", "夜曲", "钢琴", "独奏", "键盘", "rubinstein", "pires", "argerich"],
      quickGuide: "静心感受琴槌轻触钢丝的呢喃与踏板延音泛音，声场残响宁静开阔，极度适合深夜独处聆听。"
    },
    {
      id: "oriental",
      title: "🏮 东方意境·梁祝民乐",
      icon: "🏮",
      query: "东方婉转旋律、民族管弦乐与梁祝小提琴交响协奏曲高保真发烧唱片",
      keywords: ["butterfly lovers", "梁祝", "阿嬷", "陈佳", "东方", "中国", "民乐", "情书", "古筝", "二胡", "琵琶", "雨果"],
      quickGuide: "东方式写意抒情与管弦乐团磅礴气势交融，高胡与小提琴如泣如诉，线条极度顺滑耐听。"
    },
    {
      id: "live_vocal",
      title: "🎙️ 现场原声·毒性人声",
      icon: "🎙️",
      query: "现场舞台Live沉浸感、人声口型结像极其清晰温润的发烧民谣与女声",
      keywords: ["live", "tour", "doudou", "春夏秋冬", "现场", "民谣", "陈佳", "情书", "原声", "蔡琴", "邓丽君", "vocal"],
      quickGuide: "人声口型结像高度凝聚靠前，呼吸气声与现场舞台混响空间感触手可及，中频饱满温润有肉感。"
    },
    {
      id: "deep_jazz",
      title: "☕ 深夜微醺·慢调爵士",
      icon: "☕",
      query: "具有ECM或Blue Note标志性清冷声场、低音大提琴拨弦肉感与沙哑萨克斯的慢调爵士名盘",
      keywords: ["jazz", "sax", "trio", "ecm", "爵士", "萨克斯", "夜曲", "miles", "coltrane", "bill evans", "jarrett"],
      quickGuide: "低音提琴拨弦弹性十足，鼓刷拂过铜钹的沙沙声清晰逼真，萨克斯管壁金属共振如在耳畔。"
    },
    {
      id: "dynamic_orchestra",
      title: "💥 大动态爆棚·交响试金",
      icon: "💥",
      query: "具有极深声场纵深、定音鼓捶击瞬态爆发力与管弦齐鸣大动态的顶级交响试音天碟",
      keywords: ["symphony", "orchestra", "concerto", "交响", "管弦", "合奏", "动态", "telarc", "mahler", "tchaikovsky"],
      quickGuide: "大编制交响乐队齐奏时层次井然，考验播放器材的推力储备与声场下盘控制力，动态大起大落极具震撼力。"
    },
    {
      id: "ambient_nordic",
      title: "❄️ 冷冽极简·北欧声场",
      icon: "❄️",
      query: "具有Sigur Rós、Ólafur Arnalds风格的冰岛清冷空灵氛围后摇与新古典极简声场",
      keywords: ["ambient", "post-rock", "minimal", "nordic", "后摇", "氛围", "新古典", "冰岛", "极简", "olafur", "sigur"],
      quickGuide: "声场如同极地冰原般空旷通透，微妙的合成器微光与真实弦乐交织，带给人纯净的心灵洗涤。"
    },
    {
      id: "soundtrack_peace",
      title: "🌧️ 雨天独处·电影原声",
      icon: "🌧️",
      query: "具有深刻故事叙事感、管弦与钢琴交织的电影大师级电影原声配乐名作",
      keywords: ["soundtrack", "ost", "score", "原声", "电影", "情书", "久石让", "坂本龙一", "morricone", "zimmer"],
      quickGuide: "叙事氛围感与画面感极强，优美的器乐独奏缓缓流淌，陪伴每一个安静独处的阅读或思绪时刻。"
    }
  ];

  let activeMoodRadioId = null;
  let cachedLocalTracksForMood = null;

  let cachedLocalTracksRevision = null;
  let localTracksPromise = null;

  // 整个本地曲库（分页拉全，最多 5000 首）；曲库文件变化后自动失效。
  async function getLocalTracksCache() {
    const revision = lastState?.filesRevision ?? null;
    if (cachedLocalTracksForMood && cachedLocalTracksForMood.length > 0 && revision === cachedLocalTracksRevision) {
      return cachedLocalTracksForMood;
    }
    if (localTracksPromise) return localTracksPromise;
    localTracksPromise = (async () => {
      const all = [];
      let offset = 0;
      try {
        while (offset >= 0 && all.length < 5000) {
          const res = await call("library", { action: "local", query: "", offset, limit: 500 });
          if (!res || !Array.isArray(res.tracks)) break;
          all.push(...res.tracks);
          offset = typeof res.next === "number" ? res.next : -1;
        }
      } catch (e) {
        console.warn("Fetch local tracks err", e);
      }
      if (all.length) {
        cachedLocalTracksForMood = all;
        cachedLocalTracksRevision = revision;
      }
      return all.length ? all : (cachedLocalTracksForMood || []);
    })().finally(() => { localTracksPromise = null; });
    return localTracksPromise;
  }

  // 时段感知：按当前时段的预设偏好 + 听众在这个时段实际点过的心境排序。
  const MOOD_TIME_AFFINITY = {
    morning: ["strings", "piano", "oriental", "live_vocal"],
    afternoon: ["live_vocal", "oriental", "dynamic_orchestra", "strings"],
    evening: ["deep_jazz", "soundtrack_peace", "live_vocal", "piano"],
    night: ["deep_jazz", "ambient_nordic", "piano", "soundtrack_peace"]
  };
  const MOOD_HISTORY_KEY = "tidal_mood_hours";

  function moodTimeBucket(hour = new Date().getHours()) {
    if (hour >= 5 && hour < 11) return "morning";
    if (hour >= 11 && hour < 17) return "afternoon";
    if (hour >= 17 && hour < 22) return "evening";
    return "night";
  }

  function moodHistory() {
    try { return JSON.parse(localStorage.getItem(MOOD_HISTORY_KEY) || "{}") || {}; } catch { return {}; }
  }

  function recordMoodLaunch(moodId) {
    const history = moodHistory();
    const bucket = moodTimeBucket();
    history[bucket] = history[bucket] || {};
    history[bucket][moodId] = (history[bucket][moodId] || 0) + 1;
    try { localStorage.setItem(MOOD_HISTORY_KEY, JSON.stringify(history)); } catch {}
  }

  function orderedMoodPresets() {
    const bucket = moodTimeBucket();
    const preferred = MOOD_TIME_AFFINITY[bucket] || [];
    const learned = moodHistory()[bucket] || {};
    return AI_MOOD_PRESETS
      .map((mood, i) => {
        const rank = preferred.indexOf(mood.id);
        const score = (rank >= 0 ? (preferred.length - rank) * 2 : 0) + Math.min(6, (learned[mood.id] || 0) * 1.5) - i * 0.01;
        return { mood, score };
      })
      .sort((a, b) => b.score - a.score)
      .map(item => item.mood);
  }

  let moodChipsBucket = moodTimeBucket();
  setInterval(() => {
    if (moodTimeBucket() === moodChipsBucket) return;
    moodChipsBucket = moodTimeBucket();
    renderAiMoodRadioChips("aiMoodRadioChipsLib");
    renderAiMoodRadioChips("aiMoodRadioChipsSearch");
  }, 10 * 60 * 1000);

  function renderAiMoodRadioChips(containerId) {
    const container = $(containerId);
    if (!container) return;
    container.replaceChildren();
    const frag = document.createDocumentFragment();

    orderedMoodPresets().forEach(mood => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "ai-mood-chip";
      btn.dataset.moodId = mood.id;
      if (activeMoodRadioId === mood.id) btn.classList.add("active");
      btn.innerHTML = `<span>${mood.icon}</span> <span>${escapeHtml(mood.title.split("·")[1] || mood.title)}</span>`;
      btn.title = mood.quickGuide;
      btn.addEventListener("click", () => {
        launchAiMoodRadio(mood.id);
      });
      frag.appendChild(btn);
    });

    container.appendChild(frag);
  }

  async function launchAiMoodRadio(moodId) {
    const mood = AI_MOOD_PRESETS.find(m => m.id === moodId);
    if (!mood) return;

    activeMoodRadioId = moodId;
    $("moodRadioModal")?.classList.remove("active");
    recordMoodLaunch(moodId);
    document.querySelectorAll(".ai-mood-chip").forEach(btn => {
      btn.classList.toggle("active", btn.dataset.moodId === moodId);
    });

    // 1. 本地曲库毫秒级穿透与秒起播 (Zero-Latency Local Penetration)
    const localTracks = await getLocalTracksCache();
    let localMatches = [];
    if (localTracks.length > 0) {
      localMatches = localTracks.filter(t => {
        const text = `${t.title || ""} ${t.artist || ""} ${t.album || ""} ${t.genre || ""}`.toLowerCase();
        return mood.keywords.some(kw => text.includes(kw));
      });
    }

    if (localMatches.length > 0) {
      toast(`🎵 已唤醒本机 ${localMatches.length} 首【${mood.title}】无损音频，正在即刻起播！`);
      playTracks(localMatches, false, 0);
    } else {
      toast(`正在启动【${mood.title}】并全网调度同频发烧母带…`);
    }

    // 2. 切换到 AI 寻歌看板展示发烧导赏与同频唱片
    showView("search");
    document.querySelectorAll("[data-nav]").forEach(b => b.setAttribute("aria-current", String(b.dataset.nav === "viewSearch")));
    document.querySelectorAll("[data-search-src]").forEach(b => b.setAttribute("aria-current", String(b.dataset.searchSrc === "ai")));
    currentSearchSource = "ai";
    syncSearchSourceControls();
    if ($("aiInspirationChips")) $("aiInspirationChips").hidden = false;
    if ($("globalSearchInput")) $("globalSearchInput").value = mood.query;

    const rev = ++searchRevision;
    resetSearchLayout();

    if ($("aiCuratorBanner")) {
      if ($("aiCuratorTitle")) $("aiCuratorTitle").textContent = `✨ ${mood.title}`;
      if ($("aiCuratorGuide")) $("aiCuratorGuide").textContent = mood.quickGuide;
      if ($("aiCuratorGearFocus")) {
        $("aiCuratorGearFocus").textContent = `🎧 正在沉浸播放本机 ${localMatches.length} 首高保真音频 · ${mood.quickGuide}`;
        $("aiCuratorGearFocus").hidden = false;
      }
      $("aiCuratorBanner").hidden = false;
    }

    // 3. 后台智能补齐与云端 Hi-Res 唱片注入
    searchMessage(`已唤醒机内 ${localMatches.length} 首音轨起播，正在检索全网同频顶级发烧名盘…`);

    try {
      const prompt = `你是一位精通各类音乐母带录音、编曲配器与高保真发烧音响鉴赏的顶级音乐顾问与唱片导赏家。
当前用户正在山灵便携播放器上收听【${mood.title}】心境电台。
心境声学诉求：'${mood.query}'。

【重要专业红线】：
1. 真实存在性：所有推荐必须是主流流媒体（TIDAL / 网易云）真实公开发行的标准真实唱片，绝对不允许虚构任何不存在的专辑名或曲目！
2. 命题切合度：必须完全契合【${mood.title}】的艺术造诣与母带声学特质！
3. 请精选推荐 3-5 张在艺术造诣、器乐编排、母带品质与动态细节上极其契合的高水准唱片（兼顾国际与华语优质制作）。

输出必须严格为标准合法 JSON 格式，绝不允许任何 Markdown 外壳（如 \`\`\`json 标记）：
{
  "theme": "${mood.title}",
  "listening_guide": "结合该心境的专业发烧听音导赏分析（约 100-180 字）...",
  "recommended_gear_focus": "重点品味要点（约 30-60 字）",
  "recommendations": [
    {
      "album": "准确的唱片原名（以流媒体收录名为准）",
      "album_alt": "中文或英文常用别名",
      "artist": "准确的艺人名字",
      "artist_alt": "艺人英文或中文别名",
      "key_track": "代表高光单曲名（真实收录于该唱片中）",
      "genre": "细分发烧流派标签",
      "release_year": "发行年份",
      "acoustic_highlight": "发烧亮点标签",
      "recommendation_reason": "深度推荐理由（约 60-120 字）"
    }
  ]
}`;

      const aiReply = await callAiChat({
        messages: [{ role: "user", content: prompt }],
        temperature: 0.65,
        scene: "mood"
      });
      if (rev !== searchRevision) return;

      const parsed = extractJson(aiReply);
      const recs = parsed?.recommendations || [];

      if (recs.length > 0) {
        if ($("aiCuratorGuide")) $("aiCuratorGuide").textContent = parsed.listening_guide || mood.quickGuide;
        if ($("aiCuratorGearFocus") && parsed.recommended_gear_focus) {
          $("aiCuratorGearFocus").textContent = `🎧 重点品味要点：${parsed.recommended_gear_focus}（机内已起播 ${localMatches.length} 首）`;
          $("aiCuratorGearFocus").hidden = false;
        }

        const matchedCards = await Promise.all(recs.map(resolveRecommendationItem));
        if (rev !== searchRevision) return;

        lastAiRecommendations = matchedCards;
        const downloadableCards = matchedCards.filter(c => c.canDownload && c.rawAlbum);
        selectedAiCardIds = new Set(downloadableCards.map(c => c.id));
        updateAiSelectedCount();

        $("searchCardsTitle").textContent = `云端同频发烧唱片推荐 (${matchedCards.length}) · 支持一键勾选下载至机身`;
        $("searchCardsTitle").hidden = false;
        $("searchCardsGrid").hidden = false;
        $("searchTrackList").hidden = true;

        renderAiRecommendationCards(matchedCards, $("searchCardsGrid"));

        // 将云端匹配的高光单曲追加在播放队列后面，达成连绵不绝的沉浸听音
        const cloudTracks = matchedCards.map(c => c.trackObj).filter(Boolean);
        if (localMatches.length === 0 && cloudTracks.length > 0) {
          playTracks(cloudTracks, false, 0);
        }
      }
    } catch (err) {
      console.warn("Mood background enrich err", err);
      if (localMatches.length > 0) {
        $("searchCardsTitle").textContent = `机内已唤醒无损音频 (${localMatches.length})`;
        $("searchCardsTitle").hidden = false;
      }
    }
  }
  let lastAiRecommendations = [];
  let selectedAiCardIds = new Set();

  function updateAiSelectedCount() {
    const downloadableCount = lastAiRecommendations.filter(c => c.canDownload && c.rawAlbum).length;
    const count = selectedAiCardIds.size;
    if ($("aiSelectedDlCount")) $("aiSelectedDlCount").textContent = String(count);
    const btnDl = $("btnAiDownloadSelected");
    if (btnDl) {
      btnDl.style.opacity = count > 0 ? "1" : "0.5";
      btnDl.style.pointerEvents = count > 0 ? "" : "none";
    }
    const selectBar = $("aiSelectionBar");
    if (selectBar) {
      selectBar.hidden = downloadableCount === 0;
    }
  }
  let aiSearchSession = {
    initialQuery: "",
    turnCount: 0,
    seenAlbums: new Set(),
    initialSnapshot: null
  };

  function renderAiCategoryChips(cat) {
    currentAiInspirationCat = cat;
    const container = $("aiChipsList");
    if (!container) return;
    container.replaceChildren();
    const list = AI_INSPIRATION_DATA[cat] || AI_INSPIRATION_DATA.instrument;
    const frag = document.createDocumentFragment();
    list.forEach(item => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "ai-chip";
      btn.textContent = item.title;
      btn.dataset.query = item.query;
      btn.addEventListener("click", () => {
        $("globalSearchInput").value = item.query;
        document.querySelectorAll("[data-search-src]").forEach(b => {
          b.setAttribute("aria-current", String(b.dataset.searchSrc === "ai"));
        });
        currentSearchSource = "ai";
        syncSearchSourceControls();
        if ($("aiInspirationChips")) $("aiInspirationChips").hidden = false;
        if ($("searchKindTabs")) $("searchKindTabs").hidden = true;
        updateAiNowPlayingSeed();
        executeGlobalSearch();
      });
      frag.appendChild(btn);
    });
    container.appendChild(frag);

    document.querySelectorAll("[data-ai-cat]").forEach(pill => {
      pill.setAttribute("aria-current", String(pill.dataset.aiCat === cat));
    });
  }

  function updateAiNowPlayingSeed() {
    const pill = $("aiSeedNowPlaying");
    const text = $("aiSeedNowPlayingText");
    if (!pill || !text) return;
    const isAi = currentSearchSource === "ai";
    const cur = (lastState && lastState.queue && lastState.queue[lastState.index]) || null;
    if (isAi && cur && cur.title) {
      text.textContent = `🎵 正在播放：《${cur.title}》- ${cur.artist || "未知"} · 点击深度以歌寻歌`;
      pill.hidden = false;
    } else {
      pill.hidden = true;
    }
  }


  // --- Smart High-Fidelity Audiophile Match Engine (置信度打分与跨源精准匹配) ---
  function cleanAiTitle(str) {
    if (!str) return "";
    return str
      .replace(/\(.*?\)|\[.*?\]/g, "")
      .replace(/[^\w\s\u4e00-\u9fa5\u3040-\u30ff]/g, " ")
      .replace(/\s+/g, " ")
      .trim()
      .toLowerCase();
  }

  function computeStringSimilarity(s1, s2) {
    const a = cleanAiTitle(s1);
    const b = cleanAiTitle(s2);
    if (!a || !b) return 0;
    if (a === b) return 1.0;
    if (a.includes(b) || b.includes(a)) {
      return Math.min(a.length, b.length) / Math.max(a.length, b.length);
    }
    const bigrams = s => {
      const set = new Set();
      for (let i = 0; i < s.length - 1; i++) set.add(s.slice(i, i + 2));
      return set;
    };
    const b1 = bigrams(a);
    const b2 = bigrams(b);
    if (!b1.size || !b2.size) return 0;
    let intersect = 0;
    b1.forEach(bg => { if (b2.has(bg)) intersect++; });
    return intersect / (b1.size + b2.size - intersect);
  }

  function evaluateCandidateMatch(target, candidate) {
    if (!candidate) return 0;
    const candArt = candidate.artist || candidate.subtitle || "";
    const candAlb = candidate.album || candidate.title || "";
    const candTrk = candidate.title || "";

    const targetArts = [target.artist, target.artist_alt].filter(Boolean);
    let artScore = 0;
    for (const tart of targetArts) {
      artScore = Math.max(artScore, computeStringSimilarity(tart, candArt));
    }
    // 艺人相似度门禁：低于 0.4 直接归零，彻底杜绝张冠李戴！
    if (artScore < 0.4) return 0;

    const targetAlbs = [target.album, target.album_alt].filter(Boolean);
    let albScore = 0;
    for (const talb of targetAlbs) {
      albScore = Math.max(albScore, computeStringSimilarity(talb, candAlb));
    }

    const targetTrks = [target.key_track, target.key_track_alt].filter(Boolean);
    let trkScore = 0;
    for (const ttrk of targetTrks) {
      trkScore = Math.max(trkScore, computeStringSimilarity(ttrk, candTrk));
    }

    return artScore * 0.4 + Math.max(albScore, trkScore) * 0.6;
  }

  async function resolveRecommendationItem(item) {
    // 1. 本地曲库优先高置信度匹配
    try {
      const resLocal = await call("library", { action: "local", query: item.artist }).catch(() => ({ tracks: [] }));
      if (resLocal.tracks && resLocal.tracks.length > 0) {
        let bestLocal = null;
        let bestLocalScore = 0;
        for (const t of resLocal.tracks) {
          const sc = evaluateCandidateMatch(item, t);
          if (sc > bestLocalScore) {
            bestLocalScore = sc;
            bestLocal = t;
          }
        }
        if (bestLocalScore >= 0.68) {
          return {
            source: "local",
            sourceBadge: "本地已收录 · 无损FLAC",
            sourceColor: "var(--accent)",
            id: bestLocal.id,
            title: bestLocal.album || item.album,
            artist: bestLocal.artist || item.artist,
            year: bestLocal.year || item.release_year || "",
            keyTrack: bestLocal.title || item.key_track,
            coverUrl: `/api/artwork/${bestLocal.id}`,
            trackObj: bestLocal,
            rawAlbum: null,
            canDownload: false,
            isLocal: true,
            item
          };
        }
      }
    } catch (err) {
      console.warn("Local match err", err);
    }

    // 2. 并行跨源候选池（TIDAL 专辑、TIDAL 单曲、网易云单曲）
    try {
      const artClean = item.artist;
      const albClean = item.album;
      const trkClean = item.key_track || albClean;

      const pTidalAlb = call("library", {
        action: "tidal-collections",
        kind: "ALBUM",
        query: `${artClean} ${albClean}`
      }).catch(() => ({ collections: [] }));

      const pTidalTrk = call("library", {
        action: "tidal-search",
        query: `${artClean} ${trkClean}`
      }).catch(() => ({ tracks: [] }));

      const pNeteaseTrk = call("library", {
        action: "netease-search",
        query: `${artClean} ${trkClean}`
      }).catch(() => ({ tracks: [] }));

      const [resTidalAlb, resTidalTrk, resNeteaseTrk] = await Promise.all([pTidalAlb, pTidalTrk, pNeteaseTrk]);

      // 打分评估
      let bestTidalAlb = null, bestTidalAlbScore = 0;
      for (const c of (resTidalAlb.collections || []).slice(0, 6)) {
        const sc = evaluateCandidateMatch(item, c);
        if (sc > bestTidalAlbScore) {
          bestTidalAlbScore = sc;
          bestTidalAlb = c;
        }
      }

      let bestTidalTrk = null, bestTidalTrkScore = 0;
      for (const t of (resTidalTrk.tracks || []).slice(0, 6)) {
        const sc = evaluateCandidateMatch(item, t);
        if (sc > bestTidalTrkScore) {
          bestTidalTrkScore = sc;
          bestTidalTrk = t;
        }
      }

      let bestNetTrk = null, bestNetTrkScore = 0;
      for (const t of (resNeteaseTrk.tracks || []).slice(0, 6)) {
        const sc = evaluateCandidateMatch(item, t);
        if (sc > bestNetTrkScore) {
          bestNetTrkScore = sc;
          bestNetTrk = t;
        }
      }

      const maxTidalScore = Math.max(bestTidalAlbScore, bestTidalTrkScore);

      // 规则 A: 网易云精准命中且得分显著高于 TIDAL（典型如华语经典试音碟、东方民族录音）
      if (bestNetTrkScore >= 0.70 && bestNetTrkScore > maxTidalScore) {
        return {
          source: "netease",
          sourceBadge: "网易云 · 无损",
          sourceColor: "#e60026",
          id: bestNetTrk.id,
          title: bestNetTrk.album || item.album,
          artist: bestNetTrk.artist || item.artist,
          year: item.release_year || "",
          keyTrack: bestNetTrk.title,
          coverUrl: bestNetTrk.cover || "",
          trackObj: bestNetTrk,
          rawAlbum: null,
          canDownload: false,
          isLocal: false,
          item
        };
      }

      // 规则 B: TIDAL 专辑或单曲命中，提供 Hi-Res 母带
      if (maxTidalScore >= 0.55) {
        const cover = (bestTidalAlb && bestTidalAlb.coverUrl) || (bestTidalTrk && bestTidalTrk.cover) || "";
        return {
          source: "tidal",
          sourceBadge: "TIDAL · Hi-Res",
          sourceColor: "var(--gold)",
          id: bestTidalAlb ? bestTidalAlb.id : (bestTidalTrk ? bestTidalTrk.id : `ai-${Date.now()}`),
          title: bestTidalAlb ? bestTidalAlb.title : (bestTidalTrk?.album || item.album),
          artist: bestTidalAlb ? (bestTidalAlb.subtitle || item.artist) : (bestTidalTrk?.artist || item.artist),
          year: item.release_year || "",
          keyTrack: bestTidalTrk ? bestTidalTrk.title : (item.key_track || item.album),
          coverUrl: cover,
          trackObj: bestTidalTrk,
          rawAlbum: bestTidalAlb ? { ...bestTidalAlb, source: "tidal" } : null,
          canDownload: !!bestTidalAlb,
          isLocal: false,
          item
        };
      }

      // 规则 C: 网易云作为良好兜底
      if (bestNetTrkScore >= 0.55) {
        return {
          source: "netease",
          sourceBadge: "网易云 · 无损",
          sourceColor: "#e60026",
          id: bestNetTrk.id,
          title: bestNetTrk.album || item.album,
          artist: bestNetTrk.artist || item.artist,
          year: item.release_year || "",
          keyTrack: bestNetTrk.title,
          coverUrl: bestNetTrk.cover || "",
          trackObj: bestNetTrk,
          rawAlbum: null,
          canDownload: false,
          isLocal: false,
          item
        };
      }

    } catch (err) {
      console.warn("Multi-source smart match err", err);
    }

    // 4. 彻底未匹配（得分过低拒绝强行张冠李戴，诚实展示全网探索卡片）
    return {
      source: "unmatched",
      sourceBadge: "全网探索",
      sourceColor: "var(--muted)",
      id: `ai-${Date.now()}-${Math.random()}`,
      title: item.album,
      artist: item.artist,
      year: item.release_year || "",
      keyTrack: item.key_track || item.album,
      coverUrl: "",
      trackObj: null,
      rawAlbum: null,
      canDownload: false,
      isLocal: false,
      item
    };
  }

  async function executeAiSearch(query, rev) {
    const kindLabel = currentSearchKind === "TRACK" ? "单曲" : currentSearchKind === "ARTIST" ? "艺人" : "唱片";
    searchMessage(`✨ AI 发烧音乐顾问正在进行声学研判与【${kindLabel}】策展…`);

    const contextInfo = [];
    const cur = (lastState && lastState.queue && lastState.queue[lastState.index]) || null;
    if (cur && cur.title) {
      contextInfo.push(`当前正在播放曲目：《${cur.title}》- 艺人：${cur.artist}，所属唱片：《${cur.album || "未知"}》，流派标签：${cur.genre || "发烧音乐"}`);
    }
    const localGenres = getCachedAiGenres();
    const genreKeys = Object.keys(localGenres).slice(0, 10);
    if (genreKeys.length) {
      contextInfo.push(`用户机内曲库涵盖的发烧细分流派示例：${genreKeys.join("、")}`);
    }

    let prompt;
    if (currentSearchKind === "TRACK") {
      prompt = `你是一位精通各类音乐母带录音、编曲配器与高保真发烧音响鉴赏的顶级音乐顾问。
用户当前的寻歌诉求是查找【高光发烧单曲】：'${query}'。

${contextInfo.length ? `【听音环境与上下文参考】\n${contextInfo.join("\n")}\n` : ""}

【专业度与真实性绝对红线（严防幻觉与张冠李戴）】：
1. 真实存在性：所有推荐单曲必须是主流流媒体（TIDAL / 网易云）真实公开发行的标准歌曲，必须严格真实收录在对应专辑中，严禁任何虚构！
2. 命题切合度：必须严谨紧扣用户的声学描述（如大提琴、低频瞬态、毒性人声等）！
3. 请同时提供标准歌曲名与中/英文常用译名、原版专辑名与艺人名。

请精选推荐 6-8 首在器乐质感、母带动态与声学细节上极其卓越的高光曲目。
输出必须严格为标准合法 JSON 格式，绝不允许任何 Markdown 外壳（如 \`\`\`json 标记）：
{
  "theme": "一段精炼的单曲策展主题概括（如：极低频瞬态与微动态试音名作）",
  "listening_guide": "专业的发烧单曲听音导赏分析（约 100-180 字），重点解析这些单曲的编曲织体、声场结像与高光细节...",
  "recommended_gear_focus": "重点品味要点（约 30-60 字）",
  "recommendations": [
    {
      "key_track": "歌曲原名（必填，以流媒体收录名为准）",
      "key_track_alt": "歌曲别名或英文译名（如无留空）",
      "album": "所属原版唱片原名（必填）",
      "album_alt": "唱片别名或英文名（如无留空）",
      "artist": "准确的艺人名字",
      "artist_alt": "艺人英文或中文别名（如无留空）",
      "genre": "细分发烧流派标签",
      "release_year": "发行年份",
      "acoustic_highlight": "发烧亮点标签（如：大提琴松香感、30Hz极低频下潜）",
      "recommendation_reason": "单曲深度推荐理由（约 60-120 字）"
    }
  ]
}`;
    } else if (currentSearchKind === "ARTIST") {
      prompt = `你是一位精通全球音乐历史、母带录音与大师级演绎的高保真发烧音乐顾问。
用户当前的寻歌诉求是查找【大师级音乐家/乐手】：'${query}'。

${contextInfo.length ? `【听音环境与上下文参考】\n${contextInfo.join("\n")}\n` : ""}

【专业度与真实性绝对红线】：
1. 真实存在性：推荐的音乐家与代表专辑必须真实存在于主流流媒体（TIDAL / 网易云），严禁任何虚构！
2. 命题切合度：必须完全契合用户所描述的乐器、学派或艺术风格！
3. 必须列出该音乐家最负盛名的一张发烧代表专辑(representative_album)与高光名曲(key_track)。

请精选推荐 4-6 位在此风格领域具备顶级艺术造诣的大师级音乐家。
输出必须严格为标准合法 JSON 格式，绝不允许任何 Markdown 外壳（如 \`\`\`json 标记）：
{
  "theme": "一段精炼的大师音乐家策展概括",
  "listening_guide": "音乐家流派谱系与艺术风格导赏分析（约 100-180 字）...",
  "recommended_gear_focus": "重点品味要点（约 30-60 字）",
  "recommendations": [
    {
      "artist": "音乐家准确名字",
      "artist_alt": "英文或中文译名",
      "album": "最核心的发烧代表唱片名",
      "album_alt": "唱片别名或英文译名",
      "key_track": "该唱片中最具代表性的高光单曲",
      "key_track_alt": "单曲别名或英文名",
      "genre": "主打发烧流派与主奏乐器",
      "release_year": "代表作年份",
      "acoustic_highlight": "演奏风格与录音辨识度标签",
      "recommendation_reason": "艺术造诣与必听推荐理由（约 60-120 字）"
    }
  ]
}`;
    } else {
      prompt = `你是一位精通各类音乐母带录音、编曲配器与高保真发烧音响鉴赏的顶级音乐顾问与唱片导赏家。
用户当前的寻歌诉求是查找【发烧唱片专辑】：'${query}'。

${contextInfo.length ? `【听音环境与上下文参考】\n${contextInfo.join("\n")}\n` : ""}

【专业度与真实性绝对红线（严防幻觉与张冠李戴）】：
1. 真实存在性：所有推荐必须是主流流媒体（TIDAL / 网易云）或发烧唱片厂牌（ECM, DG, Decca, Telarc, Chesky, Blue Note, Sony Classical 等）正式公开发行的标准真实唱片，绝对不允许虚构任何不存在的专辑名或曲目！
2. 命题切合度：必须严谨审题！如果用户问人声，只推荐人声唱片，严禁推荐纯器乐；如果问纯器乐，严禁推荐带人声歌曲；如果问特定乐器（大提琴、萨克斯、吉他、钢琴），必须以该乐器为主奏录音！
3. 真实收录名：请同时提供主流流媒体的标准名称以及中/英文常用别名（用于跨源精准索引），key_track 必须真实收录于该唱片中。

请精选推荐 5-7 张在艺术造诣、器乐编排、母带品质与动态细节上极其契合的高水准唱片（包含经典名盘与冷门宝藏，兼顾国际与华语优质制作）。
输出必须严格为标准合法 JSON 格式，绝不允许任何 Markdown 外壳（如 \`\`\`json 标记）：
{
  "theme": "一段精炼的策展主题概括（如：空灵极简的北欧声场探寻）",
  "listening_guide": "专业的发烧听音导赏分析（约 100-180 字），解析编曲配器、空间声场、母带动态取向与为何契合诉求...",
  "recommended_gear_focus": "重点品味要点（约 30-60 字，如：着重聆听大提琴松香泛音与低频瞬态）",
  "recommendations": [
    {
      "album": "准确的唱片原名（以流媒体收录名为准，勿附带多余符号）",
      "album_alt": "中文或英文常用别名（如无则留空）",
      "artist": "准确的艺人名字",
      "artist_alt": "艺人英文或中文别名（如：久石让 / Joe Hisaishi，蔡琴 / Tsai Chin，如无留空）",
      "key_track": "代表高光单曲名（必填，真实收录于该唱片的代表作）",
      "key_track_alt": "单曲别名或英文译名（如无留空）",
      "genre": "细分发烧流派标签（如：氛围后摇 / 室内融合爵士 / 模拟录音人声）",
      "release_year": "发行年份（如：2015）",
      "acoustic_highlight": "发烧亮点标签（如：24bit/96kHz母带、极高频空气感、定音鼓强弱动态）",
      "recommendation_reason": "深度推荐理由（约 60-120 字，分析器乐亮点与艺术水准）"
    }
  ]
}`;
    }

    try {
      const aiReply = await callAiChat({
        messages: [{ role: "user", content: prompt }],
        temperature: 0.65,
        scene: "search"
      });
      if (rev !== searchRevision) return;

      const parsed = extractJson(aiReply);
      const recs = parsed?.recommendations || parsed?.items || [];
      if (!recs.length) {
        throw new Error("AI 未能识别出符合发烧标准的唱片列表，请尝试更换描述");
      }

      resetSearchLayout();

      if ($("aiCuratorBanner")) {
        if ($("aiCuratorTitle")) $("aiCuratorTitle").textContent = parsed.theme ? `✨ ${parsed.theme}` : "AI 发烧唱片策展与鉴赏";
        if ($("aiCuratorGuide")) $("aiCuratorGuide").textContent = parsed.listening_guide || parsed.summary || "根据你的发烧品味精选推荐：";
        if ($("aiCuratorGearFocus")) {
          if (parsed.recommended_gear_focus) {
            $("aiCuratorGearFocus").textContent = `🎧 重点品味要点：${parsed.recommended_gear_focus}`;
            $("aiCuratorGearFocus").hidden = false;
          } else {
            $("aiCuratorGearFocus").hidden = true;
          }
        }
        $("aiCuratorBanner").hidden = false;
      }

      searchMessage("正在全网（本地曲库 / TIDAL / 网易云）跨源精准匹配高保真音频…");

      const matchedCards = await Promise.all(recs.map(resolveRecommendationItem));
      if (rev !== searchRevision) return;

      lastAiRecommendations = matchedCards;
      const playableCount = matchedCards.filter(c => c.trackObj).length;
      const downloadableCards = matchedCards.filter(c => c.canDownload && c.rawAlbum);

      // 默认全选可下载的专辑
      selectedAiCardIds = new Set(downloadableCards.map(c => c.id));
      updateAiSelectedCount();

      if ($("aiPlayAllCount")) $("aiPlayAllCount").textContent = String(playableCount);

      const entityName = currentSearchKind === "TRACK" ? "发烧单曲" : currentSearchKind === "ARTIST" ? "大师音乐家与代表作" : "发烧唱片";
      $("searchCardsTitle").textContent = `深度推荐${entityName} (${matchedCards.length})`;
      $("searchCardsTitle").hidden = false;
      $("searchCardsGrid").hidden = false;
      $("searchTrackList").hidden = true;

      renderAiRecommendationCards(matchedCards, $("searchCardsGrid"));

      aiSearchSession = {
        initialQuery: query,
        turnCount: 0,
        seenAlbums: new Set(recs.map(r => r.album).filter(Boolean)),
        initialSnapshot: {
          theme: parsed.theme,
          guide: parsed.listening_guide || parsed.summary,
          gearFocus: parsed.recommended_gear_focus || "",
          cards: matchedCards,
          playableCount,
          downloadCount: downloadableCards.length
        }
      };

      if ($("aiTurnBadge")) $("aiTurnBadge").hidden = true;
      if ($("btnAiResetTuning")) $("btnAiResetTuning").hidden = true;
      if ($("aiTuningInput")) $("aiTuningInput").value = "";

    } catch (err) {
      if (rev !== searchRevision) return;
      resetSearchLayout();
      searchMessage(`AI 寻歌失败：${err.message}`, true);
    }
  }

  let isAiRefining = false;

  async function executeAiRefinement(feedbackText) {
    if (isAiRefining) return;
    const baseQuery = aiSearchSession.initialQuery || $("globalSearchInput")?.value?.trim() || "";
    if (!baseQuery) {
      toast("请先进行基础寻歌策展后再进行微调", "i-info");
      return;
    }
    const currentRev = searchRevision;
    isAiRefining = true;

    const submitBtn = $("btnAiTuneSubmit");
    const originalBtnText = submitBtn ? submitBtn.innerHTML : "";
    if (submitBtn) {
      submitBtn.disabled = true;
      submitBtn.innerHTML = `<svg class="icon spinning" style="width:13px;height:13px;"><use href="#i-refresh"/></svg> 微调中…`;
    }
    document.querySelectorAll("#aiTuningChips .ai-tuning-chip").forEach(c => c.style.pointerEvents = "none");
    toast(`正在根据「${feedbackText.length > 10 ? feedbackText.slice(0, 10) + "…" : feedbackText}」进行审美定向偏转…`);

    const excludedList = Array.from(aiSearchSession.seenAlbums).slice(-25);
    const cur = (lastState && lastState.queue && lastState.queue[lastState.index]) || null;
    const contextPlaying = cur && cur.title ? `当前播放背景曲目：《${cur.title}》- ${cur.artist}（${cur.album || ""}）` : "";

    const prompt = `你是一位精通各类音乐母带录音、编曲配器与高保真发烧音响鉴赏的顶级音乐顾问与唱片导赏家。
这是我们针对发烧唱片策展的多轮交互对话。

【用户最初始的寻歌审美基调】：'${baseQuery}'
${contextPlaying ? `【当前听音环境】：${contextPlaying}\n` : ""}
【用户最新反馈与声学定向偏转诉求】：'${feedbackText}'

【重要约束条件与排除规则】：
1. 真实存在性：所有推荐必须是主流流媒体（TIDAL / 网易云）真实公开发行的标准唱片，严禁任何虚构幻觉！
2. 绝对排除项：绝对不要重复推荐以下已经展示过的唱片（必须严格排除以下所有专辑）：
${excludedList.map(a => `• 《${a}》`).join("\n")}
3. 保持整体高级发烧母带与高保真鉴赏标准，围绕用户的定向反馈诉求（'${feedbackText}'），精选推荐 5-7 张全新的高水准唱片（兼顾经典名盘与冷门宝藏，兼顾国际与华语优质制作）。
4. 重新提炼本次微调后的策展主题(theme)、针对性发烧听音导赏分析(listening_guide)与重点品味要点(recommended_gear_focus)。
5. 每张唱片必须明确指定一首最能体现该唱片发烧特质与风格精髓的【代表高光曲目(key_track)】，以便直接试听。

输出必须严格为标准合法 JSON 格式，绝不允许任何 Markdown 外壳（如 \`\`\`json 标记）：
{
  "theme": "定向偏转后的新策展主题概括",
  "listening_guide": "结合用户微调偏向的专业发烧导赏分析（约 100-180 字），重点说明声学取向与选盘变化...",
  "recommended_gear_focus": "本次偏转后的重点品味要点（约 30-60 字）",
  "recommendations": [
    {
      "album": "准确的唱片原名（以流媒体收录名为准，勿附带多余符号）",
      "album_alt": "中文或英文常用别名（如无则留空）",
      "artist": "准确的艺人名字",
      "artist_alt": "艺人英文或中文别名（如：久石让 / Joe Hisaishi，蔡琴 / Tsai Chin，如无留空）",
      "key_track": "代表高光单曲名（必填，真实收录于该唱片的代表作）",
      "key_track_alt": "单曲别名或英文译名（如无留空）",
      "genre": "细分发烧流派标签",
      "release_year": "发行年份",
      "acoustic_highlight": "针对本次偏转的发烧亮点标签",
      "recommendation_reason": "针对本次偏转的推荐理由（约 60-120 字）"
    }
  ]
}`;

    try {
      const aiReply = await callAiChat({
        messages: [{ role: "user", content: prompt }],
        temperature: 0.65,
        scene: "search"
      });
      if (currentRev !== searchRevision) return;

      const parsed = extractJson(aiReply);
      const recs = parsed?.recommendations || parsed?.items || [];
      if (!recs.length) {
        throw new Error("未能生成微调唱片列表，请尝试更换微调方向");
      }

      recs.forEach(r => {
        if (r.album) aiSearchSession.seenAlbums.add(r.album);
      });
      aiSearchSession.turnCount++;

      const matchedCards = await Promise.all(recs.map(resolveRecommendationItem));
      if (currentRev !== searchRevision) return;

      lastAiRecommendations = matchedCards;
      const playableCount = matchedCards.filter(c => c.trackObj).length;
      const downloadCount = matchedCards.filter(c => c.canDownload && c.rawAlbum).length;

      if ($("aiCuratorBanner")) {
        if ($("aiCuratorTitle")) $("aiCuratorTitle").textContent = parsed.theme ? `✨ ${parsed.theme}` : "AI 发烧唱片策展与鉴赏";
        if ($("aiCuratorGuide")) $("aiCuratorGuide").textContent = parsed.listening_guide || parsed.summary || "根据微调偏好更新的推荐：";
        if ($("aiCuratorGearFocus")) {
          if (parsed.recommended_gear_focus) {
            $("aiCuratorGearFocus").textContent = `🎧 重点品味要点：${parsed.recommended_gear_focus}`;
            $("aiCuratorGearFocus").hidden = false;
          } else {
            $("aiCuratorGearFocus").hidden = true;
          }
        }
        $("aiCuratorBanner").hidden = false;
      }

      if ($("aiTurnBadge")) {
        $("aiTurnBadge").textContent = `第 ${aiSearchSession.turnCount} 轮微调`;
        $("aiTurnBadge").hidden = false;
      }
      if ($("btnAiResetTuning")) $("btnAiResetTuning").hidden = false;

      if ($("aiPlayAllCount")) $("aiPlayAllCount").textContent = String(playableCount);
      if ($("btnAiDownloadAll")) {
        if ($("aiDownloadCount")) $("aiDownloadCount").textContent = String(downloadCount);
        $("btnAiDownloadAll").hidden = downloadCount === 0;
      }

      $("searchCardsTitle").textContent = `深度推荐发烧唱片 (${matchedCards.length}) · 第 ${aiSearchSession.turnCount} 轮微调`;
      renderAiRecommendationCards(matchedCards, $("searchCardsGrid"));

      if ($("aiTuningInput")) $("aiTuningInput").value = "";
      toast(`已完成声学微调（第 ${aiSearchSession.turnCount} 轮）！`);

    } catch (err) {
      if (currentRev === searchRevision) {
        toast(`微调偏转失败：${err.message}`, "i-trash");
      }
    } finally {
      isAiRefining = false;
      if (submitBtn) {
        submitBtn.disabled = false;
        submitBtn.innerHTML = originalBtnText;
      }
      document.querySelectorAll("#aiTuningChips .ai-tuning-chip").forEach(c => c.style.pointerEvents = "");
    }
  }

  function resetAiToInitialSnapshot() {
    if (!aiSearchSession.initialSnapshot) return;
    const snap = aiSearchSession.initialSnapshot;
    if ($("aiCuratorTitle")) $("aiCuratorTitle").textContent = snap.theme ? `✨ ${snap.theme}` : "AI 发烧唱片策展与鉴赏";
    if ($("aiCuratorGuide")) $("aiCuratorGuide").textContent = snap.guide || "根据你的发烧品味精选推荐：";
    if ($("aiCuratorGearFocus")) {
      if (snap.gearFocus) {
        $("aiCuratorGearFocus").textContent = `🎧 重点品味要点：${snap.gearFocus}`;
        $("aiCuratorGearFocus").hidden = false;
      } else {
        $("aiCuratorGearFocus").hidden = true;
      }
    }
    lastAiRecommendations = snap.cards;
    if ($("aiPlayAllCount")) $("aiPlayAllCount").textContent = String(snap.playableCount);
    if ($("btnAiDownloadAll")) {
      if ($("aiDownloadCount")) $("aiDownloadCount").textContent = String(snap.downloadCount);
      $("btnAiDownloadAll").hidden = snap.downloadCount === 0;
    }
    $("searchCardsTitle").textContent = `深度推荐发烧唱片 (${snap.cards.length})`;
    renderAiRecommendationCards(snap.cards, $("searchCardsGrid"));

    aiSearchSession.turnCount = 0;
    if ($("aiTurnBadge")) $("aiTurnBadge").hidden = true;
    if ($("btnAiResetTuning")) $("btnAiResetTuning").hidden = true;
    if ($("aiTuningInput")) $("aiTuningInput").value = "";
    toast("已恢复初始策展推荐");
  }


  // --- AI Recommendation Cards Rendering & Batch Operations ---
  function renderAiRecommendationCards(items, container, clear = true) {
    if (!container) return;
    if (clear) container.replaceChildren();
    if (!Array.isArray(items) || items.length === 0) return;

    const frag = document.createDocumentFragment();

    items.forEach(item => {
      if (!item) return;
      const card = document.createElement("div");
      card.className = "card-item";
      card.style.display = "flex";
      card.style.flexDirection = "column";
      card.dataset.cardId = item.id || `card-${Math.random()}`;

      const canDl = !!(item.canDownload && item.rawAlbum);
      const isSelected = !!(selectedAiCardIds && selectedAiCardIds.has(item.id));
      if (isSelected) card.classList.add("selected");

      const keyTrackName = item.keyTrack || (item.trackObj && item.trackObj.title) || item.title || "试听曲目";
      const artistName = item.artist || item.subtitle || (item.rawAlbum && (item.rawAlbum.subtitle || item.rawAlbum.detail)) || "未知艺人";
      const subtitleText = `${artistName}${item.year ? ` · ${item.year}` : ""}`;

      const sourceBadge = item.sourceBadge || (item.source === "local" ? "本地已收录 · 无损FLAC" : item.source === "netease" ? "网易云 · 无损" : "TIDAL · Hi-Res");
      const sourceColor = item.sourceColor || (item.source === "local" ? "var(--accent)" : item.source === "netease" ? "#e60026" : "var(--accent)");

      // 防御性安全读取（兼容 item.item 包装或扁平结构）
      const rawMeta = item.item || item;
      const acousticHighlight = rawMeta.acoustic_highlight || rawMeta.genre || item.aiGenre || item.genre || "发烧鉴赏";
      const recommendationReason = rawMeta.recommendation_reason || rawMeta.reason || item.aiReason || item.reason || "";

      card.innerHTML = `
        <div class="card-artwork">
          <img alt="" loading="lazy" decoding="async">
          <div class="ai-card-source-tag" style="color:${sourceColor}; border:1px solid ${sourceColor}55;">
            ${escapeHtml(sourceBadge)}
          </div>
          ${canDl ? `
          <div class="ai-card-checkbox-wrap" title="勾选多选下载此专辑">
            <input type="checkbox" class="ai-card-checkbox" ${isSelected ? "checked" : ""}>
            <span style="font-size:10.5px; font-weight:600;">选</span>
          </div>` : ""}
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play" title="播放整张唱片"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title" style="margin-top:8px;" title="${escapeHtml(item.title || "")}"></div>
        <div class="card-subtitle" style="display:flex; justify-content:space-between; align-items:center;">
          <span class="sub-artist"></span>
          <span class="badge gold" style="font-size:10px; padding:1px 6px;">Hi-Res</span>
        </div>
        <div class="ai-key-track-box" title="高光代表作">
          <div style="overflow:hidden; text-overflow:ellipsis; white-space:nowrap; flex:1;">
            <span style="color:var(--muted); font-size:10.5px;">高光曲目</span>
            <span style="font-weight:600; margin-left:4px;" class="key-track-title"></span>
          </div>
          <button type="button" class="btn-track-quick-play" title="试听该曲"><svg class="icon"><use href="#i-play"/></svg></button>
        </div>
        <div class="ai-reason-tag">
          <span style="color:var(--accent); font-weight:600;">[${escapeHtml(acousticHighlight)}]</span>
          ${escapeHtml(recommendationReason)}
        </div>
        <div style="margin-top:auto; padding-top:8px; display:flex; gap:6px;">
          <button type="button" class="btn-card-listen-track primary" style="flex:1; padding:5px 8px; font-size:11.5px; justify-content:center; display:flex; align-items:center; gap:4px;">
            <svg class="icon" style="width:12px;height:12px;"><use href="#i-play"/></svg> 试听
          </button>
          ${item.rawAlbum ? `
          <button type="button" class="btn-card-view-album ghost" style="flex:1; padding:5px 8px; font-size:11.5px; justify-content:center; display:flex; align-items:center; gap:4px;">
            <svg class="icon" style="width:12px;height:12px;"><use href="#i-disc"/></svg> 专辑
          </button>` : ""}
          <button type="button" class="btn-card-enqueue ghost" title="加入播放队列" style="padding:5px 8px; display:inline-flex; align-items:center; justify-content:center;">
            <svg class="icon" style="width:12px;height:12px;"><use href="#i-add"/></svg>
          </button>
          ${canDl ? `
          <button type="button" class="btn-card-dl ghost" title="下载整张专辑到手机" style="padding:5px 8px; display:inline-flex; align-items:center; justify-content:center;">
            <svg class="icon" style="width:12px;height:12px;"><use href="#i-download"/></svg>
          </button>` : ""}
        </div>`;

      card.querySelector(".card-title").textContent = item.title || "";
      card.querySelector(".sub-artist").textContent = subtitleText;
      card.querySelector(".key-track-title").textContent = keyTrackName;
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), item.coverUrl, item.title || "");

      // Checkbox 多选事件绑定
      const cbWrap = card.querySelector(".ai-card-checkbox-wrap");
      const cb = card.querySelector(".ai-card-checkbox");
      if (cbWrap && cb) {
        const toggleCb = e => {
          e.stopPropagation();
          if (cb.checked) {
            selectedAiCardIds.add(item.id);
            card.classList.add("selected");
          } else {
            selectedAiCardIds.delete(item.id);
            card.classList.remove("selected");
          }
          updateAiSelectedCount();
        };
        cb.addEventListener("change", toggleCb);
        cbWrap.addEventListener("click", e => {
          if (e.target !== cb) {
            e.stopPropagation();
            cb.checked = !cb.checked;
            cb.dispatchEvent(new Event("change"));
          }
        });
      }

      // 1. Play Key Track Action
      const playKeyTrack = async () => {
        if (item.trackObj) {
          playTracks([item.trackObj]);
        } else if (item.rawAlbum) {
          try {
            const detail = await call("library", { action: "tidal-collection", kind: "ALBUM", collection: String(item.rawAlbum.id) });
            if (detail.tracks?.length) playTracks(detail.tracks);
          } catch {}
        } else {
          toast(`正在全网检索「${artistName} - ${keyTrackName}」…`);
          call("library", { action: "tidal-search", query: `${artistName} ${keyTrackName}` }).then(r => {
            if (r.tracks?.length) playTracks(r.tracks);
          });
        }
      };

      card.querySelector(".btn-track-quick-play")?.addEventListener("click", e => {
        e.stopPropagation();
        playKeyTrack();
      });

      card.querySelector(".btn-card-listen-track")?.addEventListener("click", e => {
        e.stopPropagation();
        playKeyTrack();
      });

      // 2. Play Entire Album Overlay
      card.querySelector(".btn-card-play")?.addEventListener("click", async e => {
        e.stopPropagation();
        if (item.rawAlbum) {
          const detail = await call("library", { action: "tidal-collection", kind: "ALBUM", collection: String(item.rawAlbum.id) });
          if (detail.tracks?.length) playTracks(detail.tracks);
        } else if (item.trackObj) {
          playTracks([item.trackObj]);
        }
      });

      // 3. View Album Details
      card.querySelector(".btn-card-view-album")?.addEventListener("click", e => {
        e.stopPropagation();
        if (item.rawAlbum) {
          openSearchCollection(item.rawAlbum, "ALBUM");
        }
      });

      // 4. Click card body
      card.addEventListener("click", e => {
        if (e.target.closest("button") || e.target.closest(".ai-card-checkbox-wrap")) return;
        if (item.rawAlbum) {
          openSearchCollection(item.rawAlbum, "ALBUM");
        } else {
          playKeyTrack();
        }
      });

      // 5. Enqueue Action
      card.querySelector(".btn-card-enqueue")?.addEventListener("click", async e => {
        e.stopPropagation();
        if (item.trackObj) {
          try {
            await call("library", {
              action: "song",
              id: item.trackObj.id,
              mode: "add",
              track: { id: item.trackObj.id, title: item.trackObj.title, artist: item.trackObj.artist, album: item.trackObj.album, cover: item.trackObj.cover }
            });
            toast(`已添加《${keyTrackName}》至播放队列`);
          } catch (err) {
            toast(`添加队列失败：${err.message}`, "i-trash");
          }
        } else {
          toast("该曲目暂无可直接入队的音源", "i-info");
        }
      });

      // 6. Download Action
      card.querySelector(".btn-card-dl")?.addEventListener("click", async e => {
        e.stopPropagation();
        if (item.rawAlbum && item.canDownload) {
          try {
            await call("downloads", { action: "add", kind: "ALBUM", id: item.rawAlbum.id });
            toast(`已添加专辑「${item.title}」到下载队列`);
          } catch (err) {
            toast(`下载添加失败：${err.message}`, "i-trash");
          }
        }
      });

      frag.appendChild(card);
    });

    container.appendChild(frag);
  }

  // --- Session Action Bar Hooks ---
  if ($("btnAiPlayAll")) {
    $("btnAiPlayAll").addEventListener("click", () => {
      const playable = lastAiRecommendations.map(c => c.trackObj).filter(Boolean);
      if (!playable.length) {
        toast("暂未匹配到可直接播放的音频", "i-trash");
        return;
      }
      toast(`正在启动畅听 ${playable.length} 首 AI 推荐高光曲目…`);
      playTracks(playable, false, 0);
    });
  }

  if ($("btnAiEnqueueAll")) {
    $("btnAiEnqueueAll").addEventListener("click", async () => {
      const playable = lastAiRecommendations.map(c => c.trackObj).filter(Boolean);
      if (!playable.length) {
        toast("暂无可加入队列的曲目", "i-trash");
        return;
      }
      let added = 0;
      for (const t of playable) {
        try {
          await call("library", {
            action: "song",
            id: t.id,
            mode: "add",
            track: { id: t.id, title: t.title, artist: t.artist, album: t.album, cover: t.cover }
          });
          added++;
        } catch {}
      }
      toast(`已将 ${added} 首推荐曲目追加至播放队列！`);
    });
  }

  if ($("btnAiSelectAll")) {
    $("btnAiSelectAll").addEventListener("click", () => {
      const downloadable = lastAiRecommendations.filter(c => c.canDownload && c.rawAlbum);
      if (!downloadable.length) {
        toast("当前推荐列表中无可下载的唱片", "i-info");
        return;
      }
      const allSelected = downloadable.every(c => selectedAiCardIds.has(c.id));
      if (allSelected) {
        selectedAiCardIds.clear();
      } else {
        downloadable.forEach(c => selectedAiCardIds.add(c.id));
      }
      document.querySelectorAll("#searchCardsGrid .card-item").forEach(cardEl => {
        const id = cardEl.dataset.cardId;
        const cb = cardEl.querySelector(".ai-card-checkbox");
        const checked = selectedAiCardIds.has(id);
        if (cb) cb.checked = checked;
        cardEl.classList.toggle("selected", checked);
      });
      updateAiSelectedCount();
    });
  }

  if ($("btnAiDownloadSelected")) {
    $("btnAiDownloadSelected").addEventListener("click", async () => {
      const toDownload = lastAiRecommendations.filter(c => selectedAiCardIds.has(c.id) && c.canDownload && c.rawAlbum);
      if (!toDownload.length) {
        toast("请先勾选需要下载的唱片（或点击全选）", "i-info");
        return;
      }
      toast(`正在将选中的 ${toDownload.length} 张专辑添加至下载队列…`);
      let count = 0;
      for (const it of toDownload) {
        try {
          await call("downloads", { action: "add", kind: "ALBUM", id: it.rawAlbum.id });
          count++;
        } catch {}
      }
      toast(`已成功添加 ${count} 张所选发烧唱片至下载队列！`);
    });
  }

  // --- Feature C: 多轮交互审美定向微调与重置事件绑定 ---
  document.querySelectorAll("#aiTuningChips .ai-tuning-chip").forEach(chip => {
    chip.addEventListener("click", () => {
      const tune = chip.dataset.tune;
      if (tune) executeAiRefinement(tune);
    });
  });

  if ($("aiTuningForm")) {
    $("aiTuningForm").addEventListener("submit", e => {
      e.preventDefault();
      const val = $("aiTuningInput")?.value?.trim();
      if (!val) {
        toast("请输入你想要的微调方向或偏好", "i-info");
        return;
      }
      executeAiRefinement(val);
    });
  }

  if ($("btnAiResetTuning")) {
    $("btnAiResetTuning").addEventListener("click", () => {
      resetAiToInitialSnapshot();
    });
  }

  if ($("aiSeedNowPlaying")) {
    $("aiSeedNowPlaying").addEventListener("click", () => {
      const cur = (lastState && lastState.queue && lastState.queue[lastState.index]) || null;
      if (!cur || !cur.title) return;
      const q = `以当前正在播放的《${cur.title}》（艺人：${cur.artist || "未知"}，所属唱片：《${cur.album || "未知"}》，流派标签：${cur.genre || "发烧音乐"}）为发烧基准，深入寻找在编曲器乐、录音动态、艺术造诣与声学美感上高度契合的同频唱片`;
      $("globalSearchInput").value = q;
      executeGlobalSearch();
    });
  }

  document.querySelectorAll("[data-ai-cat]").forEach(btn => {
    btn.addEventListener("click", () => {
      renderAiCategoryChips(btn.dataset.aiCat);
    });
  });

  // Initial chips & mood radio rendering
  renderAiMoodRadioChips("aiMoodRadioChipsLib");
  renderAiMoodRadioChips("aiMoodRadioChipsSearch");

  // --- Feature 3: 本地曲库流派智能归类 & 猜你喜欢 ---
  function getCachedAiGenres() {
    try {
      const raw = localStorage.getItem(AI_GENRES_KEY);
      if (raw) return JSON.parse(raw);
    } catch {}
    return {};
  }

  function saveCachedAiGenres(genres) {
    localStorage.setItem(AI_GENRES_KEY, JSON.stringify(genres));
  }

  function enrichGenreGroups(groups) {
    // 若曲库已有除未知流派外的真实流派分类，优先使用设备曲库的原生流派
    const validDeviceGroups = groups.filter(g => g.title && g.title !== "未知流派" && g.title !== "未知");
    if (validDeviceGroups.length > 0) return groups;

    const cached = getCachedAiGenres();
    const cachedKeys = Object.keys(cached);
    if (!cachedKeys.length) return groups;

    const genreMap = new Map();
    groups.forEach(g => {
      if (g.title && g.title !== "未知流派" && g.title !== "未知") {
        genreMap.set(g.title, { id: g.id || g.key, key: g.key || g.id, title: g.title, count: g.count, coverUrl: g.coverUrl });
      }
    });

    cachedKeys.forEach(albumTitle => {
      const info = cached[albumTitle];
      const primary = info.primary || "其他";
      const sub = info.sub || "";
      const displayTitle = sub ? `${primary} · ${sub}` : primary;
      if (!genreMap.has(displayTitle)) {
        genreMap.set(displayTitle, {
          key: `ai_genre_${primary}`,
          title: displayTitle,
          count: 1,
          isAi: true
        });
      } else {
        const item = genreMap.get(displayTitle);
        item.count += 1;
      }
    });

    return Array.from(genreMap.values());
  }

  async function fetchAllLocalAlbums(onPage) {
    const all = [];
    const seen = new Set();
    let offset = 0;
    let total = 0;
    for (let page = 0; page < 200; page++) {
      const res = await call("library", { action: "local", category: 1, offset });
      const groups = res.groups || [];
      if (typeof res.total === "number" && res.total > 0) total = res.total;
      if (!groups.length) break;
      for (const g of groups) {
        const k = g.key || g.title;
        if (!seen.has(k)) {
          seen.add(k);
          all.push(g);
        }
      }
      offset += groups.length;
      if (onPage) onPage(all.length, total || all.length);
      if (total && offset >= total) break;
      if (groups.length < 50 && !total) break;
    }
    return all;
  }

  async function openAiGenreModal() {
    $("aiGenreModal")?.classList.add("active");
    if (isClassifying) return;
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = true;
    if ($("aiGenreLogList")) $("aiGenreLogList").innerHTML = `<div style="color:var(--dim); text-align:center; padding:20px;">正在扫描本地曲库…</div>`;

    try {
      const albums = await fetchAllLocalAlbums((loaded, total) => {
        if ($("aiGenreStats")) $("aiGenreStats").textContent = `扫描中 ${loaded} / ${total} 张…`;
        if ($("aiGenreLogList")) {
          $("aiGenreLogList").innerHTML = `<div style="color:var(--dim); text-align:center; padding:20px;">正在扫描全部本地专辑…（已读取 ${loaded} / ${total} 张）</div>`;
        }
      });
      const cached = getCachedAiGenres();
      const unmapped = albums.filter(a => !cached[a.title]);
      const mappedCount = albums.length - unmapped.length;

      if ($("aiGenreStats")) $("aiGenreStats").textContent = `${albums.length} 张专辑`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${mappedCount} 个已归类`;

      if ($("aiGenreLogList")) {
        $("aiGenreLogList").innerHTML = `
          <div style="font-size:12.5px; color:var(--muted); line-height:1.6;">
            本地共发现 <strong>${albums.length}</strong> 张专辑。<br>
            已建档精准流派：<strong style="color:var(--accent);">${mappedCount}</strong> 张。<br>
            待整理流派：<strong style="color:var(--gold);">${unmapped.length}</strong> 张。<br><br>
            点击下方「开始智能归类」，AI 将结合音乐史与发烧音响体系自动规范分类。
          </div>`;
      }
    } catch (err) {
      if ($("aiGenreLogList")) $("aiGenreLogList").innerHTML = `<div style="color:var(--danger); padding:20px;">读取曲库失败: ${escapeHtml(err.message)}</div>`;
    }
  }

  let isClassifying = false;
  function aiGenreTime() {
    const d = new Date();
    const p = n => String(n).padStart(2, "0");
    return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  }

  function aiGenreLog(message, tone = "") {
    const logList = $("aiGenreLogList");
    if (!logList) return null;
    const row = document.createElement("div");
    row.style.cssText = "padding:3px 0; border-bottom:1px solid var(--border); line-height:1.45;"
      + (tone === "ok" ? " color:var(--accent);" : tone === "err" ? " color:var(--danger);" : tone === "muted" ? " color:var(--muted);" : " color:var(--ink);");
    row.textContent = `[${aiGenreTime()}] ${message}`;
    logList.prepend(row);
    return row;
  }

  function aiGenreProgress(message, percent) {
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = false;
    if ($("aiGenreProgressText")) $("aiGenreProgressText").textContent = message;
    if ($("aiGenreProgressPct")) $("aiGenreProgressPct").textContent = `${percent}%`;
    if ($("aiGenreProgressBar")) $("aiGenreProgressBar").style.width = `${percent}%`;
  }

  async function runAiGenreBatch() {
    if (isClassifying) return;
    isClassifying = true;

    const startBtn = $("btnAiGenreStart");
    if (startBtn) startBtn.disabled = true;
    const logList = $("aiGenreLogList");
    if (logList) logList.replaceChildren();
    aiGenreProgress("正在读取曲库并检查已有分类…", 0);
    aiGenreLog("开始读取本地专辑列表…", "muted");

    try {
      const albums = await fetchAllLocalAlbums((loaded, total) => {
        aiGenreProgress(`正在分页读取本地专辑（${loaded}/${total}）…`, 0);
      });
      const cached = getCachedAiGenres();
      const unmapped = albums.filter(a => !cached[a.title]);
      const alreadyCached = albums.length - unmapped.length;

      if ($("aiGenreStats")) $("aiGenreStats").textContent = `${albums.length} 张专辑`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${alreadyCached} 个已归类`;
      aiGenreLog(`读到 ${albums.length} 张专辑，已有缓存 ${alreadyCached} 张，待归类 ${unmapped.length} 张`);
      if (!unmapped.length) {
        aiGenreProgress(albums.length ? "所有专辑均已分类" : "曲库暂无专辑", 100);
        return;
      }

      const BATCH_SIZE = 12;
      const total = unmapped.length;
      let processed = 0;
      let classified = 0;
      const totalBatches = Math.ceil(total / BATCH_SIZE);

      for (let i = 0; i < unmapped.length; i += BATCH_SIZE) {
        const batch = unmapped.slice(i, i + BATCH_SIZE);
        const albumListStr = batch.map((a, idx) => `${idx + 1}. 《${a.title}》 艺人: ${a.detail || "未知"}`).join("\n");

        const prompt = `请对以下音乐专辑进行严谨、专业的音乐发烧流派精准归类：
${albumListStr}

分类标准请参考发烧与专业乐坛体系，一级大类尽量统一规范为（如：古典音乐、爵士乐、流行、摇滚、民谣、原声带、电子、民乐、R&B/灵魂等），二级子流派需具体（如：室内乐、后摇、慢调爵士、巴洛克、模拟人声）。
请以纯 JSON 格式输出，格式严格如下：
{
  "results": [
    {
      "album": "专辑原名",
      "primary": "一级大流派（简练）",
      "sub": "细分子流派或主导器乐"
    }
  ]
}`;

        const batchName = `第 ${i / BATCH_SIZE + 1}/${totalBatches} 批`;
        const startedAt = Date.now();
        const pctBefore = Math.round(processed / total * 100);
        const batchLog = aiGenreLog(`${batchName} · 正在发送 ${batch.length} 张专辑给 AI：${batch.map(album => album.title).join("、")}`, "muted");
        aiGenreProgress(`${batchName} · 等待 AI 返回（0s · 已处理 ${processed}/${total}）`, pctBefore);
        const tick = setInterval(() => {
          const sec = Math.max(1, Math.floor((Date.now() - startedAt) / 1000));
          aiGenreProgress(`${batchName} · 等待 AI 返回（${sec}s · 已处理 ${processed}/${total}）`, pctBefore);
        }, 1000);
        try {
          const aiReply = await callAiChat({
            messages: [{ role: "user", content: prompt }],
            temperature: 0.2,
            scene: "genre"
          });
          clearInterval(tick);
          const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);

          const parsed = extractJson(aiReply);
          if (!Array.isArray(parsed?.results)) throw new Error("AI 返回的分类格式无效");
          aiGenreProgress(`${batchName} · 正在保存分类结果…`, pctBefore);
          const results = new Map(parsed.results.filter(item => item && typeof item.primary === "string"
            && item.primary.trim()).map(item => [item.album, item]));
          const updates = [];
          for (const album of batch) {
            const item = results.get(album.title);
            if (item) updates.push([album.title, { primary: item.primary.trim(), sub: typeof item.sub === "string" ? item.sub.trim() : "" }]);
          }
          saveCachedAiGenres({ ...cached, ...Object.fromEntries(updates) });
          for (const [album, info] of updates) {
            cached[album] = info;
            aiGenreLog(`✓ ${album} → ${info.primary}${info.sub ? ` · ${info.sub}` : ""}`, "ok");
          }
          classified += updates.length;
          if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${alreadyCached + classified} 个已归类`;
          if (batchLog) batchLog.textContent = `[${aiGenreTime()}] ${batchName} 完成（${elapsed}s）：已归类 ${updates.length}/${batch.length} 张`;
        } catch (err) {
          clearInterval(tick);
          if (batchLog) {
            batchLog.style.color = "var(--danger)";
            batchLog.textContent = `[${aiGenreTime()}] ${batchName} 失败：${err.message}`;
          }
        }
        processed += batch.length;
        aiGenreProgress(`已处理 ${processed}/${total} 张（成功 ${classified} 张）`, Math.round(processed / total * 100));
      }

      const remaining = total - classified;
      const summary = `归类完成：成功 ${classified}/${total} 张${remaining ? `，${remaining} 张未匹配可重试` : ""}`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${albums.length - remaining} 个已归类`;
      aiGenreProgress(summary, 100);
      aiGenreLog(summary, classified ? "ok" : "err");
      toast(summary, classified ? "i-info" : "i-trash");
      if (activeView === "library") loadLibrary();

    } catch (err) {
      aiGenreProgress("归类失败", 0);
      aiGenreLog(`归类失败：${err.message}`, "err");
      toast(`归类失败: ${err.message}`, "i-trash");
    } finally {
      isClassifying = false;
      if (startBtn) startBtn.disabled = false;
    }
  }

  async function syncAiGenreToLibrary() {
    const cached = getCachedAiGenres();
    const genreUpdates = {};
    Object.entries(cached).forEach(([album, info]) => {
      const display = info.sub ? `${info.primary} · ${info.sub}` : (info.primary || "");
      if (display) genreUpdates[album] = display;
    });
    const totalAlbums = Object.keys(genreUpdates).length;
    if (!totalAlbums) {
      toast("暂无已归类的流派缓存");
      return;
    }
    const syncBtn = $("btnAiGenreSync");
    if (syncBtn) syncBtn.disabled = true;
    aiGenreProgress(`正在将 ${totalAlbums} 张专辑流派写入曲库…`, 40);
    aiGenreLog(`开始同步 ${totalAlbums} 张专辑流派到设备曲库…`, "muted");
    toast(`正在将 ${totalAlbums} 张专辑流派同步至曲库…`);
    try {
      const res = await call("library", { action: "genre-update", genres: genreUpdates });
      const msg = `成功同步 ${res.updated || 0} 首歌曲流派到曲库`;
      aiGenreProgress(msg, 100);
      aiGenreLog(`✓ ${msg}`, "ok");
      toast(msg);
      if (activeView === "library") loadLibrary();
    } catch (err) {
      aiGenreProgress("同步失败", 0);
      aiGenreLog(`同步失败：${err.message}`, "err");
      toast(`同步失败: ${err.message}`, "i-trash");
    } finally {
      if (syncBtn) syncBtn.disabled = false;
    }
  }

  const closeAiGenreModal = () => $("aiGenreModal")?.classList.remove("active");
  $("btnAiGenreTag")?.addEventListener("click", openAiGenreModal);
  $("btnOpenAiGenreModal")?.addEventListener("click", openAiGenreModal);
  $("btnAiGenreClose")?.addEventListener("click", closeAiGenreModal);
  $("btnAiGenreCancel")?.addEventListener("click", closeAiGenreModal);
  $("btnCloseAiGenreModal")?.addEventListener("click", closeAiGenreModal);
  $("btnAiGenreStart")?.addEventListener("click", runAiGenreBatch);
  $("btnStartAiGenre")?.addEventListener("click", runAiGenreBatch);
  $("btnAiGenreSync")?.addEventListener("click", syncAiGenreToLibrary);
  $("btnSyncAiGenreToLibrary")?.addEventListener("click", syncAiGenreToLibrary);
  $("btnAiGenreClear")?.addEventListener("click", () => {
    if (isClassifying) return;
    localStorage.removeItem(AI_GENRES_KEY);
    if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = "0 个已归类";
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = true;
    aiGenreLog("已清除本地 AI 流派映射缓存", "muted");
    toast("已清除流派映射缓存");
    openAiGenreModal();
    if (activeView === "library") loadLibrary();
  });

  // --- Feature 3 Part B: 猜你喜欢 (基于曲库的个性化推荐) ---
  async function executeAiCuratedLibrary(rev) {
    const container = $("libraryCardsView");
    if (!container) return;
    container.replaceChildren();
    container.innerHTML = `
      <div style="grid-column:1/-1; text-align:center; padding:60px 20px;">
        <div class="ai-thinking-indicator">
          <svg class="icon" style="width:26px; height:26px;"><use href="#i-sparkles"/></svg>
          <span>AI 音乐总监正在研判你的本地听音品味画像…</span>
        </div>
      </div>`;

    try {
      const res = await call("library", { action: "local", category: 1, offset: 0 });
      const albums = (res.groups || []).slice(0, 25);

      if (!albums.length) {
        container.innerHTML = `
          <div style="grid-column:1/-1; text-align:center; padding:60px; color:var(--muted);">
            本地曲库暂无足够的唱片来构建品味画像，请先下载或导入音乐。
          </div>`;
        return;
      }

      const sampleStr = albums.map(a => `《${a.title}》（艺人：${a.detail || "未知"}）`).join("、");
      const prompt = `用户本地高保真音乐库中收藏有以下代表性唱片：
${sampleStr}

请作为顶级音乐策展人，完成两项任务：
1. 撰写一份敏锐、精准的【听音品味画像】（约 100-150 字），概括用户的听觉审美风格与音响器材取向。
2. 精选推荐 8-12 张在 TIDAL 上具有 Hi-Res 无损母带的高契合度宝藏唱片（未在上述列表中）。

请以纯 JSON 格式输出，严格符合以下结构：
{
  "profile": "听音品味深度画像与审美分析...",
  "recommendations": [
    {
      "album": "专辑原名",
      "album_alt": "专辑英文名或原语种名（如无留空）",
      "artist": "艺人原名",
      "artist_alt": "艺人别名（如无留空）",
      "key_track": "最具代表性的高光单曲名（必填）",
      "genre": "细分发烧流派标签",
      "release_year": "发行年份",
      "acoustic_highlight": "发烧亮点标签（如：大提琴松香感、极低频下潜、模拟醇厚人声）",
      "recommendation_reason": "为何契合你的品味与该唱片的高保真鉴赏要点（约 60-120 字）"
    }
  ]
}`;

      const aiReply = await callAiChat({ messages: [{ role: "user", content: prompt }], temperature: 0.7, scene: "search" });
      if (rev !== libraryRevision) return;

      const parsed = extractJson(aiReply);
      const recs = parsed?.recommendations || [];
      if (!recs.length) {
        throw new Error("未能生成推荐唱片列表");
      }

      container.replaceChildren();

      // 1. 深度画像横幅
      const banner = document.createElement("div");
      banner.className = "ai-curator-banner";
      banner.style.gridColumn = "1 / -1";
      banner.innerHTML = `
        <svg class="icon" style="color:var(--gold); flex-shrink:0;"><use href="#i-sparkles"/></svg>
        <div>
          <div style="font-weight:750; color:var(--gold); font-size:15px; margin-bottom:4px;">🎧 你的听音品味深度画像</div>
          <div style="font-size:13.5px; color:var(--ink); line-height:1.65;">${escapeHtml(parsed.profile || "")}</div>
        </div>`;
      container.appendChild(banner);

      // 2. 跨源精准匹配并生成标准发烧卡片
      const matchedCards = await Promise.all(recs.map(resolveRecommendationItem));
      if (rev !== libraryRevision) return;

      lastAiRecommendations = matchedCards;
      const downloadableCards = matchedCards.filter(c => c.canDownload && c.rawAlbum);
      selectedAiCardIds = new Set(downloadableCards.map(c => c.id));
      updateAiSelectedCount();

      // 渲染卡片，保留顶部画像横幅 (clear = false)
      renderAiRecommendationCards(matchedCards, container, false);

    } catch (err) {
      if (rev !== libraryRevision) return;
      container.innerHTML = `
        <div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--danger);">
          生成个性化推荐失败: ${escapeHtml(err.message)}
        </div>`;
    }
  }

  // --- 同频候选：按艺人/流派/年代给本地曲库打分，再让 AI 从候选中挑选 ---
  // 无尽续播本身已移到手机端（AutoDj.java），这里的工具留给网页上的推荐功能复用。
  const AUTO_DJ_BATCH = 6;
  const AUTO_DJ_POOL = 60;
  const AUTO_DJ_MAX_EXTERNAL = 2;
  const autoDjAdded = new Set();

  function autoDjNorm(value) {
    return String(value || "").trim().toLowerCase();
  }

  function autoDjGenre(track, aiGenres) {
    return track.genre || aiGenres[track.album]?.primary || "";
  }

  function buildAutoDjPool(seeds, queue, library) {
    const aiGenres = getCachedAiGenres();
    const exclude = new Set(queue.map(t => String(t.id)));
    autoDjAdded.forEach(id => exclude.add(id));
    const seedArtists = new Set(seeds.flatMap(t => [autoDjNorm(t.artist), autoDjNorm(t.albumArtist)]).filter(Boolean));
    const seedAlbums = new Set(seeds.map(t => autoDjNorm(t.album)).filter(Boolean));
    const seedGenres = new Set(seeds.map(t => autoDjNorm(autoDjGenre(t, aiGenres))).filter(Boolean));
    const seedYears = seeds.map(t => parseInt(t.year, 10)).filter(y => y > 1000);

    const scored = [];
    for (const t of library) {
      if (!t || !t.title || exclude.has(String(t.id))) continue;
      let score = Math.random() * 1.5;
      if (seedArtists.has(autoDjNorm(t.artist)) || seedArtists.has(autoDjNorm(t.albumArtist))) score += 4;
      if (seedAlbums.has(autoDjNorm(t.album))) score += 2;
      const genre = autoDjNorm(autoDjGenre(t, aiGenres));
      if (genre && seedGenres.has(genre)) score += 3;
      const year = parseInt(t.year, 10);
      if (year > 1000 && seedYears.some(y => Math.abs(y - year) <= 5)) score += 1;
      if (t.lossless) score += 0.5;
      scored.push({ score, track: t, genre: autoDjGenre(t, aiGenres) });
    }
    scored.sort((a, b) => b.score - a.score);

    // 高分段每张专辑最多 3 首，再随机补一些远一点的曲目，给 AI 留出"拓展"空间。
    const pool = [];
    const taken = new Set();
    const perAlbum = new Map();
    for (const item of scored) {
      if (pool.length >= AUTO_DJ_POOL - 15) break;
      const albumKey = autoDjNorm(item.track.album) + "|" + autoDjNorm(item.track.albumArtist || item.track.artist);
      const count = perAlbum.get(albumKey) || 0;
      if (count >= 3) continue;
      perAlbum.set(albumKey, count + 1);
      pool.push(item);
      taken.add(item);
    }
    const rest = scored.filter(item => !taken.has(item));
    while (pool.length < AUTO_DJ_POOL && rest.length) {
      pool.push(rest.splice(Math.floor(Math.random() * rest.length), 1)[0]);
    }
    return pool;
  }

  function autoDjHeuristicPicks(pool, count) {
    const perArtist = new Map();
    const picks = [];
    for (const item of [...pool].sort((a, b) => b.score - a.score)) {
      if (picks.length >= count) break;
      const artist = autoDjNorm(item.track.artist);
      if ((perArtist.get(artist) || 0) >= 2) continue;
      perArtist.set(artist, (perArtist.get(artist) || 0) + 1);
      picks.push(item.track);
    }
    return picks;
  }

  function autoDjLine(track, genre) {
    const cut = v => String(v || "").replace(/[|\n]/g, " ").slice(0, 40);
    return [cut(track.title), cut(track.artist), cut(track.album), cut(genre), cut(track.year)].join("|");
  }

  async function autoDjAiPicks(seeds, pool, count, { scene = "autodj", allowExternal = true } = {}) {
    const aiGenres = getCachedAiGenres();
    const seedText = seeds.map((t, i) => `${i + 1}. 《${t.title}》— ${t.artist || "未知"}（${[t.album, autoDjGenre(t, aiGenres), t.year].filter(Boolean).join("，")}）`).join("\n");
    const candidates = pool.map((item, i) => `c${i + 1}|${autoDjLine(item.track, item.genre)}`).join("\n");
    const externalMax = allowExternal ? Math.min(AUTO_DJ_MAX_EXTERNAL + Math.max(0, count - pool.length), count) : 0;

    const prompt = `你是一位懂发烧录音的私人电台 DJ。听众正在连续聆听（最后一首是正在播放的）：
${seedText}

以下是听众本地曲库中的候选曲目（编号|曲名|艺人|专辑|流派|年份）：
${candidates || "（无）"}

请挑选 ${count} 首最适合接在后面播放的曲目：
- 与正在播放的曲风、情绪、能量自然衔接，按播放顺序排列，整体起伏平滑
- 同一艺人最多 2 首，不要连续两首出自同一张专辑
- picks 只能填写上面候选中的编号，不得编造
${externalMax ? `- 如果候选中合适的不足，可在 external 中补充最多 ${externalMax} 首曲库之外真实存在的曲目\n` : ""}
仅输出 JSON：{"theme":"不超过12字的续播主题","picks":["c3","c17"],"external":[{"artist":"艺人","album":"专辑","key_track":"曲名"}]}`;

    const reply = await callAiChat({
      messages: [{ role: "user", content: prompt }],
      temperature: 0.6,
      scene,
      interactive: false,
      timeout: 30000,
      maxTokens: 800
    });
    const parsed = extractJson(reply);
    if (!parsed || !Array.isArray(parsed.picks)) throw new Error("续播结果格式无效");

    // 模型不一定守规矩：在代码里强制同艺人最多 2 首、相邻两首不同专辑。
    const seen = new Set();
    const perArtist = new Map();
    const local = [];
    let prevAlbum = autoDjNorm(seeds[seeds.length - 1]?.album);
    for (const code of parsed.picks) {
      const index = parseInt(String(code).replace(/^c/i, ""), 10) - 1;
      const item = pool[index];
      if (!item || seen.has(index) || local.length >= count) continue;
      const artist = autoDjNorm(item.track.artist);
      const album = autoDjNorm(item.track.album);
      if ((perArtist.get(artist) || 0) >= 2 || (album && album === prevAlbum)) continue;
      seen.add(index);
      perArtist.set(artist, (perArtist.get(artist) || 0) + 1);
      prevAlbum = album;
      local.push(item.track);
    }
    const external = (Array.isArray(parsed.external) ? parsed.external : [])
      .filter(e => e && e.artist && (e.key_track || e.album))
      .slice(0, Math.min(externalMax, count - local.length));
    return { theme: String(parsed.theme || "").slice(0, 16), local, external };
  }

  // =========================================================================
  // AI 对话：悬浮按钮 + 抽屉。模型用文字 JSON 调用工具（搜索 / 曲目 / 播放 / 下载），
  // 只能引用工具结果里的编号（r1、r2…），前端据此渲染封面卡片。离线时退回本地曲库搜索。
  // =========================================================================

  const CHAT_STORE_KEY = "tidal_ai_chat_v1";
  const CHAT_MAX_STEPS = 5;
  const CHAT_MAX_SAVED = 60;

  const chat = {
    messages: [],   // { role: "user" | "assistant", text, cards: [{ ref, note }], notes: [] }
    items: {},      // ref -> 条目（专辑 / 单曲 / 艺人）
    seq: 0,
    busy: false,
    open: false
  };

  function chatLoad() {
    try {
      const saved = JSON.parse(localStorage.getItem(CHAT_STORE_KEY) || "null");
      if (saved && Array.isArray(saved.messages)) {
        chat.messages = saved.messages.slice(-CHAT_MAX_SAVED);
        chat.items = saved.items || {};
        chat.seq = saved.seq || 0;
      }
    } catch {}
  }

  function chatSave() {
    // 只保留仍被消息引用、或最近产生的条目，避免本地存储无限增长。
    const used = new Set();
    chat.messages.forEach(m => (m.cards || []).forEach(c => used.add(c.ref)));
    const items = {};
    Object.entries(chat.items).forEach(([ref, item]) => {
      if (used.has(ref) || Number(ref.slice(1)) > chat.seq - 60) items[ref] = item;
    });
    chat.items = items;
    try {
      localStorage.setItem(CHAT_STORE_KEY, JSON.stringify({ messages: chat.messages.slice(-CHAT_MAX_SAVED), items, seq: chat.seq }));
    } catch {}
  }

  // --- 条目登记：工具结果统一成精简结构，并分配编号 ---
  function chatRegister(raw, type, source) {
    const ref = "r" + (++chat.seq);
    const item = {
      ref, type, source,
      id: String(raw.id ?? raw.uuid ?? ""),
      title: raw.title || raw.name || "",
      artist: raw.artist || raw.subtitle || raw.detail || "",
      album: raw.album || "",
      cover: getArtworkUrl(raw, 320) || "",
      year: raw.year || "",
      count: raw.count || 0,
      duration: raw.duration || 0
    };
    // 在线专辑的 subtitle 是「艺人 · 年份」。
    const m = !raw.artist && /^(.*?)(?:\s*·\s*)?(\d{4})$/.exec(item.artist);
    if (m) { item.artist = m[1]; item.year = item.year || m[2]; }
    if (type === "album" && source === "local") item.tracks = (raw.tracks || []).map(t => chatTrackLite(t));
    chat.items[ref] = item;
    return item;
  }

  function chatTrackLite(t) {
    return { id: t.id, title: t.title, artist: t.artist, album: t.album, cover: t.cover };
  }

  function chatDescribe(item) {
    const kind = { album: "专辑", track: "单曲", artist: "艺人" }[item.type] || item.type;
    const src = { local: "本地", tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云" }[item.source] || item.source;
    const parts = [`${item.ref} ${kind}|${src}`, item.title];
    if (item.artist && item.type !== "artist") parts.push(item.artist);
    if (item.type === "track" && item.album) parts.push(`《${item.album}》`);
    if (item.year) parts.push(item.year);
    if (item.count) parts.push(`${item.count}首`);
    if (item.duration) parts.push(formatChatDuration(item.duration));
    return parts.join(" | ");
  }

  function formatChatDuration(sec) {
    const s = Math.round(Number(sec) || 0);
    return s ? `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}` : "";
  }

  // --- 工具 ---
  const CHAT_TOOLS = {
    async search_local({ query }) {
      const res = await call("library", { action: "local", query: String(query || ""), limit: 200 });
      const tracks = res.tracks || [];
      const albums = new Map();
      tracks.forEach(t => {
        const key = `${t.album || ""}|${t.artist || ""}`;
        if (!t.album) return;
        if (!albums.has(key)) albums.set(key, { id: "local:" + key, title: t.album, artist: t.artist, cover: t.cover, year: t.year, tracks: [] });
        albums.get(key).tracks.push(t);
      });
      const out = [];
      [...albums.values()].slice(0, 8).forEach(a => {
        a.count = a.tracks.length;
        out.push(chatRegister(a, "album", "local"));
      });
      tracks.slice(0, 12).forEach(t => out.push(chatRegister(t, "track", "local")));
      return out.length ? out.map(chatDescribe).join("\n") : "本地曲库无结果";
    },

    async search_online({ query, kind = "album", source = "tidal" }) {
      const src = source === "netease" || source === "qobuz" ? source : "tidal";
      const q = String(query || "").trim();
      if (!q) return "缺少 query";
      const k = String(kind).toLowerCase();
      if (k === "track") {
        const res = await call("library", { action: `${src}-search`, query: q });
        const list = (res.tracks || []).slice(0, 12).map(t => chatRegister(t, "track", src));
        return list.length ? list.map(chatDescribe).join("\n") : "无结果";
      }
      const KIND = k === "artist" ? "ARTIST" : "ALBUM";
      const res = await call("library", { action: `${src}-collections`, kind: KIND, query: q });
      const list = (res.collections || []).slice(0, 10).map(c => chatRegister(c, KIND === "ARTIST" ? "artist" : "album", src));
      return list.length ? list.map(chatDescribe).join("\n") : "无结果";
    },

    async album_tracks({ ref }) {
      const item = chat.items[ref];
      if (!item) return `未知编号 ${ref}`;
      if (item.type === "artist") {
        const res = await call("library", { action: `${item.source}-artist-albums`, collection: item.id });
        const list = (res.collections || []).slice(0, 20).map(c => chatRegister(c, "album", item.source));
        return list.length ? list.map(chatDescribe).join("\n") : "该艺人暂无专辑";
      }
      const tracks = await chatAlbumTracks(item);
      return tracks.length
        ? tracks.slice(0, 30).map((t, i) => `${i + 1}. ${t.title}${t.duration ? " " + formatChatDuration(t.duration) : ""}`).join("\n")
        : "没有曲目";
    },

    async play({ ref, queue }) {
      const item = chat.items[ref];
      if (!item) return `未知编号 ${ref}`;
      if (queue && item.type === "track") {
        await call("add", { id: item.id, next: true });
        return `已把「${item.title}」排到下一首`;
      }
      const tracks = item.type === "track" ? [item] : await chatAlbumTracks(item);
      if (!tracks.length) return "没有可播放的曲目";
      await playTracks(tracks.map(chatTrackLite));
      return `开始播放「${item.title}」`;
    },

    async download({ refs, target = "" }) {
      const list = (Array.isArray(refs) ? refs : [refs]).map(r => chat.items[r]).filter(Boolean);
      if (!list.length) return "没有有效编号";
      let targetSourceId = "";
      let targetDesc = "";
      if (target) {
        try {
          const dlCfg = await call("downloads", { action: "settings" });
          const sources = dlCfg?.settings?.sources || [];
          const needle = String(target).trim().toLowerCase();
          const hit = sources.find(s =>
            s.id.toLowerCase() === needle ||
            s.name.toLowerCase().includes(needle) ||
            (needle.includes("古典") || needle === "classical" ? s.libraryType === "classical" : false) ||
            (needle.includes("本地") || needle === "local" ? s.kind === "local" : false)
          );
          if (hit) {
            targetSourceId = hit.id;
            targetDesc = `（目标：${hit.name}）`;
          }
        } catch (_) {}
      }
      const lines = [];
      const tidalTrackIds = [];
      const neteaseTracks = [];
      for (const item of list.slice(0, 10)) {
        if (item.source === "local") {
          lines.push(`${item.ref}：已在本地曲库中，无需下载`);
          continue;
        }
        if (item.type === "artist") {
          lines.push(`${item.ref}：艺人不能直接下载，请先用 album_tracks 查专辑`);
          continue;
        }
        if (item.type === "track" && item.source === "tidal") {
          tidalTrackIds.push(Number(item.id));
          continue;
        }
        if (item.type === "track" && item.source === "netease") {
          neteaseTracks.push({
            id: Number(item.id),
            kind: "netease",
            source: "网易云",
            title: item.title || "",
            artist: item.artist || "",
            album: item.album || "",
            cover: item.cover || "",
          });
          continue;
        }
        try {
          let req;
          if (item.source === "qobuz") {
            req = item.type === "track"
              ? { source: "qobuz", ids: [Number(item.id)] }
              : { source: "qobuz", album: item.id };
          } else if (item.source === "netease") {
            req = { source: "netease", album: item.id };
          } else {
            req = { album: item.id };
          }
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", { ...req, quality: "BEST" });
          lines.push(`${item.ref}：「${item.title}」已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`${item.ref}：下载失败（${err.message}）`);
        }
      }
      if (tidalTrackIds.length) {
        try {
          const req = { ids: tidalTrackIds, quality: "BEST" };
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", req);
          lines.push(`TIDAL 单曲已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`TIDAL 单曲下载失败（${err.message}）`);
        }
      }
      if (neteaseTracks.length) {
        try {
          const req = { source: "netease", netease: neteaseTracks, quality: "BEST" };
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", req);
          lines.push(`网易云单曲已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`网易云单曲下载失败（${err.message}）`);
        }
      }
      toast("AI 已提交下载任务", "i-download");
      return lines.join("\n");
    },

    async release_radar({ artists, scan = false } = {}) {
      const action = scan || (Array.isArray(artists) && artists.length) ? "release-radar-scan" : "release-radar";
      const res = await call("library", {
        action,
        artists: Array.isArray(artists) ? artists : undefined,
        sync: Boolean(scan || (Array.isArray(artists) && artists.length)),
      });
      const items = (res.items || []).slice(0, 12).map(a => chatRegister({
        id: a.id,
        title: a.title,
        artist: a.artist,
        year: a.year || "",
        cover: a.cover || "",
        tracks: a.tracks || 0,
      }, "album", a.source || "qobuz"));
      if (!items.length) return "新碟雷达暂未发现库外近期新发行专辑（可传入 scan=true 或指定艺人名重新扫描）";
      return items.map(chatDescribe).join("\n");
    }
  };

  async function chatAlbumTracks(item) {
    if (item.source === "local") return item.tracks || [];
    const res = await call("library", { action: `${item.source}-collection`, kind: "ALBUM", collection: item.id });
    return res.tracks || [];
  }

  // --- 提示词与对话循环 ---
  function chatSystemPrompt() {
    const now = lastState && Array.isArray(lastState.queue) ? lastState.queue[lastState.index] : null;
    const playing = now ? `当前正在播放：${now.title} — ${now.artist}${now.album ? `《${now.album}》` : ""}` : "当前没有播放";
    return `你是「听音室」播放器里的音乐助理，懂古典、爵士、摇滚、流行与发烧录音。用户用中文和你聊天来找歌、找专辑、了解音乐、播放和下载。
${playing}。

你每次只输出一个 JSON 对象，不要输出任何其他文字：
{"say":"给用户看的话","actions":[{"tool":"工具名","args":{...}}],"show":[{"ref":"r3","note":"一句话介绍"}]}

工具：
- search_local {"query":"关键词"}：搜机内/云端已有曲库（优先查重）。
- search_online {"query":"艺人 专辑名","kind":"album|track|artist","source":"tidal|qobuz|netease"}：在线搜索。TIDAL 与 Qobuz 有 Hi-Res，古典和爵士优先试 Qobuz；中文/华语可搜 netease。
- album_tracks {"ref":"r3"}：查看专辑曲目；对艺人编号则列出其专辑。
- play {"ref":"r3","queue":false}：播放专辑或单曲；queue=true 时单曲排到下一首。
- download {"refs":["r3","r5"],"target":""}：把 TIDAL / Qobuz / 网易云 的专辑或单曲以最高无损音质加入下载队列；若用户指定落盘位置（如“古典馆”“本地缓存”），把关键词填到 target。
- release_radar {"artists":[],"scan":false}：查看或扫描常听艺人/作曲家近期新发行的库外 Hi-Res 专辑。

规则：
1. 需要信息时先只给 actions（say 可以简短说明在做什么），系统会把结果以「[工具结果]」发回给你，然后你再继续。
2. 只能引用工具结果里出现过的编号，绝不编造编号、专辑或曲目。搜不到就换关键词（英文原名、艺人名）再搜，最多尝试几次后如实告诉用户。
3. 最终回复时 actions 为空，show 列出要展示成封面卡片的编号（最多 8 个），note 写一句有信息量的介绍（年代、厂牌、录音、地位等你确知的内容，不确定就不写）。say 里可以做更完整的介绍和推荐理由，用 **粗体** 强调，不要重复罗列卡片里已有的标题。
4. 用户明确要求下载时直接调用 download，不必再确认；推荐类请求只展示，不要擅自下载。用户说「本地有没有」就查 search_local。
5. 同一专辑有多个版本时，优先原版/重制版中最权威的一个，并在 note 说明版本区别。`;
  }

  function chatHistoryForModel() {
    const msgs = [];
    let budget = 9000;
    for (let i = chat.messages.length - 1; i >= 0 && msgs.length < 16; i--) {
      const m = chat.messages[i];
      if (m.pending) continue;
      let text = m.text || "";
      if (m.role === "assistant" && m.cards && m.cards.length) {
        text += "\n[已展示] " + m.cards.map(c => chat.items[c.ref] ? chatDescribe(chat.items[c.ref]) : c.ref).join("；");
      }
      if (m.role === "assistant") text = JSON.stringify({ say: text, actions: [], show: [] });
      budget -= text.length;
      if (budget < 0) break;
      msgs.unshift({ role: m.role, content: text });
    }
    return msgs;
  }

  function parseChatReply(text) {
    const data = extractJson(text);
    if (data && typeof data === "object") {
      return {
        say: typeof data.say === "string" ? data.say : "",
        actions: Array.isArray(data.actions) ? data.actions.filter(a => a && CHAT_TOOLS[a.tool]).slice(0, 4) : [],
        show: Array.isArray(data.show) ? data.show : []
      };
    }
    return { say: String(text || "").trim(), actions: [], show: [] };
  }

  async function chatRunTurn(userText, liveMsg) {
    const convo = [{ role: "system", content: chatSystemPrompt() }, ...chatHistoryForModel()];
    const shown = [];
    const sayParts = [];
    for (let step = 0; step < CHAT_MAX_STEPS; step++) {
      const reply = parseChatReply(await callAiChat({ messages: convo, temperature: 0.4, scene: "chat", maxTokens: 1600, timeout: 60000 }));
      convo.push({ role: "assistant", content: JSON.stringify(reply) });
      reply.show.forEach(s => {
        const ref = typeof s === "string" ? s : s && s.ref;
        if (ref && chat.items[ref] && !shown.some(x => x.ref === ref)) shown.push({ ref, note: (s && s.note) || "" });
      });
      if (!reply.actions.length) {
        if (reply.say) sayParts.push(reply.say);
        break;
      }
      if (reply.say) chatSetStatus(liveMsg, reply.say);
      const results = [];
      for (const action of reply.actions) {
        chatSetStatus(liveMsg, chatActionLabel(action));
        let out;
        try {
          out = await CHAT_TOOLS[action.tool](action.args || {});
        } catch (err) {
          out = `出错：${err.message}`;
        }
        results.push(`${action.tool} ${JSON.stringify(action.args || {})}\n${out}`);
        if (action.tool === "download" || action.tool === "play") liveMsg.notes.push(out);
      }
      convo.push({ role: "user", content: "[工具结果]\n" + results.join("\n\n") });
      if (step === CHAT_MAX_STEPS - 2) convo.push({ role: "user", content: "请根据已有结果给出最终回复（actions 为空）。" });
    }
    liveMsg.text = sayParts.join("\n\n") || (shown.length ? "" : "这次没有找到合适的结果，换个说法试试？");
    liveMsg.cards = shown.slice(0, 8);
  }

  function chatActionLabel(action) {
    const a = action.args || {};
    switch (action.tool) {
      case "search_local": return `正在搜本地曲库：${a.query || ""}`;
      case "search_online": return `正在 ${a.source === "netease" ? "网易云" : "TIDAL"} 搜索：${a.query || ""}`;
      case "album_tracks": return "正在查看曲目…";
      case "play": return "正在播放…";
      case "download": return "正在提交下载…";
      case "release_radar": return "正在扫描新碟雷达…";
      default: return "处理中…";
    }
  }

  // 离线兜底：不经 AI，直接拿用户原话搜本地曲库。
  async function chatOfflineTurn(userText, liveMsg) {
    const before = chat.seq;
    await CHAT_TOOLS.search_local({ query: userText });
    const refs = Object.keys(chat.items).filter(r => Number(r.slice(1)) > before);
    liveMsg.text = refs.length ? "AI 暂不可用（播放器未联网或未配置），先给你本地曲库里的匹配：" : "AI 暂不可用，本地曲库里也没有找到匹配。";
    liveMsg.cards = refs.slice(0, 8).map(ref => ({ ref, note: "" }));
  }

  async function chatSend(text) {
    text = String(text || "").trim();
    if (!text || chat.busy) return;
    chat.busy = true;
    chat.messages.push({ role: "user", text });
    const liveMsg = { role: "assistant", text: "", cards: [], notes: [], pending: true, status: "思考中…" };
    chat.messages.push(liveMsg);
    renderChat();
    try {
      await refreshAiStatus();
      if (!aiReady()) await chatOfflineTurn(text, liveMsg);
      else await chatRunTurn(text, liveMsg);
    } catch (err) {
      if (err instanceof AiUnavailableError && !liveMsg.cards.length) {
        try { await chatOfflineTurn(text, liveMsg); } catch { liveMsg.text = err.message; }
      } else {
        liveMsg.text = `出错了：${err.message}`;
      }
    } finally {
      delete liveMsg.pending;
      delete liveMsg.status;
      chat.busy = false;
      chatSave();
      renderChat();
    }
  }

  // --- 界面 ---
  const CHAT_CSS = `
.ai-chat-fab { display: none !important; }
.ai-chat-drawer { position: fixed; top: 0; right: 0; bottom: 0; z-index: 160; width: min(440px, 100vw); display: flex; flex-direction: column;
  background: var(--surface); border-left: 1px solid var(--border-strong); box-shadow: var(--shadow-lg);
  transform: translateX(100%); transition: transform .26s cubic-bezier(.2,0,0,1); }
body.ai-chat-open .ai-chat-drawer { transform: none; }
.ai-chat-head { display: flex; align-items: center; gap: 8px; padding: 14px 16px; border-bottom: 1px solid var(--border); }
.ai-chat-head h2 { margin: 0; font-size: 15.5px; font-weight: 700; flex: 1; display: flex; align-items: center; gap: 8px; }
.ai-chat-head h2 .icon { color: var(--accent); width: 18px; height: 18px; }
.ai-chat-head button { background: none; border: 0; color: var(--muted); padding: 6px 8px; border-radius: var(--radius-sm); cursor: pointer; font: inherit; font-size: 13px; }
.ai-chat-head button:hover { color: var(--ink); background: var(--surface-hover); }
.ai-chat-log { flex: 1; overflow-y: auto; padding: 16px; display: flex; flex-direction: column; gap: 14px; overscroll-behavior: contain; }
.ai-chat-msg { max-width: 92%; line-height: 1.55; overflow-wrap: anywhere; font-size: 13.5px; }
.ai-chat-msg.user { align-self: flex-end; background: var(--accent); color: var(--accent-ink); font-weight: 550; padding: 8px 13px; border-radius: 14px 14px 4px 14px; }
.ai-chat-msg.assistant { align-self: stretch; max-width: 100%; color: var(--ink); }
.ai-chat-msg.assistant p { margin: 0 0 8px; }
.ai-chat-status { color: var(--muted); font-size: 13px; display: flex; align-items: center; gap: 8px; }
.ai-chat-status::before { content: ""; width: 8px; height: 8px; border-radius: 50%; background: var(--accent); animation: aiChatPulse 1s infinite alternate; }
@keyframes aiChatPulse { from { opacity: .25; } to { opacity: 1; } }
.ai-chat-note { font-size: 12.5px; color: var(--muted); background: var(--surface-raised); border-radius: var(--radius-sm); padding: 6px 10px; margin: 6px 0; white-space: pre-line; }
.ai-chat-cards { display: flex; flex-direction: column; gap: 8px; margin-top: 8px; }
.ai-chat-card { display: grid; grid-template-columns: 60px 1fr; gap: 12px; padding: 8px; border-radius: var(--radius-md);
  background: var(--surface-raised); border: 1px solid var(--border); }
.ai-chat-card img, .ai-chat-card .ph { width: 60px; height: 60px; border-radius: var(--radius-sm); object-fit: cover; background: var(--surface-hover); display: grid; place-items: center; color: var(--dim); }
.ai-chat-card.artist img { border-radius: 50%; }
.ai-chat-card .t { font-weight: 640; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.ai-chat-card .s { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.ai-chat-card .n { font-size: 12px; color: var(--ink); opacity: .85; margin-top: 2px; }
.ai-chat-card .b { display: inline-block; font-size: 10px; font-weight: 650; padding: 0 6px; border-radius: 4px; border: 1px solid var(--border-focus); color: var(--accent); margin-right: 6px; vertical-align: 1px; }
.ai-chat-card .b.netease { color: var(--danger); border-color: rgba(255,123,123,.35); }
.ai-chat-card .b.qobuz { color: #7fb2ff; border-color: rgba(127,178,255,.35); }
.ai-chat-card .b.local { color: var(--gold); border-color: rgba(var(--accent-rgb),.35); }
.ai-chat-card .acts { display: flex; gap: 5px; margin-top: 6px; flex-wrap: wrap; }
.ai-chat-card .acts button { font: inherit; font-size: 12px; padding: 3px 10px; border-radius: var(--radius-full); border: 1px solid var(--border); background: transparent; color: var(--ink); cursor: pointer; }
.ai-chat-card .acts button:hover { border-color: var(--border-focus); color: var(--accent); }
.ai-chat-suggest { display: flex; flex-wrap: wrap; gap: 6px; }
.ai-chat-suggest button { font: inherit; font-size: 12.5px; padding: 6px 12px; border-radius: var(--radius-full); border: 1px solid var(--border); background: var(--surface-raised); color: var(--ink); cursor: pointer; }
.ai-chat-suggest button:hover { border-color: var(--border-focus); color: var(--accent); }
.ai-chat-input { display: flex; gap: 8px; padding: 12px 16px calc(12px + env(safe-area-inset-bottom)); border-top: 1px solid var(--border); }
.ai-chat-input textarea { flex: 1; resize: none; font: inherit; color: var(--ink); background: var(--surface-raised); border: 1px solid var(--border);
  border-radius: var(--radius-sm); padding: 9px 12px; max-height: 120px; outline: none; }
.ai-chat-input textarea:focus { border-color: var(--accent); }
.ai-chat-input button { border: 0; border-radius: var(--radius-sm); background: var(--accent); color: var(--accent-ink); font: inherit; font-weight: 650; padding: 0 16px; cursor: pointer; }
.ai-chat-input button:disabled { opacity: .5; cursor: default; }
`;

  const CHAT_SUGGESTIONS = ["帮我找卡拉扬 1963 年的贝多芬交响曲全集", "本地有哪些 Keith Jarrett 的专辑？", "推荐几张录音特别好的后摇专辑", "下载 Radiohead 的 OK Computer"];

  function chatFormat(text) {
    return escapeHtml(text || "")
      .split(/\n{2,}/)
      .map(p => `<p>${p.replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>").replace(/\n/g, "<br>")}</p>`)
      .join("");
  }

  function chatSetStatus(msg, status) {
    msg.status = status;
    renderChat();
  }

  function chatCard(c) {
    const item = chat.items[c.ref];
    if (!item) return null;
    const el = document.createElement("div");
    el.className = "ai-chat-card" + (item.type === "artist" ? " artist" : "");
    const srcName = { local: "本地", tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云" }[item.source] || "";
    const kind = { album: "专辑", track: "单曲", artist: "艺人" }[item.type] || "";
    const sub = [kind, item.type !== "artist" ? item.artist : "", item.type === "track" ? item.album : "", item.year, item.count ? `${item.count} 首` : ""].filter(Boolean).join(" · ");
    el.innerHTML = `${item.cover ? `<img alt="" loading="lazy" decoding="async">` : `<div class="ph"><svg class="icon"><use href="#i-music"/></svg></div>`}
      <div style="min-width:0">
        <div class="t"><span class="b ${escapeHtml(item.source)}">${escapeHtml(srcName)}</span>${escapeHtml(item.title)}</div>
        <div class="s">${escapeHtml(sub)}</div>
        ${c.note ? `<div class="n">${escapeHtml(c.note)}</div>` : ""}
        <div class="acts"></div>
      </div>`;
    if (item.cover) {
      const img = el.querySelector("img");
      img.addEventListener("error", () => {
        const ph = document.createElement("div");
        ph.className = "ph";
        ph.innerHTML = `<svg class="icon"><use href="#i-music"/></svg>`;
        img.replaceWith(ph);
      }, { once: true });
      img.src = item.cover;
    }
    const acts = el.querySelector(".acts");
    const add = (label, fn) => {
      const b = document.createElement("button");
      b.type = "button";
      b.textContent = label;
      b.addEventListener("click", async () => {
        b.disabled = true;
        try { const out = await fn(); if (out) toast(out); } catch (err) { toast(err.message, "i-trash"); }
        b.disabled = false;
      });
      acts.append(b);
    };
    if (item.type !== "artist") add("播放", () => CHAT_TOOLS.play({ ref: item.ref }));
    if (item.type === "track") add("下一首", () => CHAT_TOOLS.play({ ref: item.ref, queue: true }));
    if ((item.source === "tidal" || item.source === "qobuz" || item.source === "netease") && item.type !== "artist") add("下载", () => CHAT_TOOLS.download({ refs: [item.ref] }));
    if (item.source !== "local" && item.type !== "track") add("详情", () => {
      closeChat();
      showView("search");
      openSearchCollection({ id: item.id, title: item.title, subtitle: item.artist, cover: item.cover, source: item.source }, item.type === "artist" ? "ARTIST" : "ALBUM");
    });
    return el;
  }

  function renderChat() {
    const log = $("aiChatLog");
    if (!log) return;
    log.replaceChildren();
    if (!chat.messages.length) {
      const hello = document.createElement("div");
      hello.className = "ai-chat-msg assistant";
      hello.innerHTML = `<p>想听什么？可以用自然语言找专辑、单曲，问问作品背景，或者直接让我下载到播放器。</p>`;
      const sug = document.createElement("div");
      sug.className = "ai-chat-suggest";
      CHAT_SUGGESTIONS.forEach(s => {
        const b = document.createElement("button");
        b.type = "button";
        b.textContent = s;
        b.addEventListener("click", () => chatSend(s));
        sug.append(b);
      });
      hello.append(sug);
      log.append(hello);
    }
    chat.messages.forEach(m => {
      const el = document.createElement("div");
      el.className = `ai-chat-msg ${m.role}`;
      if (m.role === "user") {
        el.textContent = m.text;
      } else {
        if (m.text) el.innerHTML = chatFormat(m.text);
        (m.notes || []).forEach(n => {
          const note = document.createElement("div");
          note.className = "ai-chat-note";
          note.textContent = n;
          el.append(note);
        });
        if (m.cards && m.cards.length) {
          const box = document.createElement("div");
          box.className = "ai-chat-cards";
          m.cards.forEach(c => { const card = chatCard(c); if (card) box.append(card); });
          el.append(box);
        }
        if (m.pending) {
          const st = document.createElement("div");
          st.className = "ai-chat-status";
          st.textContent = m.status || "思考中…";
          el.append(st);
        }
      }
      log.append(el);
    });
    log.scrollTop = log.scrollHeight;
    if ($("aiChatSend")) $("aiChatSend").disabled = chat.busy;
  }

  function openChat() {
    chat.open = true;
    document.body.classList.add("ai-chat-open");
    renderChat();
    setTimeout(() => $("aiChatText")?.focus(), 250);
    refreshAiStatus();
  }

  function closeChat() {
    chat.open = false;
    document.body.classList.remove("ai-chat-open");
  }

  function mountAiChat() {
    if ($("aiChatDrawer")) return;
    chatLoad();
    const style = document.createElement("style");
    style.textContent = CHAT_CSS;
    document.head.append(style);

    const fab = document.createElement("button");
    fab.type = "button";
    fab.className = "ai-chat-fab";
    fab.id = "aiChatFab";
    fab.title = "AI 音乐助理";
    fab.innerHTML = `<svg class="icon"><use href="#i-sparkles"/></svg>`;
    fab.addEventListener("click", openChat);

    const drawer = document.createElement("aside");
    drawer.className = "ai-chat-drawer";
    drawer.id = "aiChatDrawer";
    drawer.setAttribute("aria-label", "AI 音乐助理");
    drawer.innerHTML = `
      <div class="ai-chat-head">
        <h2><svg class="icon"><use href="#i-sparkles"/></svg>AI 音乐助理</h2>
        <button type="button" id="aiChatClear" title="清空对话">清空</button>
        <button type="button" id="aiChatClose" title="关闭">✕</button>
      </div>
      <div class="ai-chat-log" id="aiChatLog"></div>
      <form class="ai-chat-input" id="aiChatForm">
        <textarea id="aiChatText" rows="1" placeholder="找歌、找专辑、让我下载…" maxlength="500"></textarea>
        <button type="submit" id="aiChatSend">发送</button>
      </form>`;
    document.body.append(fab, drawer);
    $("btnOpenAiChat")?.addEventListener("click", openChat);
    $("btnMobileAiChat")?.addEventListener("click", openChat);

    $("aiChatClose").addEventListener("click", closeChat);
    $("aiChatClear").addEventListener("click", () => {
      if (chat.busy) return;
      chat.messages = [];
      chat.items = {};
      chatSave();
      renderChat();
    });
    const input = $("aiChatText");
    $("aiChatForm").addEventListener("submit", e => {
      e.preventDefault();
      const text = input.value;
      input.value = "";
      input.style.height = "";
      chatSend(text);
    });
    input.addEventListener("keydown", e => {
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        $("aiChatForm").requestSubmit();
      }
    });
    input.addEventListener("input", () => {
      input.style.height = "";
      input.style.height = Math.min(input.scrollHeight, 120) + "px";
    });
    document.addEventListener("keydown", e => { if (e.key === "Escape" && chat.open) closeChat(); });
  }

  // --- 曲库自然语言搜索 ---
  // 输入像"适合深夜独处的慢歌""有大提琴的古典"这类描述时：普通筛选没有结果就自动交给 AI，
  // 有结果则在顶部给出"用 AI 理解"入口。AI 只在本地曲库的专辑索引里挑选，结果都是机内文件。
  const NL_HINT = /适合|类似|风格|氛围|感觉|心情|一点|有.{1,6}的|带.{1,6}的|安静|深夜|夜晚|清晨|早上|下雨|雨天|开车|学习|工作时|睡前|放松|伤感|治愈|欢快|激昂|慢歌|快歌|纯音乐|器乐|女声|男声|年代|老歌|想听|来点|听听/;
  const LIB_AI_MAX_ALBUMS = 300;
  const LIB_AI_MAX_CHARS = 36000;
  const LIB_AI_MAX_TRACKS = 80;

  function looksNaturalLanguage(query) {
    const q = (query || "").trim();
    if (q.length < 4) return false;
    if (NL_HINT.test(q)) return true;
    return /^[a-z\s',-]+$/i.test(q) && q.split(/\s+/).length >= 4;
  }

  function buildLibraryAlbumIndex(tracks) {
    const aiGenres = getCachedAiGenres();
    const albums = new Map();
    for (const t of tracks) {
      const key = autoDjNorm(t.album) + "|" + autoDjNorm(t.albumArtist || t.artist);
      let entry = albums.get(key);
      if (!entry) {
        entry = { album: t.album || "未知专辑", artist: t.albumArtist || t.artist || "", genre: "", year: t.year || "", tracks: [] };
        albums.set(key, entry);
      }
      entry.tracks.push(t);
      if (!entry.genre) entry.genre = t.genre || aiGenres[t.album]?.primary || "";
    }
    const list = [...albums.values()];
    list.forEach(a => a.tracks.sort((x, y) => (x.discNumber || 1) - (y.discNumber || 1) || (x.trackNumber || 0) - (y.trackNumber || 0)));
    return list.slice(0, LIB_AI_MAX_ALBUMS);
  }

  function libraryAlbumLines(albums) {
    const cut = (v, n) => String(v || "").replace(/[|\n]/g, " ").slice(0, n);
    const lines = [];
    let chars = 0;
    for (let i = 0; i < albums.length; i++) {
      const a = albums[i];
      const sample = a.tracks.slice(0, 3).map(t => cut(t.title, 24)).join(" / ");
      const line = `a${i + 1}|${cut(a.album, 40)}|${cut(a.artist, 30)}|${cut(a.genre, 16)}|${cut(a.year, 4)}|${a.tracks.length}首|${sample}`;
      if (chars + line.length > LIB_AI_MAX_CHARS) break;
      chars += line.length + 1;
      lines.push(line);
    }
    return lines;
  }

  async function aiSearchLocalLibrary(query, interactive) {
    const library = await getLocalTracksCache();
    if (!library.length) return { intent: "", tracks: [] };
    const albums = buildLibraryAlbumIndex(library);
    const lines = libraryAlbumLines(albums);

    const data = await aiCached({
      cacheKey: aiCacheKey("libsearch", query, library.length),
      ttlDays: 30,
      scene: "search",
      interactive,
      temperature: 0.3,
      timeout: 30000,
      maxTokens: 900,
      messages: [{
        role: "user",
        content: `听众想在自己的本地曲库里找：「${query}」

曲库专辑清单（编号|专辑|艺人|流派|年份|曲目数|部分曲目）：
${lines.join("\n")}

请理解听众的意图（场景、情绪、乐器、人声、年代、流派等），结合你对这些专辑的了解，挑出最符合的专辑，最多 8 张，按匹配度排序。
如果意图指向专辑中的具体曲目（如某件乐器的独奏、某首歌），在 titles 中写出该专辑里最符合的真实曲名；否则 titles 留空。
只能使用清单中的编号。仅输出 JSON：{"intent":"不超过20字的意图理解","albums":[{"id":"a3","titles":["曲名"]}]}`
      }],
      parse: text => {
        const parsed = extractJson(text);
        if (!parsed || !Array.isArray(parsed.albums)) return null;
        const ids = [];
        for (const pick of parsed.albums.slice(0, 8)) {
          const album = albums[parseInt(String(pick?.id || "").replace(/^a/i, ""), 10) - 1];
          if (!album) continue;
          const titles = Array.isArray(pick.titles) ? pick.titles.filter(t => typeof t === "string" && t.trim()) : [];
          const chosen = titles.length
            ? album.tracks.filter(t => titles.some(title => computeStringSimilarity(title, t.title) >= 0.6))
            : [];
          (chosen.length ? chosen : album.tracks).forEach(t => ids.push(String(t.id)));
        }
        return { intent: String(parsed.intent || "").slice(0, 30), ids: [...new Set(ids)].slice(0, LIB_AI_MAX_TRACKS) };
      }
    });

    const byId = new Map(library.map(t => [String(t.id), t]));
    return { intent: data.intent, tracks: data.ids.map(id => byId.get(id)).filter(Boolean) };
  }

  function libraryAiBanner() {
    let banner = $("libraryAiBanner");
    if (!banner) {
      banner = document.createElement("div");
      banner.id = "libraryAiBanner";
      banner.className = "library-ai-banner";
      banner.hidden = true;
      $("libraryTrackList").before(banner);
    }
    return banner;
  }

  function hideLibraryAiBanner() {
    const banner = $("libraryAiBanner");
    if (banner) banner.hidden = true;
  }

  function setLibraryAiBanner(text, actions = []) {
    const banner = libraryAiBanner();
    banner.replaceChildren();
    const icon = document.createElement("span");
    icon.textContent = "✨";
    const label = document.createElement("span");
    label.style.cssText = "flex:1; min-width:0; color:var(--ink);";
    label.textContent = text;
    banner.append(icon, label);
    actions.forEach(([caption, handler, primary]) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = primary ? "primary" : "ghost";
      btn.style.cssText = "padding:4px 12px; font-size:12.5px;";
      btn.textContent = caption;
      btn.addEventListener("click", handler);
      banner.appendChild(btn);
    });
    banner.hidden = false;
  }

  async function runLibraryAiSearch(query, rev, interactive) {
    setLibraryAiBanner(`正在用 AI 理解「${query}」，在本地曲库里挑选…`);
    try {
      const result = await aiSearchLocalLibrary(query, interactive);
      if (rev !== libraryRevision) return;
      if (!result.tracks.length) {
        setLibraryAiBanner(`AI 没有在本地曲库里找到符合「${query}」的曲目`);
        return;
      }
      setLibraryAiBanner(`AI 理解为：${result.intent || query} · ${result.tracks.length} 首`, [
        ["播放全部", () => playTracks(result.tracks), true],
        ["随机播放", () => playTracks(result.tracks, true), false]
      ]);
      $("libraryCountText").textContent = `AI 语义匹配 ${result.tracks.length} 首`;
      renderTrackRows(result.tracks, $("libraryTrackList"));
      libraryNext = -1;
      $("btnLibMore").hidden = true;
    } catch (err) {
      if (rev !== libraryRevision) return;
      if (err instanceof AiUnavailableError && !interactive) hideLibraryAiBanner();
      else setLibraryAiBanner(`AI 搜索失败：${err.message}`);
    }
  }

  /** 本地"歌曲"列表加载完后调用：决定是否自动或可选地进行 AI 语义搜索。 */
  async function updateLibraryAiSearch(query, total, rev) {
    if (!looksNaturalLanguage(query)) {
      hideLibraryAiBanner();
      return;
    }
    await refreshAiStatus();
    if (rev !== libraryRevision) return;
    if (!aiReady()) {
      hideLibraryAiBanner();
      return;
    }
    if (total > 0) {
      setLibraryAiBanner(`「${query}」像是一句描述，要让 AI 按意思在曲库里找吗？`, [
        ["用 AI 理解", () => runLibraryAiSearch(query, libraryRevision, true), true]
      ]);
      return;
    }
    // 没有字面匹配：稍等片刻确认用户停止输入后再自动调用，避免逐字触发。
    setTimeout(() => {
      if (rev === libraryRevision && $("librarySearchInput").value.trim() === query) {
        runLibraryAiSearch(query, rev, false);
      }
    }, 700);
  }

  // =========================================================================
  // 云端（中转服务器）模式：必须登录播放器账号，登录后选择要遥控的终端。
  // 账号会话保存在本浏览器；所选终端记在 localStorage，下次自动连上（离线时也保留）。
  // =========================================================================

  const CLOUD_DEVICE_KEY = "tidal-central-device";
  let cloudDevices = [];
  let cloudDeviceName = "";
  let cloudDeviceMirror = null;
  let cloudPolling = false;
  let cloudRefreshTimer = null;

  function cloudSavedDevice() {
    try { return localStorage.getItem(CLOUD_DEVICE_KEY) || ""; } catch { return ""; }
  }

  function cloudSaveDevice(id) {
    try {
      if (id) localStorage.setItem(CLOUD_DEVICE_KEY, id);
      else localStorage.removeItem(CLOUD_DEVICE_KEY);
    } catch {}
  }

  /** "网页 · Chrome · Windows"：账号的设备列表里显示这个浏览器。 */
  function cloudClientName() {
    const ua = navigator.userAgent;
    const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome"
      : /Safari\//.test(ua) ? "Safari" : "浏览器";
    const os = /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS X/.test(ua) ? "macOS"
      : /Windows/.test(ua) ? "Windows" : /Linux/.test(ua) ? "Linux" : "";
    return ["网页", browser, os].filter(Boolean).join(" · ").slice(0, 80);
  }

  function cloudLock(locked) {
    document.body.classList.toggle("cloud-locked", locked);
  }

  function cloudShowPanel(mode, message = "") {
    const panel = $("adminPanel");
    if (!panel) return;
    panel.hidden = false;
    $("cloudLoginBox").hidden = mode !== "login";
    $("cloudDeviceBox").hidden = mode !== "devices";
    $("adminMessage").textContent = message;
    if (mode === "login") setTimeout(() => $("accountName")?.focus(), 50);
  }

  /** 会话失效或未登录：锁住界面，只显示登录框。 */
  function cloudRequireLogin(message) {
    ready = false;
    device = "";
    clearSearchResults();
    cloudDeviceName = "";
    $("status").textContent = message || "请登录播放器账号";
    $("status").classList.remove("ok");
    cloudLock(true);
    cloudShowPanel("login", message && message !== "请登录播放器账号" ? message : "");
  }

  async function cloudLogin(username, password) {
    const res = await fetchJson("/account/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password, platform: "web", name: cloudClientName() })
    }, 15000);
    if (!res.key) throw new Error("登录失败，未收到会话密钥");
    key = res.key;
    cloudSaveDevice("");
    if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
    saveLanPair(key);
  }

  async function cloudLogout() {
    try { await fetchJson("/account/logout", { method: "POST" }, 8000); } catch {}
    key = "";
    saveLanPair("");
    cloudSaveDevice("");
    if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
    cloudRequireLogin();
    $("status").textContent = "已退出登录";
  }

  function cloudAgo(seconds) {
    if (seconds == null) return "";
    if (seconds < 90) return "刚刚在线";
    if (seconds < 3600) return `${Math.round(seconds / 60)} 分钟前在线`;
    if (seconds < 86400) return `${Math.round(seconds / 3600)} 小时前在线`;
    return `${Math.round(seconds / 86400)} 天前在线`;
  }

  let cloudAccountUsername = "";

  async function cloudLoadDevices() {
    const res = await fetchJson("/api/devices", {}, 10000);
    cloudAccountUsername = res.username || cloudAccountUsername;
    // 只列可遥控的终端（播放器手机 / 桌面端），不列其他网页会话。
    cloudDevices = (res.devices || []).filter(d => d.platform !== "web");
    return cloudDevices;
  }

  function renderCloudDevices() {
    const list = $("cloudDeviceList");
    if (!list) return;
    list.replaceChildren();
    if (!cloudDevices.length) {
      const empty = document.createElement("p");
      empty.className = "modal-lead";
      empty.textContent = "这个账号下还没有终端。请在播放器的首页或「音源」页登录同一个播放器账号。";
      list.append(empty);
      return;
    }
    const sorted = [...cloudDevices].sort((a, b) => (b.online - a.online) || a.name.localeCompare(b.name));
    for (const d of sorted) {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "cloud-device" + (d.id === device ? " current" : "") + (d.online ? "" : " offline");
      const playing = d.nowPlaying && d.nowPlaying.title
        ? `${d.nowPlaying.playing ? "正在播放" : "已暂停"}：${d.nowPlaying.title}${d.nowPlaying.artist ? " — " + d.nowPlaying.artist : ""}`
        : "";
      const state = d.online ? "在线" : (cloudAgo(d.lastSeenAgo) || "离线");
      row.innerHTML = `<span class="dot"></span>
        <span class="info"><span class="name"></span><span class="meta"></span><span class="np"></span></span>
        <span class="pick"></span>`;
      const mirrorText = d.mirror && d.mirror.tracks > 0
        ? `云端曲库 ${d.mirror.tracks} 首 / ${d.mirror.albums || 0} 张专辑`
        : "";
      row.querySelector(".name").textContent = d.name;
      row.querySelector(".meta").textContent = [d.platform === "android" ? "Android 播放器" : "桌面端", state, d.version ? "v" + d.version : "", mirrorText].filter(Boolean).join(" · ");
      row.querySelector(".np").textContent = playing;
      row.querySelector(".np").hidden = !playing;
      row.querySelector(".pick").textContent = d.id === device ? "当前" : (d.online ? "遥控" : (mirrorText ? "浏览曲库" : "遥控"));
      row.addEventListener("click", () => chooseCloudDevice(d));
      list.append(row);
    }
  }

  async function openCloudDevices() {
    cloudShowPanel("devices");
    $("cloudDeviceList").textContent = "正在读取终端…";
    try {
      await cloudLoadDevices();
      renderCloudDevices();
    } catch (err) {
      if (err.status !== 401) $("adminMessage").textContent = err.message;
    }
    clearInterval(cloudRefreshTimer);
    // 选择终端时每 5 秒刷新在线状态。
    cloudRefreshTimer = setInterval(async () => {
      if ($("adminPanel").hidden || $("cloudDeviceBox").hidden) return clearInterval(cloudRefreshTimer);
      try { await cloudLoadDevices(); renderCloudDevices(); } catch {}
    }, 5000);
  }

  function chooseCloudDevice(d) {
    const switching = device && device !== d.id;
    if (device !== d.id) clearSearchResults();
    device = d.id;
    cloudDeviceName = d.name;
    cloudDeviceMirror = d.mirror || null;
    cloudSaveDevice(d.id);
    if (unifiedPage) saveOutputTarget(d.id);
    lastState = null;
    resetQueueStore();
    clearInterval(cloudRefreshTimer);
    $("adminPanel").hidden = true;
    cloudLock(false);
    const hasMirror = Boolean(cloudDeviceMirror && cloudDeviceMirror.tracks > 0);
    $("status").textContent = d.online
      ? `正在连接「${d.name}」…`
      : (hasMirror ? `「${d.name}」离线 · 可浏览云端曲库（${cloudDeviceMirror.tracks} 首）` : `「${d.name}」当前离线，上线后自动同步`);
    $("status").classList.remove("ok");
    if (switching) toast(`已切换到「${d.name}」`, "i-devices");
    pollFailures = 0;
    if (!cloudPolling) {
      cloudPolling = true;
      pollNow();
    } else {
      pollNow();
    }
    if (d.online) loadDownloads();
    if (!d.online && hasMirror && (!location.hash || location.hash === "#" || location.hash === "#/player")) {
      showView("library");
    } else {
      applyRouteFromHash(location.hash);
    }
  }

  /** 云端模式启动：未登录 → 登录框；已登录 → 恢复上次的终端，或只有一台在线时自动选中，否则让用户选。 */
  async function cloudStart() {
    if (!key) {
      cloudRequireLogin();
      return;
    }
    cloudLock(true);
    $("status").textContent = "正在读取终端…";
    let devices;
    try {
      devices = await cloudLoadDevices();
    } catch (err) {
      if (err.status === 401) return; // fetchJson 已切到登录框
      $("status").textContent = err.message;
      cloudShowPanel("devices", err.message);
      return;
    }
    const saved = devices.find(d => d.id === cloudSavedDevice());
    const online = devices.filter(d => d.online);
    if (saved) chooseCloudDevice(saved);
    else if (online.length === 1) chooseCloudDevice(online[0]);
    else {
      // 上次记录的设备不属于当前登录用户（例如切换了账号）：统一页自动切回本浏览器播放。
      cloudSaveDevice("");
      if (unifiedPage && !devices.length) {
        saveOutputTarget("browser");
        location.reload();
        return;
      }
      $("status").textContent = "请选择要遥控的终端";
      if (unifiedPage) {
        cloudLock(false);
        openOutputSwitcher();
      } else {
        openCloudDevices();
      }
    }
  }

  function mountCloud() {
    if (!central) return;
    const style = document.createElement("style");
    style.textContent = `
body.cloud-locked .app-shell { grid-template-columns: minmax(0, 1fr) !important; min-height: 100dvh; align-items: center; }
body.cloud-locked { padding-bottom: 0 !important; }
body.cloud-locked main > section:not(#adminPanel), body.cloud-locked .app-sidebar, body.cloud-locked .mobile-tabbar,
body.cloud-locked #miniPlayer, body.cloud-locked #rightDrawer, body.cloud-locked #rightDrawerBackdrop,
body.cloud-locked #btnMobileMood, body.cloud-locked #btnMobileAiChat, body.cloud-locked #btnMobileSettings { display: none !important; }
#adminPanel { max-width: 520px; margin: 32px auto; }
#adminPanel h2 { margin: 0 0 6px; font-size: 21px; }
#accountForm input { flex: 1 1 160px; }
.cloud-device-list { display: flex; flex-direction: column; gap: 8px; margin-top: 12px; }
.cloud-device { display: grid; grid-template-columns: 10px 1fr auto; align-items: center; gap: 12px; width: 100%; text-align: left;
  padding: 12px 14px; border-radius: var(--radius-md); border: 1px solid var(--border); background: var(--surface-raised);
  color: var(--ink); font: inherit; cursor: pointer; }
.cloud-device:hover { border-color: var(--border-focus); }
.cloud-device.current { border-color: var(--accent); background: var(--accent-tint); }
.cloud-device .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--success); box-shadow: 0 0 0 3px var(--success-bg); }
.cloud-device.offline .dot { background: var(--dim); box-shadow: none; }
.cloud-device .info { display: flex; flex-direction: column; min-width: 0; }
.cloud-device .name { font-weight: 650; }
.cloud-device .meta, .cloud-device .np { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.cloud-device .np { color: var(--ink); opacity: .85; margin-top: 2px; }
.cloud-device .pick { font-size: 12px; font-weight: 650; color: var(--accent); }
.cloud-actions { display: flex; gap: 8px; justify-content: space-between; margin-top: 14px; flex-wrap: wrap; }
.cloud-actions button { font: inherit; font-size: 12.5px; padding: 6px 14px; border-radius: var(--radius-full); border: 1px solid var(--border);
  background: transparent; color: var(--muted); cursor: pointer; }
.cloud-actions button:hover { color: var(--ink); border-color: var(--border-focus); }
`;
    document.head.append(style);

    const panel = $("adminPanel");
    const form = $("accountForm");
    const title = panel.querySelector("h2");
    const lead = panel.querySelector(".modal-lead");
    const login = document.createElement("div");
    login.id = "cloudLoginBox";
    title.textContent = "登录播放器账号";
    lead.textContent = "云端遥控需要登录。登录后可选择账号下任意一台在线的播放器。";
    login.append(title, lead, form);
    const devices = document.createElement("div");
    devices.id = "cloudDeviceBox";
    devices.hidden = true;
    devices.innerHTML = `<h2>选择终端</h2><p class="modal-lead">选择要遥控的播放器。离线的终端上线后会自动同步。</p>
      <div class="cloud-device-list" id="cloudDeviceList"></div>
      <div class="cloud-actions"><button type="button" id="cloudRefresh">刷新</button><button type="button" id="cloudLogout">退出登录</button></div>`;
    panel.prepend(login, devices);
    $("cloudRefresh").addEventListener("click", openCloudDevices);
    $("cloudLogout").addEventListener("click", cloudLogout);

    form.addEventListener("submit", async e => {
      e.preventDefault();
      const btn = form.querySelector("button");
      btn.disabled = true;
      $("adminMessage").textContent = "";
      try {
        await cloudLogin($("accountName").value.trim(), $("accountPassword").value);
        $("accountPassword").value = "";
        toast("登录成功", "i-music");
        await cloudStart();
      } catch (err) {
        $("adminMessage").textContent = err.status === 400 ? "用户名或密码格式无效" : err.message;
      } finally {
        btn.disabled = false;
      }
    });

    $("btnDevices").title = "选择终端 / 账号";
  }

  // --- Album views and cover zoom ---
  // Album lists (library, artist pages, search) show as a three-column grid, a list with the cover
  // beside two lines of text, or a slideshow of one album at a time, like the app. The choice is
  // remembered in this browser. Covers open full screen from album pages and the player.
  const ALBUM_VIEW_KEY = "tidal_album_view";
  const ALBUM_VIEWS = [["grid", "网格"], ["list", "列表"], ["slides", "幻灯片"]];
  let albumView = "grid";
  try {
    const saved = localStorage.getItem(ALBUM_VIEW_KEY);
    if (ALBUM_VIEWS.some(([key]) => key === saved)) albumView = saved;
  } catch {}
  const albumContainers = new Set();

  function slideIndex(container) {
    const width = container.clientWidth || 1;
    return Math.round(container.scrollLeft / width);
  }

  function slideCount(container) {
    return container.querySelectorAll(":scope > .card-item").length;
  }

  function updateSlideCounter(container) {
    const bar = container.previousElementSibling;
    const counter = bar && bar.querySelector(".album-slide-count");
    if (!counter) return;
    const total = slideCount(container);
    counter.textContent = total ? `${Math.min(total, slideIndex(container) + 1)} / ${total}` : "";
  }

  function stepSlide(container, step) {
    const total = slideCount(container);
    if (!total) return;
    const next = (slideIndex(container) + step + total) % total;
    container.scrollTo({ left: next * container.clientWidth, behavior: "smooth" });
  }

  function albumViewBar(container) {
    const bar = document.createElement("div");
    bar.className = "album-view-bar";
    const modes = document.createElement("div");
    modes.className = "album-view-modes";
    modes.setAttribute("role", "group");
    modes.setAttribute("aria-label", "显示方式");
    for (const [key, name] of ALBUM_VIEWS) {
      const button = document.createElement("button");
      button.type = "button";
      button.dataset.albumView = key;
      button.textContent = name;
      button.addEventListener("click", () => setAlbumView(key));
      modes.appendChild(button);
    }
    const nav = document.createElement("div");
    nav.className = "album-slide-nav";
    nav.innerHTML = `<button type="button" class="ghost" aria-label="上一张">‹</button>
      <span class="album-slide-count"></span>
      <button type="button" class="ghost" aria-label="下一张">›</button>`;
    const [previous, next] = nav.querySelectorAll("button");
    previous.addEventListener("click", () => stepSlide(container, -1));
    next.addEventListener("click", () => stepSlide(container, 1));
    bar.append(modes, nav);
    let pending = 0;
    container.addEventListener("scroll", () => {
      cancelAnimationFrame(pending);
      pending = requestAnimationFrame(() => updateSlideCounter(container));
    }, { passive: true });
    return bar;
  }

  /** Call after filling {@code container}: album, artist and playlist cards take the chosen view. */
  function applyAlbumView(container, isAlbums) {
    if (!container) return;
    let bar = container.previousElementSibling;
    if (!bar || !bar.classList.contains("album-view-bar")) {
      if (!isAlbums) return;
      bar = albumViewBar(container);
      container.before(bar);
    }
    container.classList.toggle("album-view", isAlbums);
    for (const [key] of ALBUM_VIEWS) container.classList.toggle(`view-${key}`, isAlbums && albumView === key);
    bar.hidden = !isAlbums;
    bar.classList.toggle("slides", isAlbums && albumView === "slides");
    bar.querySelectorAll("[data-album-view]").forEach(button =>
      button.setAttribute("aria-pressed", String(button.dataset.albumView === albumView)));
    if (isAlbums) albumContainers.add(container);
    else albumContainers.delete(container);
    container.scrollLeft = 0;
    updateSlideCounter(container);
  }

  function setAlbumView(key) {
    albumView = key;
    try { localStorage.setItem(ALBUM_VIEW_KEY, key); } catch {}
    for (const container of albumContainers) {
      if (!container.isConnected) {
        albumContainers.delete(container);
        continue;
      }
      applyAlbumView(container, true);
    }
  }

  function zoomCover(url, title) {
    if (!url) return;
    const overlay = document.createElement("div");
    overlay.className = "cover-zoom";
    overlay.setAttribute("role", "dialog");
    overlay.setAttribute("aria-label", "封面大图，点按关闭");
    const img = document.createElement("img");
    img.alt = title || "";
    img.src = url;
    overlay.appendChild(img);
    const close = () => {
      overlay.remove();
      document.removeEventListener("keydown", onKey);
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    overlay.addEventListener("click", close);
    document.addEventListener("keydown", onKey);
    document.body.appendChild(overlay);
  }

  /** The best copy of a shown cover: TIDAL and 网易云 images at 1280 px, others as they are. */
  function largeCover(src) {
    if (!src) return "";
    return src.replace(/\/\d+x\d+\.jpg$/i, "/1280x1280.jpg").replace(/param=\d+y\d+/, "param=1280y1280");
  }

  $("albumHeroArtwork")?.addEventListener("click", () => {
    const img = $("albumHeroArtwork").querySelector("img");
    if (img && !img.hidden && img.src) zoomCover(largeCover(img.src), $("albumHeroTitle")?.textContent);
  });
  // The player covers switch to lyrics on a tap, so a long press (or right click) enlarges them.
  for (const [box, image] of [["artworkBox", "artworkImg"], ["fsArtworkBox", "fsArtworkImg"]]) {
    $(box)?.addEventListener("contextmenu", e => {
      const img = $(image);
      if (!img || img.hidden || !img.src) return;
      e.preventDefault();
      zoomCover(largeCover(img.src), img.alt);
    });
  }

  // =========================================================================
  // 26. STANDALONE WEB LOSSLESS AUDIO ENGINE & NETWORK SOURCE MANAGER
  // =========================================================================
  let webAudioDeckA = null;
  let webAudioDeckB = null;
  let webAudioEl = null;
  let webAudioStandbyEl = null;
  let loadedWebTrackId = null;
  let loadedWebTrackObj = null;
  let loadedWebTrackQuality = "";
  let warmedNextTrackKey = "";
  let standbyTrackId = null;
  let standbyTrackObj = null;
  let standbyTrackQuality = "";
  let standbyReady = false;
  let gaplessSwitching = false;
  let gaplessEnabled = true;
  let replayGainMode = "off"; // "off" | "album" | "track"
  try {
    gaplessEnabled = localStorage.getItem("lr_gapless") !== "0";
    const savedRg = localStorage.getItem("lr_replaygain") || "off";
    if (savedRg === "album" || savedRg === "track" || savedRg === "off") replayGainMode = savedRg;
  } catch (_) {}
  let lastLocalSeekAt = 0;
  let autoplayBlockedTrackId = null;
  let webAudioGestureUnlocked = false;
  let lastMediaSessionKey = "";
  let lastAppliedAudioVol = -1;
  let lastAppliedRgKey = "";
  let streamStartOffsetSec = 0;
  let webAudioProxyFallbackTried = false;
  let scanWatchTimer = null;
  let prevScanActive = false;
  let prevDownloadsActive = false;
  let webNeedsSetup = false;
  let webAuthUsername = "";
  let webAuthIsAdmin = false;
  let webAuthOk = false;
  let webAuthPerms = {
    allowDownload: false,
    allowTidal: false,
    allowQobuz: false,
    allowNetease: false,
    allowAi: false,
  };
  let prevPermsSig = "";

  function isWebLibraryTabAllowed(tab) {
    if (!webPlayerMode) return true;
    if (tab === "tidal-favorites" || tab === "tidal-collections") return Boolean(webAuthPerms.allowTidal);
    if (tab === "qobuz") return Boolean(webAuthPerms.allowQobuz);
    if (tab === "netease") return Boolean(webAuthPerms.allowNetease);
    return true;
  }

  function applyWebUserPermissions(perms) {
    if (!webPlayerMode) return;
    const p = {
      allowDownload: Boolean(perms?.allowDownload),
      allowTidal: Boolean(perms?.allowTidal),
      allowQobuz: Boolean(perms?.allowQobuz),
      allowNetease: Boolean(perms?.allowNetease),
      allowAi: Boolean(perms?.allowAi),
    };
    const sig = `${p.allowDownload}|${p.allowTidal}|${p.allowQobuz}|${p.allowNetease}|${p.allowAi}`;
    webAuthPerms = p;

    const root = document.documentElement;
    root.classList.toggle("perm-allow-download", p.allowDownload);
    root.classList.toggle("perm-allow-tidal", p.allowTidal);
    root.classList.toggle("perm-allow-qobuz", p.allowQobuz);
    root.classList.toggle("perm-allow-netease", p.allowNetease);
    root.classList.toggle("perm-allow-ai", p.allowAi);

    document.querySelectorAll('[data-lib="tidal-favorites"], [data-lib="tidal-collections"]').forEach(el => {
      el.hidden = !p.allowTidal;
    });
    document.querySelectorAll('[data-lib="qobuz"]').forEach(el => {
      el.hidden = !p.allowQobuz;
    });
    document.querySelectorAll('[data-lib="netease"]').forEach(el => {
      el.hidden = !p.allowNetease;
    });
    if ($("tabNavDownloads")) $("tabNavDownloads").hidden = !p.allowDownload;
    document.querySelectorAll('[data-mob-nav="downloads"]').forEach(el => {
      el.hidden = !p.allowDownload;
    });

    if (sig !== prevPermsSig) {
      prevPermsSig = sig;
      if (typeof syncSearchSourceControls === "function") {
        try { syncSearchSourceControls(); } catch (_) {}
      }
      if (activeView === "downloads" && !p.allowDownload) {
        showView("library");
      } else if (activeView === "library" && !isWebLibraryTabAllowed(libraryTab)) {
        libraryTab = "local";
        showView("library");
      }
      if (p.allowDownload && (Boolean(key) || webAuthOk) && typeof loadDownloads === "function") {
        loadDownloads();
      }
    }
  }

  function syncAdminConsoleEntry(isAdmin) {
    webAuthIsAdmin = Boolean(isAdmin);
    const show = webPlayerMode && webAuthIsAdmin && (Boolean(key) || webAuthOk);
    if ($("btnOpenAdminConsole")) $("btnOpenAdminConsole").hidden = !show;
    if ($("btnMobileAdminConsole")) $("btnMobileAdminConsole").hidden = !show;
  }

  const WEB_QUALITY_STORAGE_KEY = "listening_room_web_stream_q";
  // True zero-amplitude (0x0000) PCM silent WAV so gesture unlock never emits a DC click
  const SILENT_WAV_DATA_URI = "data:audio/wav;base64,UklGRigAAABXQVZFZm10IBIAAAABAAEARKwAAIhYAQACABAAAABkYXRhAgAAAAAA";

  function isLanOrLocalHost(host) {
    const h = String(host || "").toLowerCase();
    if (!h || h === "localhost" || h === "127.0.0.1" || h === "[::1]" || h.endsWith(".local")) return true;
    if (h.startsWith("192.168.") || h.startsWith("10.")) return true;
    const m = h.match(/^172\.(\d+)\./);
    if (m) {
      const second = parseInt(m[1], 10);
      if (second >= 16 && second <= 31) return true;
    }
    return false;
  }

  let webStreamQuality = (() => {
    try {
      const saved = localStorage.getItem(WEB_QUALITY_STORAGE_KEY);
      if (saved === "3" || saved === "0" || saved === "1") return saved;
    } catch (_) {}
    // Default to "3" (原盘直通 · 302 网盘直连) so OpenList / WebDAV sources stream directly from cloud CDN!
    return "3";
  })();

  function getWebStreamQuality() {
    return webStreamQuality;
  }

  function buildWebStreamUrl(trackId, startSec = 0, forceProxy = false) {
    let url = `/api/stream/${trackId}?q=${encodeURIComponent(webStreamQuality)}&cid=${encodeURIComponent(webClientId || "")}`;
    if (startSec > 0.2) {
      url += `&start=${startSec.toFixed(2)}`;
    }
    if (forceProxy) {
      url += `&proxy=1`;
    }
    return url;
  }

  function setWebStreamQuality(qVal) {
    const clean = (qVal === "3" || qVal === "0" || qVal === "1") ? qVal : "3";
    if (clean === webStreamQuality) return;
    webStreamQuality = clean;
    try { localStorage.setItem(WEB_QUALITY_STORAGE_KEY, clean); } catch (_) {}
    warmedNextTrackKey = "";
    webAudioProxyFallbackTried = false;
    call("quality", { value: Number(clean) }).catch(() => {});

    const labelMap = {
      "3": "已切换：原盘直通 · 302 网盘直连（客户端直连网盘 CDN，不占服务器流量）",
      "0": "已切换：无损稳流 · 48k FLAC（服务端实时重采样）",
      "1": "已切换：弱网畅听 · 320k AAC",
    };
    toast(labelMap[clean] || "音质档位已切换", "i-check");

    if (webAudioEl && loadedWebTrackId) {
      const live = getWebAudioProgress();
      const resumePosSec = live ? live.pos : 0;
      const wasPlaying = !webAudioEl.paused;
      loadedWebTrackQuality = clean;
      streamStartOffsetSec = 0;
      webAudioEl.src = buildWebStreamUrl(loadedWebTrackId, 0);
      if (resumePosSec > 0.5) {
        webAudioEl.addEventListener("loadedmetadata", function onSwitchMeta() {
          webAudioEl.removeEventListener("loadedmetadata", onSwitchMeta);
          seekWebAudioMs(Math.round(resumePosSec * 1000));
          if (wasPlaying) webAudioEl.play().catch(() => {});
        });
      }
      if (wasPlaying) webAudioEl.play().catch(() => {});
    }
  }

  function unlockWebAudioOnGesture() {
    if (webAudioGestureUnlocked || !webAudioEl) return;
    webAudioGestureUnlocked = true;
    const unlockDeck = (deck, isBusy) => {
      if (!deck || isBusy()) return;
      deck.src = SILENT_WAV_DATA_URI;
      const p = deck.play();
      if (p && typeof p.then === "function") {
        p.then(() => {
          if (!isBusy()) {
            deck.pause();
            deck.removeAttribute("src");
          }
        }).catch(() => {});
      }
    };
    unlockDeck(webAudioDeckA, () => Boolean(loadedWebTrackId && webAudioEl === webAudioDeckA));
    unlockDeck(webAudioDeckB, () => Boolean((loadedWebTrackId && webAudioEl === webAudioDeckB) || (standbyTrackId && webAudioStandbyEl === webAudioDeckB)));
  }

  function toggleWebAudioImmediate() {
    if (!webAudioEl || !loadedWebTrackId) return;
    autoplayBlockedTrackId = null;
    if (webAudioEl.paused) {
      webAudioEl.play().catch(() => {});
    } else {
      webAudioEl.pause();
    }
  }

  function getWebAudioProgress() {
    if (!webAudioEl || !loadedWebTrackId) return null;
    const rawCur = Number.isFinite(webAudioEl.currentTime) ? webAudioEl.currentTime : 0;
    const pos = streamStartOffsetSec + rawCur;
    const elDur = Number.isFinite(webAudioEl.duration) && webAudioEl.duration > 0 ? webAudioEl.duration : 0;
    const dur = (streamStartOffsetSec === 0 && elDur > 0)
      ? elDur
      : ((lastState?.duration || 0) / 1000) || elDur;
    return { pos, dur };
  }

  function getWebAudioDurationMs() {
    if (streamStartOffsetSec === 0 && webAudioEl && Number.isFinite(webAudioEl.duration) && webAudioEl.duration > 0) {
      return Math.round(webAudioEl.duration * 1000);
    }
    return lastState?.duration || 0;
  }

  function computeReplayGainInfo(track) {
    if (replayGainMode === "off" || !track) {
      return { mult: 1.0, db: null, active: false };
    }
    let db = null;
    let peak = 0;
    if (replayGainMode === "album") {
      if (typeof track.rgAlbumGain === "number") {
        db = track.rgAlbumGain;
        peak = Number(track.rgAlbumPeak || track.rgTrackPeak || 0);
      } else if (typeof track.rgTrackGain === "number") {
        db = track.rgTrackGain;
        peak = Number(track.rgTrackPeak || 0);
      }
    } else if (replayGainMode === "track") {
      if (typeof track.rgTrackGain === "number") {
        db = track.rgTrackGain;
        peak = Number(track.rgTrackPeak || 0);
      } else if (typeof track.rgAlbumGain === "number") {
        db = track.rgAlbumGain;
        peak = Number(track.rgAlbumPeak || 0);
      }
    }
    if (db === null || !Number.isFinite(db)) {
      return { mult: 1.0, db: null, active: false };
    }
    // Convert ReplayGain dB to linear multiplier with anti-clipping true-peak limiter
    let mult = Math.pow(10, Math.max(-18, Math.min(6, db)) / 20);
    if (peak > 0 && mult * peak > 0.99) {
      mult = 0.99 / peak;
    }
    mult = Math.max(0.15, Math.min(1.08, mult));
    return { mult, db: Math.round(db * 10) / 10, active: true };
  }

  function syncAudiophileControlButtons() {
    const gapBtn = $("btnGaplessToggle");
    if (gapBtn) {
      gapBtn.hidden = !webPlayerMode;
      gapBtn.textContent = gaplessEnabled ? "无缝: 开" : "无缝: 关";
      gapBtn.style.opacity = gaplessEnabled ? "1" : "0.62";
    }
    const rgBtn = $("btnReplayGainToggle");
    if (rgBtn) {
      rgBtn.hidden = !webPlayerMode;
      const modeName = replayGainMode === "album" ? "专辑" : replayGainMode === "track" ? "单曲" : "关";
      const rg = computeReplayGainInfo(loadedWebTrackObj);
      rgBtn.textContent = rg.active
        ? `均衡: ${modeName} (${rg.db > 0 ? "+" : ""}${rg.db}dB)`
        : `均衡: ${modeName}`;
      rgBtn.style.opacity = replayGainMode === "off" ? "0.62" : "1";
    }
    const peqBtn = $("btnPeq");
    if (peqBtn) {
      peqBtn.hidden = !webPlayerMode;
      const pName = peqProfile?.enabled ? (peqFindPresetName(peqProfile.presetId) || "开") : "关";
      peqBtn.textContent = peqProfile?.enabled ? `PEQ: ${pName}` : "PEQ: 关";
      peqBtn.style.opacity = peqProfile?.enabled ? "1" : "0.62";
    }
    const hoBtn = $("btnHandoff");
    if (hoBtn) hoBtn.hidden = !webPlayerMode;
  }

  // ─── 10-Band Web Audio Parametric Equalizer (PEQ) ──────────────────────
  const PEQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
  let peqAudioCtx = null;
  let peqPreampNode = null;
  let peqFilterNodes = [];
  let peqConnectedEls = new WeakSet();
  let peqPresets = [];
  let peqProfile = {
    enabled: false,
    presetId: "flat",
    preampDb: 0,
    bands: PEQ_FREQS.map(f => ({ freq: f, gainDb: 0, q: 1.41 })),
    customPresets: [],
  };

  function peqFindPresetName(id) {
    const all = [...(peqPresets || []), ...(peqProfile.customPresets || [])];
    const hit = all.find(p => p.id === id);
    if (!hit) return id === "custom" ? "自定义" : "";
    return String(hit.name || "").split("(")[0].trim().slice(0, 8);
  }

  function ensureWebPeqGraph() {
    if (!peqProfile.enabled) return;
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    try {
      if (!peqAudioCtx) {
        peqAudioCtx = new AC();
        peqPreampNode = peqAudioCtx.createGain();
        peqFilterNodes = PEQ_FREQS.map((freq, idx) => {
          const bq = peqAudioCtx.createBiquadFilter();
          bq.type = idx === 0 ? "lowshelf" : idx === PEQ_FREQS.length - 1 ? "highshelf" : "peaking";
          bq.frequency.value = freq;
          bq.Q.value = 1.41;
          bq.gain.value = 0;
          return bq;
        });
        let prev = peqPreampNode;
        for (const node of peqFilterNodes) {
          prev.connect(node);
          prev = node;
        }
        prev.connect(peqAudioCtx.destination);
      }
      if (peqAudioCtx.state === "suspended") {
        peqAudioCtx.resume().catch(() => {});
      }
      for (const el of [webAudioEl, webAudioElB]) {
        if (el && !peqConnectedEls.has(el)) {
          try {
            const src = peqAudioCtx.createMediaElementSource(el);
            src.connect(peqPreampNode);
            peqConnectedEls.add(el);
          } catch (_) {}
        }
      }
    } catch (_) {}
  }

  function applyWebPeqNodes() {
    if (peqProfile.enabled) ensureWebPeqGraph();
    if (!peqAudioCtx || !peqPreampNode || !peqFilterNodes.length) {
      syncAudiophileControlButtons();
      return;
    }
    const now = peqAudioCtx.currentTime;
    const preDb = peqProfile.enabled ? Number(peqProfile.preampDb || 0) : 0;
    const preGain = Math.pow(10, preDb / 20);
    peqPreampNode.gain.setTargetAtTime(preGain, now, 0.02);
    peqFilterNodes.forEach((node, idx) => {
      const b = peqProfile.bands[idx] || { gainDb: 0, q: 1.41 };
      node.gain.setTargetAtTime(peqProfile.enabled ? Number(b.gainDb || 0) : 0, now, 0.02);
      if (node.type === "peaking") node.Q.setTargetAtTime(Number(b.q || 1.41), now, 0.02);
    });
    syncAudiophileControlButtons();
  }

  function renderPeqModal() {
    const toggle = $("peqEnableToggle");
    if (toggle) toggle.checked = !!peqProfile.enabled;
    const preSlider = $("peqPreampSlider");
    const preVal = $("peqPreampVal");
    const preDb = Number(peqProfile.preampDb || 0);
    if (preSlider) preSlider.value = String(preDb);
    if (preVal) preVal.textContent = `${preDb > 0 ? "+" : ""}${preDb.toFixed(1)} dB`;

    const pills = $("peqPresetPills");
    const descEl = $("peqPresetDesc");
    const allPresets = [...(peqPresets || []), ...(peqProfile.customPresets || [])];
    const activeP = allPresets.find(p => p.id === peqProfile.presetId);
    if (descEl && activeP) descEl.textContent = activeP.desc || "10 段参数均衡曲线";
    if (pills) {
      pills.replaceChildren();
      allPresets.forEach(p => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = p.id === peqProfile.presetId ? "primary" : "ghost";
        btn.style.cssText = "padding:4px 10px;font-size:12px;";
        btn.textContent = p.name;
        btn.addEventListener("click", () => {
          peqProfile.presetId = p.id;
          peqProfile.preampDb = Number(p.preampDb || 0);
          peqProfile.bands = PEQ_FREQS.map((f, i) => ({
            freq: f,
            gainDb: Number((p.gains || [])[i] || 0),
            q: 1.41,
          }));
          if (p.id !== "flat") peqProfile.enabled = true;
          applyWebPeqNodes();
          renderPeqModal();
        });
        pills.appendChild(btn);
      });
    }

    const grid = $("peqBandsGrid");
    if (grid) {
      grid.replaceChildren();
      peqProfile.bands.forEach((b, idx) => {
        const col = document.createElement("div");
        col.style.cssText = "display:flex;flex-direction:column;align-items:center;gap:6px;";
        const valEl = document.createElement("span");
        valEl.style.cssText = "font-size:11px;font-family:monospace;color:var(--accent);min-height:14px;";
        const g = Number(b.gainDb || 0);
        valEl.textContent = `${g > 0 ? "+" : ""}${g.toFixed(1)}`;
        const slider = document.createElement("input");
        slider.type = "range";
        slider.min = "-12";
        slider.max = "12";
        slider.step = "0.5";
        slider.value = String(g);
        slider.style.cssText = "writing-mode:vertical-lr;direction:rtl;height:126px;width:24px;cursor:pointer;";
        slider.addEventListener("input", () => {
          const nv = parseFloat(slider.value) || 0;
          peqProfile.bands[idx].gainDb = nv;
          peqProfile.presetId = "custom";
          peqProfile.enabled = true;
          valEl.textContent = `${nv > 0 ? "+" : ""}${nv.toFixed(1)}`;
          if ($("peqEnableToggle")) $("peqEnableToggle").checked = true;
          applyWebPeqNodes();
        });
        const fEl = document.createElement("span");
        fEl.style.cssText = "font-size:10px;color:var(--muted);";
        fEl.textContent = b.freq >= 1000 ? `${b.freq / 1000}k` : `${b.freq}`;
        col.append(valEl, slider, fEl);
        grid.appendChild(col);
      });
    }
  }

  async function loadCloudPeqProfile(openModal = false) {
    try {
      const res = await call("peq", { action: "get" });
      if (res?.presets) peqPresets = res.presets;
      if (res?.profile) {
        peqProfile = { ...peqProfile, ...res.profile };
        if (peqProfile.enabled) applyWebPeqNodes();
        else syncAudiophileControlButtons();
      }
      if (openModal) {
        renderPeqModal();
        const modal = $("peqModal");
        if (modal) modal.hidden = false;
      }
    } catch (err) {
      if (openModal) toast(`读取云端 PEQ 失败：${err.message}`, "i-trash");
    }
  }

  function setWebAudioVolume(vol0to100, force = false) {
    if (!webAudioEl) return;
    const rounded = Math.max(0, Math.min(100, Math.round(Number(vol0to100))));
    const rg = computeReplayGainInfo(loadedWebTrackObj);
    const rgKey = `${replayGainMode}:${rg.db}:${loadedWebTrackId || ""}`;
    if (!force && rounded === lastAppliedAudioVol && rgKey === lastAppliedRgKey) return;
    lastAppliedAudioVol = rounded;
    lastAppliedRgKey = rgKey;
    // -0.6 dB (0.93x) anti-ISP headroom + optional ReplayGain multiplier (works across 302 CDN without CORS issues)
    const gain = Math.max(0, Math.min(1, (rounded / 100) * 0.93 * rg.mult));
    webAudioEl.volume = gain;
    webAudioEl.muted = rounded <= 0;
    syncAudiophileControlButtons();
  }

  function resetStandbyDeck() {
    standbyTrackId = null;
    standbyTrackObj = null;
    standbyTrackQuality = "";
    standbyReady = false;
    if (webAudioStandbyEl) {
      try {
        webAudioStandbyEl.pause();
        webAudioStandbyEl.removeAttribute("src");
        webAudioStandbyEl.load();
      } catch (_) {}
    }
  }

  function isTargetWithinSeekable(el, targetSec) {
    try {
      const ranges = el.seekable;
      if (!ranges || ranges.length === 0) return false;
      for (let i = 0; i < ranges.length; i++) {
        if (targetSec >= ranges.start(i) - 0.25 && targetSec <= ranges.end(i) + 0.25) {
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  function seekWebAudioMs(ms) {
    if (!webAudioEl || !loadedWebTrackId) return;
    lastLocalSeekAt = Date.now();
    const targetSec = Math.max(0, ms / 1000);
    const relTarget = targetSec - streamStartOffsetSec;
    if (relTarget >= 0 && (webAudioEl.readyState < 1 || isTargetWithinSeekable(webAudioEl, relTarget))) {
      try {
        webAudioEl.currentTime = relTarget;
        return;
      } catch (_) {}
    }
    // Live FFmpeg stream (uncached Hi-Res q=0 / DSD): seek cleanly via server ?start= offset
    const shouldPlay = !webAudioEl.paused || Boolean(lastState?.playing);
    streamStartOffsetSec = targetSec;
    webAudioEl.src = buildWebStreamUrl(loadedWebTrackId, targetSec);
    if (shouldPlay) {
      webAudioEl.play().catch(() => {});
    }
  }

  function updateMacMediaSession(track, state) {
    if (!("mediaSession" in navigator) || !track) return;
    const cover = getArtworkUrl(track, 640);
    const fullCover = cover ? artworkHref(cover) : "";
    const sig = `${track.id}|${track.title}|${track.artist}|${fullCover}`;
    if (sig !== lastMediaSessionKey) {
      lastMediaSessionKey = sig;
      try {
        navigator.mediaSession.metadata = new MediaMetadata({
          title: track.title || "未知曲目",
          artist: track.artist || "未知艺人",
          album: track.album || "听音室 · 无损直放",
          artwork: fullCover ? [{ src: fullCover, sizes: "512x512", type: "image/jpeg" }] : [],
        });
      } catch (_) {}
    }
    try {
      const targetState = state.playing ? "playing" : "paused";
      if (navigator.mediaSession.playbackState !== targetState) {
        navigator.mediaSession.playbackState = targetState;
      }
    } catch (_) {}
  }

  function syncWebPlayerAudio(state) {
    if (!webAudioEl) return;

    if (typeof state.isAdmin === "boolean") {
      syncAdminConsoleEntry(state.isAdmin);
    }
    if (state.permissions && typeof state.permissions === "object") {
      applyWebUserPermissions(state.permissions);
    }

    // Watch background scan completion so library views auto-refresh cleanly
    const scanActive = Boolean(state.scanStatus?.active);
    if (prevScanActive && !scanActive) {
      invalidateRemoteCacheGroup("files");
      if (activeView === "library") loadLibrary();
    }
    prevScanActive = scanActive;

    const dlActive = Boolean(state.downloadsActive);
    if (prevDownloadsActive && !dlActive) {
      invalidateRemoteCacheGroup("files");
      if (activeView === "library" && (libraryTab === "local" || libraryTab === "classical")) loadLibrary();
    }
    prevDownloadsActive = dlActive;

    const track = state.nowPlaying || state.queue?.[state.index] || null;
    if (!track || !track.id) {
      if (loadedWebTrackId !== null) {
        loadedWebTrackId = null;
        loadedWebTrackObj = null;
        loadedWebTrackQuality = "";
        streamStartOffsetSec = 0;
        warmedNextTrackKey = "";
        resetStandbyDeck();
        webAudioEl.pause();
        webAudioEl.removeAttribute("src");
        webAudioEl.load();
      }
      syncAudiophileControlButtons();
      return;
    }

    loadedWebTrackObj = track;
    if (!volumeDragging && typeof state.volume === "number") {
      setWebAudioVolume(state.volume);
    }

    // If standby deck holds a different nextTrack than queue's current nextTrack, clear stale preload
    const queuedNextId = state.nextTrack?.id || null;
    if (standbyTrackId && standbyTrackId !== queuedNextId) {
      resetStandbyDeck();
    }

    updateMacMediaSession(track, state);

    const isNewTrack = loadedWebTrackId !== track.id;

    if (isNewTrack) {
      loadedWebTrackId = track.id;
      loadedWebTrackObj = track;
      loadedWebTrackQuality = webStreamQuality;
      autoplayBlockedTrackId = null;
      streamStartOffsetSec = 0;
      webAudioProxyFallbackTried = false;
      warmedNextTrackKey = "";
      resetStandbyDeck();
      setWebAudioVolume(typeof state.volume === "number" ? state.volume : (lastAppliedAudioVol >= 0 ? lastAppliedAudioVol : 100), true);
      webAudioEl.src = buildWebStreamUrl(track.id, 0);
      if (typeof fsPlaybackRate === "number" && fsPlaybackRate > 0) {
        webAudioEl.playbackRate = fsPlaybackRate;
      }
      if ((state.position || 0) > 1500) {
        const startMs = state.position;
        webAudioEl.addEventListener("loadedmetadata", function onMeta() {
          webAudioEl.removeEventListener("loadedmetadata", onMeta);
          seekWebAudioMs(startMs);
        });
      }
      if (state.playing) {
        const p = webAudioEl.play();
        if (p && typeof p.catch === "function") {
          p.catch(err => {
            if (err && err.name === "NotAllowedError") {
              autoplayBlockedTrackId = track.id;
              toast("请点击下方播放键以启用浏览器本机无损音频输出", "i-play");
              fetchJson("/api/control", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ op: "client-sync", trackId: track.id, playing: false }),
              }).catch(() => {});
            }
          });
        }
      }
      return;
    }

    // Same track: sync play / pause & large external seeks without disturbing continuous playback
    if (state.playing && webAudioEl.paused && autoplayBlockedTrackId !== track.id) {
      webAudioEl.play().catch(() => {});
    } else if (!state.playing && !webAudioEl.paused) {
      webAudioEl.pause();
    }

    if (!seeking && Date.now() - lastLocalSeekAt > 2500 && Number.isFinite(webAudioEl.currentTime)) {
      const localMs = (streamStartOffsetSec + webAudioEl.currentTime) * 1000;
      const remoteMs = state.position || 0;
      if (!state.playing && Math.abs(localMs - remoteMs) > 2000) {
        seekWebAudioMs(remoteMs);
      }
    }
  }

  function maybeWarmNextTrackOnServer() {
    if (!webAudioEl || !lastState?.nextTrack?.id) return;
    if (lastState?.repeat === 2) return;
    const nxt = lastState.nextTrack;
    const nxtId = nxt.id;
    if (nxtId === loadedWebTrackId) return;
    const live = getWebAudioProgress();
    const cur = live ? live.pos : 0;
    const dur = live ? live.dur : 0;
    const rem = dur > 0 ? (dur - cur) : 999;
    // Cloud-drive (302) links stay cached on the server for 3 min, so re-warm every 150 s;
    // that keeps "next" instant instead of waiting 1–3 s for the drive to sign a new link.
    const warmKey = `${nxtId}:${webStreamQuality}:${Math.floor(cur / 150)}`;

    // 1. Pre-warm the next track on the server shortly after this one starts
    if (warmKey !== warmedNextTrackKey && (cur > 3 || rem < 25)) {
      warmedNextTrackKey = warmKey;
      fetchJson("/api/control", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ op: "warm-next", id: nxtId, quality: Number(webStreamQuality) }),
      }).catch(() => {});
    }

    // 2. Dual-deck Gapless preload into standby <audio> element when <= 16s remaining
    if (
      gaplessEnabled &&
      webAudioStandbyEl &&
      (standbyTrackId !== nxtId || standbyTrackQuality !== webStreamQuality) &&
      ((dur > 0 && rem <= 16) || (dur <= 0 && cur > 15))
    ) {
      standbyTrackId = nxtId;
      standbyTrackObj = nxt;
      standbyTrackQuality = webStreamQuality;
      standbyReady = false;
      try {
        webAudioStandbyEl.preload = "auto";
        webAudioStandbyEl.src = buildWebStreamUrl(nxtId, 0);
        webAudioStandbyEl.load();
      } catch (_) {}
    }

    // 3. Proactive zero-gap handoff right at the tail boundary (<= 90ms left)
    if (
      gaplessEnabled &&
      !gaplessSwitching &&
      standbyReady &&
      standbyTrackId === nxtId &&
      standbyTrackQuality === webStreamQuality &&
      dur > 2 &&
      rem > 0 &&
      rem <= 0.09
    ) {
      void performGaplessOrEndedHandoff(loadedWebTrackId, true);
    }
  }

  async function performGaplessOrEndedHandoff(finishedId, proactive = false) {
    if (!finishedId || gaplessSwitching) return;
    gaplessSwitching = true;
    try {
      const canGaplessSwap =
        gaplessEnabled &&
        lastState?.repeat !== 2 &&
        webAudioStandbyEl &&
        standbyTrackId &&
        standbyTrackId === lastState?.nextTrack?.id &&
        standbyTrackQuality === webStreamQuality &&
        webAudioStandbyEl.readyState >= 2;

      if (canGaplessSwap) {
        const oldEl = webAudioEl;
        const newEl = webAudioStandbyEl;
        const newTrackId = standbyTrackId;
        const newTrackObj = standbyTrackObj || lastState?.nextTrack || null;

        // Swap active <-> standby decks synchronously and start playback immediately (0ms network wait!)
        webAudioEl = newEl;
        webAudioStandbyEl = oldEl;
        loadedWebTrackId = newTrackId;
        loadedWebTrackObj = newTrackObj;
        loadedWebTrackQuality = webStreamQuality;
        streamStartOffsetSec = 0;
        webAudioProxyFallbackTried = false;
        warmedNextTrackKey = "";
        standbyTrackId = null;
        standbyTrackObj = null;
        standbyTrackQuality = "";
        standbyReady = false;

        if (typeof fsPlaybackRate === "number" && fsPlaybackRate > 0) {
          webAudioEl.playbackRate = fsPlaybackRate;
        }
        setWebAudioVolume(typeof lastState?.volume === "number" ? lastState.volume : (lastAppliedAudioVol >= 0 ? lastAppliedAudioVol : 100), true);
        webAudioEl.play().catch(() => {});

        try {
          oldEl.pause();
          oldEl.removeAttribute("src");
          oldEl.load();
        } catch (_) {}

        const nextState = await fetchJson("/api/control", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ op: "client-sync", trackId: finishedId, ended: true }),
        });
        if (nextState) renderPlayback(nextState);
        return;
      }

      if (proactive) return;

      const nextState = await fetchJson("/api/control", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ op: "client-sync", trackId: finishedId, ended: true }),
      });
      if (lastState?.repeat === 2 && nextState?.nowPlaying?.id === finishedId) {
        seekWebAudioMs(0);
        webAudioEl.play().catch(() => {});
      }
      if (nextState) renderPlayback(nextState);
    } catch (_) {
    } finally {
      gaplessSwitching = false;
    }
  }

  // =========================================================================
  // NETWORK SOURCES MODAL (WebDAV / Samba / Local)
  // =========================================================================
  let cachedSources = [];

  function updateScanBannerUI(scan) {
    const banner = $("srcScanBanner");
    const strip = $("lyricsFillStatus");
    if (!banner) return;
    if (scan && scan.active) {
      banner.hidden = false;
      $("srcScanBannerText").textContent = scan.message || "正在扫描音源目录…";
      if (strip && webPlayerMode) {
        strip.hidden = false;
        strip.textContent = `🔄 ${scan.message || "正在扫描音源目录…"}`;
      }
    } else {
      banner.hidden = true;
      if (strip && webPlayerMode && strip.textContent.startsWith("🔄")) {
        strip.hidden = true;
      }
    }
  }

  function syncSourceKindFields() {
    const kind = $("srcKindSelect").value;
    $("srcFieldsWebdav").hidden = kind !== "webdav";
    $("srcFieldsSmb").hidden = kind !== "smb";
    $("srcFieldsLocal").hidden = kind !== "local";
    // Auto-suggest anti-rate-limit when pointing at OpenList/AList (5244), CloudDrive2 (19798) or Baidu path
    if (!$("srcEditId").value && kind === "webdav") {
      const url = ($("srcDavUrl").value || "").toLowerCase();
      const sub = ($("srcDavSubpath").value || "").toLowerCase();
      if (url.includes("5244") || url.includes("19798") || sub.includes("baidu") || sub.includes("百度") || sub.includes("115")) {
        $("srcRateLimitedChk").checked = true;
      }
    }
  }

  function collectSourceFormPayload() {
    const id = $("srcEditId").value.trim();
    const kind = $("srcKindSelect").value;
    const libraryType = $("srcLibTypeSelect").value;
    const name = $("srcNameInput").value.trim();
    const rateLimited = $("srcRateLimitedChk").checked;
    let config = {};
    if (kind === "webdav") {
      config = {
        url: $("srcDavUrl").value.trim(),
        subpath: $("srcDavSubpath").value.trim(),
        username: $("srcDavUser").value.trim(),
        password: $("srcDavPass").value,
        direct302: $("srcDavDirect302Chk") ? Boolean($("srcDavDirect302Chk").checked) : true,
      };
    } else if (kind === "smb") {
      config = {
        host: $("srcSmbHost").value.trim(),
        port: parseInt($("srcSmbPort").value || "445", 10) || 445,
        share: $("srcSmbShare").value.trim(),
        subpath: $("srcSmbSubpath").value.trim(),
        username: $("srcSmbUser").value.trim(),
        password: $("srcSmbPass").value,
      };
    } else {
      config = {
        path: $("srcLocalPath").value.trim(),
      };
    }
    return { id, name, kind, libraryType, rateLimited, keepPassword: true, config };
  }

  function showSourceEditForm(source = null) {
    $("srcListView").hidden = true;
    $("srcEditView").hidden = false;
    $("srcTestMsg").hidden = true;

    $("srcEditId").value = source ? source.id : "";
    $("srcKindSelect").value = source ? source.kind : "webdav";
    $("srcLibTypeSelect").value = source ? source.libraryType : (libraryTab === "classical" ? "classical" : "standard");
    $("srcNameInput").value = source ? source.name : "";
    $("srcRateLimitedChk").checked = source ? Boolean(source.rateLimited) : false;

    const cfg = (source && source.config) || {};
    $("srcDavUrl").value = cfg.url || "http://5ifly.art:5244/dav";
    $("srcDavSubpath").value = cfg.subpath || "";
    $("srcDavUser").value = cfg.username || "";
    $("srcDavPass").value = "";
    $("srcDavPass").placeholder = cfg.hasPassword ? "已保存密码（留空保持不变）" : "密码（可选）";
    if ($("srcDavDirect302Chk")) {
      $("srcDavDirect302Chk").checked = cfg.direct302 !== false;
    }

    $("srcSmbHost").value = cfg.host || "";
    $("srcSmbPort").value = cfg.port || 445;
    $("srcSmbShare").value = cfg.share || "";
    $("srcSmbSubpath").value = cfg.subpath || "";
    $("srcSmbUser").value = cfg.username || "";
    $("srcSmbPass").value = "";
    $("srcSmbPass").placeholder = cfg.hasPassword ? "已保存密码（留空保持不变）" : "密码（可选）";

    $("srcLocalPath").value = cfg.path || "";
    syncSourceKindFields();
  }

  function showSourcesListView() {
    $("srcEditView").hidden = true;
    $("srcListView").hidden = false;
  }

  function formatSourceAddress(src) {
    const c = src.config || {};
    if (src.kind === "webdav") {
      return `${c.url || ""}${c.subpath ? " · " + c.subpath : ""}`;
    }
    if (src.kind === "smb") {
      return `smb://${c.host || ""}/${c.share || ""}${c.subpath ? "/" + c.subpath : ""}`;
    }
    return c.path || "";
  }

  function renderSourcesList(sources, scan) {
    cachedSources = sources || [];
    updateScanBannerUI(scan);
    const box = $("sourcesListBox");
    box.replaceChildren();

    const enabledCount = cachedSources.filter(s => s.enabled !== false).length;
    const totalTracks = cachedSources.filter(s => s.enabled !== false).reduce((acc, s) => acc + (s.trackCount || 0), 0);
    $("srcTotalSummary").textContent = cachedSources.length
      ? `共 ${cachedSources.length} 个音源（已启用 ${enabledCount}） · 已索引 ${totalTracks} 首无损曲目`
      : "尚未添加音源，点击右侧按钮添加 WebDAV 或 Samba 共享";

    if (!cachedSources.length) {
      const empty = document.createElement("div");
      empty.style.cssText = "text-align:center; padding:28px 14px; color:var(--muted); font-size:13px;";
      empty.textContent = "暂无音源目录。支持连接百度网盘 (CloudDrive2 WebDAV)、家庭 NAS (Samba / WebDAV) 或本地文件夹。";
      box.appendChild(empty);
      return;
    }

    cachedSources.forEach(src => {
      const isEnabled = src.enabled !== false;
      const card = document.createElement("div");
      card.className = "src-card";
      if (!isEnabled) card.style.opacity = "0.62";

      const main = document.createElement("div");
      main.className = "src-card-main";

      const titleRow = document.createElement("div");
      titleRow.className = "src-card-title";
      const nameEl = document.createElement("span");
      nameEl.textContent = src.name;
      titleRow.appendChild(nameEl);

      if (!isEnabled) {
        const disPill = document.createElement("span");
        disPill.className = "src-pill";
        disPill.textContent = "⏸ 已禁用";
        titleRow.appendChild(disPill);
      }

      const protoPill = document.createElement("span");
      protoPill.className = "src-pill";
      protoPill.textContent = src.kind.toUpperCase();
      titleRow.appendChild(protoPill);

      const libPill = document.createElement("span");
      libPill.className = "src-pill " + (src.libraryType === "classical" ? "classical" : "standard");
      libPill.textContent = src.libraryType === "classical" ? "🎻 古典音乐馆" : "🎵 标准曲库";
      titleRow.appendChild(libPill);

      if (src.rateLimited) {
        const safePill = document.createElement("span");
        safePill.className = "src-pill safe";
        safePill.textContent = "🛡️ 防风控";
        titleRow.appendChild(safePill);
      }

      if (src.kind === "webdav" && src.config?.direct302 !== false) {
        const d302Pill = document.createElement("span");
        d302Pill.className = "src-pill standard";
        d302Pill.textContent = "⚡ 302网盘直连";
        titleRow.appendChild(d302Pill);
      }

      const sub = document.createElement("div");
      sub.className = "src-card-sub";
      const countText = `${src.trackCount || 0} 首曲目`;
      const errText = src.lastError ? ` · ⚠️ ${src.lastError}` : "";
      sub.textContent = `${formatSourceAddress(src)} · ${countText}${errText}`;

      main.appendChild(titleRow);
      main.appendChild(sub);

      const actions = document.createElement("div");
      actions.style.cssText = "display:flex; gap:6px; flex-shrink:0;";

      const btnToggle = document.createElement("button");
      btnToggle.type = "button";
      btnToggle.className = "ghost";
      btnToggle.style.cssText = "padding:5px 10px; font-size:12px;";
      btnToggle.textContent = isEnabled ? "禁用" : "启用";
      btnToggle.addEventListener("click", async () => {
        btnToggle.disabled = true;
        try {
          const nextEnabled = !isEnabled;
          const res = await call("sources", { action: "set-enabled", id: src.id, enabled: nextEnabled });
          invalidateRemoteCacheGroup("files");
          renderSourcesList(res.sources || [], null);
          refreshWebDownloadSettings();
          if (activeView === "library") loadLibrary();
          toast(nextEnabled ? `已启用音源「${src.name}」` : `已禁用音源「${src.name}」`);
        } catch (err) {
          btnToggle.disabled = false;
          toast(`操作失败：${err.message}`, "i-trash");
        }
      });

      const btnScan = document.createElement("button");
      btnScan.type = "button";
      btnScan.className = "subtle";
      btnScan.style.cssText = "padding:5px 10px; font-size:12px;";
      btnScan.textContent = "扫描";
      btnScan.disabled = !isEnabled;
      btnScan.addEventListener("click", async () => {
        try {
          const res = await call("sources", { action: "scan", id: src.id });
          updateScanBannerUI(res.scan);
          toast(`已开始扫描「${src.name}」`);
          startScanWatcher();
        } catch (err) {
          toast(`扫描失败：${err.message}`, "i-trash");
        }
      });

      const btnEdit = document.createElement("button");
      btnEdit.type = "button";
      btnEdit.className = "ghost";
      btnEdit.style.cssText = "padding:5px 10px; font-size:12px;";
      btnEdit.textContent = "编辑";
      btnEdit.addEventListener("click", () => showSourceEditForm(src));

      const btnDel = document.createElement("button");
      btnDel.type = "button";
      btnDel.className = "ghost danger";
      btnDel.style.cssText = "padding:5px 10px; font-size:12px;";
      btnDel.textContent = "移除";
      btnDel.addEventListener("click", () => {
        openConfirmModal("移除音源", `确定从曲库中移除「${src.name}」吗？（不会删除网盘或 NAS 上的原始音频文件）`, async () => {
          try {
            const res = await call("sources", { action: "delete", id: src.id });
            invalidateRemoteCacheGroup("files");
            renderSourcesList(res.sources || [], null);
            refreshWebDownloadSettings();
            if (activeView === "library") loadLibrary();
            toast("已移除音源");
          } catch (err) {
            toast(`移除失败：${err.message}`, "i-trash");
          }
        });
      });

      actions.append(btnToggle, btnScan, btnEdit, btnDel);
      card.append(main, actions);
      box.appendChild(card);
    });
  }

  async function loadSourcesIntoModal() {
    try {
      const res = await call("sources", { action: "list" });
      renderSourcesList(res.sources || [], res.scan);
      if (res.scan?.active) startScanWatcher();
    } catch (err) {
      toast(`加载音源列表失败：${err.message}`, "i-trash");
    }
  }

  function startScanWatcher() {
    if (scanWatchTimer) return;
    scanWatchTimer = setInterval(async () => {
      try {
        const res = await call("sources", { action: "list" });
        updateScanBannerUI(res.scan);
        if ($("sourcesModal")?.classList.contains("active") && !$("srcListView").hidden) {
          renderSourcesList(res.sources || [], res.scan);
        }
        if (!res.scan?.active) {
          clearInterval(scanWatchTimer);
          scanWatchTimer = null;
          invalidateRemoteCacheGroup("files");
          if (activeView === "library") loadLibrary();
        }
      } catch {
        clearInterval(scanWatchTimer);
        scanWatchTimer = null;
      }
    }, 1200);
  }

  function openSourcesModal() {
    showSourcesListView();
    $("sourcesModal")?.classList.add("active");
    loadSourcesIntoModal();
  }

  // =========================================================================
  // CLOUD STREAMING HUB (TIDAL + Qobuz + NetEase) & OVERSEAS PROXY + DL TARGETS
  // =========================================================================
  let tidalDevicePollTimer = null;
  let neteaseQrPollTimer = null;
  let searchSourcesAutoSynced = false;

  function stopStreamingAuthPolls() {
    if (tidalDevicePollTimer) {
      clearInterval(tidalDevicePollTimer);
      tidalDevicePollTimer = null;
    }
    if (neteaseQrPollTimer) {
      clearInterval(neteaseQrPollTimer);
      neteaseQrPollTimer = null;
    }
  }

  function updateStreamingNavIndicator(st) {
    if (!st) return;
    const dot = $("stmNavDot");
    if (dot) {
      const anyActive = Boolean(st.tidal?.loggedIn || st.qobuz?.loggedIn || st.netease?.loggedIn || st.proxy?.enabled);
      dot.style.background = anyActive ? "#22c55e" : "var(--dim)";
      dot.title = anyActive ? "流媒体或海外代理已连接" : "点击配置流媒体账号与代理";
    }
    if (!searchSourcesAutoSynced && isStreamingServerMode()) {
      searchSourcesAutoSynced = true;
      const enabledPlatforms = ["local", "netease"];
      if (st.tidal?.loggedIn) enabledPlatforms.push("tidal");
      if (st.qobuz?.loggedIn) enabledPlatforms.push("qobuz");
      currentSearchSource = enabledPlatforms.length === 4 ? "all" : enabledPlatforms.join(",");
      if (typeof syncSearchSourceControls === "function") syncSearchSourceControls();
    }
  }

  function renderStreamingStatusUI(st) {
    if (!st) return;
    updateStreamingNavIndicator(st);

    if (st.proxy) {
      $("stmProxyEnabled").checked = Boolean(st.proxy.enabled);
      if (!$("stmProxyUrl").matches(":focus")) {
        $("stmProxyUrl").value = st.proxy.url || "";
      }
    }

    const tBadge = $("stmTidalBadge");
    if (tBadge) {
      if (st.tidal?.loggedIn) {
        tBadge.className = "stm-badge ok";
        tBadge.textContent = `✓ 已登录 ${st.tidal.username || st.tidal.userId || ""} (${st.tidal.country || "US"}${st.tidal.hiRes ? " · Max Hi-Res" : ""})`;
        $("btnStmTidalLogout").hidden = false;
        $("stmTidalDeviceBox").hidden = true;
      } else {
        tBadge.className = "stm-badge";
        tBadge.textContent = "未登录";
        $("btnStmTidalLogout").hidden = true;
      }
    }

    const qBadge = $("stmQobuzBadge");
    if (qBadge) {
      const qAccts = st.qobuz?.accounts || [];
      const actCnt = Number(st.qobuz?.activeCount || 0);
      const totCnt = Number(st.qobuz?.totalCount || qAccts.length || 0);
      const hasDead = qAccts.some(a => a.status === "expired" || a.status === "blocked");
      if ($("btnStmQobuzPurgeDead")) $("btnStmQobuzPurgeDead").hidden = !hasDead;
      if (actCnt > 0) {
        qBadge.className = "stm-badge ok";
        qBadge.style.color = "";
        qBadge.textContent = totCnt > 1
          ? `✓ 在线 ${actCnt}/${totCnt} 号 · 自动轮询保活中`
          : `✓ 已登录 ${st.qobuz.name || ""} (自动保活中)`;
        $("btnStmQobuzLogout").hidden = false;
      } else if (totCnt > 0) {
        qBadge.className = "stm-badge";
        qBadge.style.color = "var(--danger)";
        qBadge.textContent = `⚠️ 0/${totCnt} 号可用 · 请补充新账号`;
        $("btnStmQobuzLogout").hidden = false;
      } else {
        qBadge.className = "stm-badge";
        qBadge.style.color = "";
        qBadge.textContent = "未配置号池";
        $("btnStmQobuzLogout").hidden = true;
      }

      const dlPoolBtnTxt = $("dlQobuzPoolBtnText");
      if (dlPoolBtnTxt) {
        dlPoolBtnTxt.textContent = totCnt > 0 ? `Qobuz号池: ${actCnt}/${totCnt}号 (+加号)` : "Qobuz多号池 (+加号)";
      }
      const poolBox = $("stmQobuzPoolList");
      if (poolBox) {
        poolBox.replaceChildren();
        poolBox.style.display = qAccts.length === 0 ? "none" : "flex";
        qAccts.forEach((a, idx) => {
          const row = document.createElement("div");
          row.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:8px;padding:6px 10px;border-radius:6px;background:var(--surface);border:1px solid var(--border);font-size:12px;";
          const left = document.createElement("div");
          left.style.cssText = "min-width:0;flex:1;display:flex;align-items:center;gap:7px;flex-wrap:wrap;";
          const dot = document.createElement("span");
          const isOk = a.status === "active";
          const isCd = a.status === "cooldown";
          dot.textContent = isOk ? "🟢" : (isCd ? "🟡" : "🔴");
          const nameEl = document.createElement("strong");
          nameEl.style.cssText = "overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:210px;";
          nameEl.textContent = `#${idx + 1} ${a.name || a.id}`;
          const metaEl = document.createElement("span");
          metaEl.style.color = isOk ? "var(--muted)" : "var(--danger)";
          if (isOk) {
            metaEl.textContent = `${a.country || "FR"}${a.hires ? " · Studio" : ""} · 已轮询 ${a.usedCount || 0} 首`;
          } else if (isCd) {
            metaEl.textContent = `冷却休眠 (${a.cooldownLeft || 0}s)`;
          } else {
            metaEl.textContent = a.lastError || (a.status === "blocked" ? "USER_BLOCKED 封禁" : "令牌已过期");
          }
          left.append(dot, nameEl, metaEl);

          const rmBtn = document.createElement("button");
          rmBtn.type = "button";
          rmBtn.className = "ghost danger";
          rmBtn.style.cssText = "padding:2px 8px;font-size:11px;flex:none;";
          rmBtn.textContent = "移除";
          rmBtn.addEventListener("click", async () => {
            try {
              const r = await call("streaming-auth", { action: "qobuz-remove", accountId: a.id });
              renderStreamingStatusUI(r.status);
              toast(`已移除账号 ${a.name || a.id}`);
            } catch (err) {
              toast(`移除失败：${err.message}`, "i-trash");
            }
          });
          row.append(left, rmBtn);
          poolBox.appendChild(row);
        });
      }
    }

    const nBadge = $("stmNeteaseBadge");
    if (nBadge) {
      if (st.netease?.loggedIn) {
        nBadge.className = "stm-badge ok";
        nBadge.textContent = `✓ 已登录 ${st.netease.nickname || st.netease.uid || "黑胶 VIP"}`;
        $("btnStmNeteaseLogout").hidden = false;
        $("stmNeteaseQrBox").hidden = true;
      } else {
        nBadge.className = "stm-badge";
        nBadge.textContent = "免登可用推荐 · 未绑 VIP";
        $("btnStmNeteaseLogout").hidden = true;
      }
    }
  }

  async function refreshStreamingStatus() {
    try {
      const st = await call("streaming-auth", { action: "status" });
      renderStreamingStatusUI(st);
    } catch (_) {}
  }

  let cachedMcpToken = "";

  function renderCentralRelayUI(cr) {
    if (!cr) return;
    const bdg = $("stmCentralBadge");
    const disBtn = $("btnStmCentralDisconnect");
    const navLbl = $("centralNavLabel");
    const navDot = $("centralNavDot");
    if (bdg) {
      if (cr.connected) {
        bdg.className = "stm-badge ok";
        bdg.textContent = `✓ ${cr.statusText || "已上线"} · ${cr.username || ""}`;
      } else if (cr.enabled) {
        bdg.className = "stm-badge";
        bdg.textContent = cr.statusText || "连接中…";
      } else {
        bdg.className = "stm-badge";
        bdg.textContent = "未接入";
      }
    }
    if (navLbl) {
      navLbl.textContent = cr.connected ? "云中枢 · 已上线" : (cr.enabled ? "云中枢 · 连接中" : "接入云中枢");
    }
    const dlBindTxt = $("dlBindCentralText");
    if (dlBindTxt) {
      dlBindTxt.textContent = cr.connected ? "✓ 云中枢已上线" : "绑定云中枢";
    }
    if (navDot) {
      navDot.style.background = cr.connected ? "#22c55e" : "var(--gold)";
    }
    if (disBtn) disBtn.hidden = !cr.enabled;
    const orgInp = $("stmCentralOrigin");
    if (orgInp && !orgInp.matches(":focus") && cr.origin) orgInp.value = cr.origin;
    const nameInp = $("stmCentralDeviceName");
    if (nameInp && !nameInp.matches(":focus") && cr.deviceName) nameInp.value = cr.deviceName;
    const usrInp = $("stmCentralUser");
    if (usrInp && !usrInp.matches(":focus") && cr.username) usrInp.value = cr.username;
  }

  async function refreshCentralRelayUI() {
    if (!webPlayerMode) return;
    try {
      const cr = await call("central-relay", { action: "status" });
      renderCentralRelayUI(cr);
    } catch (_) {}
  }

  async function refreshMcpConfigUI() {
    if (!webPlayerMode) return;
    try {
      const res = await call("mcp-config", {});
      if (res?.token) {
        cachedMcpToken = res.token;
        const inp = $("stmMcpUrlInput");
        if (inp) inp.value = `${location.origin}/mcp?token=${res.token}`;
        const bdg = $("stmMcpBadge");
        if (bdg && res.toolsCount) bdg.textContent = `✓ 已就绪 · ${res.toolsCount} 个工具`;
      }
    } catch (_) {}
  }

  // =========================================================================
  // STANDALONE STREAMING AUTH & INDEPENDENT CLIENT ENDPOINT MANAGEMENT
  // =========================================================================
  function webSetLocked(locked) {
    document.body.classList.toggle("cloud-locked", Boolean(locked));
    const panel = $("adminPanel");
    if (panel) panel.hidden = !locked;
    if (locked && webAudioEl) {
      loadedWebTrackId = null;
      loadedWebTrackQuality = "";
      streamStartOffsetSec = 0;
      webAudioEl.pause();
      webAudioEl.removeAttribute("src");
      try { webAudioEl.load(); } catch (_) {}
    }
  }

  function syncWebAuthPanelCopy(needsSetup, message = "") {
    webNeedsSetup = Boolean(needsSetup);
    const panel = $("adminPanel");
    if (!panel) return;
    const h2 = panel.querySelector("h2");
    const lead = panel.querySelector(".modal-lead");
    const btn = $("accountForm")?.querySelector("button[type=submit], button");
    if (webNeedsSetup) {
      if (h2) h2.textContent = "初始化流媒体服务器 · 创建管理员账号";
      if (lead) lead.textContent = "首次访问请创建本流媒体服务器的独立账号（与云中枢互不绑定）。每个浏览器均为独立播放端，互不串播。";
      if (btn) btn.textContent = "创建账号并进入听音室";
    } else {
      if (h2) h2.textContent = "登录听音室 · 独立流媒体播放端";
      if (lead) lead.textContent = "请输入本流媒体服务器的独立账号与密码。每个浏览器窗口均拥有独立的播放队列与进度。";
      if (btn) btn.textContent = "登录进入听音室";
    }
    if ($("adminMessage")) $("adminMessage").textContent = message || "";
  }

  async function webRequireLogin(message = "") {
    if (!webPlayerMode) return;
    ready = false;
    key = "";
    webAuthOk = false;
    syncAdminConsoleEntry(false);
    applyWebUserPermissions({});
    saveLanPair("");
    $("status")?.classList.remove("ok");
    if ($("status")) $("status").textContent = "请先登录流媒体账号";
    closeStreamingModal();
    $("sourcesModal")?.classList.remove("active");
    webSetLocked(true);
    try {
      const res = await fetch("/account/bootstrap", { headers: { "Cache-Control": "no-store" } });
      const data = res.ok ? await res.json().catch(() => ({})) : {};
      syncWebAuthPanelCopy(Boolean(data.needsSetup), message);
    } catch (_) {
      syncWebAuthPanelCopy(webNeedsSetup, message);
    }
    setTimeout(() => $("accountName")?.focus(), 40);
  }

  async function webStart() {
    if (!webPlayerMode) return;
    try {
      const hdrs = {};
      if (key) hdrs["Authorization"] = `Bearer ${key}`;
      const res = await fetch("/account/bootstrap", { headers: hdrs });
      const data = res.ok ? await res.json().catch(() => ({})) : {};
      if (data.authenticated) {
        webAuthOk = true;
        webAuthUsername = data.username || webAuthUsername;
        syncAdminConsoleEntry(Boolean(data.isAdmin));
        applyWebUserPermissions(data.permissions || {});
        webSetLocked(false);
        pollState();
        if (typeof refreshAiStatus === "function") refreshAiStatus(true);
        applyRouteFromHash(location.hash);
        return;
      }
      await webRequireLogin();
    } catch (_) {
      await webRequireLogin("无法连接流媒体认证服务，请稍后重试");
    }
  }

  async function webLogout() {
    if (!webPlayerMode) return;
    const oldKey = key;
    ready = false;
    key = "";
    webAuthOk = false;
    webAuthUsername = "";
    syncAdminConsoleEntry(false);
    applyWebUserPermissions({});
    lastState = null;
    saveLanPair("");
    try { localStorage.removeItem("tidal-central-device"); } catch {}
    if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
    webSetLocked(true);
    try {
      const hdrs = { "Content-Type": "application/json" };
      if (oldKey) hdrs["Authorization"] = `Bearer ${oldKey}`;
      await fetch("/account/logout", { method: "POST", headers: hdrs, body: "{}" });
    } catch (_) {}
    toast("已安全退出当前流媒体账号");
    await webRequireLogin();
  }

  function renderWebUsersList(users, currentUser) {
    const box = $("stmWebUsersList");
    const badge = $("stmWebCurrentUserBadge");
    if (badge) {
      const cu = currentUser || webAuthUsername || "";
      badge.textContent = cu ? `当前登录：${cu}` : "已登录";
    }
    if (!box) return;
    box.replaceChildren();
    (users || []).forEach(u => {
      const chip = document.createElement("div");
      chip.style.cssText = "display:inline-flex; align-items:center; gap:6px; padding:4px 10px; border-radius:99px; background:var(--surface); border:1px solid var(--border); font-size:12.5px;";
      const nameSpan = document.createElement("span");
      nameSpan.style.fontWeight = "650";
      nameSpan.textContent = u === currentUser ? `👤 ${u} (当前)` : `👤 ${u}`;
      chip.appendChild(nameSpan);
      if (u !== currentUser && (users || []).length > 1) {
        const delBtn = document.createElement("button");
        delBtn.type = "button";
        delBtn.className = "ghost danger";
        delBtn.style.cssText = "padding:1px 6px; font-size:11px; border-radius:99px;";
        delBtn.textContent = "移除";
        delBtn.addEventListener("click", () => {
          openConfirmModal("移除独立用户", `确定移除流媒体登录账号「${u}」吗？该账号已打开的浏览器将需要重新登录。`, async () => {
            try {
              const r = await call("web-users", { action: "delete", username: u });
              renderWebUsersList(r.users || [], currentUser);
              toast(`已移除用户 ${u}`);
            } catch (err) {
              toast(`移除失败：${err.message}`, "i-trash");
            }
          });
        });
        chip.appendChild(delBtn);
      }
      box.appendChild(chip);
    });
  }

  async function refreshWebUsersUI() {
    if (!webPlayerMode || !key) return;
    try {
      const res = await call("web-users", { action: "list" });
      if (res.currentUser) webAuthUsername = res.currentUser;
      renderWebUsersList(res.users || [], res.currentUser || webAuthUsername);
    } catch (_) {}
  }

  function mountWebAuth() {
    if (!webPlayerMode) return;
    const form = $("accountForm");
    if (form && !form.dataset.webAuthBound) {
      form.dataset.webAuthBound = "1";
      form.addEventListener("submit", async e => {
        e.preventDefault();
        const btn = form.querySelector("button[type=submit], button");
        if (btn) btn.disabled = true;
        if ($("adminMessage")) $("adminMessage").textContent = "";
        const uname = ($("accountName")?.value || "").trim();
        const pw = $("accountPassword")?.value || "";
        const endpoint = webNeedsSetup ? "/account/setup" : "/account/login";
        try {
          const res = await fetch(endpoint, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "X-Client-ID": webClientId,
            },
            body: JSON.stringify({
              username: uname,
              password: pw,
              name: `${navigator.platform || "Web"} · ${webClientId}`,
            }),
          });
          const data = await res.json().catch(() => ({}));
          if (!res.ok || !data.key) {
            if (typeof data.needsSetup === "boolean") {
              syncWebAuthPanelCopy(data.needsSetup, data.error || "登录失败");
            } else if ($("adminMessage")) {
              $("adminMessage").textContent = data.error || `登录失败 (HTTP ${res.status})`;
            }
            return;
          }
          key = data.key;
          webAuthOk = true;
          webAuthUsername = data.username || uname;
          syncAdminConsoleEntry(Boolean(data.isAdmin));
          applyWebUserPermissions(data.permissions || {});
          saveLanPair(key);
          try { localStorage.removeItem("tidal-central-device"); } catch {}
          if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
          if (typeof refreshAiStatus === "function") refreshAiStatus(true);
          if ($("accountPassword")) $("accountPassword").value = "";
          webSetLocked(false);
          toast(webNeedsSetup ? `管理员账号 ${webAuthUsername} 创建成功！` : `欢迎回来，${webAuthUsername}`, "i-check");
          webNeedsSetup = false;
          pollState();
          if (typeof refreshAiStatus === "function") refreshAiStatus(true);
          applyRouteFromHash(location.hash);
        } catch (err) {
          if ($("adminMessage")) $("adminMessage").textContent = err.message || "网络异常，请重试";
        } finally {
          if (btn) btn.disabled = false;
        }
      });
    }

    $("btnWebLogout")?.addEventListener("click", webLogout);
    $("btnStmWebLogout")?.addEventListener("click", webLogout);
    $("btnWebUsersQuick")?.addEventListener("click", () => {
      openStreamingModal("stmWebUsersSec");
      setTimeout(() => $("stmWebNewUser")?.focus(), 100);
    });
    $("btnStmWebAddUser")?.addEventListener("click", async () => {
      const u = ($("stmWebNewUser")?.value || "").trim();
      const p = $("stmWebNewPass")?.value || "";
      if (!u || !p) {
        toast("请输入用户名和至少 4 位密码", "i-trash");
        return;
      }
      try {
        const res = await call("web-users", { action: "create", username: u, password: p });
        if ($("stmWebNewUser")) $("stmWebNewUser").value = "";
        if ($("stmWebNewPass")) $("stmWebNewPass").value = "";
        renderWebUsersList(res.users || [], webAuthUsername);
        toast(`已保存独立用户「${res.username}」`, "i-check");
      } catch (err) {
        toast(`保存用户失败：${err.message}`, "i-trash");
      }
    });
  }

  function openStreamingModal(jumpId = "") {
    $("streamingModal")?.classList.add("active");
    $("stmProxyMsg").hidden = true;
    refreshWebUsersUI();
    refreshStreamingStatus();
    refreshCentralRelayUI();
    refreshMcpConfigUI();
    if (jumpId && $(jumpId)) {
      setTimeout(() => {
        $(jumpId)?.scrollIntoView({ behavior: "smooth", block: "start" });
        if (jumpId === "stmQobuzSec") $("stmQobuzToken")?.focus();
      }, 80);
    }
  }

  function closeStreamingModal() {
    stopStreamingAuthPolls();
    $("streamingModal")?.classList.remove("active");
  }

  function syncWebDownloadSettingsUI(settings) {
    if (!isStreamingServerMode() || !settings) return;
    const bar = $("webDlTargetBar");
    const sel = $("dlTargetSourceSelect");
    const chk = $("dlAutoRouteClassicalChk");
    if (!bar || !sel) return;
    bar.hidden = false;
    const sources = settings.sources || [];
    sel.replaceChildren();
    if (!sources.length) {
      sel.appendChild(new Option("尚未添加存储源（请点击右侧按钮添加目录/WebDAV/SMB）", ""));
    } else {
      sources.forEach(s => {
        const tag = s.kind === "webdav" ? "WebDAV" : s.kind === "smb" ? "Samba" : "本地文件夹";
        const cls = s.libraryType === "classical" ? " · 古典馆" : "";
        sel.appendChild(new Option(`[${tag}${cls}] ${s.name}`, s.id));
      });
      if (settings.targetSourceId) sel.value = settings.targetSourceId;
    }
    if (chk) chk.checked = Boolean(settings.autoRouteClassical);
    const qSafeSel = $("dlQobuzSafeSelect");
    if (qSafeSel && settings.qobuzSafeMode) qSafeSel.value = settings.qobuzSafeMode;
  }

  async function refreshWebDownloadSettings() {
    if (!isStreamingServerMode()) return;
    try {
      const res = await call("downloads", { action: "settings" });
      if (res && res.settings) syncWebDownloadSettingsUI(res.settings);
    } catch (_) {}
  }

  let prevRemoteStreamingCapable = false;

  function syncStreamingServerRemoteUI(state) {
    const isStmSrv = Boolean(state?.streamingStatus) || state?.version === "web-2.0";
    document.querySelectorAll('[data-lib="qobuz"]').forEach(el => {
      el.hidden = !isStmSrv;
    });
    if ($("btnOpenStreamingModal")) $("btnOpenStreamingModal").hidden = !isStmSrv;
    if ($("btnMobileStreamingHub")) $("btnMobileStreamingHub").hidden = !isStmSrv;
    if ($("btnStreamingHubSearch")) $("btnStreamingHubSearch").hidden = !isStmSrv;
    if ($("webDlTargetBar")) $("webDlTargetBar").hidden = !isStmSrv;
    if ($("btnDlBindCentral")) $("btnDlBindCentral").hidden = true;
    if ($("stmCentralSec")) $("stmCentralSec").hidden = true;
    if ($("stmMcpSec")) $("stmMcpSec").hidden = true;
    if (isStmSrv && state?.streamingStatus) {
      updateStreamingNavIndicator(state.streamingStatus);
    }
    if (isStmSrv && !prevRemoteStreamingCapable) {
      refreshWebDownloadSettings();
    }
    prevRemoteStreamingCapable = isStmSrv;
  }

  function mountWebPlayer() {
    webAudioDeckA = $("webLosslessAudio");
    webAudioDeckB = $("webLosslessAudioB");
    webAudioEl = webAudioDeckA;
    webAudioStandbyEl = webAudioDeckB;

    if (webPlayerMode) {
      // Clean Listener Frontend: network sources & downloads are dynamically governed by user permissions
      applyWebUserPermissions(webAuthPerms);
      if ($("btnWebLogout")) $("btnWebLogout").hidden = false;
      if ($("btnDevices")) $("btnDevices").title = "当前登录的独立无损播放端";

      const qSel = $("qualitySelect");
      if (qSel) {
        qSel.hidden = false;
        qSel.title = "切换音频传输档位（默认「原盘直通 · 302网盘直连」不消耗流媒体服务器带宽）";
        qSel.innerHTML = [
          `<option value="3">原盘直通 · 302网盘直连</option>`,
          `<option value="0">无损稳流 · 48k FLAC</option>`,
          `<option value="1">弱网畅听 · 320k AAC</option>`,
        ].join("");
        qSel.value = webStreamQuality;
      }

      syncAudiophileControlButtons();
      $("btnGaplessToggle")?.addEventListener("click", () => {
        gaplessEnabled = !gaplessEnabled;
        try { localStorage.setItem("lr_gapless", gaplessEnabled ? "1" : "0"); } catch (_) {}
        if (!gaplessEnabled) resetStandbyDeck();
        syncAudiophileControlButtons();
        toast(gaplessEnabled ? "已开启双缓冲无缝播放（Gapless）" : "已关闭无缝播放", "i-play");
      });
      $("btnReplayGainToggle")?.addEventListener("click", () => {
        replayGainMode = replayGainMode === "off" ? "album" : replayGainMode === "album" ? "track" : "off";
        try { localStorage.setItem("lr_replaygain", replayGainMode); } catch (_) {}
        setWebAudioVolume(typeof lastState?.volume === "number" ? lastState.volume : (lastAppliedAudioVol >= 0 ? lastAppliedAudioVol : 100), true);
        const label = replayGainMode === "album" ? "专辑响度均衡（保留专辑内动态差）" : replayGainMode === "track" ? "单曲响度均衡" : "关闭响度均衡";
        toast(`ReplayGain：${label}`, "i-sparkles");
      });
      $("btnPeq")?.addEventListener("click", () => loadCloudPeqProfile(true));
      $("btnClosePeq")?.addEventListener("click", () => {
        if ($("peqModal")) $("peqModal").hidden = true;
      });
      $("peqModal")?.addEventListener("click", e => {
        if (e.target === $("peqModal")) $("peqModal").hidden = true;
      });
      $("peqEnableToggle")?.addEventListener("change", () => {
        peqProfile.enabled = !!$("peqEnableToggle").checked;
        applyWebPeqNodes();
      });
      $("peqPreampSlider")?.addEventListener("input", () => {
        const v = parseFloat($("peqPreampSlider").value) || 0;
        peqProfile.preampDb = v;
        if ($("peqPreampVal")) $("peqPreampVal").textContent = `${v > 0 ? "+" : ""}${v.toFixed(1)} dB`;
        applyWebPeqNodes();
      });
      $("btnPeqReset")?.addEventListener("click", () => {
        peqProfile.presetId = "flat";
        peqProfile.preampDb = 0;
        peqProfile.bands = PEQ_FREQS.map(f => ({ freq: f, gainDb: 0, q: 1.41 }));
        applyWebPeqNodes();
        renderPeqModal();
      });
      $("btnPeqSaveCustom")?.addEventListener("click", async () => {
        const name = window.prompt("为当前 10 段均衡曲线输入预设名称：", "我的耳机调音");
        if (!name || !name.trim()) return;
        try {
          const res = await call("peq", {
            action: "save-preset",
            name: name.trim(),
            preampDb: peqProfile.preampDb,
            gains: peqProfile.bands.map(b => b.gainDb),
          });
          if (res?.profile) peqProfile = res.profile;
          renderPeqModal();
          toast(`已保存自定义 PEQ 预设「${name.trim()}」`, "i-check");
        } catch (err) {
          toast(`保存预设失败：${err.message}`, "i-trash");
        }
      });
      $("btnPeqSaveCloud")?.addEventListener("click", async () => {
        try {
          const res = await call("peq", {
            action: "save",
            enabled: peqProfile.enabled,
            presetId: peqProfile.presetId,
            preampDb: peqProfile.preampDb,
            bands: peqProfile.bands,
          });
          if (res?.profile) peqProfile = res.profile;
          syncAudiophileControlButtons();
          if ($("peqSyncStatus")) $("peqSyncStatus").textContent = "已同步至云端 ✓";
          toast("PEQ 均衡配置已同步至云端（手机 APK 可直接同步）", "i-check");
        } catch (err) {
          toast(`保存云端 PEQ 失败：${err.message}`, "i-trash");
        }
      });
      setTimeout(() => { if (webPlayerMode) loadCloudPeqProfile(false); }, 1500);
      $("btnHandoff")?.addEventListener("click", async () => {
        if (!webPlayerMode) return;
        try {
          const res = await call("handoff", { action: "get" });
          const ho = res?.handoff;
          if (!ho || !ho.trackId) {
            if (loadedWebTrackId) {
              await call("handoff", { action: "push", deviceName: "Web 无损播放端" });
              toast("已将当前播放进度推送至云端接力，手机/M7 可一键续播", "i-devices");
            } else {
              toast("暂无跨端播放记录", "i-devices");
            }
            return;
          }
          const sec = Math.floor((ho.positionMs || 0) / 1000);
          const posStr = `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, "0")}`;
          openConfirmModal(
            "跨端播放接力",
            `最近记录来自「${ho.deviceName || "其他设备"}」：\n${ho.title || "未知曲目"}${ho.artist ? " — " + ho.artist : ""}\n进度：${posStr}\n\n确认在此浏览器接力续播？（取消则把本端当前播放推送到云端）`,
            async () => {
              const st = await call("handoff", { action: "resume" });
              if (st) renderPlayback(st);
              toast(`已接力续播：${ho.title || ""}（${posStr}）`, "i-play");
            }
          );
        } catch (err) {
          toast(`跨端接力失败：${err.message}`, "i-trash");
        }
      });
      $("qualityBadge")?.addEventListener("click", async () => {
        if (!webPlayerMode || !loadedWebTrackObj || Number(loadedWebTrackObj.id) >= 0) return;
        const tid = loadedWebTrackObj.id;
        toast("正在进行 FFmpeg 真假无损频谱验真与响度分析…", "i-sparkles");
        try {
          const res = await call("library", { action: "verify-lossless", id: tid });
          const item = res?.results?.[0];
          if (!item || !item.ok) {
            toast(`频谱验真失败：${item?.error || "无法分析"}`, "i-trash");
            return;
          }
          const lc = item.losslessCheck || {};
          if (loadedWebTrackObj && loadedWebTrackObj.id === tid) {
            loadedWebTrackObj.losslessCheck = lc;
            if (typeof item.lufs === "number") loadedWebTrackObj.lufs = item.lufs;
            if (typeof item.dr === "number") loadedWebTrackObj.dr = item.dr;
            if (typeof item.rgTrackGain === "number") loadedWebTrackObj.rgTrackGain = item.rgTrackGain;
            if (lastState?.nowPlaying?.id === tid) {
              lastState.nowPlaying = { ...lastState.nowPlaying, ...loadedWebTrackObj };
              renderPlayback(lastState);
            }
            setWebAudioVolume(typeof lastState?.volume === "number" ? lastState.volume : 100, true);
          }
          const msg = [
            lc.label || "已校验",
            lc.cutoffKhz ? `有效带宽 ~${lc.cutoffKhz} kHz` : "",
            typeof lc.dr === "number" ? `DR ${lc.dr}` : "",
            typeof lc.lufs === "number" ? `${lc.lufs} LUFS` : "",
          ].filter(Boolean).join(" · ");
          toast(msg, "i-sparkles");
        } catch (err) {
          toast(`频谱验真失败：${err.message}`, "i-trash");
        }
      });

      // Default landing to Library Albums if nothing specified in hash
      if (!location.hash) {
        libraryTab = "local";
        localSubCat = "albums";
        document.querySelectorAll("[data-local-cat]").forEach(b => {
          b.setAttribute("aria-current", b.dataset.localCat === "albums" ? "true" : "false");
        });
      }
    }

    const bindDeckEvents = deck => {
      if (!deck) return;
      deck.addEventListener("canplay", () => {
        if (deck === webAudioStandbyEl && standbyTrackId) {
          standbyReady = true;
        }
      });
      deck.addEventListener("timeupdate", () => {
        if (deck !== webAudioEl) return;
        maybeWarmNextTrackOnServer();
      });
      deck.addEventListener("loadedmetadata", () => {
        if (deck !== webAudioEl) return;
        if (!loadedWebTrackId || streamStartOffsetSec > 0) return;
        if (!Number.isFinite(deck.duration) || deck.duration <= 0) return;
        const durMs = Math.round(deck.duration * 1000);
        if (lastState) lastState.duration = durMs;
        fetchJson("/api/control", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            op: "client-sync",
            trackId: loadedWebTrackId,
            duration: durMs,
            position: Math.round((deck.currentTime || 0) * 1000),
          }),
        }).catch(() => {});
      });
      deck.addEventListener("ended", () => {
        if (deck !== webAudioEl || !loadedWebTrackId) return;
        void performGaplessOrEndedHandoff(loadedWebTrackId, false);
      });
      deck.addEventListener("error", () => {
        if (deck === webAudioStandbyEl) {
          standbyReady = false;
          return;
        }
        if (deck !== webAudioEl || !loadedWebTrackId) return;
        const curSrc = deck.getAttribute("src") || "";
        if (!webAudioProxyFallbackTried && curSrc && !curSrc.includes("proxy=1")) {
          // Automatic seamless fallback to server proxy if client network blocks direct 302 CDN
          webAudioProxyFallbackTried = true;
          const shouldPlay = Boolean(lastState?.playing);
          deck.src = buildWebStreamUrl(loadedWebTrackId, streamStartOffsetSec, true);
          if (shouldPlay) deck.play().catch(() => {});
          return;
        }
        toast("音频流加载失败，请检查 WebDAV / NAS 连接状态", "i-trash");
      });
    };

    if (webAudioDeckA) {
      document.addEventListener("pointerdown", unlockWebAudioOnGesture, { once: true, capture: true });
      document.addEventListener("keydown", unlockWebAudioOnGesture, { once: true, capture: true });
      bindDeckEvents(webAudioDeckA);
      bindDeckEvents(webAudioDeckB);

      // Sync position to server periodically while playing
      setInterval(() => {
        if (!webPlayerMode || !webAudioEl || webAudioEl.paused || !loadedWebTrackId) return;
        const live = getWebAudioProgress();
        fetchJson("/api/control", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            op: "client-sync",
            trackId: loadedWebTrackId,
            position: Math.round((live ? live.pos : 0) * 1000),
            duration: (streamStartOffsetSec === 0 && Number.isFinite(webAudioEl.duration) && webAudioEl.duration > 0)
              ? Math.round(webAudioEl.duration * 1000) : 0,
          }),
        }).catch(() => {});
      }, 5000);
    }

    // Bind macOS / OS Hardware Media Keys
    if (webPlayerMode && "mediaSession" in navigator) {
      const safeHandler = (action, fn) => {
        try { navigator.mediaSession.setActionHandler(action, fn); } catch (_) {}
      };
      safeHandler("play", () => call("toggle"));
      safeHandler("pause", () => call("toggle"));
      safeHandler("previoustrack", () => call("previous"));
      safeHandler("nexttrack", () => call("next"));
      safeHandler("seekto", details => {
        if (details && typeof details.seekTime === "number") {
          const ms = Math.round(details.seekTime * 1000);
          seekWebAudioMs(ms);
          call("seek", { ms });
        }
      });
    }

    // Bind Sources Modal events
    $("btnManageSourcesLib")?.addEventListener("click", openSourcesModal);
    $("btnManageSourcesMenu")?.addEventListener("click", openSourcesModal);
    $("btnSourcesClose")?.addEventListener("click", () => $("sourcesModal")?.classList.remove("active"));
    $("sourcesModal")?.addEventListener("click", e => {
      if (e.target === $("sourcesModal")) $("sourcesModal").classList.remove("active");
    });
    $("btnAddSourceOpen")?.addEventListener("click", () => showSourceEditForm(null));
    $("btnSrcCancelEdit")?.addEventListener("click", showSourcesListView);
    $("srcKindSelect")?.addEventListener("change", syncSourceKindFields);
    $("srcDavUrl")?.addEventListener("input", syncSourceKindFields);
    $("srcDavSubpath")?.addEventListener("input", syncSourceKindFields);

    $("btnScanAllSources")?.addEventListener("click", async () => {
      try {
        const res = await call("sources", { action: "scan" });
        updateScanBannerUI(res.scan);
        toast("已开始扫描全部音源");
        startScanWatcher();
      } catch (err) {
        toast(`启动扫描失败：${err.message}`, "i-trash");
      }
    });

    $("btnSrcTest")?.addEventListener("click", async () => {
      const msg = $("srcTestMsg");
      msg.hidden = false;
      msg.style.color = "var(--muted)";
      msg.textContent = "正在连接测试…";
      try {
        const payload = collectSourceFormPayload();
        const res = await call("sources", {
          action: "test",
          id: payload.id,
          kind: payload.kind,
          config: payload.config,
        });
        msg.style.color = "var(--accent)";
        msg.textContent = `✓ 连接成功！根目录下发现 ${res.directories || 0} 个子目录、${res.audioFiles || 0} 个音频文件。`;
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 连接失败：${err.message}`;
      }
    });

    $("srcEditView")?.addEventListener("submit", async e => {
      e.preventDefault();
      const btn = $("btnSrcSave");
      btn.disabled = true;
      try {
        const payload = collectSourceFormPayload();
        const res = await call("sources", { action: "save", ...payload, scanNow: true });
        invalidateRemoteCacheGroup("files");
        showSourcesListView();
        renderSourcesList(res.sources || [], res.scan);
        refreshWebDownloadSettings();
        toast("音源已保存并开始后台扫描", "i-check");
        startScanWatcher();
      } catch (err) {
        const msg = $("srcTestMsg");
        msg.hidden = false;
        msg.style.color = "var(--danger)";
        msg.textContent = `保存失败：${err.message}`;
      } finally {
        btn.disabled = false;
      }
    });

    // Bind Multi-Target Download Bar & Streaming Hub Modal events
    const openStreamingDefault = () => openStreamingModal();
    const openQobuzPoolJump = () => openStreamingModal("stmQobuzSec");
    $("btnDlManageSources")?.addEventListener("click", openSourcesModal);
    $("btnDlQobuzPool")?.addEventListener("click", openQobuzPoolJump);
    $("btnDlOpenStreaming")?.addEventListener("click", openStreamingDefault);
    $("btnDlBindCentral")?.addEventListener("click", () => {
      openStreamingModal("stmCentralSec");
      setTimeout(() => $("stmCentralPass")?.focus(), 100);
    });
    $("btnOpenStreamingModal")?.addEventListener("click", openStreamingDefault);
    $("btnOpenCentralRelayNav")?.addEventListener("click", () => {
      openStreamingModal("stmCentralSec");
      setTimeout(() => $("stmCentralPass")?.focus(), 100);
    });
    $("btnMobileStreamingHub")?.addEventListener("click", openStreamingDefault);
    $("btnStreamingHubLib")?.addEventListener("click", () => {
      openStreamingModal(libraryTab === "qobuz" ? "stmQobuzSec" : "");
    });
    $("btnStreamingHubSearch")?.addEventListener("click", openStreamingDefault);
    document.querySelectorAll("[data-stm-jump]").forEach(b => {
      b.addEventListener("click", () => {
        const jid = b.dataset.stmJump || "";
        if ($(jid)) {
          $(jid).scrollIntoView({ behavior: "smooth", block: "start" });
          if (jid === "stmQobuzSec") $("stmQobuzToken")?.focus();
        }
      });
    });
    $("btnStreamingClose")?.addEventListener("click", closeStreamingModal);
    $("streamingModal")?.addEventListener("click", e => {
      if (e.target === $("streamingModal")) closeStreamingModal();
    });

    const saveDlRouting = async () => {
      try {
        const res = await call("downloads", {
          action: "settings",
          save: {
            targetSourceId: $("dlTargetSourceSelect")?.value || "",
            autoRouteClassical: Boolean($("dlAutoRouteClassicalChk")?.checked),
            qobuzSafeMode: $("dlQobuzSafeSelect")?.value || "balanced",
          },
        });
        if (res?.settings) syncWebDownloadSettingsUI(res.settings);
        toast("下载存储与防封策略已更新", "i-check");
      } catch (err) {
        toast(`保存下载设置失败：${err.message}`, "i-trash");
      }
    };
    $("dlTargetSourceSelect")?.addEventListener("change", saveDlRouting);
    $("dlAutoRouteClassicalChk")?.addEventListener("change", saveDlRouting);
    $("dlQobuzSafeSelect")?.addEventListener("change", saveDlRouting);

    // 1. Proxy Test & Save
    $("btnStmProxyTest")?.addEventListener("click", async () => {
      const msg = $("stmProxyMsg");
      msg.hidden = false;
      msg.style.color = "var(--muted)";
      msg.textContent = "正在测试 TIDAL 与 Qobuz 海外连通性…";
      try {
        const urlVal = $("stmProxyUrl").value.trim();
        const enabledVal = $("stmProxyEnabled").checked || Boolean(urlVal);
        const res = await call("streaming-auth", { action: "test-proxy", url: urlVal, enabled: enabledVal });
        const parts = Object.entries(res.results || {}).map(([k, v]) =>
          v.ok ? `${k}: ✓ ${v.ms}ms` : `${k}: ✕ ${v.error || "连接失败"}`
        );
        const allOk = Object.values(res.results || {}).every(v => v.ok);
        msg.style.color = allOk ? "#22c55e" : "var(--gold)";
        msg.textContent = `测试完成（${res.proxy}）— ${parts.join("  |  ")}`;
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 代理测试失败：${err.message}`;
      }
    });

    $("btnStmProxySave")?.addEventListener("click", async () => {
      const msg = $("stmProxyMsg");
      msg.hidden = false;
      try {
        const urlVal = $("stmProxyUrl").value.trim();
        if (urlVal && !$("stmProxyEnabled").checked) $("stmProxyEnabled").checked = true;
        const res = await call("streaming-auth", {
          action: "save-proxy",
          enabled: $("stmProxyEnabled").checked,
          url: urlVal,
        });
        renderStreamingStatusUI(res.status);
        msg.style.color = "#22c55e";
        msg.textContent = res.proxy?.enabled ? `✓ 海外代理已启用：${res.proxy.url}` : "✓ 已关闭海外代理（切换为直连）";
        toast("海外代理设置已保存", "i-check");
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 保存失败：${err.message}`;
      }
    });

    // 2. TIDAL Device OAuth & Token
    $("btnStmTidalDevice")?.addEventListener("click", async () => {
      stopStreamingAuthPolls();
      const btn = $("btnStmTidalDevice");
      btn.disabled = true;
      try {
        const res = await call("streaming-auth", { action: "tidal-device-start" });
        $("stmTidalDeviceBox").hidden = false;
        $("stmTidalVerifyLink").href = res.verificationUri;
        $("stmTidalVerifyLink").textContent = res.verificationUri;
        $("stmTidalUserCode").textContent = res.userCode || "";
        $("stmTidalQrImg").src = `/api/qr?data=${encodeURIComponent(res.verificationUri)}&t=${Date.now()}`;
        $("stmTidalPollStatus").textContent = "请在手机或新标签页确认授权，系统正在自动检测…";
        tidalDevicePollTimer = setInterval(async () => {
          try {
            const p = await call("streaming-auth", { action: "tidal-device-poll" });
            if (!p.pending && p.status) {
              stopStreamingAuthPolls();
              renderStreamingStatusUI(p.status);
              searchSourcesAutoSynced = false;
              updateStreamingNavIndicator(p.status);
              toast("TIDAL 账号授权成功！已解锁 Max Hi-Res 无损曲库", "i-check");
              if (activeView === "library" && libraryTab.startsWith("tidal")) loadLibrary();
            }
          } catch (err) {
            stopStreamingAuthPolls();
            $("stmTidalPollStatus").textContent = `授权终止：${err.message}`;
          }
        }, 3500);
      } catch (err) {
        toast(`获取 TIDAL 设备码失败：${err.message}`, "i-trash");
      } finally {
        btn.disabled = false;
      }
    });

    $("btnStmTidalSaveToken")?.addEventListener("click", async () => {
      try {
        const res = await call("streaming-auth", {
          action: "tidal-token",
          accessToken: $("stmTidalAccessToken").value.trim(),
          refreshToken: $("stmTidalRefreshToken").value.trim(),
        });
        $("stmTidalAccessToken").value = "";
        $("stmTidalRefreshToken").value = "";
        renderStreamingStatusUI(res.status);
        searchSourcesAutoSynced = false;
        updateStreamingNavIndicator(res.status);
        toast("TIDAL Token 登录成功", "i-check");
        if (activeView === "library" && libraryTab.startsWith("tidal")) loadLibrary();
      } catch (err) {
        toast(`TIDAL 登录失败：${err.message}`, "i-trash");
      }
    });

    $("btnStmTidalLogout")?.addEventListener("click", async () => {
      const res = await call("streaming-auth", { action: "tidal-logout" });
      renderStreamingStatusUI(res.status);
      toast("已退出 TIDAL 账号");
    });

    // 3. Qobuz Web OAuth / localuser / Token
    const doQobuzLogin = async payload => {
      const btn = $("btnStmQobuzSaveToken");
      if (btn) btn.disabled = true;
      try {
        toast("正在验证 Qobuz 凭证并提取 Hi-Res 签名密钥…");
        const res = await call("streaming-auth", { action: "qobuz-login", ...payload });
        if ($("stmQobuzToken")) $("stmQobuzToken").value = "";
        renderStreamingStatusUI(res.status);
        searchSourcesAutoSynced = false;
        updateStreamingNavIndicator(res.status);
        const resumedCnt = Number(res.resumedDownloads || 0);
        const addedCnt = Number(res.addedCount || 1);
        toast(
          resumedCnt > 0
            ? `已成功导入 ${addedCnt} 个 Qobuz 账号至轮询池！自动恢复 ${resumedCnt} 首中断任务`
            : `已成功导入 ${addedCnt} 个 Qobuz 账号至防封轮询池！`,
          "i-check"
        );
        if (activeView === "library" && libraryTab === "qobuz") loadLibrary();
      } catch (err) {
        toast(`Qobuz 登录失败：${err.message}`, "i-trash");
      } finally {
        if (btn) btn.disabled = false;
      }
    };
    $("btnStmQobuzCopyCmd")?.addEventListener("click", async () => {
      const snippet = "if(location.hostname!=='play.qobuz.com'){location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}else{var _q=localStorage.getItem('localuser');if(_q){copy(_q);console.log('✅ 已复制 Qobuz localuser 凭证！')}else{location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}}";
      try {
        await navigator.clipboard.writeText(snippet);
        toast("已复制智能提取命令！若停在 club.qobuz.com 运行它会自动跳回 play.qobuz.com", "i-check");
      } catch (_) {
        if ($("stmQobuzToken")) {
          $("stmQobuzToken").value = snippet;
          $("stmQobuzToken").select();
        }
        toast("请复制输入框中的命令，到 play.qobuz.com 的 F12 Console 运行");
      }
    });
    $("btnStmQobuzSaveToken")?.addEventListener("click", () => {
      doQobuzLogin({ token: $("stmQobuzToken")?.value.trim() || "" });
    });
    $("stmQobuzToken")?.addEventListener("keydown", e => {
      if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) {
        e.preventDefault();
        doQobuzLogin({ token: $("stmQobuzToken")?.value.trim() || "" });
      }
    });
    $("btnStmQobuzPurgeDead")?.addEventListener("click", async () => {
      const res = await call("streaming-auth", { action: "qobuz-remove", accountId: "__dead__" });
      renderStreamingStatusUI(res.status);
      toast("已清理所有失效/受限账号");
    });
    $("btnStmQobuzLogout")?.addEventListener("click", async () => {
      const res = await call("streaming-auth", { action: "qobuz-logout" });
      renderStreamingStatusUI(res.status);
      toast("已清空 Qobuz 号池");
    });

    // 4. NetEase QR & Cookie
    $("btnStmNeteaseQr")?.addEventListener("click", async () => {
      stopStreamingAuthPolls();
      const btn = $("btnStmNeteaseQr");
      btn.disabled = true;
      try {
        const res = await call("streaming-auth", { action: "netease-qr-start" });
        $("stmNeteaseQrBox").hidden = false;
        $("stmNeteaseQrImg").src = res.qrImg || `/api/qr?data=${encodeURIComponent(res.qrUrl)}&t=${Date.now()}`;
        $("stmNeteasePollStatus").textContent = "请用网易云音乐 App 扫码确认（自动检测中）…";
        neteaseQrPollTimer = setInterval(async () => {
          try {
            const p = await call("streaming-auth", { action: "netease-qr-poll" });
            if (!p.pending && p.status) {
              stopStreamingAuthPolls();
              renderStreamingStatusUI(p.status);
              toast("网易云音乐扫码登录成功！", "i-check");
              if (activeView === "library" && libraryTab === "netease") loadLibrary();
            } else if (p.code === 802) {
              $("stmNeteasePollStatus").textContent = "已扫码！请在手机上点击「确认登录」…";
            }
          } catch (err) {
            stopStreamingAuthPolls();
            $("stmNeteasePollStatus").textContent = `${err.message}`;
          }
        }, 2500);
      } catch (err) {
        toast(`获取网易云二维码失败：${err.message}`, "i-trash");
      } finally {
        btn.disabled = false;
      }
    });

    $("btnStmNeteaseSaveCookie")?.addEventListener("click", async () => {
      try {
        const res = await call("streaming-auth", {
          action: "netease-cookie",
          cookie: $("stmNeteaseCookie").value.trim(),
        });
        $("stmNeteaseCookie").value = "";
        renderStreamingStatusUI(res.status);
        toast("网易云 Cookie 保存成功！", "i-check");
        if (activeView === "library" && libraryTab === "netease") loadLibrary();
      } catch (err) {
        toast(`网易云 Cookie 无效：${err.message}`, "i-trash");
      }
    });

    $("btnStmNeteaseLogout")?.addEventListener("click", async () => {
      const res = await call("streaming-auth", { action: "netease-logout" });
      renderStreamingStatusUI(res.status);
      toast("已退出网易云账号");
    });

    // 5. Central Cloud Relay (stream.5ifly.art)
    const doCentralConnect = async () => {
      const btn = $("btnStmCentralConnect");
      if (btn) btn.disabled = true;
      try {
        const res = await call("central-relay", {
          action: "login",
          origin: $("stmCentralOrigin")?.value.trim() || "https://stream.5ifly.art",
          deviceName: $("stmCentralDeviceName")?.value.trim() || "家庭无损音乐服务器",
          username: $("stmCentralUser")?.value.trim() || "",
          password: $("stmCentralPass")?.value || "",
        });
        if ($("stmCentralPass")) $("stmCentralPass").value = "";
        renderCentralRelayUI(res);
        toast("已接入 stream.5ifly.art 云中枢！正在自动同步曲库镜像…", "i-check");
        setTimeout(refreshCentralRelayUI, 1800);
      } catch (err) {
        toast(`接入云中枢失败：${err.message}`, "i-trash");
      } finally {
        if (btn) btn.disabled = false;
      }
    };
    $("btnStmCentralConnect")?.addEventListener("click", doCentralConnect);
    $("stmCentralPass")?.addEventListener("keydown", e => {
      if (e.key === "Enter") {
        e.preventDefault();
        doCentralConnect();
      }
    });
    $("btnStmCentralDisconnect")?.addEventListener("click", async () => {
      try {
        const res = await call("central-relay", { action: "disconnect" });
        renderCentralRelayUI(res);
        toast("已从 stream.5ifly.art 云中枢断开");
      } catch (err) {
        toast(`断开失败：${err.message}`, "i-trash");
      }
    });

    // 6. MCP Copy Helpers
    $("btnStmCopyMcpUrl")?.addEventListener("click", async () => {
      const urlVal = $("stmMcpUrlInput")?.value || "";
      try {
        await navigator.clipboard.writeText(urlVal);
        toast("已复制 MCP Streamable HTTP 地址", "i-check");
      } catch (_) {
        $("stmMcpUrlInput")?.select();
        toast("请按 Ctrl/Cmd+C 复制选中地址");
      }
    });

    $("btnStmCopyMcpJson")?.addEventListener("click", async () => {
      const baseUrl = `${location.origin}/mcp`;
      const cfgJson = JSON.stringify({
        mcpServers: {
          "listening-room": {
            type: "streamable-http",
            url: baseUrl,
            headers: {
              Authorization: `Bearer ${cachedMcpToken}`,
            },
          },
        },
      }, null, 2);
      try {
        await navigator.clipboard.writeText(cfgJson);
        toast("已复制完整 mcpServers JSON 配置！", "i-check");
      } catch (_) {
        toast("复制失败，请先点击复制 URL");
      }
    });
  }

  // =========================================================================
  // 统一页面（/remote）的「播放到」切换：本浏览器，或账号下任意一台终端（M7 / 手机）。
  // 两种播放端共用一个登录；切换后重新载入页面，进入对应模式。
  // =========================================================================

  function saveOutputTarget(target) {
    try { localStorage.setItem(OUTPUT_KEY, target || "browser"); } catch {}
  }

  function currentOutputLabel() {
    if (!central) return "本浏览器";
    return cloudDeviceName || "终端";
  }

  function refreshOutputBadge() {
    const badge = $("outputBadge");
    if (badge) badge.textContent = "播放到 · " + currentOutputLabel();
  }

  function switchOutputTo(target, name) {
    const next = target || "browser";
    const now = central ? (device || savedOutput) : "browser";
    closeOutputSwitcher();
    if (next === now) return;
    saveOutputTarget(next);
    if (next !== "browser") {
      try { localStorage.setItem("tidal-central-device", next); } catch {}
    }
    toast(`正在切换到「${name || (next === "browser" ? "本浏览器" : "终端")}」…`, "i-devices");
    setTimeout(() => location.reload(), 250);
  }

  function closeOutputSwitcher() {
    $("outputSwitcher")?.remove();
  }

  async function openOutputSwitcher() {
    closeOutputSwitcher();
    const overlay = document.createElement("div");
    overlay.id = "outputSwitcher";
    overlay.className = "output-overlay";
    overlay.innerHTML = `<div class="output-sheet" role="dialog" aria-label="选择播放端">
      <div class="output-head"><strong>播放到</strong><button type="button" class="output-close" title="关闭">✕</button></div>
      <p class="output-lead">选择在哪里出声。曲库、搜索、古典音乐馆和 AI 在两种播放端下都一样可用。</p>
      <div class="output-list" id="outputList"></div>
      <div class="output-foot"><button type="button" id="outputLogout">退出登录</button></div>
    </div>`;
    overlay.addEventListener("click", e => { if (e.target === overlay) closeOutputSwitcher(); });
    overlay.querySelector(".output-close").addEventListener("click", closeOutputSwitcher);
    overlay.querySelector("#outputLogout").addEventListener("click", async () => {
      try { await fetchJson("/account/logout", { method: "POST" }, 8000); } catch {}
      key = "";
      saveLanPair("");
      try { localStorage.removeItem("tidal-central-device"); } catch {}
      saveOutputTarget("browser");
      location.reload();
    });
    document.body.append(overlay);

    const list = $("outputList");
    const nowTarget = central ? device : "browser";
    const addRow = (id, name, meta, online, current) => {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "output-row" + (current ? " current" : "") + (online ? "" : " offline");
      row.innerHTML = `<span class="dot"></span><span class="info"><span class="name"></span><span class="meta"></span></span><span class="pick"></span>`;
      row.querySelector(".name").textContent = name;
      row.querySelector(".meta").textContent = meta;
      row.querySelector(".pick").textContent = current ? "当前" : "切换";
      row.addEventListener("click", () => switchOutputTo(id, name));
      list.append(row);
    };
    addRow("browser", "本浏览器", "在这台电脑 / 手机的浏览器里无损播放", true, nowTarget === "browser");

    const loading = document.createElement("p");
    loading.className = "output-lead";
    loading.textContent = "正在读取终端…";
    list.append(loading);
    try {
      const res = await fetchJson("/api/devices", {}, 10000);
      loading.remove();
      const leadEl = overlay.querySelector(".output-lead");
      if (leadEl && res.username) {
        leadEl.textContent = `当前账号：${res.username}（仅显示本人名下的在线设备）。选择在哪里出声。`;
      }
      const devices = (res.devices || []).filter(d => d.platform !== "web")
        .sort((a, b) => (b.online - a.online) || String(a.name).localeCompare(String(b.name)));
      if (!devices.length) {
        loading.textContent = "当前账号下还没有已登录的终端。在 M7 或手机 App 登录同一账号后会出现在这里。";
        list.append(loading);
      }
      for (const d of devices) {
        const np = d.nowPlaying && d.nowPlaying.title
          ? `${d.nowPlaying.playing ? "正在播放" : "已暂停"}：${d.nowPlaying.title}`
          : "";
        const state = d.online ? "在线" : "离线";
        const meta = [d.platform === "android" ? "Android 播放器" : "桌面端", state, np].filter(Boolean).join(" · ");
        addRow(d.id, d.name, meta, d.online, d.id === nowTarget);
      }
    } catch (err) {
      loading.textContent = err.message || "读取终端失败";
    }
  }

  function mountOutputSwitcher() {
    if (!unifiedPage) return;
    const style = document.createElement("style");
    style.textContent = `
.output-badge { display: block; font-size: 11px; font-weight: 650; color: var(--accent); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.output-overlay { position: fixed; inset: 0; z-index: 9000; background: rgba(0,0,0,.45); display: flex; align-items: center; justify-content: center; padding: 16px; }
.output-sheet { width: min(460px, 100%); max-height: calc(100dvh - 32px); overflow-y: auto; background: var(--surface-raised, var(--surface)); color: var(--ink);
  border: 1px solid var(--border); border-radius: var(--radius-lg, 16px); padding: 18px; box-shadow: 0 24px 60px rgba(0,0,0,.35); }
.output-head { display: flex; align-items: center; justify-content: space-between; font-size: 17px; }
.output-close { border: 0; background: transparent; color: var(--muted); font-size: 16px; cursor: pointer; padding: 4px 8px; }
.output-lead { margin: 6px 0 12px; font-size: 12.5px; color: var(--muted); }
.output-list { display: flex; flex-direction: column; gap: 8px; }
.output-row { display: grid; grid-template-columns: 10px 1fr auto; align-items: center; gap: 12px; width: 100%; text-align: left;
  padding: 12px 14px; border-radius: var(--radius-md, 10px); border: 1px solid var(--border); background: var(--surface);
  color: var(--ink); font: inherit; cursor: pointer; }
.output-row:hover { border-color: var(--border-focus, var(--accent)); }
.output-row.current { border-color: var(--accent); background: var(--accent-tint, transparent); }
.output-row .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--success, #3c9); }
.output-row.offline .dot { background: var(--dim, #888); }
.output-row .info { display: flex; flex-direction: column; min-width: 0; }
.output-row .name { font-weight: 650; }
.output-row .meta { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.output-row .pick { font-size: 12px; font-weight: 650; color: var(--accent); }
.output-foot { display: flex; justify-content: flex-end; margin-top: 14px; }
.output-foot button { font: inherit; font-size: 12.5px; padding: 6px 14px; border-radius: 999px; border: 1px solid var(--border);
  background: transparent; color: var(--muted); cursor: pointer; }
`;
    document.head.append(style);
    const wrap = document.querySelector("#btnDevices .device-status-wrap");
    if (wrap && !$("outputBadge")) {
      const badge = document.createElement("span");
      badge.id = "outputBadge";
      badge.className = "output-badge";
      wrap.prepend(badge);
    }
    $("btnDevices").title = "切换播放端（本浏览器 / M7 / 手机）";
    refreshOutputBadge();
    setInterval(refreshOutputBadge, 2000);
  }

  // 遥控终端时，「本地音乐」和「古典音乐馆」可以看终端本机的文件，也可以直接看云端曲库。
  function syncLibraryScopeToggle() {
    const actions = $("libraryHeaderActions");
    if (!actions) return;
    let box = $("libraryScopeToggle");
    const show = unifiedPage && central && (libraryTab === "local" || libraryTab === "classical");
    if (!show) {
      if (box) box.hidden = true;
      return;
    }
    if (!box) {
      box = document.createElement("div");
      box.id = "libraryScopeToggle";
      box.className = "scope-toggle";
      box.setAttribute("role", "tablist");
      for (const [scope, label] of [["device", ""], ["cloud", "云端曲库"]]) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.dataset.scope = scope;
        btn.textContent = label;
        btn.addEventListener("click", () => {
          if (libraryScope === scope) return;
          setLibraryScope(scope);
          detailStack = [];
          currentDetail = null;
          currentCollection = null;
          currentGroup = null;
          if (typeof classicalWebState === "object") {
            classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "", era: "", form: "", label: "", hiRes: false, multiOnly: false, focusOpen: false };
          }
          loadLibrary();
        });
        box.append(btn);
      }
      const style = document.createElement("style");
      style.textContent = `
.scope-toggle { display: inline-flex; gap: 2px; padding: 3px; border-radius: 999px; border: 1px solid var(--border); background: var(--surface); }
.scope-toggle button { font: inherit; font-size: 12.5px; padding: 5px 12px; border-radius: 999px; border: 0; background: transparent; color: var(--muted); cursor: pointer; white-space: nowrap; }
.scope-toggle button[aria-selected="true"] { background: var(--accent); color: var(--on-accent, #fff); font-weight: 650; }
`;
      document.head.append(style);
      actions.prepend(box);
    }
    box.hidden = false;
    for (const btn of box.querySelectorAll("button")) {
      if (btn.dataset.scope === "device") btn.textContent = `${cloudDeviceName || "终端"} 本机`;
      btn.setAttribute("aria-selected", String(btn.dataset.scope === libraryScope));
    }
  }

  // --- Theme ---
  const THEME_STORAGE_KEY = "listening_room_theme";
  function applyTheme(theme) {
    const light = theme === "light";
    if (light) document.documentElement.setAttribute("data-theme", "light");
    else document.documentElement.removeAttribute("data-theme");
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", light ? "#f6f7f9" : "#090c10");
    const iconHref = light ? "#i-moon" : "#i-sun";
    const label = light ? "切换暗色主题" : "切换亮色主题";
    for (const id of ["btnThemeToggle", "btnMobileTheme"]) {
      const btn = $(id);
      if (btn) {
        btn.title = label;
        btn.setAttribute("aria-label", label);
        const use = btn.querySelector("use");
        if (use) use.setAttribute("href", iconHref);
      }
    }
  }
  function toggleTheme() {
    const next = document.documentElement.getAttribute("data-theme") === "light" ? "dark" : "light";
    try { localStorage.setItem(THEME_STORAGE_KEY, next); } catch (_) {}
    applyTheme(next);
  }
  function initTheme() {
    let saved = "dark";
    try {
      saved = localStorage.getItem(THEME_STORAGE_KEY) || "dark";
    } catch (_) {}
    applyTheme(saved);
    $("btnThemeToggle")?.addEventListener("click", toggleTheme);
    $("btnMobileTheme")?.addEventListener("click", toggleTheme);
  }

  function initShellInteractions() {
    // Mirror #status into mobile topbar automatically
    const statusEl = $("status");
    const mobStatus = $("mobileStatus");
    const mobDot = $("mobileStatusDot");
    const mobText = $("mobileStatusText");
    if (statusEl && mobStatus && mobText) {
      const syncStatus = () => {
        const ok = statusEl.classList.contains("ok");
        mobStatus.classList.toggle("ok", ok);
        mobDot?.classList.toggle("ok", ok);
        mobText.textContent = statusEl.textContent || "";
      };
      syncStatus();
      new MutationObserver(syncStatus).observe(statusEl, { childList: true, characterData: true, subtree: true, attributes: true });
    }

    // Mobile topbar quick triggers
    $("btnMobileDevices")?.addEventListener("click", () => $("btnDevices")?.click());
    $("btnMobileSettings")?.addEventListener("click", () => $("btnAiSettings")?.click());

    // Mood Radio Modal
    const openMoodModal = () => {
      renderAiMoodRadioChips("aiMoodRadioChipsLib");
      $("moodRadioModal")?.classList.add("active");
    };
    const closeMoodModal = () => $("moodRadioModal")?.classList.remove("active");
    $("btnOpenMoodModal")?.addEventListener("click", openMoodModal);
    $("btnMobileMood")?.addEventListener("click", openMoodModal);
    $("btnMoodModalClose")?.addEventListener("click", closeMoodModal);
    $("moodRadioModal")?.addEventListener("click", e => {
      if (e.target === $("moodRadioModal")) closeMoodModal();
    });

    // Library Tools Popover
    const toolsBtn = $("btnLibTools");
    const toolsMenu = $("libToolsMenu");
    if (toolsBtn && toolsMenu) {
      toolsBtn.addEventListener("click", e => {
        e.stopPropagation();
        const nextOpen = toolsMenu.hidden;
        toolsMenu.hidden = !nextOpen;
        toolsBtn.setAttribute("aria-expanded", String(nextOpen));
      });
      toolsMenu.addEventListener("click", () => {
        setTimeout(() => {
          toolsMenu.hidden = true;
          toolsBtn.setAttribute("aria-expanded", "false");
        }, 80);
      });
      document.addEventListener("click", e => {
        if (!toolsMenu.hidden && !e.target.closest("#libToolsWrap")) {
          toolsMenu.hidden = true;
          toolsBtn.setAttribute("aria-expanded", "false");
        }
      });
    }

    // Global keyboard shortcuts ('/' focuses search, Space toggles play when not typing)
    document.addEventListener("keydown", e => {
      const tag = document.activeElement?.tagName;
      const inInput = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || document.activeElement?.isContentEditable;
      if (e.key === "/" && !inInput && !e.metaKey && !e.ctrlKey && !e.altKey) {
        e.preventDefault();
        showView("search");
        setTimeout(() => $("globalSearchInput")?.focus(), 50);
      } else if (e.key === " " && !inInput && !e.metaKey && !e.ctrlKey && !e.altKey && document.activeElement?.tagName !== "BUTTON") {
        e.preventDefault();
        if (webPlayerMode && typeof toggleWebAudioImmediate === "function") toggleWebAudioImmediate();
        call("toggle");
      } else if (e.key === "Escape") {
        closeMoodModal();
        $("sourcesModal")?.classList.remove("active");
        if (toolsMenu && !toolsMenu.hidden) toolsMenu.hidden = true;
      }
    });
  }

  // --- Init ---
  window.addEventListener("DOMContentLoaded", () => {
    initTheme();
    initShellInteractions();
    if (typeof mountWebPlayer === "function") mountWebPlayer();
    if (typeof syncStageViewportLayout === "function") syncStageViewportLayout();
    startProgressTicker();
    mountAiChat();
    mountOutputSwitcher();
    if (central) {
      mountCloud();
      cloudStart();
    } else if (webPlayerMode) {
      mountWebAuth();
      webStart();
    } else if (sharedCode) {
      pair(sharedCode);
    } else if (!key) {
      requireLanPair("请先在手机配对");
    } else {
      pollState();
      loadDownloads();
      applyRouteFromHash(location.hash);
    }
  });

})();

