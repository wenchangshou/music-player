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
    queue.forEach((item, index) => {
      const realIndex = queueOffset + index;
      const li = document.createElement("li");
      li.className = `track-row ${index === currentIndex ? "active" : ""}`;
      const isFsQueue = list === $("fsQueueList");
      const cover = getArtworkUrl(item, 160);
      const numCell = (isFsQueue && index === currentIndex)
        ? `<div class="track-num" aria-label="正在播放"><span class="fs-eq-bars"><i></i><i></i><i></i></span></div>`
        : `<div class="track-num" aria-label="队列第 ${realIndex + 1} 首">${realIndex + 1}</div>`;
      const subText = isFsQueue && item.album
        ? `${item.artist || "未知艺人"} · ${item.album}`
        : (item.artist || "未知艺人");
      li.innerHTML = `
        ${numCell}
        <div class="track-thumb">
          <img alt="" loading="lazy">
        </div>
        <div class="track-info">
          <div class="track-title">${escapeHtml(item.title || "")}</div>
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

  const btnAutoDj = $("btnToggleAutoDj");
  if (btnAutoDj) {
    // 续播由手机自己执行（不依赖打开的网页），这里只读写手机上的开关。
    btnAutoDj.classList.toggle("active", autoDjEnabled);
    btnAutoDj.addEventListener("click", async () => {
      const enabled = !autoDjEnabled;
      try {
        await call("library", { action: "autodj", enabled });
        toast(enabled ? "✨ 已开启智能续播：队列快播完时，手机会自动续上同频曲目" : "已关闭智能续播", "i-sparkles");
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

