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

  function buildWebStreamUrl(trackId, startSec = 0, forceProxy = false) {
    let url = `/api/stream/${trackId}?q=${encodeURIComponent(webStreamQuality)}&cid=${encodeURIComponent(webClientId || "")}`;
    if (startSec > 0.2) {
      url += `&start=${startSec.toFixed(2)}`;
    }
    if (forceProxy || (typeof peqProfile === "object" && peqProfile && peqProfile.enabled)) {
      url += `&proxy=1`;
    }
    return url;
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
      "0": "已切换：无损稳流 · 48k FLAC（服务端实时重采样）",
      "1": "已切换：弱网畅听 · 320k AAC",
      "2": "已切换：极速省流 · 96k AAC",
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
    if (typeof syncFsAudiophileControls === "function") syncFsAudiophileControls();
  }

  // ─── 10-Band Web Audio Parametric Equalizer (PEQ) + Stereo Analyser ────
  const PEQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
  let peqAudioCtx = null;
  let peqPreampNode = null;
  let peqFilterNodes = [];
  let peqAnalyserFft = null;
  let peqAnalyserL = null;
  let peqAnalyserR = null;
  let peqConnectedEls = new WeakSet();
  let peqPresets = [];
  let peqCategoryFilter = "all";
  let peqSearchQuery = "";
  let peqAiAutoMode = (() => { try { return localStorage.getItem("lr_peq_ai_auto") === "1"; } catch (_) { return false; } })();
  let peqBaseHeadphoneId = (() => { try { return localStorage.getItem("lr_peq_base_hp") || ""; } catch (_) { return ""; } })();
  const peqAiTrackCache = new Map();
  let peqAiTuning = false;
  let peqProfile = {
    enabled: false,
    presetId: "flat",
    preampDb: 0,
    bands: PEQ_FREQS.map(f => ({ freq: f, gainDb: 0, q: 1.41 })),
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
      if (res?.profile) {
        peqProfile = { ...peqProfile, ...res.profile };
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
          prev.connect(peqAnalyserFft);
          prev.connect(splitter);
          splitter.connect(peqAnalyserL, 0);
          splitter.connect(peqAnalyserR, 1);
        } catch (_) {}
        prev.connect(peqAudioCtx.destination);
      }
      if (peqAudioCtx.state === "suspended") {
        peqAudioCtx.resume().catch(() => {});
      }
      for (const el of [webAudioDeckA, webAudioDeckB]) {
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
    const allPresets = [
      ...(peqPresets || []),
      ...(peqProfile.customPresets || []).map(p => ({ ...p, category: "custom" })),
    ];
    const activeP = allPresets.find(p => p.id === peqProfile.presetId);
    if (descEl) {
      if (peqProfile.presetId === "ai_smart") {
        descEl.textContent = `✨ ${peqProfile.aiStyle || "AI 智能调音"}${peqBaseHeadphoneId ? ` · 耳机基准：${peqFindPresetName(peqBaseHeadphoneId) || peqBaseHeadphoneId}` : ""}`;
      } else if (activeP) {
        descEl.textContent = activeP.desc || "10 段参数均衡曲线";
      } else {
        descEl.textContent = "自定义 10 段参数均衡曲线";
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
        empty.textContent = "未匹配到耳机曲线，可手动调节下方 10 段滑杆并另存为预设。";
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
          peqProfile.bands = PEQ_FREQS.map((f, i) => ({
            freq: f,
            gainDb: Number((p.gains || [])[i] || 0),
            q: 1.41,
          }));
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
      : 1;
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
    if (gaplessSwitching) return;
    if (track && track.id === gaplessSwappedFromId && Date.now() < gaplessSwappedUntil && loadedWebTrackId && loadedWebTrackId !== gaplessSwappedFromId) {
      // Ignore stale in-flight /api/state poll returning the previous track right after gapless swap.
      return;
    }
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
        loadedWebTrackId = newTrackId;
        loadedWebTrackObj = newTrackObj;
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
          name: `${navigator.platform || "Web"} · ${webClientId}`,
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
          `<option value="2">极速省流 · 96k AAC</option>`,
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
        peqProfile.aiStyle = "";
        peqProfile.aiReason = "";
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
          updateMediaSessionPosition(true);
        }
      });
      safeHandler("seekbackward", details => {
        const live = getWebAudioProgress();
        if (!live) return;
        const step = (details && details.seekOffset) || 10;
        const ms = Math.max(0, Math.round((live.pos - step) * 1000));
        seekWebAudioMs(ms);
        call("seek", { ms });
        updateMediaSessionPosition(true);
      });
      safeHandler("seekforward", details => {
        const live = getWebAudioProgress();
        if (!live) return;
        const step = (details && details.seekOffset) || 10;
        const maxMs = live.dur > 0 ? live.dur * 1000 : (live.pos + step) * 1000;
        const ms = Math.min(Math.round(maxMs), Math.round((live.pos + step) * 1000));
        seekWebAudioMs(ms);
        call("seek", { ms });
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
