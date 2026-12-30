  // --- Session Queue History ("刚才播放过") ---
  let historyOutput = "";
  let sessionQueueHistory = [];
  let sessionHistoryCurrentTrack = null;

  function syncQueueHistoryOutput() {
    // Android local IDs can collide with this server's library and with the
    // local files of another device. Only replay history from this output.
    const output = central ? device : webPlayerMode ? webClientId : "lan";
    const next = "tidal_session_queue_history_v2:" + output;
    if (next === historyOutput) return;
    historyOutput = next;
    sessionHistoryCurrentTrack = null;
    sessionQueueHistory = [];
    try {
      const raw = sessionStorage.getItem(historyOutput);
      const parsed = raw ? JSON.parse(raw) : [];
      if (Array.isArray(parsed)) sessionQueueHistory = parsed.slice(0, 20);
    } catch {}
  }

  function recordSessionQueueHistory(track) {
    syncQueueHistoryOutput();
    if (!track || (!track.id && !track.title)) return;
    const keyOf = t => (t && t.id != null && t.id !== 0) ? String(t.id) : `${t?.title || ""}|${t?.artist || ""}`;
    const nextKey = keyOf(track);
    const prevKey = sessionHistoryCurrentTrack ? keyOf(sessionHistoryCurrentTrack) : "";
    if (nextKey === prevKey) return;
    if (sessionHistoryCurrentTrack && prevKey) {
      const slim = {
        id: sessionHistoryCurrentTrack.id,
        kind: sessionHistoryCurrentTrack.kind || (sessionHistoryCurrentTrack.isLocal ? "local" : "online"),
        isLocal: Boolean(sessionHistoryCurrentTrack.isLocal || Number(sessionHistoryCurrentTrack.id || 0) < 0),
        title: sessionHistoryCurrentTrack.title || "",
        artist: sessionHistoryCurrentTrack.artist || "",
        album: sessionHistoryCurrentTrack.album || "",
        cover: sessionHistoryCurrentTrack.cover || "",
        artworkId: sessionHistoryCurrentTrack.artworkId || sessionHistoryCurrentTrack.id || 0,
        duration: sessionHistoryCurrentTrack.duration || 0
      };
      sessionQueueHistory = [slim, ...sessionQueueHistory.filter(x => keyOf(x) !== prevKey)].slice(0, 20);
      try { sessionStorage.setItem(historyOutput, JSON.stringify(sessionQueueHistory)); } catch {}
      renderSessionQueueHistoryMount($("queueList"));
      renderSessionQueueHistoryMount($("fsQueueList"));
    }
    sessionHistoryCurrentTrack = track;
  }

  function renderSessionQueueHistoryMount(list) {
    if (!list || !list.parentElement) return;
    const mountId = list.id === "fsQueueList" ? "fsQueueHistoryMount" : "mainQueueHistoryMount";
    let box = $(mountId);
    if (!sessionQueueHistory.length) {
      if (box) box.remove();
      return;
    }
    const histSig = sessionQueueHistory.map(t => `${t.id ?? ""}:${t.title || ""}`).join("|");
    if (box && box._histSig === histSig) return;
    const wasOpen = box ? box.open : false;
    if (!box) {
      box = document.createElement("details");
      box.id = mountId;
      box.className = "queue-history-details";
      list.parentElement.insertBefore(box, list);
    }
    box._histSig = histSig;
    box.open = wasOpen;
    box.replaceChildren();
    const sum = document.createElement("summary");
    sum.className = "queue-history-summary";
    sum.innerHTML = `<span>刚才播放过（${sessionQueueHistory.length}）</span><span style="font-size:11px;font-weight:500;">点击重播 ▾</span>`;
    box.appendChild(sum);

    const ul = document.createElement("ul");
    ul.className = "queue-history-list";
    sessionQueueHistory.forEach(t => {
      const li = document.createElement("li");
      li.className = "queue-history-item";
      li.innerHTML = `
        <div class="queue-history-thumb"><img alt="" loading="lazy"></div>
        <div class="queue-history-meta">
          <div class="queue-history-title">${escapeHtml(t.title || "未知曲目")}</div>
          <div class="queue-history-sub">${escapeHtml([t.artist, t.album].filter(Boolean).join(" · "))}</div>
        </div>
      `;
      applyArtwork(li.querySelector(".queue-history-thumb"), li.querySelector("img"), getArtworkUrl(t, 120), t.title);
      li.onclick = () => {
        playTracks([t], false, 0);
        toast(`重播：${t.title}`, "i-play");
      };
      ul.appendChild(li);
    });
    box.appendChild(ul);
  }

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
      const rev = page.revision ?? page.queueRevision ?? 0;
      if (lastState && (lastState.revision ?? lastState.queueRevision ?? 0) !== rev) return;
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
    renderSessionQueueHistoryMount(list);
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
          <button type="button" class="icon-btn hover-only queue-reorder-btn btn-move-up" title="上移一位" aria-label="上移一位"${realIndex <= 0 ? " disabled" : ""}>↑</button>
          <button type="button" class="icon-btn hover-only queue-reorder-btn btn-move-down" title="下移一位" aria-label="下移一位"${realIndex >= queueTotal - 1 ? " disabled" : ""}>↓</button>
          <button type="button" class="icon-btn hover-only btn-remove" title="从队列移除"><svg class="icon"><use href="#i-trash"/></svg></button>
        </div>
      `;
      li.draggable = queueTotal > 1;
      li.dataset.queueRealIndex = String(realIndex);
      if (queueTotal > 1) {
        li.addEventListener("dragstart", e => {
          list._dragFromRealIdx = realIndex;
          list._dragRevision = rev;
          li.classList.add("pl-dragging");
          if (e.dataTransfer) {
            e.dataTransfer.effectAllowed = "move";
            e.dataTransfer.setData("text/plain", String(realIndex));
          }
        });
        li.addEventListener("dragend", () => {
          list._dragFromRealIdx = -1;
          li.classList.remove("pl-dragging");
          list.querySelectorAll("li.track-row.pl-drag-over").forEach(el => el.classList.remove("pl-drag-over"));
        });
        li.addEventListener("dragover", e => {
          e.preventDefault();
          if (e.dataTransfer) e.dataTransfer.dropEffect = "move";
          li.classList.add("pl-drag-over");
        });
        li.addEventListener("dragleave", () => li.classList.remove("pl-drag-over"));
        li.addEventListener("drop", async e => {
          e.preventDefault();
          li.classList.remove("pl-drag-over");
          const fromIdx = list._dragFromRealIdx;
          list._dragFromRealIdx = -1;
          if (list._dragRevision !== rev) return;
          if (Number.isInteger(fromIdx) && fromIdx >= 0 && fromIdx !== realIndex) {
            await moveQueueItem(fromIdx, realIndex, rev);
          }
        });
      }
      applyArtwork(li.querySelector(".track-thumb"), li.querySelector(".track-thumb img"), cover, item.title);
      li.addEventListener("click", async e => {
        if (e.target.closest(".btn-move-up")) {
          e.stopPropagation();
          if (realIndex > 0) await moveQueueItem(realIndex, realIndex - 1, rev);
          return;
        }
        if (e.target.closest(".btn-move-down")) {
          e.stopPropagation();
          if (realIndex < queueTotal - 1) await moveQueueItem(realIndex, realIndex + 1, rev);
          return;
        }
        if (e.target.closest(".btn-remove")) {
          e.stopPropagation();
          try {
            await call("remove", rev !== "" ? { index: realIndex, revision: rev } : { index: realIndex });
            toast(`已移出队列：${item.title}`);
          } catch (err) {
            toast(`移除失败：${err.message}`, "i-trash");
          }
          return;
        }
        try {
          await call("play", rev !== "" ? { index: realIndex, revision: rev } : { index: realIndex });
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

  async function moveQueueItem(fromIndex, toIndex, rev = lastState?.revision ?? lastState?.queueRevision) {
    if (!Number.isInteger(fromIndex) || !Number.isInteger(toIndex) || fromIndex === toIndex || fromIndex < 0 || toIndex < 0) return;
    try {
      const payload = { from: fromIndex, to: toIndex };
      if (rev != null && rev !== "") payload.revision = rev;
      await call("move", payload);
      toast(`已调整队列顺序（#${fromIndex + 1} → #${toIndex + 1}）`, "i-queue");
    } catch (err) {
      toast(`调整队列顺序失败：${err.message}`, "i-trash");
    }
  }

  async function saveCurrentQueueAsPlaylist() {
    const total = lastState?.queueTotal ?? (lastState?.queue?.length || 0);
    if (!total) {
      toast("当前播放队列为空");
      return;
    }
    let tracks = Array.isArray(lastState?.queue) ? [...lastState.queue] : [];
    if (total > tracks.length) {
      try {
        const fetched = [];
        let offset = 0;
        const cap = Math.min(total, 500);
        while (offset < cap) {
          const page = await call("queue", { offset, limit: QUEUE_PAGE_SIZE, aroundCurrent: false });
          const items = Array.isArray(page?.items) ? page.items : [];
          if (!items.length) break;
          fetched.push(...items);
          offset += items.length;
          if (!page.hasMore) break;
        }
        if (fetched.length) tracks = fetched;
      } catch (_) {}
    }
    if (!tracks.length) {
      toast("队列中暂无可保存的曲目");
      return;
    }
    if (typeof chooseCloudPlaylist === "function" && typeof cloudPlaylistScope === "function" && cloudPlaylistScope()) {
      await chooseCloudPlaylist(tracks);
    } else if (typeof openCustomModal === "function" && typeof writeCloudPlaylist === "function" && typeof cloudPlaylistItems === "function") {
      try {
        const items = cloudPlaylistItems(tracks);
        openCustomModal("将队列存为歌单", `将当前队列中的 ${items.length} 首曲目保存为新歌单：`, "队列精选", async name => {
          if (!name || !name.trim()) return;
          try {
            await writeCloudPlaylist("playlist-add", name.trim(), items);
            toast(`已保存队列到歌单「${name.trim()}」`, "i-check");
          } catch (err) {
            toast(`保存歌单失败：${err.message}`, "i-trash");
          }
        });
      } catch (err) {
        toast(err.message || "无法保存队列到歌单", "i-trash");
      }
    } else {
      toast("当前模式暂不支持将队列存为歌单");
    }
  }

  $("btnClearQueue").addEventListener("click", () => {
    clearUpcomingQueue();
  });
  $("btnSaveQueuePlaylist")?.addEventListener("click", saveCurrentQueueAsPlaylist);
  $("btnFsSaveQueuePlaylist")?.addEventListener("click", saveCurrentQueueAsPlaylist);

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
        else if (Array.isArray(res?.tracks) && res.tracks.length) await playTracks(res.tracks, false, 0, "", "auto");
        toast(`📻 古典电台续播：${[res.composer?.split(" · ")[0], res.workTitle].filter(Boolean).join(" · ")}`, "i-sparkles");
      } catch (err) {
        toast(`古典电台续播失败：${err.message}`, "i-trash");
      }
    });
  }

  // Desktop Exclusive USB/WASAPI/ALSA status inspector
  function getDesktopExclusiveUsbStatus() {
    const usb = typeof window !== "undefined" ? window.listeningRoomUSB : null;
    if (!usb) return null;
    let status = {};
    try {
      if (typeof usb.getStatus === "function") status = usb.getStatus() || {};
    } catch (_) {}
    let isExcl = false;
    try {
      if (typeof usb.isExclusive === "function") {
        isExcl = Boolean(usb.isExclusive());
      } else if (status.exclusive !== undefined) {
        isExcl = Boolean(status.exclusive);
      } else if (status.active !== undefined) {
        isExcl = Boolean(status.active);
      } else {
        isExcl = true;
      }
    } catch (_) {
      isExcl = true;
    }
    if (!isExcl) return null;
    const btnText = typeof document !== "undefined" ? (document.getElementById("lrUsbOutput")?.textContent?.trim() || "") : "";
    return {
      exclusive: true,
      deviceName: status.deviceName || status.device || (btnText ? btnText.split("·")[0].replace(/^Hi-Fi\s*/, "").trim() : "USB DAC"),
      sampleRate: Number(status.sampleRate || status.rate || 0),
      sourceRate: Number(status.sourceRate || status.source || 0),
      bitDepth: Number(status.bitDepth || status.hardwareBits || status.bits || 0),
      dop: Number(status.dop || 0),
      hardwareVolume: Boolean(status.hardwareVolume ?? usb.hardwareVolume),
      fixedVolume: Boolean(status.fixedVolume),
      volumeDb: typeof status.db === "number" ? status.db : (typeof status.volumeDb === "number" ? status.volumeDb : null),
      muted: Boolean(status.muted),
      backend: status.backend || status.driver || "",
      detail: status.detail || btnText || ""
    };
  }

  // Pure Signal Path model builder (also unit-tested directly)
  function buildSignalPathModel({
    track,
    state = {},
    isWebPlayer = false,
    streamQuality = "3",
    gapless = false,
    peq = null,
    peqPresetName = "",
    peqAbBypassed = false,
    rgMode = "off",
    rgInfo = { active: false, db: null, mult: 1 },
    audioCtxRate = 0,
    rgViaWebAudio = false,
    desktopUsb = null
  }) {
    const fmt = (track.audioFormat || "").toUpperCase() || (track.lossless ? "FLAC" : "STREAM");
    const isDsd = fmt === "DSF" || fmt === "DFF" || fmt.includes("DSD");
    const bit = Number(track.bitDepth || 0);
    const sr = Number(track.sampleRate || 0);
    const br = Number(track.bitrate || 0);
    const isLosslessSource = Boolean(track.lossless || isDsd || ["FLAC", "ALAC", "WAV", "APE", "WV"].includes(fmt));
    const qVal = String(streamQuality ?? "3");
    const gaplessTxt = gapless ? "双缓冲无缝衔接（Gapless 已开）" : "常规缓冲切换";
    const srLabel = sr >= 1000 ? `${(sr / 1000).toFixed(sr % 1000 === 0 ? 0 : 1)} kHz` : (sr > 0 ? `${sr} Hz` : "");
    const q0TargetSr = sr > 0 && sr % 44100 === 0 ? "44.1 kHz" : "48 kHz";

    const specParts = [
      fmt,
      bit > 0 ? `${bit}-bit` : "",
      srLabel,
      br > 0 ? `${br} kbps` : ""
    ].filter(Boolean);
    const lc = track.losslessCheck;
    const lcText = lc && lc.label
      ? `频谱验真：${lc.label}${typeof lc.dr === "number" ? ` · DR${lc.dr}` : ""}`
      : "";
    const sourceDetail = [
      specParts.join(" · ") || track.audioSummary || track.audioBadge || "标准音频流",
      lcText,
      track.label ? `厂牌：${track.label}` : "",
      track.source ? `音源：${track.source}` : ""
    ].filter(Boolean).join(" | ");

    const peqEnabledRaw = Boolean(peq?.enabled && !peqAbBypassed);
    const rgEnabledRaw = Boolean(rgMode !== "off" && rgInfo?.active);

    const nodes = [
      {
        cls: isLosslessSource ? "lossless" : "highquality",
        title: "源介质（Source）",
        detail: sourceDetail
      }
    ];

    // Case 1: Desktop Exclusive USB / WASAPI / ALSA Hardware Output
    if (isWebPlayer && desktopUsb && desktopUsb.exclusive) {
      const grade = isLosslessSource ? "lossless" : "highquality";
      const gradeTitle = isLosslessSource ? "Bit-Perfect 独占直通" : "独占硬件直出";
      const gradeSub = desktopUsb.dop
        ? `Desktop Exclusive · DSD${desktopUsb.dop} DoP · WebAudio PEQ/ReplayGain 已旁路`
        : "Desktop Exclusive · Bit-Perfect 硬件直通 · WebAudio PEQ/ReplayGain 已旁路";

      nodes.push({
        cls: isLosslessSource ? "lossless" : "highquality",
        title: "服务端传输（Listening Room Engine）",
        detail: isLosslessSource
          ? "HTTP 原盘无损直连（Desktop 独占跳过浏览器转码）"
          : "原流传输（Desktop 独占直通）"
      });

      const bypassedNames = [];
      if (peqEnabledRaw) bypassedNames.push("WebAudio PEQ");
      if (rgEnabledRaw) bypassedNames.push("ReplayGain");
      nodes.push({
        cls: isLosslessSource ? "lossless" : "highquality",
        title: "音频 DSP 引擎（WebAudio 已旁路）",
        detail: bypassedNames.length
          ? `Bit-Perfect 旁路 · 独占模式自动绕过 ${bypassedNames.join(" 与 ")}，保持源码逐比特直出`
          : "Bit-Perfect 旁路 · 已绕过浏览器 WebAudio PEQ 与 ReplayGain"
      });

      const hwRate = desktopUsb.sampleRate > 0
        ? `${(desktopUsb.sampleRate / 1000).toFixed(desktopUsb.sampleRate % 1000 === 0 ? 0 : 1)} kHz`
        : "";
      const volText = desktopUsb.muted
        ? "静音"
        : desktopUsb.hardwareVolume
          ? `DAC 硬件音量${desktopUsb.volumeDb != null ? ` (${desktopUsb.volumeDb.toFixed(1)} dB)` : ""}`
          : (desktopUsb.fixedVolume ? "固定电平（Fixed Volume）" : "独占输出音量");
      const hwParts = [
        desktopUsb.dop ? `DSD${desktopUsb.dop} DoP 原生封包` : "",
        hwRate ? `硬件采样率 ${hwRate}` : "",
        desktopUsb.bitDepth > 0 && !desktopUsb.dop ? `${desktopUsb.bitDepth}-bit 硬件输出` : "",
        volText,
        !hwRate && desktopUsb.detail ? desktopUsb.detail : "",
        state.playing ? "正在播放" : "已暂停"
      ].filter(Boolean);
      const backendTag = desktopUsb.backend ? ` · ${desktopUsb.backend}` : "";
      nodes.push({
        cls: grade,
        title: `Desktop 独占硬件输出（${desktopUsb.deviceName || "USB DAC"}${backendTag}）`,
        detail: hwParts.join(" · ")
      });
      return { grade, gradeTitle, gradeSub, nodes };
    }

    // Case 2: Standard Web Player (honest quality tier + 32-bit Float WebAudio DSP)
    const dspActive = isWebPlayer && (peqEnabledRaw || rgEnabledRaw);
    let grade = "lossless";
    let gradeTitle = "无损直通";
    let gradeSub = "Lossless Signal Path · 原盘直通，未经有损重采样";

    if (isWebPlayer) {
      let transportCls = isLosslessSource ? "lossless" : "highquality";
      let transportDetail = "";
      if (qVal === "3") {
        transportCls = isLosslessSource ? "lossless" : "highquality";
        transportDetail = `${isDsd ? "原盘流（DSD 实时无损转 PCM/FLAC）" : (isLosslessSource ? "HTTP Range / 302 原盘无损直通流" : "自适应流媒体传输")} · ${gaplessTxt}`;
      } else if (qVal === "0") {
        transportCls = isLosslessSource ? "enhanced" : "highquality";
        transportDetail = `服务端 SoX 28-bit 高精度重采样 → ${q0TargetSr} FLAC（-0.6 dB 防削波） · ${gaplessTxt}`;
      } else if (qVal === "1") {
        transportCls = "highquality";
        transportDetail = `服务端有损转码 → 320 kbps AAC (ADTS) · ${gaplessTxt}`;
      } else {
        transportCls = "highquality";
        transportDetail = `服务端有损转码 → 128 kbps AAC (ADTS) · ${gaplessTxt}`;
      }

      nodes.push({
        cls: transportCls,
        title: "服务端传输（Listening Room Engine）",
        detail: transportDetail
      });

      if (!isLosslessSource || qVal === "1" || qVal === "2") {
        grade = "highquality";
        if (qVal === "1") {
          gradeTitle = "高质有损流（320k AAC）";
          gradeSub = dspActive
            ? "High Quality Transcode (320k AAC) · 32-bit Float WebAudio DSP"
            : "High Quality Transcode · 320k AAC（非无损直通）";
        } else if (qVal === "2") {
          gradeTitle = "省流有损流（128k AAC）";
          gradeSub = dspActive
            ? "Bandwidth Saver (128k AAC) · 32-bit Float WebAudio DSP"
            : "Bandwidth Saver · 128k AAC（非无损直通）";
        } else {
          gradeTitle = "高质流媒体";
          gradeSub = dspActive ? "High Quality Stream · 32-bit Float WebAudio DSP" : "High Quality Stream";
        }
      } else if (qVal === "0" || dspActive) {
        grade = "enhanced";
        if (dspActive) {
          gradeTitle = qVal === "0" ? `无损增强（SoX ${q0TargetSr} + DSP）` : "无损增强（DSP）";
          gradeSub = "Enhanced Signal Path · 32-bit Float WebAudio DSP";
        } else {
          gradeTitle = `无损重采样（${q0TargetSr} SoX FLAC）`;
          gradeSub = `Enhanced Signal Path · SoX 28-bit 重采样至 ${q0TargetSr} FLAC（非原盘直通）`;
        }
      }

      if (peqEnabledRaw) {
        const bands = Array.isArray(peq?.bands) ? peq.bands : [];
        const activeBands = bands.filter(b => Math.abs(Number(b.gainDb || 0)) >= 0.05).length;
        nodes.push({
          cls: "enhanced",
          title: `${bands.length || 10} 段参数均衡器（PEQ · 32-bit Float）`,
          detail: `预设：${peqPresetName || "已开启"} · ${activeBands} 个生效频段 · 前级 ${Number(peq?.preampDb || 0).toFixed(1)} dB`
        });
      }
      if (rgEnabledRaw) {
        const modeName = rgMode === "album" ? "专辑模式" : "单曲模式";
        const rgStage = rgViaWebAudio ? "32-bit Float WebAudio GainNode · True-Peak 防削波" : "HTML5 线性衰减 · 防削波";
        nodes.push({
          cls: "enhanced",
          title: "响度均衡（ReplayGain）",
          detail: `${modeName} · 实时增益 ${rgInfo.db > 0 ? "+" : ""}${rgInfo.db} dB（${rgStage}）`
        });
      }
      if (!dspActive) {
        nodes.push({
          cls: transportCls,
          title: "音频 DSP 引擎",
          detail: peqAbBypassed
            ? "A/B 对比直通（Bypass）· PEQ 临时旁路"
            : "Bypass · 32-bit Float WebAudio PEQ 与响度均衡已旁路直通"
        });
      }

      const ctxRate = audioCtxRate > 0
        ? `${(audioCtxRate / 1000).toFixed(audioCtxRate % 1000 === 0 ? 0 : 1)} kHz`
        : "";
      nodes.push({
        cls: grade,
        title: "Web 播放端输出（Browser Audio）",
        detail: [
          ctxRate ? `32-bit Float WebAudio 引擎 · 输出采样率 ${ctxRate}` : "原生 HTML5 音频管线",
          state.playing ? "正在播放" : "已暂停"
        ].filter(Boolean).join(" · ")
      });
      return { grade, gradeTitle, gradeSub, nodes };
    }

    // Case 3: Remote Player (Android / Shanling M7 / UPnP)
    const remoteDirect = state.directOutput && typeof state.directOutput === "object" ? state.directOutput : null;
    const remoteOutRate = Number(state.outputSampleRate || 0);
    const remoteOutRateLabel = remoteOutRate >= 1000
      ? `${(remoteOutRate / 1000).toFixed(remoteOutRate % 1000 === 0 ? 0 : 1)} kHz`
      : "";
    grade = !isLosslessSource ? "highquality" : "lossless";
    gradeTitle = grade === "lossless" ? "无损直通" : "高质流媒体";
    gradeSub = grade === "lossless" ? "Lossless Signal Path · 远端设备原生硬解" : "High Quality Stream";
    nodes.push({
      cls: isLosslessSource ? "lossless" : "highquality",
      title: "服务端传输（Listening Room Engine）",
      detail: isLosslessSource ? "HTTP Range 无损直通流" : "自适应流媒体传输"
    });
    const outTitle = remoteDirect && remoteDirect.active
      ? `USB DAC 源码直通（${remoteDirect.deviceName || "USB DAC"}）`
      : "远端播放器输出";
    const outDetailParts = remoteDirect && remoteDirect.active
      ? [remoteDirect.detail || "Bit-Perfect 源码直通 · 已绕过 Android SRC", state.playing ? "正在播放" : "已暂停"]
      : [
          remoteDirect && remoteDirect.enabled ? `直通状态：${remoteDirect.headline}` : "设备原生硬解输出",
          remoteOutRateLabel ? `音轨采样率 ${remoteOutRateLabel}` : "",
          state.playing ? "正在播放" : "已暂停"
        ];
    nodes.push({
      cls: remoteDirect && remoteDirect.active ? "lossless" : grade,
      title: outTitle,
      detail: outDetailParts.filter(Boolean).join(" · ")
    });
    return { grade, gradeTitle, gradeSub, nodes };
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
    const rgInfo = typeof computeReplayGainInfo === "function" ? computeReplayGainInfo(track) : { active: false, db: null, mult: 1 };
    const peqPresetName = (typeof peqFindPresetName === "function" && typeof peqProfile !== "undefined")
      ? (peqFindPresetName(peqProfile.presetId) || "自定义")
      : "";
    const model = buildSignalPathModel({
      track,
      state,
      isWebPlayer: Boolean(webPlayerMode),
      streamQuality: (webPlayerMode && typeof getWebStreamQuality === "function") ? getWebStreamQuality() : "3",
      gapless: typeof gaplessEnabled !== "undefined" ? Boolean(gaplessEnabled) : false,
      peq: typeof peqProfile !== "undefined" ? peqProfile : null,
      peqPresetName,
      peqAbBypassed: typeof peqAbBypassed !== "undefined" ? Boolean(peqAbBypassed) : false,
      rgMode: typeof replayGainMode !== "undefined" ? replayGainMode : "off",
      rgInfo,
      audioCtxRate: (typeof peqAudioCtx !== "undefined" && peqAudioCtx && peqAudioCtx.sampleRate) ? peqAudioCtx.sampleRate : 0,
      rgViaWebAudio: Boolean(typeof peqAudioCtx !== "undefined" && peqAudioCtx && typeof peqRgGainNode !== "undefined" && peqRgGainNode),
      desktopUsb: getDesktopExclusiveUsbStatus()
    });

    $("spGradeDot").className = `signal-dot ${model.grade}`;
    $("spGradeTitle").textContent = model.gradeTitle;
    $("spGradeSub").textContent = model.gradeSub;

    const host = $("spNodes");
    host.replaceChildren();
    model.nodes.forEach(n => {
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

    const verifyBtn = $("btnSignalPathVerify");
    if (verifyBtn) {
      const canVerify = Boolean(webPlayerMode && track && Number(track.id) < 0);
      verifyBtn.hidden = !canVerify;
      if (canVerify) {
        const lc = track.losslessCheck;
        verifyBtn.textContent = lc?.label
          ? `✓ ${lc.label}${typeof lc.dr === "number" ? ` · DR${lc.dr}` : ""}（重新频谱验真）`
          : "FFmpeg 真假无损频谱验真";
      }
    }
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
  if ($("btnSignalPathVerify")) {
    $("btnSignalPathVerify").addEventListener("click", () => {
      if (typeof window.verifyCurrentTrackLossless === "function") {
        window.verifyCurrentTrackLossless();
      }
    });
  }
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

  // --- Side Queue / Side Lyrics / Side Comments / Side Notes / Side Search Tab Switching ---
  function switchSideTab(tab) {
    activeRightTab = tab;
    $("tabSideQueue").setAttribute("aria-current", String(tab === "queue"));
    $("tabSideLyrics").setAttribute("aria-current", String(tab === "lyrics"));
    if ($("tabSideComments")) $("tabSideComments").setAttribute("aria-current", String(tab === "comments"));
    if ($("tabSideNotes")) $("tabSideNotes").setAttribute("aria-current", String(tab === "notes"));
    $("tabSideSearch").setAttribute("aria-current", String(tab === "search"));
    $("sideQueueContent").hidden = tab !== "queue";
    $("sideLyricsContent").hidden = tab !== "lyrics";
    if ($("sideCommentsContent")) $("sideCommentsContent").hidden = tab !== "comments";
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
    if (tab === "comments" && typeof ensureNeteaseComments === "function") {
      ensureNeteaseComments(false);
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
  if ($("tabSideComments")) $("tabSideComments").addEventListener("click", () => {
    if (typeof neCommentState === "object") neCommentState.pinnedTrack = null;
    switchSideTab("comments");
  });
  if ($("tabSideNotes")) $("tabSideNotes").addEventListener("click", () => switchSideTab("notes"));
  if ($("btnOpenNotes")) $("btnOpenNotes").addEventListener("click", () => toggleRightDrawer("notes"));
  $("tabSideSearch").addEventListener("click", () => switchSideTab("search"));
  if ($("btnSideLyricsDownload")) {
    $("btnSideLyricsDownload").addEventListener("click", () => {
      if (lyricsTrack) openLyricsPicker(lyricsTrack);
    });
  }

  let sideSearchRequest = 0;
  $("sideSearchForm").addEventListener("submit", async e => {
    e.preventDefault();
    const q = $("sideSearchInput").value.trim();
    if (!q) return;
    const request = ++sideSearchRequest;
    const list = $("sideSearchResults");
    list.textContent = "正在搜索曲库…";
    try {
      const res = await call("library", { action: "local", query: q, limit: 50 });
      if (request !== sideSearchRequest) return;
      list.textContent = res.tracks?.length ? "" : "未找到匹配曲目";
      for (const track of res.tracks || []) {
        list.appendChild(createTrackRow(track, () => enqueueNext(track)));
      }
    } catch (err) {
      if (request === sideSearchRequest) list.textContent = err.message || "搜索失败";
    }
  });

