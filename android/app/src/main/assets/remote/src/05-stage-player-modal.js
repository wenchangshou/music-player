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
  // Unified Sleep Timer Controller shared by Fullscreen & Rituals Deck
  const sleepTimerState = {
    mode: "off", // "off" | "timer" | "track" | "album"
    minutes: 0,
    endAtMs: 0,
    targetTrackId: null,
    targetAlbum: "",
    tickInterval: null,
    savedVol: null
  };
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
      if (sleepTimerState.mode === "track") parts.push("播完本首暂停");
      else if (sleepTimerState.mode === "album") parts.push("播完本专暂停");
      else if (sleepTimerState.mode === "timer" && sleepTimerState.endAtMs > Date.now()) {
        parts.push(`睡眠 ${formatTime((sleepTimerState.endAtMs - Date.now()) / 1000)}`);
      }
      if (showWeb) {
        if (peqOn) parts.push(`PEQ · ${peqShort}`);
        if (rgOn) parts.push(`RG ${rgText.replace(/^均衡:\s*/, "")}`);
        if (!parts.length) parts.push(gapOn ? "无损直通 · 无缝" : "无损直通");
      } else if (!parts.length) {
        parts.push(cloudDeviceName ? `遥控 · ${cloudDeviceName}` : "远端播放");
      }
      dockText.textContent = parts.join(" · ");
      dockBtn.classList.toggle("active", Boolean(peqOn || rgOn || sleepTimerState.mode !== "off"));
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
      const canFav = Boolean(track && (Number(track.id) < 0 || personalTrackId(track)));
      favBtn.hidden = !canFav;
      if (canFav) paintPersonalControls(favBtn, null, track);
    }

    const fmt = (track?.audioFormat || (track?.lossless === false ? "AAC" : "FLAC")).toUpperCase();
    const rawSpec = state?.audioSummary || track?.audioSummary || track?.audioBadge || state?.actualLevel || (track?.lossless ? "无损" : "标准流媒体");
    const cleanSpec = String(rawSpec || "").replace(new RegExp(`^${fmt}\\s*[·•\\-:]?\\s*`, "i"), "").trim() || rawSpec;
    const srcName = track?.source || (track?.isLocal ? "本地无损曲库" : "网络流媒体");
    const qVal = (webPlayerMode && typeof getWebStreamQuality === "function") ? getWebStreamQuality() : String(state?.quality ?? "3");

    const desktopUsb = typeof getDesktopExclusiveUsbStatus === "function" ? getDesktopExclusiveUsbStatus() : null;
    const sr = Number(track?.sampleRate || 0);
    const q0TargetSr = sr > 0 && sr % 44100 === 0 ? "44.1kHz" : "48kHz";
    let transport = state?.remotePlayer ? "由播放设备解码输出" : "远端播放器原生解码";
    let output = state?.deviceName || cloudDeviceName || "远端音频输出";
    if (webPlayerMode) {
      if (desktopUsb) {
        transport = desktopUsb.dop
          ? `USB 独占源码直通 · DSD${desktopUsb.dop} DoP`
          : "USB 独占原盘直通（WebAudio DSP 已旁路）";
        output = `${desktopUsb.deviceName || "USB DAC"} · 硬件独占输出`;
      } else if (qVal === "2") {
        transport = "128k AAC 省流有损转码";
        output = "本机浏览器音频管线";
      } else if (qVal === "1") {
        transport = "320k AAC 弱网有损转码";
        output = "本机浏览器音频管线";
      } else if (qVal === "0") {
        transport = `${q0TargetSr} SoX 28-bit 重采样 FLAC`;
        output = "本机浏览器无损解码输出";
      } else {
        transport = "原盘直通 · 302/HTTP 无损流";
        output = "本机浏览器无损解码输出";
      }
    }

    const codecBadge = track ? ((!desktopUsb && (qVal === "1" || qVal === "2") && webPlayerMode) ? "AAC" : fmt) : "IDLE";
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

    // Unified sleep-after-track / sleep-after-album trigger check
    checkSleepTimerOnState(state);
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
      if (personalTrackId(tr)) {
        const state = personalAccount();
        if (!state.reading && !state.pending.size) readPersonalHome(state).catch(() => {});
      }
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

  function restoreSleepVolumeIfNeeded() {
    if (sleepTimerState.savedVol != null && typeof webAudioEl !== "undefined" && webAudioEl) {
      try { webAudioEl.volume = sleepTimerState.savedVol; } catch (_) {}
      sleepTimerState.savedVol = null;
    }
  }

  function getSleepTimerState() {
    return {
      mode: sleepTimerState.mode,
      minutes: sleepTimerState.minutes,
      endAtMs: sleepTimerState.endAtMs,
      targetTrackId: sleepTimerState.targetTrackId,
      targetAlbum: sleepTimerState.targetAlbum,
    };
  }

  function formatSleepBadge() {
    if (sleepTimerState.mode === "off") return "";
    if (sleepTimerState.mode === "track") return "本曲后停";
    if (sleepTimerState.mode === "album") return "本专后停";
    const sec = Math.max(0, Math.ceil((sleepTimerState.endAtMs - Date.now()) / 1000));
    const m = Math.floor(sec / 60);
    const s = sec % 60;
    return `${m}:${String(s).padStart(2, "0")}`;
  }

  function syncSleepTimerUi() {
    const mode = sleepTimerState.mode;
    const mins = sleepTimerState.minutes;
    document.querySelectorAll("[data-fs-sleep]").forEach(btn => {
      const v = Number(btn.dataset.fsSleep);
      const isAct = (v === 0 && mode === "off")
        || (v === -1 && mode === "track")
        || (v === -2 && mode === "album")
        || (v > 0 && mode === "timer" && mins === v);
      btn.classList.toggle("active", isAct);
    });
    const statusEl = $("fsSleepStatus");
    if (statusEl) {
      if (mode === "off") statusEl.textContent = "";
      else if (mode === "track") statusEl.textContent = "本首播完后自动暂停";
      else if (mode === "album") statusEl.textContent = sleepTimerState.targetAlbum ? `《${sleepTimerState.targetAlbum}》播完后暂停` : "本专辑播完后自动暂停";
      else if (mode === "timer") statusEl.textContent = `剩余 ${formatTime(Math.max(0, sleepTimerState.endAtMs - Date.now()) / 1000)}`;
    }
    const ritualsOverlay = $("ritualsOverlay");
    if (ritualsOverlay) {
      ritualsOverlay.querySelectorAll("#ritualSleepPills button").forEach(b => {
        const v = b.dataset.sleep;
        const active = (v === "off" && mode === "off")
          || (v === "track" && mode === "track")
          || (v === "album" && mode === "album")
          || (mode === "timer" && Number(v) === mins);
        b.classList.toggle("active", active);
      });
    }
    syncFsAudiophileControls();
    if (typeof syncRitualsUi === "function") syncRitualsUi();
  }

  function cancelSleepTimer(silent = false) {
    sleepTimerState.mode = "off";
    sleepTimerState.minutes = 0;
    sleepTimerState.endAtMs = 0;
    sleepTimerState.targetTrackId = null;
    sleepTimerState.targetAlbum = "";
    if (sleepTimerState.tickInterval) {
      clearInterval(sleepTimerState.tickInterval);
      sleepTimerState.tickInterval = null;
    }
    restoreSleepVolumeIfNeeded();
    syncSleepTimerUi();
    if (!silent) toast("已关闭睡眠定时");
  }

  function finishSleepAndPause(message = "🌙 睡眠定时已到，播放已柔和暂停") {
    sleepTimerState.mode = "off";
    sleepTimerState.minutes = 0;
    sleepTimerState.endAtMs = 0;
    sleepTimerState.targetTrackId = null;
    sleepTimerState.targetAlbum = "";
    if (sleepTimerState.tickInterval) {
      clearInterval(sleepTimerState.tickInterval);
      sleepTimerState.tickInterval = null;
    }
    if (typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) {
      try { webAudioEl.pause(); } catch (_) {}
    }
    if (lastState?.playing) {
      runPlaybackControl("pause");
    }
    setTimeout(restoreSleepVolumeIfNeeded, 600);
    syncSleepTimerUi();
    toast(message, "i-moon");
  }

  function checkSleepTimerOnState(state) {
    if (sleepTimerState.mode === "off") return;
    const track = state?.nowPlaying || state?.queue?.[state?.index] || null;
    if (sleepTimerState.mode === "track") {
      const curId = track?.id ?? null;
      if (sleepTimerState.targetTrackId != null && curId != null && curId !== sleepTimerState.targetTrackId) {
        finishSleepAndPause("🌙 睡眠定时：本首已播完，播放已柔和暂停");
      }
    } else if (sleepTimerState.mode === "album") {
      const curAlb = String(track?.album || "").trim();
      if (sleepTimerState.targetAlbum && curAlb && curAlb !== sleepTimerState.targetAlbum) {
        finishSleepAndPause("🌙 睡眠定时：本专辑已播完，播放已柔和暂停");
      }
    }
  }

  function tickSleepTimer() {
    if (sleepTimerState.mode === "off") return;
    if (sleepTimerState.mode === "timer") {
      const remMs = sleepTimerState.endAtMs - Date.now();
      if (remMs <= 0) {
        finishSleepAndPause("🌙 睡眠定时已到，播放已柔和暂停");
        return;
      }
      // Smooth 10-second linear fade-out before pausing
      if (remMs <= 10000 && typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) {
        if (sleepTimerState.savedVol == null) sleepTimerState.savedVol = webAudioEl.volume;
        webAudioEl.volume = Math.max(0.01, sleepTimerState.savedVol * (remMs / 10000));
      }
    } else {
      checkSleepTimerOnState(lastState);
    }
    syncSleepTimerUi();
  }

  function startSleepTimer(mode, minutes = 0) {
    cancelSleepTimer(true);
    if (mode === "off") return;
    sleepTimerState.mode = mode;
    const curTrack = lastState?.nowPlaying || lastState?.queue?.[lastState?.index] || null;
    if (mode === "timer") {
      const mins = Math.max(1, Number(minutes) || 15);
      sleepTimerState.minutes = mins;
      sleepTimerState.endAtMs = Date.now() + mins * 60 * 1000;
      toast(`🌙 已开启睡眠定时：${mins} 分钟后渐弱暂停`, "i-moon");
    } else if (mode === "track") {
      sleepTimerState.targetTrackId = curTrack?.id ?? null;
      toast("🌙 将在当前曲目播完后自动暂停", "i-moon");
    } else if (mode === "album") {
      sleepTimerState.targetAlbum = String(curTrack?.album || "").trim();
      toast(sleepTimerState.targetAlbum ? `🌙 将在专辑《${sleepTimerState.targetAlbum}》播完后自动暂停` : "🌙 将在当前专辑播完后自动暂停", "i-moon");
    }
    sleepTimerState.tickInterval = setInterval(tickSleepTimer, 500);
    syncSleepTimerUi();
  }

  function setFsSleepTimer(val) {
    const n = Number(val) || 0;
    if (n === 0) cancelSleepTimer(false);
    else if (n === -1) startSleepTimer("track");
    else if (n === -2) startSleepTimer("album");
    else startSleepTimer("timer", n);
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
  $("fsVerifyPill")?.addEventListener("click", e => {
    e.stopPropagation();
    if (typeof window.verifyCurrentTrackLossless === "function") window.verifyCurrentTrackLossless();
  });
  $("fsBtnVerifyLossless")?.addEventListener("click", e => {
    e.stopPropagation();
    if (typeof window.verifyCurrentTrackLossless === "function") window.verifyCurrentTrackLossless();
  });
  $("btnFsGenerateNotes")?.addEventListener("click", () => {
    if (typeof renderSideNotes === "function") renderSideNotes();
  });

  $("fsBtnFavorite")?.addEventListener("click", async () => {
    const track = lastState?.nowPlaying || lastState?.queue?.[lastState?.index];
    if (!track || !(Number(track.id) < 0 || personalTrackId(track))) return;
    await changePersonalPreference(track, "favorite");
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
          runPlaybackControl("next");
          toast("下一首", "i-next");
        } else {
          runPlaybackControl("previous");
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
    clearUpcomingQueue();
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
      if (typeof updateMediaSessionPosition === "function") updateMediaSessionPosition(true);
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
      runPlaybackControl("seek", { ms: Math.round(nextMs) });
      return;
    }
    if (keyLow === "n") { event.preventDefault(); runPlaybackControl("next"); return; }
    if (keyLow === "p") { event.preventDefault(); runPlaybackControl("previous"); return; }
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

