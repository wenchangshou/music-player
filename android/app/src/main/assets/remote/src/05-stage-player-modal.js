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
  $("btnStageComments")?.addEventListener("click", () => {
    if (typeof neCommentState === "object") neCommentState.pinnedTrack = null;
    openRightDrawer("comments");
  });
  $("btnCloseRightDrawer")?.addEventListener("click", closeRightDrawer);
  $("rightDrawerBackdrop")?.addEventListener("click", closeRightDrawer);

  $("btnStageFs").addEventListener("click", () => openFullscreen(isLyricsViewStage));
  $("btnStageFsMobile")?.addEventListener("click", () => openFullscreen(isLyricsViewStage));
  $("btnExpandFs")?.addEventListener("click", () => openFullscreen(false));
  $("btnStageLyricsDownload").addEventListener("click", () => {
    if (lyricsTrack) openLyricsPicker(lyricsTrack);
  });

  // --- Fullscreen Hi-Fi Listening Room Modal (#fullscreenPlayer) ---
  let fullscreenOpener;
  let fullscreenQueueKey = "";
  let fsActiveTab = "lyrics"; // "lyrics" | "queue" | "notes" | "info"
  let fsPreferredTab = "lyrics";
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
            // Deep obsidian listening-room tint blended softly with album color
            const bg = [
              Math.max(9, Math.min(34, Math.round(r * 0.18 + 7))),
              Math.max(11, Math.min(32, Math.round(g * 0.18 + 8))),
              Math.max(15, Math.min(38, Math.round(b * 0.18 + 11))),
            ];
            const lum = Math.max(1, (r + g + b) / 3);
            const boost = Math.min(2.1, 185 / lum);
            const acc = [
              Math.max(150, Math.min(238, Math.round(r * boost * 0.66 + 64))),
              Math.max(138, Math.min(220, Math.round(g * boost * 0.66 + 52))),
              Math.max(110, Math.min(210, Math.round(b * boost * 0.66 + 38))),
            ];
            fsPaletteUrl = src;
            applyFsPaletteRgb(bg, acc);
            return;
          }
        }
      } catch (_) {}
    }
    const hue = typeof hueOf === "function" ? hueOf(fallbackSeed || "ListeningRoom") : 36;
    applyFsPaletteRgb(hslToRgbTuple(hue, 0.20, 0.07), hslToRgbTuple(hue, 0.36, 0.62));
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

  function syncFsAudiophileControls() {
    const showWeb = Boolean(webPlayerMode);
    const peqTop = $("fsBtnPeqTop");
    const hoTop = $("fsBtnHandoffTop");
    const dspCard = $("fsAudiophileCard");
    if (peqTop) peqTop.hidden = !showWeb;
    if (hoTop) hoTop.hidden = !showWeb;
    if (dspCard) dspCard.hidden = !showWeb;

    // Sync from bottom bar buttons / live web-player state
    const gapText = $("btnGaplessToggle")?.textContent || "无缝: 开";
    const gapOn = gapText.includes("开");
    $("fsBtnGapless")?.classList.toggle("active", gapOn);
    if ($("fsGaplessState")) $("fsGaplessState").textContent = gapOn ? "已开启" : "已关闭";

    const rgText = $("btnReplayGainToggle")?.textContent || "均衡: 关";
    const rgOn = !rgText.includes("关");
    $("fsBtnReplayGain")?.classList.toggle("active", rgOn);
    if ($("fsRgState")) $("fsRgState").textContent = rgText.replace(/^均衡:\s*/, "") || "关";

    const peqText = $("btnPeq")?.textContent || "PEQ: 关";
    const peqOn = !peqText.includes("关");
    const peqShort = peqText.replace(/^PEQ:\s*/, "") || "关";
    if (peqTop) {
      peqTop.classList.toggle("is-on", peqOn);
      if ($("fsPeqTopText")) $("fsPeqTopText").textContent = peqOn ? `PEQ · ${peqShort}` : "PEQ";
    }
    $("fsBtnPeqCard")?.classList.toggle("active", peqOn);
    if ($("fsPeqCardState")) $("fsPeqCardState").textContent = peqOn ? peqShort : "直通";

    // Output label
    const outLabel = $("fsOutputLabel");
    if (outLabel) {
      if (typeof currentOutputLabel === "function") {
        outLabel.textContent = currentOutputLabel();
      } else {
        outLabel.textContent = webPlayerMode ? "本浏览器" : (cloudDeviceName || "远端终端");
      }
    }

    // Bottom-left whisper status summary
    const dockBtn = $("fsDockStatus");
    const dockText = $("fsDockStatusText");
    if (dockBtn && dockText) {
      const parts = [];
      if (fsSleepMode === -1) parts.push("播完本首暂停");
      else if (fsSleepMode > 0 && fsSleepEndsAt > Date.now()) parts.push(`睡眠 ${formatTime((fsSleepEndsAt - Date.now()) / 1000)}`);
      if (showWeb) {
        if (peqOn) parts.push(`PEQ · ${peqShort}`);
        if (rgOn) parts.push(`RG ${rgText.replace(/^均衡:\s*/, "")}`);
        if (!parts.length) parts.push(gapOn ? "无损直通 · 无缝" : "无损直通");
      } else if (!parts.length) {
        parts.push(cloudDeviceName ? `遥控 · ${cloudDeviceName}` : "远端播放");
      }
      dockText.textContent = parts.join(" · ");
      dockBtn.classList.toggle("active", Boolean(peqOn || rgOn || fsSleepMode !== 0));
    }
  }

  function updateFsSignalInfo(state) {
    const track = state?.nowPlaying || state?.queue?.[state?.index] || null;
    const rawIdx = typeof state?.rawIndex === "number" ? state.rawIndex : (state?.index ?? -1);
    const total = state?.queueTotal || (state?.queue?.length || 0);
    const posEl = $("fsTrackPos");
    if (posEl) {
      if (track && total > 0 && rawIdx >= 0) {
        posEl.textContent = `${rawIdx + 1} / ${total}`;
        posEl.hidden = false;
      } else {
        posEl.hidden = true;
      }
    }

    // Queue badge count on dock button
    const qBadge = $("fsQueueCountBadge");
    if (qBadge) {
      if (total > 0) {
        qBadge.textContent = total > 99 ? "99+" : String(total);
        qBadge.hidden = false;
      } else {
        qBadge.hidden = true;
      }
    }

    // Favorite button (local tracks)
    const favBtn = $("fsBtnFavorite");
    if (favBtn) {
      const canFav = Boolean(track && Number(track.id) < 0);
      favBtn.hidden = !canFav;
      if (canFav) {
        const liked = Boolean(track.favorite);
        favBtn.classList.toggle("is-fav", liked);
        $("fsFavIcon")?.setAttribute("href", liked ? "#i-heart-fill" : "#i-heart");
        favBtn.title = liked ? "已收藏（点击取消）" : "加入「我喜欢」";
      }
    }

    const fmt = (track?.audioFormat || (track?.lossless === false ? "AAC" : "FLAC")).toUpperCase();
    const rawSpec = state?.audioSummary || track?.audioSummary || track?.audioBadge || state?.actualLevel || (track?.lossless ? "无损" : "标准流媒体");
    const cleanSpec = String(rawSpec || "").replace(new RegExp(`^${fmt}\\s*[·•\\-:]?\\s*`, "i"), "").trim() || rawSpec;
    const srcName = track?.source || (track?.isLocal ? "本地无损曲库" : "网络流媒体");
    const qVal = (webPlayerMode && typeof getWebStreamQuality === "function") ? getWebStreamQuality() : String(state?.quality ?? "3");

    let transport = "远端播放器原生解码";
    let output = state?.deviceName || cloudDeviceName || "远端音频输出";
    if (webPlayerMode) {
      if (qVal === "2") transport = "96k AAC 极速省流转码";
      else if (qVal === "1") transport = "320k AAC 弱网畅听转码";
      else if (qVal === "0") transport = "48kHz FLAC 稳流重采样";
      else transport = "原盘直通 · 302 网盘直连";
      output = "本机浏览器无损解码输出";
    }

    const codecBadge = track ? ((qVal === "1" || qVal === "2") && webPlayerMode ? "AAC" : fmt) : "IDLE";
    if ($("fsSignalCodec")) $("fsSignalCodec").textContent = codecBadge;
    if ($("fsSignalChain")) {
      $("fsSignalChain").textContent = track
        ? `${cleanSpec ? cleanSpec + " · " : ""}${transport}`
        : "选择任意曲目开始无损聆听";
    }

    // Lossless verification pill (local tracks in web player mode)
    const verifyPill = $("fsVerifyPill");
    const verifyBtnCard = $("fsBtnVerifyLossless");
    const canVerify = Boolean(webPlayerMode && track && Number(track.id) < 0);
    if (verifyBtnCard) verifyBtnCard.hidden = !canVerify;
    if (verifyPill) {
      const lc = track?.losslessCheck;
      verifyPill.hidden = !canVerify;
      if (canVerify) {
        verifyPill.classList.remove("verified", "suspect");
        if (lc && lc.label) {
          const isOk = lc.verdict === "hires_verified" || lc.verdict === "cd_verified";
          const isBad = lc.verdict === "suspect_lossy" || lc.verdict === "upsampled_hires";
          if (isOk) verifyPill.classList.add("verified");
          else if (isBad) verifyPill.classList.add("suspect");
          const drPart = typeof lc.dr === "number" ? ` · DR${lc.dr}` : (typeof track.dr === "number" ? ` · DR${track.dr}` : "");
          const icon = isOk ? "✓ " : isBad ? "⚠ " : "";
          if ($("fsVerifyText")) $("fsVerifyText").textContent = `${icon}${lc.label}${drPart}`;
          verifyPill.title = `${lc.label}${lc.cutoffKhz ? ` · 带宽 ~${lc.cutoffKhz}kHz` : ""}${typeof lc.lufs === "number" ? ` · ${lc.lufs} LUFS` : ""}（点击重新验真）`;
        } else {
          if ($("fsVerifyText")) $("fsVerifyText").textContent = "频谱验真";
          verifyPill.title = "点击执行 FFmpeg 真假无损频谱验真与响度分析";
        }
      }
    }

    const lcSummary = track?.losslessCheck?.label
      ? ` (${track.losslessCheck.label}${typeof track.losslessCheck.dr === "number" ? ` · DR${track.losslessCheck.dr}` : ""})`
      : "";
    if ($("fsInfoSource")) $("fsInfoSource").textContent = track ? srcName : "—";
    if ($("fsInfoSpec")) $("fsInfoSpec").textContent = track ? `${cleanSpec && cleanSpec !== fmt ? `${fmt} · ${cleanSpec}` : fmt}${lcSummary}` : "—";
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

    syncFsAudiophileControls();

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

    const showLyrics = fsPanelVisible && fsActiveTab === "lyrics";
    const showQueue = fsPanelVisible && fsActiveTab === "queue";
    const showComments = fsPanelVisible && fsActiveTab === "comments";
    const showNotes = fsPanelVisible && fsActiveTab === "notes";
    const showInfo = fsPanelVisible && fsActiveTab === "info";

    isLyricsViewFs = showLyrics && player.classList.contains("active");
    player.dataset.mode = showLyrics ? "lyrics" : "artwork";

    if ($("fsLyricsSection")) $("fsLyricsSection").hidden = !showLyrics;
    if ($("fsQueuePanel")) $("fsQueuePanel").hidden = !showQueue;
    if ($("fsCommentsSection")) $("fsCommentsSection").hidden = !showComments;
    if ($("fsNotesSection")) $("fsNotesSection").hidden = !showNotes;
    if ($("fsInfoSection")) $("fsInfoSection").hidden = !showInfo;

    $("fsSwitchLyrics")?.classList.toggle("active", showLyrics);
    $("fsSwitchLyrics")?.setAttribute("aria-selected", String(showLyrics));
    $("fsSwitchArtwork")?.classList.toggle("active", showQueue);
    $("fsSwitchArtwork")?.setAttribute("aria-selected", String(showQueue));
    $("fsSwitchComments")?.classList.toggle("active", showComments);
    $("fsSwitchComments")?.setAttribute("aria-selected", String(showComments));
    $("fsSwitchNotes")?.classList.toggle("active", showNotes);
    $("fsSwitchNotes")?.setAttribute("aria-selected", String(showNotes));
    $("fsSwitchInfo")?.classList.toggle("active", showInfo);
    $("fsSwitchInfo")?.setAttribute("aria-selected", String(showInfo));

    $("fsBtnCollapsePanel")?.classList.toggle("active", !fsPanelVisible);

    // Unified nav strip sync (desktop + mobile)
    const activeNav = fsPanelVisible ? fsActiveTab : "cover";
    document.querySelectorAll("[data-fs-mob]").forEach(btn => {
      const isAct = btn.dataset.fsMob === activeNav;
      btn.classList.toggle("active", isAct);
      btn.setAttribute("aria-selected", String(isAct));
    });

    if (showQueue && lastState) updateFullscreenQueue(lastState);
    if (showLyrics && lastState) {
      const track = lastState.nowPlaying || lastState.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
      const live = (webPlayerMode && typeof getWebAudioProgress === "function") ? getWebAudioProgress() : null;
      const pos = live ? live.pos : ((lastState.position || 0) / 1000);
      activeLyricIndex = -1;
      syncLyricsPosition(pos);
    }
    if (showComments && typeof ensureNeteaseComments === "function") {
      if (typeof neCommentState === "object") neCommentState.pinnedTrack = null;
      ensureNeteaseComments(false);
    }
    if (showNotes && typeof renderSideNotes === "function") {
      renderSideNotes();
    }
    if (showInfo && lastState) updateFsSignalInfo(lastState);
  }

  function setFsPanelTab(tab, allowToggleCollapse = false) {
    if (allowToggleCollapse && fsPanelVisible && fsActiveTab === tab) {
      fsPanelVisible = false;
    } else {
      fsActiveTab = tab;
      fsPreferredTab = tab;
      fsPanelVisible = true;
    }
    syncFsRightColumnUI();
  }

  function openFullscreen(showLyrics = false) {
    const player = $("fullscreenPlayer");
    if (!player.classList.contains("active")) fullscreenOpener = document.activeElement;
    player.inert = false;
    player.classList.add("active");
    fsActiveTab = showLyrics ? "lyrics" : (fsPreferredTab || "lyrics");
    fsPanelVisible = window.innerWidth >= 860 ? true : showLyrics;
    syncFsRightColumnUI();
    if (lastState) {
      updateFsSignalInfo(lastState);
      const tr = lastState.nowPlaying || lastState.queue?.[lastState.index];
      extractFsPaletteFromImg($("fsArtworkImg"), tr?.album || tr?.title || "");
      if (typeof fetchWaveformForTrack === "function") fetchWaveformForTrack(tr);
    }
    if (typeof drawAllWaveforms === "function") {
      requestAnimationFrame(drawAllWaveforms);
      setTimeout(drawAllWaveforms, 120);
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
      syncFsAudiophileControls();
      return;
    }
    if (fsSleepMode === -1) {
      if (statusEl) statusEl.textContent = "本首播完后自动暂停";
      syncFsAudiophileControls();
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
      syncFsAudiophileControls();
    };
    tick();
    fsSleepTicker = setInterval(tick, 1000);
    toast(`睡眠定时已设为 ${fsSleepMode} 分钟`, "i-moon");
  }

  // Bind all Fullscreen buttons, unified nav strip & audiophile shortcuts
  $("fsSignalPill")?.addEventListener("click", () => setFsPanelTab("info", true));
  $("fsDockStatus")?.addEventListener("click", () => setFsPanelTab("info", true));
  $("fsBtnCollapsePanel")?.addEventListener("click", () => {
    fsPanelVisible = !fsPanelVisible;
    syncFsRightColumnUI();
  });

  document.querySelectorAll("[data-fs-mob]").forEach(btn => {
    btn.addEventListener("click", () => {
      const mode = btn.dataset.fsMob;
      if (mode === "cover") {
        fsPanelVisible = false;
        syncFsRightColumnUI();
      } else if (mode) {
        setFsPanelTab(mode, false);
      }
    });
  });

  $("fsOutputPill")?.addEventListener("click", () => {
    if (typeof openOutputSwitcher === "function" && unifiedPage) {
      openOutputSwitcher();
    } else {
      closeFullscreen();
      $("btnDevices")?.click();
    }
  });
  $("fsBtnPeqTop")?.addEventListener("click", () => $("btnPeq")?.click());
  $("fsBtnPeqCard")?.addEventListener("click", () => $("btnPeq")?.click());
  $("fsBtnHandoffTop")?.addEventListener("click", () => $("btnHandoff")?.click());
  $("fsBtnHandoffCard")?.addEventListener("click", () => $("btnHandoff")?.click());
  $("fsBtnGapless")?.addEventListener("click", () => $("btnGaplessToggle")?.click());
  $("fsBtnReplayGain")?.addEventListener("click", () => $("btnReplayGainToggle")?.click());
  $("fsVerifyPill")?.addEventListener("click", () => $("qualityBadge")?.click());
  $("fsBtnVerifyLossless")?.addEventListener("click", () => $("qualityBadge")?.click());
  $("btnFsGenerateNotes")?.addEventListener("click", () => {
    if (typeof renderSideNotes === "function") renderSideNotes();
  });

  $("fsBtnFavorite")?.addEventListener("click", async () => {
    const track = lastState?.nowPlaying || lastState?.queue?.[lastState?.index];
    if (!track || Number(track.id) >= 0) return;
    try {
      const res = await call("library", { action: "local-favorite", id: track.id });
      const liked = Boolean(res?.favorite);
      track.favorite = liked;
      if (lastState?.nowPlaying?.id === track.id) lastState.nowPlaying.favorite = liked;
      updateFsSignalInfo(lastState);
      toast(liked ? "已加入「我喜欢」" : "已取消收藏", "i-heart");
    } catch (err) {
      toast(`操作失败：${err.message || "无法收藏"}`);
    }
  });

  $("fsArtworkBox")?.addEventListener("dblclick", () => {
    const img = $("fsArtworkImg");
    if (img && !img.hidden && img.src && typeof zoomCover === "function") {
      zoomCover(typeof largeCover === "function" ? largeCover(img.src) : img.src, img.alt);
    }
  });

  // Mobile / Touch Gestures on Fullscreen Artwork: swipe left/right to skip, swipe down to close
  (() => {
    const target = $("fsArtworkBox");
    if (!target) return;
    let startX = 0, startY = 0, active = false, axis = "";
    const reset = () => {
      target.style.transition = "transform 0.22s ease, opacity 0.22s ease";
      target.style.transform = "";
      target.style.opacity = "";
      setTimeout(() => { target.style.transition = ""; }, 230);
    };
    target.addEventListener("touchstart", e => {
      if (e.touches.length !== 1) return;
      startX = e.touches[0].clientX;
      startY = e.touches[0].clientY;
      active = true;
      axis = "";
      target.style.transition = "none";
    }, { passive: true });
    target.addEventListener("touchmove", e => {
      if (!active || e.touches.length !== 1) return;
      const dx = e.touches[0].clientX - startX;
      const dy = e.touches[0].clientY - startY;
      if (!axis && (Math.abs(dx) > 12 || Math.abs(dy) > 12)) {
        axis = Math.abs(dx) >= Math.abs(dy) ? "x" : "y";
      }
      if (axis === "x") {
        const clamped = Math.max(-96, Math.min(96, dx * 0.55));
        target.style.transform = `translateX(${clamped}px)`;
        target.style.opacity = String(Math.max(0.55, 1 - Math.abs(clamped) / 220));
      } else if (axis === "y" && dy > 0) {
        const clamped = Math.min(110, dy * 0.55);
        target.style.transform = `translateY(${clamped}px) scale(${Math.max(0.92, 1 - clamped / 900)})`;
        target.style.opacity = String(Math.max(0.5, 1 - clamped / 240));
      }
    }, { passive: true });
    target.addEventListener("touchend", e => {
      if (!active) return;
      active = false;
      const t = e.changedTouches[0];
      const dx = t.clientX - startX;
      const dy = t.clientY - startY;
      reset();
      if (axis === "x" && Math.abs(dx) >= 56 && Math.abs(dx) > Math.abs(dy) * 1.3) {
        if (dx < 0) {
          call("next");
          toast("下一首", "i-next");
        } else {
          call("previous");
          toast("上一首", "i-prev");
        }
      } else if (axis === "y" && dy >= 76 && dy > Math.abs(dx) * 1.4) {
        closeFullscreen();
      }
    }, { passive: true });
    target.addEventListener("touchcancel", () => {
      if (!active) return;
      active = false;
      reset();
    }, { passive: true });
  })();

  $("fsBtnNativeFs")?.addEventListener("click", toggleNativeBrowserFullscreen);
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
      const audB = $("webLosslessAudioB");
      if (audB) audB.playbackRate = rate;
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
    if (keyLow === "c") { event.preventDefault(); setFsPanelTab("comments", true); return; }
    if (keyLow === "l") { event.preventDefault(); setFsPanelTab("notes", true); return; }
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

