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
  let gaplessSwappedFromId = null;
  let gaplessSwappedUntil = 0;
  let gaplessEnabled = true;
  let replayGainMode = "off"; // "off" | "album" | "track"
  try {
    gaplessEnabled = localStorage.getItem("lr_gapless") !== "0";
    const savedRg = localStorage.getItem("lr_replaygain") || "off";
    if (savedRg === "album" || savedRg === "track" || savedRg === "off") replayGainMode = savedRg;
  } catch (_) {}
  let lastLocalSeekAt = 0;
  let appliedRemoteSeekRevision;
  let pendingWebStartMs = null;
  let previousWebSample = null;
  let confirmedWebRevision;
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

  function canDeleteLibraryItems() {
    return Boolean(isStreamingServerMode() && (!webPlayerMode || webAuthIsAdmin));
  }

  function syncAdminConsoleEntry(isAdmin) {
    webAuthIsAdmin = Boolean(isAdmin);
    const show = webPlayerMode && webAuthIsAdmin && (Boolean(key) || webAuthOk);
    if ($("btnOpenAdminConsole")) $("btnOpenAdminConsole").hidden = !show;
    if ($("btnMobileAdminConsole")) $("btnMobileAdminConsole").hidden = !show;
    document.documentElement.classList.toggle("lr-can-delete", canDeleteLibraryItems());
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
      if (saved === "3" || saved === "0" || saved === "1" || saved === "2") return saved;
    } catch (_) {}
    // Default to "3" (原盘直通 · 302 网盘直连) so OpenList / WebDAV sources stream directly from cloud CDN!
    return "3";
  })();

  function getWebStreamQuality() {
    return webStreamQuality;
  }

  function isDesktopExclusiveUsbDeck() {
    return Boolean(webAudioDeckA?.__usbDeck || webAudioDeckB?.__usbDeck);
  }

  function buildWebStreamUrl(trackId, startSec = 0, forceProxy = false) {
    let url = `/api/stream/${trackId}?q=${encodeURIComponent(webStreamQuality)}&cid=${encodeURIComponent(webClientId || "")}`;
    if (startSec > 0.2) {
      url += `&start=${startSec.toFixed(2)}`;
    }
    const rgNeedsWebAudio = !isDesktopExclusiveUsbDeck() && computeReplayGainInfo(loadedWebTrackObj).needsWebAudioBoost;
    const webAudioAttached = !isDesktopExclusiveUsbDeck() && (
      (typeof peqProfile === "object" && peqProfile && peqProfile.enabled) ||
      peqAudioCtx !== null ||
      rgNeedsWebAudio
    );
    if (forceProxy || webAudioAttached) {
      url += `&proxy=1`;
    }
    return url;
  }

  function ensureSameOriginProxyForWebAudio() {
    if (!webPlayerMode || isDesktopExclusiveUsbDeck()) return;
    if (standbyTrackId && webAudioStandbyEl) {
      const sbSrc = webAudioStandbyEl.getAttribute("src") || "";
      if (sbSrc && sbSrc.includes("/api/stream/") && !sbSrc.includes("proxy=1")) {
        resetStandbyDeck();
      }
    }
    if (!webAudioEl || !loadedWebTrackId) return;
    const curSrc = webAudioEl.getAttribute("src") || "";
    if (!curSrc || !curSrc.includes("/api/stream/") || curSrc.includes("proxy=1")) return;
    const live = getWebAudioProgress();
    const resumeSec = live ? Math.max(0, live.pos) : 0;
    const wasPlaying = !webAudioEl.paused || Boolean(lastState?.playing);
    streamStartOffsetSec = 0;
    lastLocalSeekAt = Date.now();
    webAudioProxyFallbackTried = true;
    suspendListenClock();
    webAudioEl.src = buildWebStreamUrl(loadedWebTrackId, 0, true);
    pendingWebStartMs = pendingWebStartMs ?? (resumeSec > 0.3 ? Math.round(resumeSec * 1000) : null);
    if (wasPlaying) playWebDeck(loadedWebTrackId);
  }

  function setWebStreamQuality(qVal) {
    const clean = (qVal === "3" || qVal === "0" || qVal === "1" || qVal === "2") ? qVal : "3";
    if (clean === webStreamQuality) return;
    webStreamQuality = clean;
    try { localStorage.setItem(WEB_QUALITY_STORAGE_KEY, clean); } catch (_) {}
    warmedNextTrackKey = "";
    webAudioProxyFallbackTried = false;
    call("quality", { value: Number(clean) }).catch(() => {});

    const labelMap = {
      "3": "已切换：原盘直通 · 302 网盘直连（客户端直连网盘 CDN，不占服务器流量）",
      "0": "已切换：无损稳流 · 44.1/48kHz SoX 28-bit FLAC（服务端高精度重采样）",
      "1": "已切换：弱网畅听 · 320k AAC",
      "2": "已切换：极速省流 · 128k AAC",
    };
    toast(labelMap[clean] || "音质档位已切换", "i-check");

    if (webAudioEl && loadedWebTrackId) {
      const live = getWebAudioProgress();
      const resumePosSec = live ? live.pos : 0;
      const wasPlaying = !webAudioEl.paused;
      loadedWebTrackQuality = clean;
      streamStartOffsetSec = 0;
      suspendListenClock();
      webAudioEl.src = buildWebStreamUrl(loadedWebTrackId, 0);
      pendingWebStartMs = pendingWebStartMs ?? (resumePosSec > 0.5 ? Math.round(resumePosSec * 1000) : null);
      if (pendingWebStartMs !== null && webAudioEl.__usbDeck) seekWebAudioMs(pendingWebStartMs);
      if (wasPlaying) playWebDeck(loadedWebTrackId);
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

  function setWebPlaybackImmediate(play) {
    if (!webAudioEl || !loadedWebTrackId) return;
    autoplayBlockedTrackId = null;
    if (play) {
      if (webAudioEl.paused) playWebDeck(loadedWebTrackId);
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
      return { mult: 1.0, db: null, peak: 0, active: false, needsWebAudioBoost: false };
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
      return { mult: 1.0, db: null, peak: 0, active: false, needsWebAudioBoost: false };
    }
    // Convert ReplayGain dB to linear multiplier with true-peak safety cap: min(rgMult, 0.96 / rgPeak)
    let mult = Math.pow(10, Math.max(-18, Math.min(12, db)) / 20);
    if (peak > 0) {
      mult = Math.min(mult, 0.96 / peak);
    } else if (mult > 1.0) {
      // Without peak metadata, cap positive gain conservatively at +6 dB (2.0x)
      mult = Math.min(mult, 2.0);
    }
    mult = Math.max(0.12, Math.min(4.0, mult));
    const roundedDb = Math.round(db * 10) / 10;
    return {
      mult,
      db: roundedDb,
      peak,
      active: true,
      needsWebAudioBoost: roundedDb > 0.5 && mult > 1.0
    };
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
      const pName = peqAbBypassed ? "旁路" : (peqProfile?.enabled ? (peqFindPresetName(peqProfile.presetId) || "开") : "关");
      peqBtn.textContent = peqProfile?.enabled ? `PEQ: ${pName}` : "PEQ: 关";
      peqBtn.style.opacity = (peqProfile?.enabled && !peqAbBypassed) ? "1" : "0.62";
    }
    const hoBtn = $("btnHandoff");
    if (hoBtn) hoBtn.hidden = !webPlayerMode;
    if (typeof syncFsAudiophileControls === "function") syncFsAudiophileControls();
  }

  // ─── True Parametric Equalizer (PEQ, 1–20 Bands) + ReplayGain + Stereo Analyser ────
  const PEQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
  let peqAudioCtx = null;
  let peqRgGainNode = null;
  let peqPreampNode = null;
  let peqOutputTapNode = null;
  let peqFilterNodes = [];
  let peqAnalyserFft = null;
  let peqAnalyserL = null;
  let peqAnalyserR = null;
  let peqConnectedEls = new WeakSet();
  let peqPresets = [];
  let peqCategoryFilter = "all";
  let peqSearchQuery = "";
  let peqAbBypassed = false;
  let peqShowParams = false;
  let peqServerRecommendedPreampDb = null;
  let peqAiAutoMode = (() => { try { return localStorage.getItem("lr_peq_ai_auto") === "1"; } catch (_) { return false; } })();
  let peqBaseHeadphoneId = (() => { try { return localStorage.getItem("lr_peq_base_hp") || ""; } catch (_) { return ""; } })();
  const peqAiTrackCache = new Map();
  let peqAiTuning = false;

  function defaultPeqBandType(idx, total) {
    if (idx === 0) return "lowshelf";
    if (idx + 1 === total) return "highshelf";
    return "peaking";
  }

  function normalizePeqBandType(raw, idx, total) {
    const t = String(raw || "").trim().toLowerCase();
    if (t === "lowshelf" || t === "ls" || t === "lsc" || t === "lsq") return "lowshelf";
    if (t === "highshelf" || t === "hs" || t === "hsc" || t === "hsq") return "highshelf";
    if (t === "lowpass" || t === "lp" || t === "lpq") return "lowpass";
    if (t === "highpass" || t === "hp" || t === "hpq") return "highpass";
    if (t === "peaking" || t === "pk" || t === "peak") return "peaking";
    return defaultPeqBandType(idx, total);
  }

  function normalizePeqBands(rawBands) {
    const src = Array.isArray(rawBands) && rawBands.length ? rawBands.slice(0, 20) : PEQ_FREQS.map((f, i) => ({
      type: defaultPeqBandType(i, PEQ_FREQS.length),
      freq: f,
      gainDb: 0,
      q: 1.41,
    }));
    const total = src.length;
    return src.map((b, i) => {
      const defF = PEQ_FREQS[i] || 1000;
      const freq = Math.max(20, Math.min(20000, Number(b?.freq ?? defF) || defF));
      const gainDb = Math.max(-18, Math.min(18, Number(b?.gainDb ?? b?.gain ?? 0) || 0));
      const q = Math.max(0.1, Math.min(20, Number(b?.q ?? 1.41) || 1.41));
      return {
        type: normalizePeqBandType(b?.type, i, total),
        freq: Math.round(freq * 10) / 10,
        gainDb: Math.round(gainDb * 10) / 10,
        q: Math.round(q * 100) / 100,
      };
    });
  }

  function peqHasCustomBandParams(bands) {
    if (!Array.isArray(bands) || bands.length !== PEQ_FREQS.length) return true;
    return bands.some((b, i) =>
      Math.abs(Number(b.freq) - PEQ_FREQS[i]) > 0.5 ||
      Math.abs(Number(b.q || 1.41) - 1.41) > 0.05 ||
      normalizePeqBandType(b.type, i, bands.length) !== defaultPeqBandType(i, bands.length)
    );
  }

  // Exact RBJ Audio EQ Cookbook biquad magnitude response (matches server/src/services.rs)
  function evalPeqBandMagDb(filterType, fc, gainDb, q, freq, fs = 48000) {
    if (Math.abs(gainDb) < 1e-4 && (filterType === "peaking" || filterType === "lowshelf" || filterType === "highshelf")) {
      return 0;
    }
    const clampedFc = Math.max(10, Math.min(fs * 0.48, fc));
    const clampedQ = Math.max(0.1, Math.min(20, q));
    const w0 = (2 * Math.PI * clampedFc) / fs;
    const cw0 = Math.cos(w0);
    const sw0 = Math.sin(w0);
    const A = Math.pow(10, gainDb / 40);
    const alpha = sw0 / (2 * clampedQ);
    let b0, b1, b2, a0, a1, a2;
    if (filterType === "lowshelf") {
      const s = 2 * Math.sqrt(A) * alpha;
      b0 = A * ((A + 1) - (A - 1) * cw0 + s);
      b1 = 2 * A * ((A - 1) - (A + 1) * cw0);
      b2 = A * ((A + 1) - (A - 1) * cw0 - s);
      a0 = (A + 1) + (A - 1) * cw0 + s;
      a1 = -2 * ((A - 1) + (A + 1) * cw0);
      a2 = (A + 1) + (A - 1) * cw0 - s;
    } else if (filterType === "highshelf") {
      const s = 2 * Math.sqrt(A) * alpha;
      b0 = A * ((A + 1) + (A - 1) * cw0 + s);
      b1 = -2 * A * ((A - 1) + (A + 1) * cw0);
      b2 = A * ((A + 1) + (A - 1) * cw0 - s);
      a0 = (A + 1) - (A - 1) * cw0 + s;
      a1 = 2 * ((A - 1) - (A + 1) * cw0);
      a2 = (A + 1) - (A - 1) * cw0 - s;
    } else if (filterType === "lowpass") {
      const c = (1 - cw0) * 0.5;
      b0 = c; b1 = 1 - cw0; b2 = c;
      a0 = 1 + alpha; a1 = -2 * cw0; a2 = 1 - alpha;
    } else if (filterType === "highpass") {
      const c = (1 + cw0) * 0.5;
      b0 = c; b1 = -(1 + cw0); b2 = c;
      a0 = 1 + alpha; a1 = -2 * cw0; a2 = 1 - alpha;
    } else {
      b0 = 1 + alpha * A;
      b1 = -2 * cw0;
      b2 = 1 - alpha * A;
      a0 = 1 + alpha / A;
      a1 = -2 * cw0;
      a2 = 1 - alpha / A;
    }
    const w = (2 * Math.PI * freq) / fs;
    const cw = Math.cos(w);
    const sw = Math.sin(w);
    const c2w = Math.cos(2 * w);
    const s2w = Math.sin(2 * w);
    const numRe = b0 + b1 * cw + b2 * c2w;
    const numIm = -(b1 * sw + b2 * s2w);
    const denRe = a0 + a1 * cw + a2 * c2w;
    const denIm = -(a1 * sw + a2 * s2w);
    const mag2 = (numRe * numRe + numIm * numIm) / Math.max(1e-18, denRe * denRe + denIm * denIm);
    return 10 * Math.log10(Math.max(1e-18, mag2));
  }

  function computePeqPeakDb(bands) {
    const norm = normalizePeqBands(bands);
    if (!norm.length) return 0;
    let maxDb = 0;
    const steps = 180;
    const logMin = Math.log(20);
    const logMax = Math.log(20000);
    for (let s = 0; s <= steps; s++) {
      const freq = Math.exp(logMin + ((logMax - logMin) * s) / steps);
      let sum = 0;
      for (const b of norm) {
        sum += evalPeqBandMagDb(b.type, b.freq, b.gainDb, b.q, freq, 48000);
      }
      if (sum > maxDb) maxDb = sum;
    }
    return Math.round(maxDb * 10) / 10;
  }

  function computeRecommendedPreampDb(bands) {
    const peak = computePeqPeakDb(bands);
    return Math.max(-18, Math.min(0, Math.round((-peak - 0.2) * 10) / 10));
  }

  let peqProfile = {
    enabled: false,
    presetId: "flat",
    preampDb: 0,
    bands: normalizePeqBands(null),
    customPresets: [],
    aiStyle: "",
    aiReason: "",
    aiBaseHeadphoneId: "",
  };

  function peqFindPresetName(id) {
    if (id === "ai_smart") {
      const s = String(peqProfile.aiStyle || "").replace(/^AI\s*/i, "").trim();
      return s ? `AI·${s.slice(0, 5)}` : "AI智能";
    }
    const all = [...(peqPresets || []), ...(peqProfile.customPresets || [])];
    const hit = all.find(p => p.id === id);
    if (!hit) return id === "custom" ? "自定义" : "";
    return String(hit.name || "").split("(")[0].trim().slice(0, 8);
  }

  async function triggerWebAiPeqTune(trackObj, preference = "", silent = false) {
    const tr = trackObj || loadedWebTrackObj || lastState?.track || null;
    const pref = String(preference || "").trim();
    const baseHp = peqBaseHeadphoneId || (peqProfile.presetId === "ai_smart" ? (peqProfile.aiBaseHeadphoneId || "") : peqProfile.presetId) || "flat";
    const cacheKey = `${tr?.id || "none"}|${baseHp}|${pref}`;
    if (!pref && peqAiTrackCache.has(cacheKey)) {
      const cached = peqAiTrackCache.get(cacheKey);
      peqProfile = { ...peqProfile, ...cached };
      applyWebPeqNodes();
      if ($("peqModal") && !$("peqModal").hidden) renderPeqModal();
      return;
    }
    if (peqAiTuning && silent) return;
    peqAiTuning = true;
    const btn = $("btnPeqAiTune");
    if (btn && !silent) { btn.disabled = true; btn.textContent = "AI 调音中…"; }
    try {
      const res = await call("peq", {
        action: "ai-tune",
        headphoneId: baseHp,
        title: tr?.origTitle || tr?.title || "",
        artist: tr?.origArtist || tr?.artist || "",
        album: tr?.origAlbum || tr?.album || "",
        genre: tr?.genre || "",
        classical: !!tr?.classical,
        preference: pref,
      });
      if (res?.presets) peqPresets = res.presets;
      if (typeof res?.recommendedPreampDb === "number") peqServerRecommendedPreampDb = res.recommendedPreampDb;
      if (res?.profile) {
        peqProfile = { ...peqProfile, ...res.profile, bands: normalizePeqBands(res.profile.bands) };
        if (res.profile.aiBaseHeadphoneId) {
          peqBaseHeadphoneId = res.profile.aiBaseHeadphoneId;
          try { localStorage.setItem("lr_peq_base_hp", peqBaseHeadphoneId); } catch (_) {}
        }
        if (!pref) {
          if (peqAiTrackCache.size > 40) peqAiTrackCache.clear();
          peqAiTrackCache.set(cacheKey, {
            enabled: peqProfile.enabled,
            presetId: peqProfile.presetId,
            preampDb: peqProfile.preampDb,
            bands: peqProfile.bands,
            aiStyle: peqProfile.aiStyle,
            aiReason: peqProfile.aiReason,
            aiBaseHeadphoneId: peqProfile.aiBaseHeadphoneId,
          });
        }
        applyWebPeqNodes();
        if ($("peqModal") && !$("peqModal").hidden) renderPeqModal();
        if (!silent) {
          const style = res?.ai?.style || peqProfile.aiStyle || "AI 智能调音";
          toast(`✨ 已应用「${style}」`, "i-sparkles");
        }
      }
    } catch (err) {
      if (!silent) toast(`AI 智能调音失败：${err.message}`, "i-trash");
    } finally {
      peqAiTuning = false;
      if (btn && !silent) { btn.disabled = false; btn.textContent = "✨ AI 智能匹配"; }
    }
  }

  function rebuildWebPeqFilterChain() {
    if (!peqAudioCtx || !peqPreampNode || !peqOutputTapNode) return;
    try { peqPreampNode.disconnect(); } catch (_) {}
    for (const node of peqFilterNodes) {
      try { node.disconnect(); } catch (_) {}
    }
    const bands = normalizePeqBands(peqProfile.bands);
    peqFilterNodes = bands.map(b => {
      const bq = peqAudioCtx.createBiquadFilter();
      bq.type = b.type;
      bq.frequency.value = b.freq;
      bq.Q.value = b.q;
      bq.gain.value = 0;
      return bq;
    });
    let prev = peqPreampNode;
    for (const node of peqFilterNodes) {
      prev.connect(node);
      prev = node;
    }
    prev.connect(peqOutputTapNode);
  }

  function ensureWebPeqGraph(forceAttach = false) {
    if (!forceAttach && !peqProfile.enabled) return;
    if (isDesktopExclusiveUsbDeck()) return;
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    try {
      const wasUnattached = !peqAudioCtx;
      if (!peqAudioCtx) {
        peqAudioCtx = new AC();
        peqRgGainNode = peqAudioCtx.createGain();
        peqRgGainNode.gain.value = 1.0;
        peqPreampNode = peqAudioCtx.createGain();
        peqPreampNode.gain.value = 1.0;
        peqOutputTapNode = peqAudioCtx.createGain();
        peqOutputTapNode.gain.value = 1.0;
        peqRgGainNode.connect(peqPreampNode);
        rebuildWebPeqFilterChain();
        // Tap stereo L/R + FFT analysers for Hi-Fi VU Meter & Spectrum Visualizer
        try {
          peqAnalyserFft = peqAudioCtx.createAnalyser();
          peqAnalyserFft.fftSize = 256;
          peqAnalyserFft.smoothingTimeConstant = 0.78;
          const splitter = peqAudioCtx.createChannelSplitter(2);
          peqAnalyserL = peqAudioCtx.createAnalyser();
          peqAnalyserR = peqAudioCtx.createAnalyser();
          peqAnalyserL.fftSize = 256;
          peqAnalyserR.fftSize = 256;
          peqOutputTapNode.connect(peqAnalyserFft);
          peqOutputTapNode.connect(splitter);
          splitter.connect(peqAnalyserL, 0);
          splitter.connect(peqAnalyserR, 1);
        } catch (_) {}
        peqOutputTapNode.connect(peqAudioCtx.destination);
      }
      if (peqAudioCtx.state === "suspended") {
        peqAudioCtx.resume().catch(() => {});
      }
      for (const el of [webAudioDeckA, webAudioDeckB]) {
        if (el && !el.__usbDeck && !peqConnectedEls.has(el)) {
          try {
            const src = peqAudioCtx.createMediaElementSource(el);
            src.connect(peqRgGainNode);
            peqConnectedEls.add(el);
          } catch (_) {}
        }
      }
      // Prevent 302 cross-origin CORS taint silence when attaching WebAudio mid-track
      if (wasUnattached || peqProfile.enabled) {
        ensureSameOriginProxyForWebAudio();
      }
    } catch (_) {}
  }

  function applyWebPeqNodes() {
    peqProfile.bands = normalizePeqBands(peqProfile.bands);
    if (peqProfile.enabled) ensureWebPeqGraph(false);
    if (!peqAudioCtx || !peqPreampNode || !peqOutputTapNode) {
      renderPeqCurveSvg();
      syncAudiophileControlButtons();
      return;
    }
    if (peqFilterNodes.length !== peqProfile.bands.length) {
      rebuildWebPeqFilterChain();
    }
    const effectiveOn = Boolean(peqProfile.enabled && !peqAbBypassed);
    const now = peqAudioCtx.currentTime;
    const preDb = effectiveOn ? Number(peqProfile.preampDb || 0) : 0;
    const preGain = Math.pow(10, preDb / 20);
    peqPreampNode.gain.setTargetAtTime(preGain, now, 0.02);
    peqFilterNodes.forEach((node, idx) => {
      const b = peqProfile.bands[idx] || { type: "peaking", freq: 1000, gainDb: 0, q: 1.41 };
      if (node.type !== b.type) node.type = b.type;
      node.frequency.setTargetAtTime(Math.max(20, Math.min(20000, Number(b.freq || 1000))), now, 0.02);
      node.Q.setTargetAtTime(Math.max(0.1, Math.min(20, Number(b.q || 1.41))), now, 0.02);
      node.gain.setTargetAtTime(effectiveOn ? Number(b.gainDb || 0) : 0, now, 0.02);
    });
    renderPeqCurveSvg();
    syncAudiophileControlButtons();
  }

  function renderPeqCurveSvg() {
    const svg = $("peqCurveSvg");
    const badge = $("peqPeakBadge");
    const bands = normalizePeqBands(peqProfile.bands);
    const preampDb = Number(peqProfile.preampDb || 0);
    const rawPeak = computePeqPeakDb(bands);
    const effPeak = Math.round((rawPeak + preampDb) * 10) / 10;
    const effectiveOn = Boolean(peqProfile.enabled && !peqAbBypassed);
    const isClipping = effectiveOn && effPeak > 0.1;

    if (badge) {
      badge.classList.toggle("is-clip", isClipping);
      badge.classList.toggle("is-bypass", !effectiveOn);
      if (peqAbBypassed) {
        badge.textContent = "B · 直通对比中 (BYPASS)";
      } else if (!peqProfile.enabled) {
        badge.textContent = "PEQ 已关闭（直通）";
      } else if (isClipping) {
        badge.textContent = `⚠ 峰值 +${effPeak.toFixed(1)} dB（建议点 Auto Preamp）`;
      } else {
        badge.textContent = `峰值 ${effPeak >= 0 ? "+" : ""}${effPeak.toFixed(1)} dB · 安全余量`;
      }
    }

    if (!svg) return;
    const W = 600, H = 156;
    const padL = 34, padR = 14, padT = 14, padB = 24;
    const plotW = W - padL - padR;
    const plotH = H - padT - padB;
    const minDb = -15, maxDb = 15;
    const logMin = Math.log(20), logMax = Math.log(20000);
    const xOf = f => padL + plotW * ((Math.log(Math.max(20, Math.min(20000, f))) - logMin) / (logMax - logMin));
    const yOf = db => padT + plotH * ((maxDb - Math.max(minDb, Math.min(maxDb, db))) / (maxDb - minDb));
    const yZero = yOf(0);

    const gridFreqs = [
      [20, "20"], [50, "50"], [100, "100"], [200, "200"], [500, "500"],
      [1000, "1k"], [2000, "2k"], [5000, "5k"], [10000, "10k"], [20000, "20k"]
    ];
    const gridDbs = [12, 6, 0, -6, -12];

    const parts = [];
    // Danger zone above 0 dB (subtle red tint)
    parts.push(`<rect x="${padL}" y="${padT}" width="${plotW}" height="${Math.max(0, yZero - padT).toFixed(1)}" fill="rgba(239,68,68,0.045)"/>`);

    // Horizontal dB lines
    for (const db of gridDbs) {
      const y = yOf(db).toFixed(1);
      const isZero = db === 0;
      parts.push(`<line x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}" stroke="${isZero ? "rgba(255,255,255,0.28)" : "rgba(255,255,255,0.08)"}" stroke-width="${isZero ? 1.2 : 1}"${isZero ? "" : ' stroke-dasharray="3 3"'}/>`);
      parts.push(`<text x="${padL - 5}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" fill="currentColor" opacity="${isZero ? "0.75" : "0.45"}" font-size="9.5" font-family="monospace">${db > 0 ? `+${db}` : db}</text>`);
    }

    // Vertical log-frequency lines
    for (const [f, lbl] of gridFreqs) {
      const x = xOf(f).toFixed(1);
      parts.push(`<line x1="${x}" y1="${padT}" x2="${x}" y2="${H - padB}" stroke="rgba(255,255,255,0.07)" stroke-width="1"/>`);
      parts.push(`<text x="${x}" y="${H - 7}" text-anchor="middle" fill="currentColor" opacity="0.5" font-size="9.5" font-family="monospace">${lbl}</text>`);
    }

    // Evaluate frequency response across 120 log-spaced points
    const samples = 120;
    const rawPts = [];
    const effPts = [];
    for (let s = 0; s <= samples; s++) {
      const freq = Math.exp(logMin + ((logMax - logMin) * s) / samples);
      let sum = 0;
      for (const b of bands) {
        sum += evalPeqBandMagDb(b.type, b.freq, b.gainDb, b.q, freq, 48000);
      }
      const x = xOf(freq).toFixed(1);
      rawPts.push(`${x},${yOf(sum).toFixed(1)}`);
      effPts.push(`${x},${yOf(sum + preampDb).toFixed(1)}`);
    }

    const strokeColor = !effectiveOn ? "rgba(154,163,178,0.55)" : (isClipping ? "#ef4444" : "#d4a359");
    const fillColor = !effectiveOn ? "rgba(154,163,178,0.08)" : (isClipping ? "rgba(239,68,68,0.16)" : "rgba(212,163,89,0.18)");

    if (Math.abs(preampDb) >= 0.05 && effectiveOn) {
      parts.push(`<polyline fill="none" stroke="rgba(148,163,184,0.35)" stroke-width="1.2" stroke-dasharray="4 3" points="${rawPts.join(" ")}"/>`);
    }
    const areaPath = `M ${padL},${yZero.toFixed(1)} L ${effPts.join(" L ")} L ${(W - padR).toFixed(1)},${yZero.toFixed(1)} Z`;
    parts.push(`<path d="${areaPath}" fill="${fillColor}"/>`);
    parts.push(`<polyline fill="none" stroke="${strokeColor}" stroke-width="2.1" stroke-linejoin="round"${!effectiveOn ? ' stroke-dasharray="5 4"' : ""} points="${effPts.join(" ")}"/>`);

    // Band control dots
    bands.forEach((b, i) => {
      const cx = xOf(b.freq).toFixed(1);
      const cy = yOf(b.gainDb + preampDb).toFixed(1);
      const activeDot = Math.abs(b.gainDb) >= 0.05;
      parts.push(`<circle cx="${cx}" cy="${cy}" r="${activeDot ? 3.5 : 2.3}" fill="${strokeColor}" opacity="${effectiveOn ? (activeDot ? 0.95 : 0.5) : 0.35}"><title>#${i + 1} ${b.type.toUpperCase()} ${b.freq}Hz ${b.gainDb > 0 ? "+" : ""}${b.gainDb}dB Q=${b.q}</title></circle>`);
    });

    if (peqAbBypassed) {
      parts.push(`<text x="${(W / 2).toFixed(1)}" y="${(padT + 22).toFixed(1)}" text-anchor="middle" fill="#eab308" font-size="11" font-weight="700" letter-spacing="0.12em">A/B BYPASS · 原始直通</text>`);
    }

    svg.innerHTML = parts.join("");
  }

  function renderPeqModal() {
    peqProfile.bands = normalizePeqBands(peqProfile.bands);
    const toggle = $("peqEnableToggle");
    if (toggle) toggle.checked = !!peqProfile.enabled;
    const abBtn = $("btnPeqAbBypass");
    if (abBtn) {
      abBtn.classList.toggle("active", peqAbBypassed);
      abBtn.textContent = peqAbBypassed ? "B · 直通 (切回 EQ)" : "A/B 对比: EQ";
      abBtn.disabled = !peqProfile.enabled;
    }
    const paramBtn = $("btnPeqToggleParams");
    if (paramBtn) {
      paramBtn.classList.toggle("active", peqShowParams);
      paramBtn.textContent = peqShowParams ? "收起 Type/Hz/Q" : "展开 Type/Hz/Q";
    }
    const preSlider = $("peqPreampSlider");
    const preVal = $("peqPreampVal");
    const preDb = Number(peqProfile.preampDb || 0);
    if (preSlider) preSlider.value = String(preDb);
    if (preVal) preVal.textContent = `${preDb > 0 ? "+" : ""}${preDb.toFixed(1)} dB`;

    const pills = $("peqPresetPills");
    const descEl = $("peqPresetDesc");
    const allPresets = [
      ...(peqPresets || []),
      ...(peqProfile.customPresets || []).map(p => ({ ...p, category: "custom" })),
    ];
    const activeP = allPresets.find(p => p.id === peqProfile.presetId);
    if (descEl) {
      if (peqProfile.presetId === "ai_smart") {
        descEl.textContent = `✨ ${peqProfile.aiStyle || "AI 智能调音"}${peqBaseHeadphoneId ? ` · 耳机基准：${peqFindPresetName(peqBaseHeadphoneId) || peqBaseHeadphoneId}` : ""}`;
      } else if (activeP) {
        descEl.textContent = activeP.desc || `${peqProfile.bands.length} 段参数均衡曲线`;
      } else {
        descEl.textContent = `自定义 ${peqProfile.bands.length} 段参数均衡曲线`;
      }
    }
    const aiAutoEl = $("peqAiAutoToggle");
    if (aiAutoEl) aiAutoEl.checked = !!peqAiAutoMode;
    const aiReasonEl = $("peqAiReason");
    if (aiReasonEl) {
      if (peqProfile.presetId === "ai_smart" && peqProfile.aiReason) {
        aiReasonEl.style.display = "block";
        aiReasonEl.textContent = `✨ ${peqProfile.aiStyle || "AI 智能调音"}：${peqProfile.aiReason}`;
      } else {
        aiReasonEl.style.display = "none";
      }
    }
    if (pills) {
      pills.replaceChildren();
      // Category filter tabs + quick headphone search bar
      const toolbar = document.createElement("div");
      toolbar.style.cssText = "width:100%;display:flex;align-items:center;gap:6px;flex-wrap:wrap;margin-bottom:6px;";
      const cats = [
        { id: "all", label: "全部" },
        { id: "over-ear", label: "头戴大耳" },
        { id: "iem", label: "入耳耳塞" },
        { id: "basic", label: "常见曲风" },
        { id: "custom", label: "我的预设" },
      ];
      cats.forEach(c => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = peqCategoryFilter === c.id ? "subtle" : "ghost";
        b.style.cssText = "padding:3px 9px;font-size:11.5px;" + (peqCategoryFilter === c.id ? "border-color:var(--accent);color:var(--accent);" : "");
        b.textContent = c.label;
        b.onclick = () => { peqCategoryFilter = c.id; renderPeqModal(); };
        toolbar.appendChild(b);
      });
      const qInp = document.createElement("input");
      qInp.type = "search";
      qInp.placeholder = "搜索型号/曲风 (HD490 / Rockies / 摇滚 / 爵士)…";
      qInp.value = peqSearchQuery;
      qInp.style.cssText = "flex:1;min-width:150px;padding:4px 9px;font-size:11.5px;";
      qInp.oninput = () => { peqSearchQuery = qInp.value; renderPeqModal(); };
      toolbar.appendChild(qInp);
      pills.appendChild(toolbar);

      const qLow = peqSearchQuery.trim().toLowerCase();
      const filtered = allPresets.filter(p => {
        const cat = p.category || "basic";
        if (peqCategoryFilter !== "all" && cat !== peqCategoryFilter) return false;
        if (qLow && !(`${p.name || ""} ${p.desc || ""} ${p.id || ""}`).toLowerCase().includes(qLow)) return false;
        return true;
      });
      if (!filtered.length) {
        const empty = document.createElement("span");
        empty.style.cssText = "font-size:12px;color:var(--muted);padding:4px 0;";
        empty.textContent = "未匹配到耳机曲线，可手动调节下方滑杆或导入 AutoEQ .txt 曲线。";
        pills.appendChild(empty);
      }
      filtered.forEach(p => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = p.id === peqProfile.presetId ? "primary" : "ghost";
        btn.style.cssText = "padding:4px 10px;font-size:12px;";
        btn.textContent = p.name;
        btn.title = p.desc || "";
        btn.addEventListener("click", () => {
          peqProfile.presetId = p.id;
          peqProfile.preampDb = Number(p.preampDb || 0);
          peqServerRecommendedPreampDb = null;
          peqAbBypassed = false;
          if (Array.isArray(p.bands) && p.bands.length) {
            peqProfile.bands = normalizePeqBands(p.bands);
            if (peqHasCustomBandParams(peqProfile.bands)) peqShowParams = true;
          } else {
            peqProfile.bands = normalizePeqBands(PEQ_FREQS.map((f, i) => ({
              type: defaultPeqBandType(i, PEQ_FREQS.length),
              freq: f,
              gainDb: Number((p.gains || [])[i] || 0),
              q: 1.41,
            })));
          }
          if (p.category === "over-ear" || p.category === "iem" || p.id === "flat") {
            peqBaseHeadphoneId = p.id;
            try { localStorage.setItem("lr_peq_base_hp", peqBaseHeadphoneId); } catch (_) {}
          }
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
        col.className = "peq-band-col";
        const valEl = document.createElement("span");
        valEl.className = "peq-band-gain";
        const g = Number(b.gainDb || 0);
        valEl.textContent = `${g > 0 ? "+" : ""}${g.toFixed(1)}`;
        const slider = document.createElement("input");
        slider.type = "range";
        slider.min = "-15";
        slider.max = "15";
        slider.step = "0.1";
        slider.value = String(g);
        slider.className = "peq-band-slider";
        slider.addEventListener("input", () => {
          const nv = Math.round((parseFloat(slider.value) || 0) * 10) / 10;
          peqProfile.bands[idx].gainDb = nv;
          peqProfile.presetId = "custom";
          peqProfile.enabled = true;
          peqAbBypassed = false;
          peqServerRecommendedPreampDb = null;
          valEl.textContent = `${nv > 0 ? "+" : ""}${nv.toFixed(1)}`;
          if ($("peqEnableToggle")) $("peqEnableToggle").checked = true;
          if ($("btnPeqAbBypass")) {
            $("btnPeqAbBypass").disabled = false;
            $("btnPeqAbBypass").classList.remove("active");
            $("btnPeqAbBypass").textContent = "A/B 对比: EQ";
          }
          applyWebPeqNodes();
        });
        const fEl = document.createElement("span");
        fEl.className = "peq-band-freq";
        const fVal = Number(b.freq || 1000);
        fEl.textContent = fVal >= 1000 ? `${(fVal / 1000).toFixed(fVal % 1000 === 0 ? 0 : 1)}k` : `${Math.round(fVal)}`;
        col.append(valEl, slider, fEl);

        if (peqShowParams) {
          const paramsBox = document.createElement("div");
          paramsBox.className = "peq-band-params";
          const typeSel = document.createElement("select");
          typeSel.className = "peq-param-input";
          typeSel.title = "滤波器类型 (PK 峰值 / LS 低架 / HS 高架)";
          [["peaking", "PK"], ["lowshelf", "LS"], ["highshelf", "HS"]].forEach(([val, lbl]) => {
            typeSel.add(new Option(lbl, val, false, b.type === val));
          });
          typeSel.addEventListener("change", () => {
            peqProfile.bands[idx].type = typeSel.value;
            peqProfile.presetId = "custom";
            peqServerRecommendedPreampDb = null;
            applyWebPeqNodes();
          });

          const freqInp = document.createElement("input");
          freqInp.type = "number";
          freqInp.className = "peq-param-input";
          freqInp.min = "20";
          freqInp.max = "20000";
          freqInp.step = "1";
          freqInp.value = String(Math.round(fVal));
          freqInp.title = "中心频率 Fc (20–20000 Hz)";
          freqInp.addEventListener("change", () => {
            const nf = Math.max(20, Math.min(20000, parseFloat(freqInp.value) || fVal));
            peqProfile.bands[idx].freq = Math.round(nf * 10) / 10;
            freqInp.value = String(Math.round(nf));
            fEl.textContent = nf >= 1000 ? `${(nf / 1000).toFixed(nf % 1000 === 0 ? 0 : 1)}k` : `${Math.round(nf)}`;
            peqProfile.presetId = "custom";
            peqServerRecommendedPreampDb = null;
            applyWebPeqNodes();
          });

          const qInp = document.createElement("input");
          qInp.type = "number";
          qInp.className = "peq-param-input";
          qInp.min = "0.1";
          qInp.max = "20";
          qInp.step = "0.05";
          qInp.value = String(Number(b.q || 1.41).toFixed(2));
          qInp.title = "品质因数 Q (0.1–20)";
          qInp.addEventListener("change", () => {
            const nq = Math.max(0.1, Math.min(20, parseFloat(qInp.value) || 1.41));
            peqProfile.bands[idx].q = Math.round(nq * 100) / 100;
            qInp.value = peqProfile.bands[idx].q.toFixed(2);
            peqProfile.presetId = "custom";
            peqServerRecommendedPreampDb = null;
            applyWebPeqNodes();
          });

          paramsBox.append(typeSel, freqInp, qInp);
          col.appendChild(paramsBox);
        }

        grid.appendChild(col);
      });
    }
    renderPeqCurveSvg();
  }

  async function loadCloudPeqProfile(openModal = false) {
    try {
      const res = await call("peq", { action: "get" });
      if (res?.presets) peqPresets = res.presets;
      if (typeof res?.recommendedPreampDb === "number") peqServerRecommendedPreampDb = res.recommendedPreampDb;
      if (res?.profile) {
        peqProfile = { ...peqProfile, ...res.profile, bands: normalizePeqBands(res.profile.bands) };
        if (peqHasCustomBandParams(peqProfile.bands)) peqShowParams = true;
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
    const rgKey = `${replayGainMode}:${rg.db}:${rg.mult.toFixed(3)}:${loadedWebTrackId || ""}`;
    if (!force && rounded === lastAppliedAudioVol && rgKey === lastAppliedRgKey) return;
    lastAppliedAudioVol = rounded;
    lastAppliedRgKey = rgKey;

    // When positive ReplayGain > +0.5 dB on a quiet track (or WebAudio graph is already attached),
    // route ReplayGain through WebAudio GainNode with true-peak cap instead of clipping at HTMLMediaElement.volume <= 1.0
    if (rg.active && rg.needsWebAudioBoost && !isDesktopExclusiveUsbDeck()) {
      ensureWebPeqGraph(true);
    }

    const baseVol = Math.max(0, Math.min(1, (rounded / 100) * 0.93));
    if (peqAudioCtx && peqRgGainNode && peqConnectedEls.has(webAudioEl) && !isDesktopExclusiveUsbDeck()) {
      const rgTarget = rg.active ? rg.mult : 1.0;
      try {
        peqRgGainNode.gain.setTargetAtTime(rgTarget, peqAudioCtx.currentTime, 0.02);
      } catch (_) {
        peqRgGainNode.gain.value = rgTarget;
      }
      webAudioEl.volume = baseVol;
    } else {
      if (peqAudioCtx && peqRgGainNode) {
        try { peqRgGainNode.gain.setTargetAtTime(1.0, peqAudioCtx.currentTime, 0.02); } catch (_) {}
      }
      webAudioEl.volume = Math.max(0, Math.min(1, baseVol * rg.mult));
    }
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

  function clearWebDecks() {
    finishWebListen();
    pendingWebStartMs = null;
    if (loadedWebTrackId === null) return;
    loadedWebTrackId = null;
    loadedWebTrackObj = null;
    loadedWebTrackQuality = "";
    streamStartOffsetSec = 0;
    warmedNextTrackKey = "";
    stopActiveCrossfade();
    resetStandbyDeck();
    webAudioEl.pause();
    webAudioEl.removeAttribute("src");
    webAudioEl.load();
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
    suspendListenClock();
    pendingWebStartMs = null;
    lastLocalSeekAt = Date.now();
    const targetSec = Math.max(0, ms / 1000);
    const relTarget = targetSec - streamStartOffsetSec;
    if (relTarget >= 0 && (webAudioEl.readyState < 1 || isTargetWithinSeekable(webAudioEl, relTarget))) {
      try {
        webAudioEl.currentTime = relTarget;
        // USB decks apply the new position synchronously without a seeking event.
        anchorListenClock(webAudioEl);
        return;
      } catch (_) {}
    }
    // Live FFmpeg stream (uncached Hi-Res q=0 / DSD): seek cleanly via server ?start= offset
    const shouldPlay = !webAudioEl.paused || Boolean(lastState?.playing);
    streamStartOffsetSec = targetSec;
    webAudioEl.src = buildWebStreamUrl(loadedWebTrackId, targetSec);
    if (shouldPlay) playWebDeck(loadedWebTrackId);
  }

  // Send the revision actually applied by this deck. An old timer or an ended
  // event must not undo a newer remote seek, even if it targets the same song.
  function syncWebDeckState(trackId, changes) {
    return fetchJson("/api/control", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ op: "client-sync", trackId, remoteSeekRevision: appliedRemoteSeekRevision, ...changes }),
    });
  }

  // Only the active audio deck can accrue listening time. The transport clock
  // also moves while waiting for a stream, and can jump on seek or transfer.
  let webListen = null;

  function listenUuid() {
    if (globalThis.crypto?.randomUUID) return crypto.randomUUID();
    // Plain HTTP on a LAN only exposes getRandomValues.
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    return Array.from(bytes, (v, i) => ([4, 6, 8, 10].includes(i) ? "-" : "") + v.toString(16).padStart(2, "0")).join("");
  }

  function selectWebListen(track, revision, username, playIntent) {
    const owner = (username || webAuthUsername).trim().toLowerCase();
    // Only the server knows which command selected a remote receiver's
    // current song. Never infer intent from the receiver's active screen.
    const intent = ["manual", "search", "replay", "auto"].includes(playIntent) ? playIntent : undefined;
    const s = webListen;
    if (s && (s.account !== key || s.owner !== owner)) webListen = null;
    if (webListen && s.track.id === track.id &&
        (s.revision == null || revision == null || s.revision === revision)) {
      // The gapless deck can be playing before its server reply arrives.
      s.revision = revision ?? s.revision;
      if (!s.intent) s.intent = intent;
      s.track = track;
      return;
    }
    finishWebListen();
    webListen = {
      account: key, owner, track, revision, intent, sample: null, radioSession: lastState?.radioSession,
      playedMs: 0, sentMs: 0, playedAt: 0, playId: null,
    };
    if (loadedWebTrackId === track.id) anchorListenClock(webAudioEl);
  }

  function anchorListenClock(deck) {
    if (!webListen || deck !== webAudioEl) return;
    webListen.sample = (!deck.paused && !deck.ended && !deck.seeking && pendingWebStartMs === null)
      ? { time: performance.now(), pos: deck.currentTime, rate: deck.__usbDeck ? 1 : (deck.playbackRate || 1) }
      : null;
  }

  const webRecommendationShelves = new Set([
    "mix", "familiar", "explore", "frequent", "rediscover", "memories", "daily", "repeat", "gems",
    "newPicks", "night", "hifi", "oldAlbums", "now", "rising", "forYou", "fromTrack", "radio"
  ]);

  function webRecommendation(track) {
    const { recSection, recBucket, recBatch } = track;
    if (Number(track.id) < 0 && webRecommendationShelves.has(recSection) &&
        ["familiar", "rediscover", "explore"].includes(recBucket) &&
        typeof recBatch === "string" && /^[A-Za-z0-9_-]{1,128}$/.test(recBatch)) {
      return { recSection, recBucket, recBatch };
    }
  }

  function prepareWebSkip(op, fields) {
    const selected = op === "library" && (fields.action === "play-list" ||
      (fields.action === "song" && (!fields.mode || fields.mode === "play")));
    if (!selected && op !== "next" && op !== "previous" && !(op === "play" && fields.index != null)) return;
    const s = webListen;
    const audible = () => s && s === webListen && s.track.id === loadedWebTrackId &&
      Number(s.track.id) < 0 && webAudioEl && !webAudioEl.paused && !webAudioEl.ended &&
      !webAudioEl.seeking && pendingWebStartMs === null && !gaplessSwitching;
    if (!audible()) return;
    return state => {
      const next = state.nowPlaying || state.queue?.[state.index];
      if (!next?.id || Number(next.id) === Number(s.track.id) || !audible()) return;
      if (state.username && s.owner !== state.username.trim().toLowerCase()) return;
      sampleWebListen(webAudioEl, true, true);
    };
  }

  function sampleWebListen(deck, flush = false, skip = false) {
    const s = webListen;
    if (!s || deck !== webAudioEl || s.track.id !== loadedWebTrackId || central || !webPlayerMode) return;
    if (s.account !== key || (!key && !webAuthOk) || (webAuthUsername && s.owner !== webAuthUsername.trim().toLowerCase())) {
      webListen = null;
      return;
    }
    const prev = s.sample;
    if (prev && !deck.seeking && pendingWebStartMs === null) {
      const elapsed = performance.now() - prev.time;
      const advanced = 1000 * (deck.currentTime - prev.pos) / prev.rate;
      // Accept delayed background events and small audio clock jitter, but
      // reject discontinuities (including seek acknowledgements from USB).
      if (advanced > 0 && advanced <= elapsed + 500) {
        if (!s.playedAt) s.playedAt = Math.floor((Date.now() - advanced) / 1000);
        s.playedMs += advanced;
        s.progressed = true;
      } else if (advanced !== 0) {
        s.progressed = false;
      }
    }
    anchorListenClock(deck);
    const playedMs = Math.round(s.playedMs);
    // An ended event can follow a checkpoint at exactly the final millisecond.
    // Update that same play once. A seek directly to EOF is not a natural finish.
    const ended = deck.ended && s.progressed && !deck.seeking && pendingWebStartMs === null;
    if (playedMs < (skip ? 1 : 3000) || s.sentSkip || (s.sentEnded && !s.retry)) return;
    if (playedMs <= s.sentMs && !ended && !skip && !(flush && s.retry)) return;
    const durationMs = (streamStartOffsetSec === 0 && Number.isFinite(deck.duration) && deck.duration > 0)
      ? Math.round(deck.duration * 1000) : Math.round((s.track.duration || 0) * 1000);
    const threshold = durationMs > 0 ? Math.min(durationMs / 2, 30000) : 30000;
    // Keep the old half-song/30 s checkpoint for earlier servers. A long
    // piece also needs a checkpoint when its longer learning threshold is met.
    const longThreshold = Math.min(120000, Math.ceil(durationMs / 10));
    if (!flush && !ended && s.sentMs && playedMs - s.sentMs < 30000 &&
        !(s.sentMs < threshold && playedMs >= threshold) &&
        !(longThreshold > 30000 && s.sentMs < longThreshold && playedMs >= longThreshold)) return;
    const trackId = Number(s.track.id);
    if (!Number.isSafeInteger(trackId) || !trackId || !globalThis.crypto?.getRandomValues) return;
    if (!s.playId) s.playId = listenUuid();
    s.sentMs = playedMs;
    if (ended) s.sentEnded = true;
    if (skip && !ended) s.sentSkip = true;
    s.retry = false;
    const body = {
      op: "listening-stats", action: "record", trackId, durationMs, playedMs,
      device: window.listeningRoomDesktop?.isDesktop ? "desktop" : "web",
      playId: s.playId, playedAt: s.playedAt, expectedUsername: s.owner,
      utcOffset: -new Date(s.playedAt * 1000).getTimezoneOffset(),
    };
    if (s.intent) body.intent = s.intent;
    if (ended) body.ended = true;
    if (s.sentSkip) body.endReason = "skip";
    if (trackId < 0) Object.assign(body, webRecommendation(s.track));
    if (trackId < 0 && s.radioSession && typeof noteRadioListen === "function") noteRadioListen(s, body);
    if (trackId > 0) {
      // Do not include stream links, temporary credentials or artwork data.
      const { source, kind, title, artist, album, composer, genre, sampleRate, bitDepth, audioFormat, qualityLabel } = s.track;
      body.track = { id: trackId, source, kind, title, artist, album, composer, genre,
        duration: Math.round(durationMs / 1000), sampleRate, bitDepth, audioFormat, qualityLabel };
    }
    fetchJson("/api/control", {
      method: "POST", keepalive: true, headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    }).catch(() => {
      // A later checkpoint still carries the full total under the same ID.
      if (s.sentMs === playedMs) s.retry = true;
    });
  }

  function suspendListenClock(seeking = false) {
    if (!seeking) sampleWebListen(webAudioEl);
    if (webListen) {
      webListen.sample = null;
      webListen.progressed = false;
    }
  }

  function finishWebListen() {
    sampleWebListen(webAudioEl, true);
    webListen = null;
  }

  function webPlaybackReceipt() {
    if (!Number.isSafeInteger(confirmedWebRevision) || confirmedWebRevision !== lastState?.remoteSeekRevision ||
        !lastState?.playing || !webAudioEl || webAudioEl.paused || webAudioEl.ended ||
        webAudioEl.seeking || pendingWebStartMs !== null || gaplessSwitching ||
        loadedWebTrackId !== (lastState.nowPlaying || lastState.queue?.[lastState.index])?.id) return null;
    return String(confirmedWebRevision);
  }

  // A play() promise alone can resolve before native USB output has opened.
  // Confirm a transfer only after the active media clock really advances.
  function observeWebPlayback(deck) {
    if (deck !== webAudioEl || deck.paused || deck.ended || deck.seeking || pendingWebStartMs !== null ||
        !Number.isSafeInteger(appliedRemoteSeekRevision) || confirmedWebRevision === appliedRemoteSeekRevision) return;
    const sample = deck.currentTime;
    if (previousWebSample !== null && sample > previousWebSample) {
      confirmedWebRevision = appliedRemoteSeekRevision;
      if (webPlaybackReceipt() !== null) pollNow();
    }
    previousWebSample = sample;
  }

  function playWebDeck(trackId) {
    const deck = webAudioEl;
    const revision = appliedRemoteSeekRevision;
    deck.play()?.catch(err => {
      if (err?.name !== "NotAllowedError" || deck !== webAudioEl || trackId !== loadedWebTrackId ||
          revision !== appliedRemoteSeekRevision || autoplayBlockedTrackId === trackId || !deck.paused) return;
      autoplayBlockedTrackId = trackId;
      toast("请在本机点击播放，允许此设备输出音频后再遥控", "i-play");
      syncWebDeckState(trackId, { playing: false }).catch(() => {});
    });
  }

  let lastMediaSessionPosAt = 0;

  function updateMediaSessionPosition(force = false) {
    if (!("mediaSession" in navigator) || typeof navigator.mediaSession.setPositionState !== "function") return;
    const now = Date.now();
    if (!force && now - lastMediaSessionPosAt < 4000) return;
    const live = getWebAudioProgress();
    if (!live || !Number.isFinite(live.dur) || live.dur <= 0) return;
    const dur = Math.max(0.1, live.dur);
    const pos = Math.max(0, Math.min(dur, Number.isFinite(live.pos) ? live.pos : 0));
    const rate = (webAudioEl && Number.isFinite(webAudioEl.playbackRate) && webAudioEl.playbackRate > 0)
      ? webAudioEl.playbackRate
      : (typeof fsPlaybackRate === "number" && fsPlaybackRate > 0 ? fsPlaybackRate : 1);
    try {
      navigator.mediaSession.setPositionState({ duration: dur, playbackRate: rate, position: pos });
      lastMediaSessionPosAt = now;
    } catch (_) {}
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
        updateMediaSessionPosition(true);
      } else {
        updateMediaSessionPosition(false);
      }
    } catch (_) {}
  }

  function syncWebPlayerAudio(state) {
    if (central || !webPlayerMode || (!key && !webAuthOk) || !webAudioEl) return;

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
    if (gaplessSwitching) return;
    const newRevision = Number.isSafeInteger(state.remoteSeekRevision) && state.remoteSeekRevision !== appliedRemoteSeekRevision;
    if (!newRevision && track && track.id === gaplessSwappedFromId && Date.now() < gaplessSwappedUntil && loadedWebTrackId && loadedWebTrackId !== gaplessSwappedFromId) {
      // Ignore stale in-flight /api/state poll returning the previous track right after gapless swap.
      return;
    }
    if (newRevision || loadedWebTrackId !== track?.id || !state.playing) {
      previousWebSample = null;
      confirmedWebRevision = undefined;
      autoplayBlockedTrackId = null;
    }
    appliedRemoteSeekRevision = state.remoteSeekRevision;
    if (!track || !track.id) {
      clearWebDecks();
      syncAudiophileControlButtons();
      return;
    }

    if (activeCrossfadeTimer && (!state.playing || loadedWebTrackId !== track.id)) {
      stopActiveCrossfade(webAudioStandbyEl);
      lastAppliedAudioVol = -1;
    }
    selectWebListen(track, state.playRevision, state.username, state.playIntent);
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
      if (peqAiAutoMode) triggerWebAiPeqTune(track, "", true);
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
      pendingWebStartMs = state.position > 0 ? state.position : null;
      if (pendingWebStartMs !== null && webAudioEl.__usbDeck) seekWebAudioMs(pendingWebStartMs);
      if (state.playing) playWebDeck(track.id);
      return;
    }

    // Follow explicit remote changes once. Normal polling drift must never
    // repeatedly seek a continuously playing stream.
    if (!state.playing && !webAudioEl.paused) webAudioEl.pause();
    if (Number.isFinite(webAudioEl.currentTime)) {
      const localMs = (streamStartOffsetSec + webAudioEl.currentTime) * 1000;
      const remoteMs = Math.max(0, state.position || 0);
      const drift = Math.abs(localMs - remoteMs);
      if ((newRevision && (drift > 150 || pendingWebStartMs !== null)) ||
          (!state.playing && !seeking && Date.now() - lastLocalSeekAt > 2500 && drift > 2000)) {
        if (webAudioEl.readyState < 1 && !webAudioEl.__usbDeck) pendingWebStartMs = remoteMs;
        else seekWebAudioMs(remoteMs);
      }
    }
    if (state.playing && webAudioEl.paused && autoplayBlockedTrackId !== track.id) playWebDeck(track.id);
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

    // 3. Proactive zero-gap or smart crossfade handoff right at the tail boundary
    const cfSec = typeof getEffectiveCrossfadeSec === "function" ? getEffectiveCrossfadeSec(loadedWebTrackObj, nxt) : 0;
    const triggerRem = cfSec > 0 ? Math.min(cfSec, Math.max(0.5, dur * 0.25)) : 0.09;
    if (
      gaplessEnabled &&
      !gaplessSwitching &&
      standbyReady &&
      standbyTrackId === nxtId &&
      standbyTrackQuality === webStreamQuality &&
      dur > 2 &&
      rem > 0 &&
      rem <= triggerRem
    ) {
      void performGaplessOrEndedHandoff(loadedWebTrackId, true, cfSec > 0 ? triggerRem : 0);
    }
  }

  let activeCrossfadeTimer = null;
  function stopActiveCrossfade(oldDeck = null) {
    if (activeCrossfadeTimer) {
      clearInterval(activeCrossfadeTimer);
      activeCrossfadeTimer = null;
    }
    if (oldDeck) {
      try {
        oldDeck.pause();
        oldDeck.removeAttribute("src");
        oldDeck.load();
      } catch (_) {}
    }
  }

  async function performGaplessOrEndedHandoff(finishedId, proactive = false, crossfadeDurSec = 0) {
    if (!finishedId || gaplessSwitching) return;
    const session = key;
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
        finishWebListen();
        stopActiveCrossfade();
        const oldEl = webAudioEl;
        const newEl = webAudioStandbyEl;
        const newTrackId = standbyTrackId;
        const newTrackObj = standbyTrackObj || lastState?.nextTrack || null;
        const oldStartVol = oldEl ? oldEl.volume : 0;

        // Swap active <-> standby decks synchronously and start playback immediately (0ms network wait!)
        gaplessSwappedFromId = finishedId;
        gaplessSwappedUntil = Date.now() + 3000;
        webAudioEl = newEl;
        webAudioStandbyEl = oldEl;
        previousWebSample = null;
        confirmedWebRevision = undefined;
        pendingWebStartMs = null;
        loadedWebTrackId = newTrackId;
        loadedWebTrackObj = newTrackObj;
        if (newTrackObj) selectWebListen(newTrackObj, undefined, lastState?.username, "auto");
        if (peqAiAutoMode && newTrackObj) triggerWebAiPeqTune(newTrackObj, "", true);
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

        if (crossfadeDurSec > 0.2 && oldEl && !oldEl.paused && !webAudioEl.muted) {
          const targetVol = webAudioEl.volume;
          webAudioEl.volume = 0.01;
          webAudioEl.play().catch(() => {});
          const startedAt = Date.now();
          const totalMs = Math.round(crossfadeDurSec * 1000);
          activeCrossfadeTimer = setInterval(() => {
            const p = Math.min(1, (Date.now() - startedAt) / totalMs);
            const fadeIn = Math.sin(p * Math.PI * 0.5);
            const fadeOut = Math.cos(p * Math.PI * 0.5);
            try {
              if (webAudioEl === newEl) newEl.volume = Math.max(0.01, Math.min(1, targetVol * fadeIn));
              oldEl.volume = Math.max(0, Math.min(1, oldStartVol * fadeOut));
            } catch (_) {}
            if (p >= 1) {
              if (webAudioEl === newEl) {
                try { newEl.volume = targetVol; } catch (_) {}
              }
              stopActiveCrossfade(oldEl);
            }
          }, 50);
        } else {
          webAudioEl.play().catch(() => {});
          try {
            oldEl.pause();
            oldEl.removeAttribute("src");
            oldEl.load();
          } catch (_) {}
        }

        const nextState = await syncWebDeckState(finishedId, { ended: true });
        if (key !== session || !loadedWebTrackId) return;
        gaplessSwitching = false;
        if (nextState) renderPlayback(nextState);
        return;
      }

      if (proactive) return;

      finishWebListen();
      const nextState = await syncWebDeckState(finishedId, { ended: true });
      if (key !== session || !loadedWebTrackId) return;
      gaplessSwitching = false;
      if (lastState?.repeat === 2 && nextState?.playing && nextState?.nowPlaying?.id === finishedId &&
          !(nextState.position > 200)) {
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

  let cachedWebdavConns = [];
  let davConnReturnToDirForm = false;
  let srcBrowseCurrentPath = "/";
  let srcBrowseParentPath = null;

  function renderWebdavConnSelect(selectedId = "") {
    const sel = $("srcDavConnSelect");
    if (!sel) return;
    sel.replaceChildren();
    if (!cachedWebdavConns.length) {
      const opt = document.createElement("option");
      opt.value = "";
      opt.textContent = "暂无 WebDAV 连接（请点击右侧「+ 新建连接」）";
      sel.appendChild(opt);
      return;
    }
    cachedWebdavConns.forEach(c => {
      const opt = document.createElement("option");
      opt.value = c.id;
      opt.textContent = `${c.name} (${c.url})`;
      sel.appendChild(opt);
    });
    if (selectedId && cachedWebdavConns.some(c => c.id === selectedId)) {
      sel.value = selectedId;
    } else if (cachedWebdavConns.length) {
      sel.value = cachedWebdavConns[0].id;
    }
  }

  function syncSourceKindFields() {
    const kind = $("srcKindSelect").value;
    $("srcFieldsWebdav").hidden = kind !== "webdav";
    $("srcFieldsSmb").hidden = kind !== "smb";
    $("srcFieldsLocal").hidden = kind !== "local";
    const useCustom = Boolean($("srcDavUseCustomChk")?.checked);
    if ($("srcDavCustomWrap")) $("srcDavCustomWrap").hidden = !useCustom;
    if (!$("srcEditId").value && kind === "webdav") {
      if (!useCustom) {
        const cid = $("srcDavConnSelect")?.value || "";
        const hit = cachedWebdavConns.find(c => c.id === cid);
        if (hit) $("srcRateLimitedChk").checked = Boolean(hit.rateLimited);
      } else {
        const url = ($("srcDavUrl").value || "").toLowerCase();
        const sub = ($("srcDavSubpath").value || "").toLowerCase();
        if (url.includes("5244") || url.includes("19798") || sub.includes("baidu") || sub.includes("百度") || sub.includes("115")) {
          $("srcRateLimitedChk").checked = true;
        }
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
      const useCustom = Boolean($("srcDavUseCustomChk")?.checked);
      const connId = $("srcDavConnSelect")?.value || "";
      if (!useCustom && connId) {
        config = {
          connectionId: connId,
          subpath: $("srcDavSubpath").value.trim(),
        };
      } else {
        config = {
          url: $("srcDavUrl").value.trim(),
          subpath: $("srcDavSubpath").value.trim(),
          username: $("srcDavUser").value.trim(),
          password: $("srcDavPass").value,
          direct302: $("srcDavDirect302Chk") ? Boolean($("srcDavDirect302Chk").checked) : true,
        };
      }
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

  function showSourcesSubView(viewName) {
    $("srcListView").hidden = viewName !== "dirs";
    $("srcEditView").hidden = viewName !== "dir-edit";
    if ($("srcWebdavView")) $("srcWebdavView").hidden = viewName !== "webdav";
    if ($("srcWebdavEditView")) $("srcWebdavEditView").hidden = viewName !== "webdav-edit";
    const isWebdavTab = viewName === "webdav" || viewName === "webdav-edit";
    if ($("btnSrcTabDirs")) $("btnSrcTabDirs").className = isWebdavTab ? "ghost" : "primary";
    if ($("btnSrcTabWebdav")) $("btnSrcTabWebdav").className = isWebdavTab ? "primary" : "ghost";
  }

  function showSourceEditForm(source = null, presetConnId = "") {
    showSourcesSubView("dir-edit");
    $("srcTestMsg").hidden = true;
    if ($("srcDavBrowseBox")) $("srcDavBrowseBox").hidden = true;

    $("srcEditId").value = source ? source.id : "";
    $("srcKindSelect").value = source ? source.kind : "webdav";
    $("srcLibTypeSelect").value = source ? source.libraryType : (libraryTab === "classical" ? "classical" : "standard");
    $("srcNameInput").value = source ? source.name : "";
    $("srcRateLimitedChk").checked = source ? Boolean(source.rateLimited) : true;

    const cfg = (source && source.config) || {};
    const targetConnId = presetConnId || cfg.connectionId || "";
    renderWebdavConnSelect(targetConnId);
    const useCustom = Boolean(source && source.kind === "webdav" && !cfg.connectionId);
    if ($("srcDavUseCustomChk")) $("srcDavUseCustomChk").checked = useCustom;

    $("srcDavUrl").value = cfg.url || "http://127.0.0.1:5244/dav";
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
    if ($("srcKindSelect").value === "webdav" && !$("srcDavUseCustomChk")?.checked && $("srcDavConnSelect")?.value) {
      browseSrcWebdavDir($("srcDavSubpath").value.trim() || "/");
    }
  }

  function showSourcesListView() {
    showSourcesSubView("dirs");
  }

  function showWebdavConnEditForm(conn = null, returnToDirForm = false) {
    davConnReturnToDirForm = returnToDirForm;
    showSourcesSubView("webdav-edit");
    if ($("davConnTestMsg")) $("davConnTestMsg").hidden = true;
    $("davConnEditId").value = conn ? conn.id : "";
    $("davConnName").value = conn ? conn.name : "";
    $("davConnUrl").value = conn ? conn.url : "http://127.0.0.1:5244/dav";
    $("davConnUser").value = conn ? (conn.username || "") : "";
    $("davConnPass").value = "";
    $("davConnPass").placeholder = conn?.hasPassword ? "已保存密码（留空保持不变）" : "密码（可选）";
    $("davConnNotes").value = conn ? (conn.notes || "") : "";
    $("davConnDirect302").checked = conn ? Boolean(conn.direct302) : true;
    $("davConnRateLimited").checked = conn ? Boolean(conn.rateLimited) : true;
  }

  function renderWebdavConnectionsList(conns) {
    cachedWebdavConns = conns || [];
    const sum = $("srcWebdavSummary");
    if (sum) {
      sum.textContent = cachedWebdavConns.length
        ? `共 ${cachedWebdavConns.length} 个 WebDAV 服务器连接（可被多个音乐目录共享引用）`
        : "尚未配置 WebDAV 连接，点击右侧新建";
    }
    const box = $("webdavConnsListBox");
    if (!box) return;
    box.replaceChildren();
    if (!cachedWebdavConns.length) {
      const empty = document.createElement("div");
      empty.style.cssText = "text-align:center; padding:26px 14px; color:var(--muted); font-size:13px;";
      empty.textContent = "暂无 WebDAV 连接。先建一个连接，再挂载多个音乐子目录，改密码/地址只需改一次。";
      box.appendChild(empty);
      return;
    }
    cachedWebdavConns.forEach(c => {
      const card = document.createElement("div");
      card.className = "src-card";
      const main = document.createElement("div");
      main.className = "src-card-main";

      const titleRow = document.createElement("div");
      titleRow.className = "src-card-title";
      const nameEl = document.createElement("span");
      nameEl.textContent = c.name;
      titleRow.appendChild(nameEl);

      const refPill = document.createElement("span");
      refPill.className = "src-pill standard";
      refPill.textContent = `已挂载 ${c.refCount || 0} 个目录`;
      titleRow.appendChild(refPill);

      if (c.direct302) {
        const p = document.createElement("span");
        p.className = "src-pill";
        p.textContent = "⚡ 302直连";
        titleRow.appendChild(p);
      }
      if (c.rateLimited) {
        const p = document.createElement("span");
        p.className = "src-pill safe";
        p.textContent = "🛡️ 默认防风控";
        titleRow.appendChild(p);
      }

      const sub = document.createElement("div");
      sub.className = "src-card-sub";
      sub.textContent = `${c.url}${c.username ? " · 用户 " + c.username : ""}${c.notes ? " · " + c.notes : ""}`;

      main.append(titleRow, sub);

      const actions = document.createElement("div");
      actions.style.cssText = "display:flex; gap:6px; flex-shrink:0; flex-wrap:wrap;";

      const btnMount = document.createElement("button");
      btnMount.type = "button";
      btnMount.className = "primary";
      btnMount.style.cssText = "padding:5px 10px; font-size:12px;";
      btnMount.textContent = "+ 挂载目录";
      btnMount.addEventListener("click", () => showSourceEditForm(null, c.id));

      const btnTest = document.createElement("button");
      btnTest.type = "button";
      btnTest.className = "subtle";
      btnTest.style.cssText = "padding:5px 10px; font-size:12px;";
      btnTest.textContent = "测试";
      btnTest.addEventListener("click", async () => {
        btnTest.disabled = true;
        try {
          const r = await call("sources", { action: "webdav-test", id: c.id });
          toast(`「${c.name}」连接正常（根目录 ${r.directories || 0} 个文件夹）`, "i-check");
        } catch (err) {
          toast(`连接失败：${err.message}`, "i-trash");
        } finally {
          btnTest.disabled = false;
        }
      });

      const btnEdit = document.createElement("button");
      btnEdit.type = "button";
      btnEdit.className = "ghost";
      btnEdit.style.cssText = "padding:5px 10px; font-size:12px;";
      btnEdit.textContent = "编辑";
      btnEdit.addEventListener("click", () => showWebdavConnEditForm(c, false));

      const btnDel = document.createElement("button");
      btnDel.type = "button";
      btnDel.className = "ghost danger";
      btnDel.style.cssText = "padding:5px 10px; font-size:12px;";
      btnDel.textContent = "删除";
      btnDel.disabled = (c.refCount || 0) > 0;
      btnDel.title = (c.refCount || 0) > 0 ? "请先移除引用此连接的音乐目录" : "删除连接";
      btnDel.addEventListener("click", () => {
        openConfirmModal("删除 WebDAV 连接", `确定删除「${c.name}」吗？`, async () => {
          try {
            const res = await call("sources", { action: "webdav-delete", id: c.id });
            renderWebdavConnectionsList(res.webdavConnections || []);
            toast("已删除 WebDAV 连接");
          } catch (err) {
            toast(`删除失败：${err.message}`, "i-trash");
          }
        });
      });

      actions.append(btnMount, btnTest, btnEdit, btnDel);
      card.append(main, actions);
      box.appendChild(card);
    });
  }

  async function browseSrcWebdavDir(path) {
    const box = $("srcDavBrowseBox");
    const list = $("srcDavBrowseList");
    const pathEl = $("srcDavBrowsePath");
    if (!box || !list) return;
    box.hidden = false;
    list.textContent = "读取目录中…";
    try {
      const useCustom = Boolean($("srcDavUseCustomChk")?.checked);
      const payload = { action: "webdav-browse", path };
      if (!useCustom && $("srcDavConnSelect")?.value) {
        payload.id = $("srcDavConnSelect").value;
      } else {
        payload.url = $("srcDavUrl").value.trim();
        payload.username = $("srcDavUser").value.trim();
        payload.password = $("srcDavPass").value;
      }
      const res = await call("sources", payload);
      srcBrowseCurrentPath = res.path || "/";
      srcBrowseParentPath = res.parent || null;
      if (pathEl) pathEl.textContent = `${srcBrowseCurrentPath}${res.audioCount ? ` (${res.audioCount} 首音频)` : ""}`;
      if ($("btnSrcBrowseUp")) $("btnSrcBrowseUp").disabled = !srcBrowseParentPath;
      list.replaceChildren();
      const dirs = res.dirs || [];
      if (!dirs.length) {
        const empty = document.createElement("span");
        empty.style.cssText = "font-size:12px; color:var(--muted);";
        empty.textContent = "当前目录下没有子文件夹，可直接点击「选定此目录」。";
        list.appendChild(empty);
        return;
      }
      dirs.forEach(d => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "ghost";
        b.style.cssText = "padding:4px 9px; font-size:12px;";
        b.textContent = `📁 ${d.name}`;
        b.addEventListener("click", () => browseSrcWebdavDir(d.path));
        list.appendChild(b);
      });
    } catch (err) {
      list.textContent = `读取失败：${err.message}`;
    }
  }

  function formatSourceAddress(src) {
    const c = src.config || {};
    if (src.kind === "webdav") {
      if (c.connectionName) return `${c.subpath || "/"} (${c.url || ""})`;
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

      if (src.kind === "webdav" && src.config?.connectionName) {
        const connPill = document.createElement("span");
        connPill.className = "src-pill standard";
        connPill.textContent = `🔗 ${src.config.connectionName}`;
        titleRow.appendChild(connPill);
      }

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
      renderWebdavConnectionsList(res.webdavConnections || []);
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

  let webAuthMode = "login";
  let webRegPolicy = { allowInviteRegister: true, allowApplyRegister: true };
  let webPendingInviteCode = (() => {
    try {
      const p = new URLSearchParams(location.search);
      return (p.get("invite") || "").trim().toUpperCase();
    } catch (_) {
      return "";
    }
  })();

  function setAdminMsg(text, isOk = false) {
    const el = $("adminMessage");
    if (!el) return;
    el.textContent = text || "";
    el.classList.toggle("ok", Boolean(isOk));
  }

  function setWebAuthMode(mode) {
    const canReg = !webNeedsSetup && (webRegPolicy.allowInviteRegister || webRegPolicy.allowApplyRegister);
    webAuthMode = (mode === "register" && canReg) ? "register" : "login";
    syncWebAuthPanelCopy(webNeedsSetup, "", webRegPolicy, false);
  }

  function syncWebAuthPanelCopy(needsSetup, message = "", regPolicy = null, isOk = false) {
    webNeedsSetup = Boolean(needsSetup);
    if (regPolicy && typeof regPolicy === "object") {
      webRegPolicy = {
        allowInviteRegister: Boolean(regPolicy.allowInviteRegister),
        allowApplyRegister: Boolean(regPolicy.allowApplyRegister),
      };
    }
    const canReg = !webNeedsSetup && (webRegPolicy.allowInviteRegister || webRegPolicy.allowApplyRegister);
    if (!canReg) webAuthMode = "login";
    if (webPendingInviteCode && canReg && webRegPolicy.allowInviteRegister) {
      webAuthMode = "register";
      const invEl = $("accountInviteCode");
      if (invEl && !invEl.value) invEl.value = webPendingInviteCode;
    }

    const panel = $("adminPanel");
    if (!panel) return;
    const h2 = panel.querySelector("h2");
    const lead = panel.querySelector(".modal-lead");
    const btn = $("accountForm")?.querySelector("button[type=submit], button");
    const tabs = $("authModeTabs");
    const tabLogin = $("authTabLogin");
    const tabReg = $("authTabRegister");
    const regFields = $("accountRegFields");
    const pwEl = $("accountPassword");
    const pw2El = $("accountPasswordConfirm");
    const invEl = $("accountInviteCode");
    const noteEl = $("accountRegNote");
    const hintEl = $("accountRegHint");

    if (tabs) tabs.hidden = !canReg;
    if (tabLogin) {
      tabLogin.classList.toggle("active", webAuthMode === "login");
      tabLogin.setAttribute("aria-selected", webAuthMode === "login" ? "true" : "false");
    }
    if (tabReg) {
      tabReg.classList.toggle("active", webAuthMode === "register");
      tabReg.setAttribute("aria-selected", webAuthMode === "register" ? "true" : "false");
    }

    if (webNeedsSetup) {
      if (regFields) regFields.hidden = true;
      if (pw2El) pw2El.required = false;
      if (invEl) invEl.required = false;
      if (pwEl) pwEl.autocomplete = "new-password";
      if (h2) h2.textContent = "初始化流媒体服务器 · 创建管理员账号";
      if (lead) lead.textContent = "首次访问请创建本流媒体服务器的独立账号（与云中枢互不绑定）。每个浏览器均为独立播放端，互不串播。";
      if (btn) btn.textContent = "创建账号并进入听音室";
    } else if (webAuthMode === "register") {
      if (regFields) regFields.hidden = false;
      if (pwEl) pwEl.autocomplete = "new-password";
      if (pw2El) pw2El.required = true;
      if (invEl) {
        invEl.hidden = !webRegPolicy.allowInviteRegister;
        invEl.required = webRegPolicy.allowInviteRegister && !webRegPolicy.allowApplyRegister;
        invEl.placeholder = webRegPolicy.allowApplyRegister
          ? "邀请码（选填：填邀请码可立即激活，留空则提交审核）"
          : "邀请码（必填，如 LR-XXXX-XXXX）";
      }
      if (noteEl) {
        noteEl.hidden = !webRegPolicy.allowApplyRegister;
      }
      if (hintEl) {
        if (webRegPolicy.allowInviteRegister && webRegPolicy.allowApplyRegister) {
          hintEl.textContent = "提示：填写有效邀请码可直接激活登录；无邀请码提交后将进入待审核列表，管理员批准后即可登录。";
        } else if (webRegPolicy.allowInviteRegister) {
          hintEl.textContent = "提示：当前仅开放邀请码注册，请向管理员获取邀请码。";
        } else {
          hintEl.textContent = "提示：提交注册申请后，需等待管理员在后台审核通过后方可登录。";
        }
      }
      if (h2) h2.textContent = "注册听音室账号";
      if (lead) lead.textContent = "创建您的独立听音室账号，拥有独立的播放队列、收藏与听歌记录。";
      if (btn) {
        const hasInv = Boolean((invEl?.value || "").trim());
        btn.textContent = (hasInv || !webRegPolicy.allowApplyRegister) ? "注册并进入听音室" : "提交注册申请";
      }
    } else {
      if (regFields) regFields.hidden = true;
      if (pwEl) pwEl.autocomplete = "current-password";
      if (pw2El) pw2El.required = false;
      if (invEl) invEl.required = false;
      if (h2) h2.textContent = "登录听音室 · 独立流媒体播放端";
      if (lead) lead.textContent = "请输入本流媒体服务器的独立账号与密码。每个浏览器窗口均拥有独立的播放队列与进度。";
      if (btn) btn.textContent = "登录进入听音室";
    }
    if (message || isOk) {
      setAdminMsg(message, isOk);
    } else if ($("adminMessage") && !$("adminMessage").classList.contains("ok")) {
      setAdminMsg("", false);
    }
  }

  function stopWebReceiver() {
    if (typeof personalSession !== "undefined" && personalSession?.radio) detachPersonalRadio(personalSession);
    lastState = null;
    window.__notifyDesktopBridge?.();
    appliedRemoteSeekRevision = undefined;
    previousWebSample = null;
    confirmedWebRevision = undefined;
    clearWebDecks();
  }

  async function webRequireLogin(message = "") {
    if (!webPlayerMode) return;
    if (typeof personalSession !== "undefined") personalSession?.dialog?.close();
    stopWebReceiver();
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
      syncWebAuthPanelCopy(Boolean(data.needsSetup), message, data.registration || null);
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
    stopWebReceiver();
    key = "";
    webAuthOk = false;
    webAuthUsername = "";
    syncAdminConsoleEntry(false);
    applyWebUserPermissions({});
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
    $("authTabLogin")?.addEventListener("click", () => {
      webPendingInviteCode = "";
      setAdminMsg("", false);
      setWebAuthMode("login");
      setTimeout(() => $("accountName")?.focus(), 30);
    });
    $("authTabRegister")?.addEventListener("click", () => {
      setAdminMsg("", false);
      setWebAuthMode("register");
      setTimeout(() => $("accountName")?.focus(), 30);
    });
    $("accountInviteCode")?.addEventListener("input", () => {
      if (webAuthMode === "register" && !webNeedsSetup) {
        const btn = $("accountForm")?.querySelector("button[type=submit], button");
        const hasInv = Boolean(($("accountInviteCode")?.value || "").trim());
        if (btn) btn.textContent = (hasInv || !webRegPolicy.allowApplyRegister) ? "注册并进入听音室" : "提交注册申请";
      }
    });
    const form = $("accountForm");
    if (form && !form.dataset.webAuthBound) {
      form.dataset.webAuthBound = "1";
      form.addEventListener("submit", async e => {
        e.preventDefault();
        const btn = form.querySelector("button[type=submit], button");
        if (btn) btn.disabled = true;
        setAdminMsg("", false);
        const uname = ($("accountName")?.value || "").trim();
        const pw = $("accountPassword")?.value || "";
        const isRegister = !webNeedsSetup && webAuthMode === "register";
        if (isRegister) {
          const pw2 = $("accountPasswordConfirm")?.value || "";
          if (pw.length < 4) {
            setAdminMsg("密码长度至少需要 4 位", false);
            if (btn) btn.disabled = false;
            return;
          }
          if (pw !== pw2) {
            setAdminMsg("两次输入的密码不一致，请重新核对", false);
            if (btn) btn.disabled = false;
            return;
          }
        }
        const endpoint = webNeedsSetup ? "/account/setup" : (isRegister ? "/account/register" : "/account/login");
        const payload = {
          username: uname,
          password: pw,
          name: `${cloudClientName()} · ${webClientId.slice(-4)}`,
        };
        if (isRegister) {
          payload.inviteCode = ($("accountInviteCode")?.value || "").trim().toUpperCase();
          payload.note = ($("accountRegNote")?.value || "").trim();
        }
        try {
          const res = await fetch(endpoint, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "X-Client-ID": webClientId,
            },
            body: JSON.stringify(payload),
          });
          const data = await res.json().catch(() => ({}));
          if (!res.ok) {
            if (typeof data.needsSetup === "boolean") {
              syncWebAuthPanelCopy(data.needsSetup, data.error || "操作失败");
            } else {
              setAdminMsg(data.error || `操作失败 (HTTP ${res.status})`, false);
            }
            return;
          }
          if (isRegister && data.pending) {
            if ($("accountPassword")) $("accountPassword").value = "";
            if ($("accountPasswordConfirm")) $("accountPasswordConfirm").value = "";
            if ($("accountInviteCode")) $("accountInviteCode").value = "";
            if ($("accountRegNote")) $("accountRegNote").value = "";
            webPendingInviteCode = "";
            try {
              const u = new URL(location.href);
              if (u.searchParams.has("invite")) {
                u.searchParams.delete("invite");
                history.replaceState(null, "", u.pathname + u.search + u.hash);
              }
            } catch (_) {}
            webAuthMode = "login";
            syncWebAuthPanelCopy(false, data.message || "注册申请已提交，请等待管理员审核通过后登录", webRegPolicy, true);
            toast("注册申请已提交，请等待管理员审核", "i-check");
            return;
          }
          if (!data.key) {
            setAdminMsg(data.error || "登录失败，请稍后重试", false);
            return;
          }
          key = data.key;
          webAuthOk = true;
          webAuthUsername = data.username || uname;
          webPendingInviteCode = "";
          try {
            const u = new URL(location.href);
            if (u.searchParams.has("invite")) {
              u.searchParams.delete("invite");
              history.replaceState(null, "", u.pathname + u.search + u.hash);
            }
          } catch (_) {}
          syncAdminConsoleEntry(Boolean(data.isAdmin));
          applyWebUserPermissions(data.permissions || {});
          saveLanPair(key);
          try { localStorage.removeItem("tidal-central-device"); } catch {}
          if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
          if (typeof refreshAiStatus === "function") refreshAiStatus(true);
          if ($("accountPassword")) $("accountPassword").value = "";
          if ($("accountPasswordConfirm")) $("accountPasswordConfirm").value = "";
          if ($("accountInviteCode")) $("accountInviteCode").value = "";
          if ($("accountRegNote")) $("accountRegNote").value = "";
          webSetLocked(false);
          toast(
            webNeedsSetup
              ? `管理员账号 ${webAuthUsername} 创建成功！`
              : (isRegister ? `欢迎加入听音室，${webAuthUsername}！` : `欢迎回来，${webAuthUsername}`),
            "i-check"
          );
          webNeedsSetup = false;
          webAuthMode = "login";
          pollState();
          if (typeof refreshAiStatus === "function") refreshAiStatus(true);
          applyRouteFromHash(location.hash);
        } catch (err) {
          setAdminMsg(err.message || "网络异常，请重试", false);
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
        const tag = s.kind === "webdav" ? "WebDAV" : s.kind === "smb" ? "Samba" : "服务器文件夹";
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
          `<option value="0">无损稳流 · 44.1/48k SoX FLAC</option>`,
          `<option value="1">弱网畅听 · 320k AAC</option>`,
          `<option value="2">极速省流 · 128k AAC</option>`,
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
      const closePeqModal = () => {
        const modal = $("peqModal");
        if (!modal || modal.hidden) return;
        modal.hidden = true;
        if (peqAbBypassed) {
          peqAbBypassed = false;
          applyWebPeqNodes();
        }
      };
      $("btnPeq")?.addEventListener("click", () => loadCloudPeqProfile(true));
      $("btnClosePeq")?.addEventListener("click", closePeqModal);
      $("peqModal")?.addEventListener("click", e => {
        if (e.target === $("peqModal")) closePeqModal();
      });
      document.addEventListener("keydown", e => {
        if (e.key === "Escape" && $("peqModal") && !$("peqModal").hidden && !$("customModalOverlay")?.classList.contains("active")) {
          e.preventDefault();
          closePeqModal();
        }
      });
      $("peqEnableToggle")?.addEventListener("change", () => {
        peqProfile.enabled = !!$("peqEnableToggle").checked;
        if (!peqProfile.enabled) peqAbBypassed = false;
        applyWebPeqNodes();
        renderPeqModal();
      });
      $("btnPeqAbBypass")?.addEventListener("click", () => {
        if (!peqProfile.enabled) return;
        peqAbBypassed = !peqAbBypassed;
        applyWebPeqNodes();
        renderPeqModal();
        toast(peqAbBypassed ? "A/B 对比：已切至原始直通（Bypass）" : "A/B 对比：已切回 PEQ 生效", "i-sliders");
      });
      $("btnPeqAutoPreamp")?.addEventListener("click", () => {
        const rec = peqServerRecommendedPreampDb != null
          ? peqServerRecommendedPreampDb
          : computeRecommendedPreampDb(peqProfile.bands);
        peqProfile.preampDb = rec;
        if ($("peqPreampSlider")) $("peqPreampSlider").value = String(rec);
        if ($("peqPreampVal")) $("peqPreampVal").textContent = `${rec > 0 ? "+" : ""}${rec.toFixed(1)} dB`;
        applyWebPeqNodes();
        toast(`已应用推荐防削波前级：${rec.toFixed(1)} dB`, "i-check");
      });
      $("btnPeqToggleParams")?.addEventListener("click", () => {
        peqShowParams = !peqShowParams;
        renderPeqModal();
      });
      $("btnPeqImportAutoeq")?.addEventListener("click", () => {
        openCustomModal(
          "导入 AutoEQ / EqualizerAPO (.txt)",
          "在下方粘贴标准 AutoEQ 参数文本（含 Preamp 与 Filter 行），上方输入框可命名预设：",
          "",
          async nameVal => {
            const rawTxt = ($("peqAutoeqTextarea")?.value || "").trim();
            if (!rawTxt) {
              toast("请粘贴 AutoEQ 参数文本内容", "i-trash");
              return;
            }
            try {
              const res = await call("peq", {
                action: "import-autoeq",
                name: (nameVal || "").trim() || "AutoEQ 导入曲线",
                text: rawTxt,
              });
              if (res?.presets) peqPresets = res.presets;
              if (typeof res?.recommendedPreampDb === "number") peqServerRecommendedPreampDb = res.recommendedPreampDb;
              if (res?.profile) {
                peqProfile = { ...peqProfile, ...res.profile, bands: normalizePeqBands(res.profile.bands) };
                peqAbBypassed = false;
                peqShowParams = true;
                applyWebPeqNodes();
                renderPeqModal();
                toast(`已导入 AutoEQ 曲线（${peqProfile.bands.length} 段 · 前级 ${Number(peqProfile.preampDb || 0).toFixed(1)} dB）`, "i-check");
              }
            } catch (err) {
              toast(`导入 AutoEQ 失败：${err.message}`, "i-trash");
            }
          }
        );
        const inp = $("customModalInput");
        if (inp) inp.placeholder = "预设名称（可选，如：HD650 Harman）";
        $("peqAutoeqTextarea")?.remove();
        const ta = document.createElement("textarea");
        ta.id = "peqAutoeqTextarea";
        ta.rows = 8;
        ta.placeholder = "Preamp: -4.2 dB\nFilter 1: ON LSC Fc 105 Hz Gain 3.4 dB Q 0.71\nFilter 2: ON PK Fc 240 Hz Gain -1.8 dB Q 1.40";
        ta.style.cssText = "width:100%;margin-top:8px;padding:8px 10px;border-radius:8px;border:1px solid var(--border);background:var(--bg);color:var(--ink);font:12px/1.5 ui-monospace,SFMono-Regular,Menlo,monospace;resize:vertical;";
        inp?.after(ta);
        setTimeout(() => ta.focus(), 30);
      });
      $("peqPreampSlider")?.addEventListener("input", () => {
        const v = Math.round((parseFloat($("peqPreampSlider").value) || 0) * 10) / 10;
        peqProfile.preampDb = v;
        if ($("peqPreampVal")) $("peqPreampVal").textContent = `${v > 0 ? "+" : ""}${v.toFixed(1)} dB`;
        applyWebPeqNodes();
      });
      $("btnPeqReset")?.addEventListener("click", () => {
        peqProfile.presetId = "flat";
        peqProfile.preampDb = 0;
        peqProfile.bands = normalizePeqBands(null);
        peqProfile.aiStyle = "";
        peqProfile.aiReason = "";
        peqAbBypassed = false;
        peqServerRecommendedPreampDb = 0;
        applyWebPeqNodes();
        renderPeqModal();
      });
      $("peqAiAutoToggle")?.addEventListener("change", () => {
        peqAiAutoMode = !!$("peqAiAutoToggle").checked;
        try { localStorage.setItem("lr_peq_ai_auto", peqAiAutoMode ? "1" : "0"); } catch (_) {}
        if (peqAiAutoMode) {
          toast("✨ 已开启 AI 智能调音模式：切歌自动按耳机与曲风适配 EQ", "i-sparkles");
          triggerWebAiPeqTune(loadedWebTrackObj || lastState?.track || null, "", false);
        } else {
          toast("已关闭 AI 切歌自动适配", "i-sparkles");
        }
      });
      $("btnPeqAiTune")?.addEventListener("click", () => {
        const pref = $("peqAiPrefInput")?.value || "";
        triggerWebAiPeqTune(loadedWebTrackObj || lastState?.track || null, pref, false);
      });
      $("btnPeqSaveCustom")?.addEventListener("click", () => {
        openCustomModal("另存为自定义 PEQ 预设", "为当前参数均衡曲线输入预设名称：", "我的耳机调音", async name => {
          if (!name || !name.trim()) return;
          try {
            const res = await call("peq", {
              action: "save-preset",
              name: name.trim(),
              preampDb: peqProfile.preampDb,
              bands: peqProfile.bands,
              gains: peqProfile.bands.map(b => b.gainDb),
            });
            if (typeof res?.recommendedPreampDb === "number") peqServerRecommendedPreampDb = res.recommendedPreampDb;
            if (res?.profile) peqProfile = { ...peqProfile, ...res.profile, bands: normalizePeqBands(res.profile.bands) };
            renderPeqModal();
            toast(`已保存自定义 PEQ 预设「${name.trim()}」`, "i-check");
          } catch (err) {
            toast(`保存预设失败：${err.message}`, "i-trash");
          }
        });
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
          if (typeof res?.recommendedPreampDb === "number") peqServerRecommendedPreampDb = res.recommendedPreampDb;
          if (res?.profile) peqProfile = { ...peqProfile, ...res.profile, bands: normalizePeqBands(res.profile.bands) };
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
        const pushLocal = async () => {
          const live = getWebAudioProgress();
          const positionMs = live ? Math.max(0, Math.round(live.pos * 1000)) : Math.max(0, Math.round(lastState?.position || 0));
          const playing = Boolean(webAudioEl && !webAudioEl.paused);
          await call("handoff", { action: "push", deviceName: "Web 无损播放端", positionMs, playing });
          const s = Math.floor(positionMs / 1000);
          toast(`已推送当前进度（${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}）至云端接力，手机/M7 可一键续播`, "i-devices");
        };
        try {
          const res = await call("handoff", { action: "get" });
          const ho = res?.handoff;
          if (!ho || !ho.trackId) {
            if (loadedWebTrackId) {
              await pushLocal();
            } else {
              toast("暂无跨端播放记录", "i-devices");
            }
            return;
          }
          const sec = Math.floor((ho.positionMs || 0) / 1000);
          const posStr = `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, "0")}`;
          const sameAsHere = loadedWebTrackId && String(ho.trackId) === String(loadedWebTrackId)
            && (ho.deviceName || "").includes("Web");
          if (sameAsHere) {
            await pushLocal();
            return;
          }
          openConfirmModal(
            "跨端播放接力",
            `云端接力记录来自「${ho.deviceName || "其他设备"}」：\n${ho.title || "未知曲目"}${ho.artist ? " — " + ho.artist : ""}\n进度：${posStr}\n\n点「确定」在此浏览器接力续播；若想将本端正在播放的进度推送到云端，请先点击取消或确认后再点一次。`,
            async () => {
              const st = await call("handoff", { action: "resume" });
              if (st) renderPlayback(st);
              toast(`已接力续播：${ho.title || ""}（${posStr}）`, "i-play");
            }
          );
          // Inject quick secondary "推送本端到云端" button inside confirm modal actions when playing locally
          if (loadedWebTrackId) {
            const cancelBtn = $("btnCustomModalCancel");
            const actionsRow = cancelBtn?.parentElement;
            if (actionsRow && !actionsRow.querySelector("#btnHandoffPushAlt")) {
              const pushBtn = document.createElement("button");
              pushBtn.id = "btnHandoffPushAlt";
              pushBtn.type = "button";
              pushBtn.className = "subtle";
              pushBtn.textContent = "改为推送本端";
              pushBtn.addEventListener("click", async () => {
                pushBtn.remove();
                closeCustomModal();
                try { await pushLocal(); } catch (e) { toast(`推送失败：${e.message}`, "i-trash"); }
              });
              actionsRow.insertBefore(pushBtn, cancelBtn);
              const cleanup = () => pushBtn.remove();
              cancelBtn.addEventListener("click", cleanup, { once: true });
              $("btnCustomModalConfirm")?.addEventListener("click", cleanup, { once: true });
            }
          }
        } catch (err) {
          toast(`跨端接力失败：${err.message}`, "i-trash");
        }
      });
      window.verifyCurrentTrackLossless = async function verifyCurrentTrackLossless() {
        const tr = loadedWebTrackObj || lastState?.nowPlaying || lastState?.queue?.[lastState?.index] || null;
        if (!webPlayerMode || !tr || Number(tr.id) >= 0) {
          toast("仅本地无损曲目支持 FFmpeg 频谱验真", "i-info");
          return;
        }
        const tid = tr.id;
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
            if (typeof item.rgTrackPeak === "number") loadedWebTrackObj.rgTrackPeak = item.rgTrackPeak;
            if (lastState?.nowPlaying?.id === tid) {
              lastState.nowPlaying = { ...lastState.nowPlaying, ...loadedWebTrackObj };
              renderPlayback(lastState);
            }
            setWebAudioVolume(typeof lastState?.volume === "number" ? lastState.volume : 100, true);
          }
          if ($("signalPathModal") && !$("signalPathModal").hidden && typeof openSignalPathModal === "function") {
            openSignalPathModal();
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
      };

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
      for (const event of ["play", "playing", "seeked"]) {
        deck.addEventListener(event, () => anchorListenClock(deck));
      }
      deck.addEventListener("seeking", () => {
        if (deck === webAudioEl) suspendListenClock(true);
      });
      deck.addEventListener("pause", () => sampleWebListen(deck, true));
      deck.addEventListener("ratechange", () => sampleWebListen(deck));
      deck.addEventListener("canplay", () => {
        if (deck === webAudioStandbyEl && standbyTrackId) {
          standbyReady = true;
        }
      });
      deck.addEventListener("timeupdate", () => {
        if (deck !== webAudioEl) return;
        sampleWebListen(deck);
        observeWebPlayback(deck);
        maybeWarmNextTrackOnServer();
      });
      deck.addEventListener("loadedmetadata", () => {
        if (deck !== webAudioEl) return;
        if (!loadedWebTrackId || streamStartOffsetSec > 0) return;
        if (pendingWebStartMs !== null) {
          seekWebAudioMs(pendingWebStartMs);
          if (streamStartOffsetSec > 0) return;
        }
        if (!Number.isFinite(deck.duration) || deck.duration <= 0) return;
        const durMs = Math.round(deck.duration * 1000);
        if (lastState) lastState.duration = durMs;
        syncWebDeckState(loadedWebTrackId, { duration: durMs }).catch(() => {});
      });
      deck.addEventListener("ended", () => {
        if (deck !== webAudioEl || !loadedWebTrackId) return;
        void performGaplessOrEndedHandoff(loadedWebTrackId, false);
      });
      const stopFailedDeck = () => {
        if (deck !== webAudioEl || !deck.paused || !loadedWebTrackId || !lastState?.playing ||
            autoplayBlockedTrackId === loadedWebTrackId) return;
        confirmedWebRevision = undefined;
        autoplayBlockedTrackId = loadedWebTrackId;
        syncWebDeckState(loadedWebTrackId, { playing: false }).catch(() => {});
      };
      deck.addEventListener("lr-usb-error", stopFailedDeck);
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
          suspendListenClock();
          deck.src = buildWebStreamUrl(loadedWebTrackId, streamStartOffsetSec, true);
          if (shouldPlay) playWebDeck(loadedWebTrackId);
          return;
        }
        stopFailedDeck();
        const probeUrl = buildWebStreamUrl(loadedWebTrackId, streamStartOffsetSec, true);
        fetch(probeUrl, { headers: { Range: "bytes=0-0" }, credentials: "same-origin" })
          .then(async r => {
            if (!r.ok) {
              const j = await r.json().catch(() => null);
              if (j && j.error) {
                toast(j.error, "i-trash");
                return;
              }
            }
            toast("音频流加载失败，请检查云盘 / WebDAV 连接或授权状态", "i-trash");
          })
          .catch(() => {
            toast("音频流加载失败，请检查网络连接或存储源状态", "i-trash");
          });
      });
    };

    if (webPlayerMode && !central && webAudioDeckA) {
      document.addEventListener("pointerdown", unlockWebAudioOnGesture, { once: true, capture: true });
      document.addEventListener("keydown", unlockWebAudioOnGesture, { once: true, capture: true });
      bindDeckEvents(webAudioDeckA);
      bindDeckEvents(webAudioDeckB);
      document.addEventListener("visibilitychange", () => {
        if (document.hidden) sampleWebListen(webAudioEl, true);
      });
      window.addEventListener("pagehide", () => sampleWebListen(webAudioEl, true));

      // Sync position to server periodically while playing
      setInterval(() => {
        if (!webPlayerMode || central || !webAudioEl || webAudioEl.paused || !loadedWebTrackId ||
            pendingWebStartMs !== null || webAudioEl.seeking || gaplessSwitching) return;
        sampleWebListen(webAudioEl);
        const live = getWebAudioProgress();
        syncWebDeckState(loadedWebTrackId, {
          position: Math.round((live ? live.pos : 0) * 1000),
          duration: (streamStartOffsetSec === 0 && Number.isFinite(webAudioEl.duration) && webAudioEl.duration > 0)
            ? Math.round(webAudioEl.duration * 1000) : 0,
        }).catch(() => {});
      }, 5000);
    }

    // Bind macOS / OS Hardware Media Keys (single source of truth, preserving fsPlaybackRate)
    if (webPlayerMode && "mediaSession" in navigator) {
      const safeHandler = (action, fn) => {
        try { navigator.mediaSession.setActionHandler(action, fn); } catch (_) {}
      };
      safeHandler("play", () => runPlaybackControl("resume"));
      safeHandler("pause", () => runPlaybackControl("pause"));
      safeHandler("previoustrack", () => runPlaybackControl("previous"));
      safeHandler("nexttrack", () => runPlaybackControl("next"));
      safeHandler("seekto", details => {
        if (details && typeof details.seekTime === "number") {
          const ms = Math.round(details.seekTime * 1000);
          runPlaybackControl("seek", { ms });
          updateMediaSessionPosition(true);
        }
      });
      safeHandler("seekbackward", details => {
        const live = getWebAudioProgress();
        if (!live) return;
        const step = (details && details.seekOffset) || 10;
        const ms = Math.max(0, Math.round((live.pos - step) * 1000));
        runPlaybackControl("seek", { ms });
        updateMediaSessionPosition(true);
      });
      safeHandler("seekforward", details => {
        const live = getWebAudioProgress();
        if (!live) return;
        const step = (details && details.seekOffset) || 10;
        const maxMs = live.dur > 0 ? live.dur * 1000 : (live.pos + step) * 1000;
        const ms = Math.min(Math.round(maxMs), Math.round((live.pos + step) * 1000));
        runPlaybackControl("seek", { ms });
        updateMediaSessionPosition(true);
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
    $("btnSrcTabDirs")?.addEventListener("click", () => showSourcesSubView("dirs"));
    $("btnSrcTabWebdav")?.addEventListener("click", () => showSourcesSubView("webdav"));
    $("btnAddWebdavConnOpen")?.addEventListener("click", () => showWebdavConnEditForm(null, false));
    $("btnSrcNewConnInline")?.addEventListener("click", () => showWebdavConnEditForm(null, true));
    $("btnDavConnCancel")?.addEventListener("click", () => {
      if (davConnReturnToDirForm) showSourcesSubView("dir-edit");
      else showSourcesSubView("webdav");
    });
    $("srcDavConnSelect")?.addEventListener("change", () => {
      syncSourceKindFields();
      if ($("srcKindSelect").value === "webdav" && !$("srcDavUseCustomChk")?.checked && $("srcDavConnSelect")?.value) {
        browseSrcWebdavDir("/");
      }
    });
    $("srcDavUseCustomChk")?.addEventListener("change", syncSourceKindFields);
    $("btnSrcBrowseSubpath")?.addEventListener("click", () => {
      browseSrcWebdavDir($("srcDavSubpath").value.trim() || "/");
    });
    $("btnSrcBrowseUp")?.addEventListener("click", () => {
      if (srcBrowseParentPath) browseSrcWebdavDir(srcBrowseParentPath);
    });
    $("btnSrcBrowsePick")?.addEventListener("click", () => {
      $("srcDavSubpath").value = srcBrowseCurrentPath === "/" ? "" : srcBrowseCurrentPath;
      if (!$("srcNameInput").value.trim() && srcBrowseCurrentPath !== "/") {
        const seg = srcBrowseCurrentPath.split("/").filter(Boolean).pop();
        if (seg) $("srcNameInput").value = seg;
      }
      if ($("srcDavBrowseBox")) $("srcDavBrowseBox").hidden = true;
    });
    $("btnSrcBrowseClose")?.addEventListener("click", () => {
      if ($("srcDavBrowseBox")) $("srcDavBrowseBox").hidden = true;
    });
    $("btnDavConnTest")?.addEventListener("click", async () => {
      const msg = $("davConnTestMsg");
      msg.hidden = false;
      msg.style.color = "var(--muted)";
      msg.textContent = "正在连接测试…";
      try {
        const res = await call("sources", {
          action: "webdav-test",
          id: $("davConnEditId").value.trim(),
          url: $("davConnUrl").value.trim(),
          username: $("davConnUser").value.trim(),
          password: $("davConnPass").value,
          direct302: Boolean($("davConnDirect302").checked),
          keepPassword: true,
        });
        msg.style.color = "var(--accent)";
        msg.textContent = `✓ 连接成功！根目录发现 ${res.directories || 0} 个文件夹、${res.audioFiles || 0} 个音频文件。`;
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 连接失败：${err.message}`;
      }
    });
    $("srcWebdavEditView")?.addEventListener("submit", async e => {
      e.preventDefault();
      const btn = $("btnDavConnSave");
      btn.disabled = true;
      try {
        const res = await call("sources", {
          action: "webdav-save",
          id: $("davConnEditId").value.trim(),
          name: $("davConnName").value.trim(),
          url: $("davConnUrl").value.trim(),
          username: $("davConnUser").value.trim(),
          password: $("davConnPass").value,
          notes: $("davConnNotes").value.trim(),
          direct302: Boolean($("davConnDirect302").checked),
          rateLimited: Boolean($("davConnRateLimited").checked),
          keepPassword: true,
        });
        renderWebdavConnectionsList(res.webdavConnections || []);
        if (res.sources) renderSourcesList(res.sources, null);
        toast("WebDAV 连接已保存", "i-check");
        if (davConnReturnToDirForm) {
          renderWebdavConnSelect(res.id || "");
          if ($("srcDavUseCustomChk")) $("srcDavUseCustomChk").checked = false;
          showSourcesSubView("dir-edit");
          syncSourceKindFields();
        } else {
          showSourcesSubView("webdav");
        }
      } catch (err) {
        const msg = $("davConnTestMsg");
        msg.hidden = false;
        msg.style.color = "var(--danger)";
        msg.textContent = `保存失败：${err.message}`;
      } finally {
        btn.disabled = false;
      }
    });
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
        if (res.webdavConnections) renderWebdavConnectionsList(res.webdavConnections);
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
