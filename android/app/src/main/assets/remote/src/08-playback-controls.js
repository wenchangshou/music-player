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
      ? (state.scanStatus?.active ? `扫描中 · ${state.scanStatus.discovered || 0}首` : (state.username ? state.username : "本机无损"))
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
    renderClassicalStage(track, title);

    $("miniTrackTitle").textContent = title;
    $("miniTrackArtist").textContent = track?.artist || "听音室 · Hi-Res 播放";
    const fsTitleEl = $("fsTrackTitle");
    if (fsTitleEl.textContent !== title) {
      fsTitleEl.textContent = title;
      fsTitleEl.classList.remove("is-expanded");
    }
    for (const id of ["trackArtist", "fsTrackArtist"]) {
      const artist = $(id);
      artist.textContent = track?.artist || (track ? "未知艺人" : "请选择曲目");
      artist.disabled = !track?.artist;
      artist.title = track?.artist ? `${track.artist}（点击搜索歌手或表演家）` : "";
    }
    for (const id of ["trackAlbum", "fsTrackAlbum"]) {
      const album = $(id);
      album.textContent = track?.album || "";
      album.hidden = !track?.album;
      album.title = track?.album ? `${track.album}（点击搜索这张专辑）` : "";
    }
    if ($("fsMetaDot")) $("fsMetaDot").hidden = !(track?.artist && track?.album);
    $("fullscreenPlayer")?.classList.toggle("is-paused", !isPlaying);
    if (typeof updateFsSignalInfo === "function") updateFsSignalInfo(state);
    if (typeof fetchWaveformForTrack === "function") fetchWaveformForTrack(track);
    if (typeof recordSessionQueueHistory === "function") recordSessionQueueHistory(track);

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
    if (typeof onPlaybackTrackChangedForComments === "function") onPlaybackTrackChangedForComments(track);
    if (typeof syncFolderPlayingHighlight === "function") syncFolderPlayingHighlight();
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
    return coverUrl.startsWith("/api/artwork/") && /^(https?:|blob:|\/artwork\/[rm]\/)/i.test(shownCover);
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
        if (typeof updateWaveformProgress === "function") updateWaveformProgress(pct);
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

