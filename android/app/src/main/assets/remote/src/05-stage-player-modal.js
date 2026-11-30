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

