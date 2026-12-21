  // --- Session Queue History ("刚才播放过") ---
  const SESSION_HISTORY_KEY = "tidal_session_queue_history_v1";
  let sessionQueueHistory = (() => {
    try {
      const raw = sessionStorage.getItem(SESSION_HISTORY_KEY);
      const parsed = raw ? JSON.parse(raw) : [];
      return Array.isArray(parsed) ? parsed.slice(0, 20) : [];
    } catch {
      return [];
    }
  })();
  let sessionHistoryCurrentTrack = null;

  function recordSessionQueueHistory(track) {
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
      try { sessionStorage.setItem(SESSION_HISTORY_KEY, JSON.stringify(sessionQueueHistory)); } catch {}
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

