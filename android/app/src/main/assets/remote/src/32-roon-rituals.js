  // =========================================================================
  // 32-roon-rituals.js — Sleep Timer Fade-Out, Desktop Floating Mini PiP,
  // Smart Crossfade (auto-bypass classical), PWA Install & Enhanced MediaSession
  // =========================================================================

  // --- 1. Crossfade Preference (0 / 2 / 4 / 6 seconds) ---
  const CROSSFADE_KEY = "lr_crossfade_sec_v1";
  let crossfadeSec = (() => {
    try {
      const v = Number(localStorage.getItem(CROSSFADE_KEY) || 0);
      return [0, 2, 4, 6].includes(v) ? v : 0;
    } catch {
      return 0;
    }
  })();

  function setCrossfadeSec(sec) {
    crossfadeSec = [0, 2, 4, 6].includes(Number(sec)) ? Number(sec) : 0;
    try { localStorage.setItem(CROSSFADE_KEY, String(crossfadeSec)); } catch {}
    syncRitualsUi();
    toast(crossfadeSec > 0 ? `已开启 ${crossfadeSec} 秒平滑 Crossfade（古典乐章自动保持无缝）` : "已关闭 Crossfade（纯 Gapless 无缝衔接）", "i-sliders");
  }

  function getEffectiveCrossfadeSec(curTrack, nextTrack) {
    if (!crossfadeSec || crossfadeSec <= 0) return 0;
    // Never crossfade classical multi-movement works or same-work movements
    if (curTrack?.classical || nextTrack?.classical) return 0;
    const cw = String(curTrack?.workTitle || curTrack?.work || "").trim();
    const nw = String(nextTrack?.workTitle || nextTrack?.work || "").trim();
    if (cw && nw && cw === nw) return 0;
    return crossfadeSec;
  }

  // --- 2. Sleep Timer with Smooth 10s Fade-Out ---
  let sleepMode = "off"; // "off" | "timer" | "track" | "album"
  let sleepEndAtMs = 0;
  let sleepTargetAlbum = "";
  let sleepTargetTrackId = null;
  let sleepTickInterval = null;
  let sleepSavedVol = null;

  function restoreSleepVolumeIfNeeded() {
    if (sleepSavedVol != null && typeof webAudioEl !== "undefined" && webAudioEl) {
      try { webAudioEl.volume = sleepSavedVol; } catch {}
      sleepSavedVol = null;
    }
  }

  function cancelSleepTimer(silent = false) {
    sleepMode = "off";
    sleepEndAtMs = 0;
    sleepTargetAlbum = "";
    sleepTargetTrackId = null;
    clearInterval(sleepTickInterval);
    sleepTickInterval = null;
    restoreSleepVolumeIfNeeded();
    syncRitualsUi();
    if (!silent) toast("已关闭睡眠定时");
  }

  function finishSleepAndPause() {
    sleepMode = "off";
    sleepEndAtMs = 0;
    sleepTargetAlbum = "";
    sleepTargetTrackId = null;
    clearInterval(sleepTickInterval);
    sleepTickInterval = null;
    if (typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) {
      try { webAudioEl.pause(); } catch {}
    }
    if (lastState?.playing) {
      call("toggle").catch(() => {});
    }
    setTimeout(restoreSleepVolumeIfNeeded, 600);
    syncRitualsUi();
    toast("🌙 睡眠定时已到，播放已柔和暂停", "i-moon");
  }

  function startSleepTimer(mode, minutes = 0) {
    cancelSleepTimer(true);
    if (mode === "off") return;
    sleepMode = mode;
    if (mode === "timer") {
      sleepEndAtMs = Date.now() + Math.max(1, minutes) * 60 * 1000;
      toast(`🌙 已开启睡眠定时：${minutes} 分钟后渐弱暂停`, "i-moon");
    } else if (mode === "track") {
      sleepTargetTrackId = lastState?.nowPlaying?.id || null;
      toast("🌙 将在当前曲目播完后自动暂停", "i-moon");
    } else if (mode === "album") {
      sleepTargetAlbum = String(lastState?.nowPlaying?.album || "").trim();
      toast(sleepTargetAlbum ? `🌙 将在专辑《${sleepTargetAlbum}》播完后自动暂停` : "🌙 将在当前专辑播完后自动暂停", "i-moon");
    }
    sleepTickInterval = setInterval(tickSleepTimer, 500);
    syncRitualsUi();
  }

  function tickSleepTimer() {
    if (sleepMode === "off") return;
    if (sleepMode === "timer") {
      const remMs = sleepEndAtMs - Date.now();
      if (remMs <= 0) {
        finishSleepAndPause();
        return;
      }
      // Smooth 10-second linear fade-out
      if (remMs <= 10000 && typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) {
        if (sleepSavedVol == null) sleepSavedVol = webAudioEl.volume;
        webAudioEl.volume = Math.max(0.01, sleepSavedVol * (remMs / 10000));
      }
    } else if (sleepMode === "track") {
      const curId = lastState?.nowPlaying?.id || null;
      if (sleepTargetTrackId && curId && curId !== sleepTargetTrackId) {
        finishSleepAndPause();
        return;
      }
    } else if (sleepMode === "album") {
      const curAlb = String(lastState?.nowPlaying?.album || "").trim();
      if (sleepTargetAlbum && curAlb && curAlb !== sleepTargetAlbum) {
        finishSleepAndPause();
        return;
      }
    }
    syncRitualsUi();
  }

  function formatSleepBadge() {
    if (sleepMode === "off") return "";
    if (sleepMode === "track") return "本曲后停";
    if (sleepMode === "album") return "本专后停";
    const sec = Math.max(0, Math.ceil((sleepEndAtMs - Date.now()) / 1000));
    const m = Math.floor(sec / 60);
    const s = sec % 60;
    return `${m}:${String(s).padStart(2, "0")}`;
  }

  function syncRitualsUi() {
    const badge = formatSleepBadge();
    for (const id of ["btnSleepTimer", "fsBtnSleepTimer"]) {
      const btn = $(id);
      if (!btn) continue;
      btn.classList.toggle("active", sleepMode !== "off" || crossfadeSec > 0);
      const lbl = btn.querySelector(".ritual-lbl");
      if (lbl) {
        lbl.textContent = badge || (crossfadeSec > 0 ? `CF ${crossfadeSec}s` : "定时 / CF");
      }
    }
    const trig = $("btnDeckAudioMenu");
    const dot = $("deckAudioDot");
    const hasActive = sleepMode !== "off" || crossfadeSec > 0 || (typeof peqProfile !== "undefined" && !!peqProfile?.enabled);
    if (trig) trig.classList.toggle("has-active", hasActive);
    if (dot) dot.hidden = !hasActive;
  }

  // Wire clean Popover menus for decluttered Bottom Deck & Fullscreen Topbar
  function bindDeckPopover(triggerId, popId, wrapId) {
    const trig = $(triggerId);
    const pop = $(popId);
    const wrap = $(wrapId);
    if (!trig || !pop || !wrap) return;
    const setOpen = open => {
      pop.hidden = !open;
      trig.setAttribute("aria-expanded", String(open));
    };
    trig.addEventListener("click", e => {
      e.stopPropagation();
      setOpen(pop.hidden);
    });
    pop.addEventListener("click", e => {
      const btn = e.target.closest("button");
      if (btn && !["btnGaplessToggle", "btnReplayGainToggle"].includes(btn.id)) {
        setOpen(false);
      }
    });
    document.addEventListener("click", e => {
      if (!pop.hidden && !wrap.contains(e.target)) setOpen(false);
    });
    document.addEventListener("keydown", e => {
      if (e.key === "Escape" && !pop.hidden) setOpen(false);
    });
  }
  bindDeckPopover("btnDeckAudioMenu", "deckAudioPopover", "deckAudioWrap");
  bindDeckPopover("fsBtnMoreMenu", "fsMorePopover", "fsMoreWrap");

  function openRitualsSheet() {
    $("ritualsOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "ritualsOverlay";
    ov.className = "output-overlay";
    ov.innerHTML = `
      <div class="output-sheet" role="dialog" aria-label="聆听仪式设置">
        <div class="output-head">
          <div>
            <strong>聆听仪式 · 定时与过渡</strong>
            <div class="output-sub-kicker">睡眠渐弱定时 · 平滑 Crossfade · 桌面悬浮小窗</div>
          </div>
          <button type="button" class="output-close" title="关闭">✕</button>
        </div>

        <div class="ritual-sec">
          <div class="ritual-sec-title">🌙 睡眠定时（最后 10 秒平滑渐弱暂停）</div>
          <div class="ritual-pill-grid" id="ritualSleepPills">
            <button type="button" data-sleep="off">关闭</button>
            <button type="button" data-sleep="15">15 分钟</button>
            <button type="button" data-sleep="30">30 分钟</button>
            <button type="button" data-sleep="60">60 分钟</button>
            <button type="button" data-sleep="track">播完本曲</button>
            <button type="button" data-sleep="album">播完本专辑</button>
          </div>
        </div>

        <div class="ritual-sec">
          <div class="ritual-sec-title">〰 平滑过渡 Crossfade（古典乐章自动保持无缝）</div>
          <div class="ritual-pill-grid" id="ritualCfPills">
            <button type="button" data-cf="0">关闭 (Gapless)</button>
            <button type="button" data-cf="2">2 秒</button>
            <button type="button" data-cf="4">4 秒</button>
            <button type="button" data-cf="6">6 秒</button>
          </div>
        </div>

        <div class="ritual-sec">
          <div class="ritual-sec-title">🪟 办公悬浮小窗（Picture-in-Picture）</div>
          <button type="button" class="primary" id="btnRitualLaunchPip" style="width:100%;justify-content:center;">弹出桌面置顶迷你听音窗（封面 + 实时歌词）</button>
        </div>
      </div>
    `;
    ov.addEventListener("click", e => { if (e.target === ov) ov.remove(); });
    ov.querySelector(".output-close").onclick = () => ov.remove();

    const syncSheet = () => {
      ov.querySelectorAll("#ritualSleepPills button").forEach(b => {
        const v = b.dataset.sleep;
        const active = (v === "off" && sleepMode === "off") || (v === sleepMode);
        b.classList.toggle("active", active);
      });
      ov.querySelectorAll("#ritualCfPills button").forEach(b => {
        b.classList.toggle("active", Number(b.dataset.cf) === crossfadeSec);
      });
    };
    syncSheet();

    ov.querySelectorAll("#ritualSleepPills button").forEach(b => {
      b.onclick = () => {
        const v = b.dataset.sleep;
        if (v === "off") cancelSleepTimer();
        else if (v === "track" || v === "album") startSleepTimer(v);
        else startSleepTimer("timer", Number(v));
        syncSheet();
      };
    });
    ov.querySelectorAll("#ritualCfPills button").forEach(b => {
      b.onclick = () => {
        setCrossfadeSec(Number(b.dataset.cf));
        syncSheet();
      };
    });
    ov.querySelector("#btnRitualLaunchPip").onclick = () => {
      ov.remove();
      toggleFloatingMiniPip();
    };
    document.body.appendChild(ov);
  }

  // --- 3. Desktop Floating Mini Window (Document PiP + Canvas Video PiP Fallback) ---
  let docPipWin = null;
  let pipVideoEl = null;
  let pipCanvasEl = null;
  let pipCoverImg = null;
  let pipCoverUrl = "";
  let pipRenderTimer = null;

  function getActiveLyricLineText() {
    if (typeof currentLyrics === "undefined" || !Array.isArray(currentLyrics) || !currentLyrics.length) return "";
    const curSec = typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : ((lastState?.position || 0) / 1000);
    let line = "";
    for (let i = 0; i < currentLyrics.length; i++) {
      if (currentLyrics[i].time <= curSec + 0.25) {
        line = currentLyrics[i].text || "";
      } else {
        break;
      }
    }
    return line;
  }

  function updateDocPipWindow() {
    if (!docPipWin || docPipWin.closed) return;
    const d = docPipWin.document;
    const tr = lastState?.nowPlaying || null;
    const titleEl = d.getElementById("pipTitle");
    const artistEl = d.getElementById("pipArtist");
    const lyrEl = d.getElementById("pipLyric");
    const imgEl = d.getElementById("pipCover");
    const playBtn = d.getElementById("pipPlayBtn");
    if (titleEl) titleEl.textContent = tr?.title || "等待播放…";
    if (artistEl) artistEl.textContent = tr ? [tr.artist, tr.album].filter(Boolean).join(" · ") : "听音室";
    const lyr = getActiveLyricLineText();
    if (lyrEl) lyrEl.textContent = lyr || (tr?.audioBadge || "Hi-Fi Listening Room");
    if (playBtn) playBtn.textContent = lastState?.playing ? "⏸" : "▶";
    const url = tr ? getArtworkUrl(tr, 240) : "";
    if (imgEl && url && imgEl.dataset.src !== url) {
      imgEl.dataset.src = url;
      imgEl.src = url;
    }
  }

  function drawCanvasPipFrame() {
    if (!pipCanvasEl) return;
    const ctx = pipCanvasEl.getContext("2d");
    if (!ctx) return;
    const w = pipCanvasEl.width;
    const h = pipCanvasEl.height;
    ctx.fillStyle = "#0e1015";
    ctx.fillRect(0, 0, w, h);

    const tr = lastState?.nowPlaying || null;
    const url = tr ? getArtworkUrl(tr, 240) : "";
    if (url && url !== pipCoverUrl) {
      pipCoverUrl = url;
      const img = new Image();
      img.crossOrigin = "anonymous";
      img.onload = () => { pipCoverImg = img; };
      img.src = url;
    }

    // Left cover art
    const artSize = 148;
    const ax = 20, ay = (h - artSize) / 2;
    ctx.fillStyle = "#1a1e28";
    ctx.fillRect(ax, ay, artSize, artSize);
    if (pipCoverImg && pipCoverImg.complete && pipCoverImg.naturalWidth > 0) {
      ctx.drawImage(pipCoverImg, ax, ay, artSize, artSize);
    }

    // Right info + lyric
    const tx = ax + artSize + 18;
    const maxW = w - tx - 18;
    ctx.fillStyle = "#d4a359";
    ctx.font = "600 12px system-ui, sans-serif";
    ctx.fillText(lastState?.playing ? "● PLAYING · 听音室" : "❚❚ PAUSED · 听音室", tx, 56);

    ctx.fillStyle = "#f2f4f8";
    ctx.font = "700 18px system-ui, sans-serif";
    ctx.fillText(String(tr?.title || "等待播放").slice(0, 26), tx, 88, maxW);

    ctx.fillStyle = "#9aa3b2";
    ctx.font = "500 13px system-ui, sans-serif";
    ctx.fillText(String(tr?.artist || "").slice(0, 32), tx, 114, maxW);

    const lyr = getActiveLyricLineText();
    ctx.fillStyle = "#e8c07a";
    ctx.font = "600 14px system-ui, sans-serif";
    ctx.fillText(String(lyr || tr?.audioBadge || "Hi-Fi Lossless").slice(0, 34), tx, 160, maxW);
  }

  async function toggleFloatingMiniPip() {
    // 1. Toggle off if already open
    if (docPipWin && !docPipWin.closed) {
      docPipWin.close();
      docPipWin = null;
      return;
    }
    if (document.pictureInPictureElement) {
      try { await document.exitPictureInPicture(); } catch {}
      return;
    }

    // 2. Modern Document Picture-in-Picture (interactive controls + live lyrics)
    if (window.documentPictureInPicture && typeof window.documentPictureInPicture.requestWindow === "function") {
      try {
        docPipWin = await window.documentPictureInPicture.requestWindow({ width: 360, height: 186 });
        const d = docPipWin.document;
        d.head.innerHTML = `<title>听音室 · 迷你窗</title><style>
          *{box-sizing:border-box;margin:0;padding:0;font-family:system-ui,-apple-system,sans-serif}
          body{background:#0d0f14;color:#f2f4f8;display:flex;align-items:center;gap:14px;padding:14px;height:100vh;overflow:hidden}
          #pipCover{width:104px;height:104px;border-radius:10px;object-fit:cover;background:#1a1e28;flex-shrink:0;border:1px solid rgba(212,163,89,.28)}
          .info{flex:1;min-width:0;display:flex;flex-direction:column;gap:4px}
          #pipTitle{font-size:14px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
          #pipArtist{font-size:11.5px;color:#9aa3b2;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
          #pipLyric{font-size:12.5px;color:#e5b869;margin-top:4px;min-height:18px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
          .ctrls{display:flex;align-items:center;gap:8px;margin-top:8px}
          button{border:1px solid rgba(255,255,255,.14);background:rgba(255,255,255,.06);color:#f2f4f8;border-radius:999px;height:30px;min-width:36px;cursor:pointer;font-size:13px}
          button.primary{background:#d4a359;color:#111;border-color:#d4a359;font-weight:700;padding:0 14px}
        </style>`;
        d.body.innerHTML = `
          <img id="pipCover" alt="">
          <div class="info">
            <div id="pipTitle">听音室</div>
            <div id="pipArtist"></div>
            <div id="pipLyric"></div>
            <div class="ctrls">
              <button id="pipPrevBtn" title="上一首">⏮</button>
              <button id="pipPlayBtn" class="primary" title="播放/暂停">▶</button>
              <button id="pipNextBtn" title="下一首">⏭</button>
            </div>
          </div>
        `;
        d.getElementById("pipPrevBtn").onclick = () => call("previous");
        d.getElementById("pipPlayBtn").onclick = () => call("toggle");
        d.getElementById("pipNextBtn").onclick = () => call("next");
        updateDocPipWindow();
        const iv = setInterval(() => {
          if (!docPipWin || docPipWin.closed) { clearInterval(iv); return; }
          updateDocPipWindow();
        }, 500);
        docPipWin.addEventListener("pagehide", () => { clearInterval(iv); docPipWin = null; });
        return;
      } catch (_) {
        docPipWin = null;
      }
    }

    // 3. Fallback: Canvas -> Video -> native Picture-in-Picture
    if (document.pictureInPictureEnabled) {
      try {
        if (!pipCanvasEl) {
          pipCanvasEl = document.createElement("canvas");
          pipCanvasEl.width = 440;
          pipCanvasEl.height = 200;
        }
        drawCanvasPipFrame();
        if (!pipVideoEl) {
          pipVideoEl = document.createElement("video");
          pipVideoEl.muted = true;
          pipVideoEl.playsInline = true;
          pipVideoEl.style.cssText = "position:fixed;left:-9999px;width:1px;height:1px;opacity:0;pointer-events:none;";
          document.body.appendChild(pipVideoEl);
        }
        pipVideoEl.srcObject = pipCanvasEl.captureStream(4);
        await pipVideoEl.play();
        await pipVideoEl.requestPictureInPicture();
        clearInterval(pipRenderTimer);
        pipRenderTimer = setInterval(drawCanvasPipFrame, 500);
        pipVideoEl.addEventListener("leavepictureinpicture", () => { clearInterval(pipRenderTimer); }, { once: true });
        return;
      } catch (err) {
        toast("当前浏览器暂不支持画中画小窗", "i-info");
      }
    } else {
      toast("当前浏览器不支持画中画悬浮小窗", "i-info");
    }
  }

  // --- 4. PWA Service Worker + Install Prompt + Enhanced MediaSession ---
  let deferredPwaPrompt = null;
  if ("serviceWorker" in navigator) {
    window.addEventListener("load", () => {
      navigator.serviceWorker.register("/sw.js").catch(() => {});
    });
  }
  window.addEventListener("beforeinstallprompt", e => {
    e.preventDefault();
    deferredPwaPrompt = e;
    const btn = $("btnInstallPwa");
    if (btn) btn.hidden = false;
  });
  if ($("btnInstallPwa")) {
    $("btnInstallPwa").addEventListener("click", async () => {
      if (!deferredPwaPrompt) return;
      deferredPwaPrompt.prompt();
      try { await deferredPwaPrompt.userChoice; } catch {}
      deferredPwaPrompt = null;
      $("btnInstallPwa").hidden = true;
    });
  }

  function syncEnhancedMediaSession() {
    if (!("mediaSession" in navigator)) return;
    try {
      const tr = lastState?.nowPlaying;
      if (!tr) return;
      const dur = Math.max(0, Number(lastState?.duration || (tr.duration ? tr.duration * 1000 : 0)) / 1000);
      const pos = Math.max(0, Math.min(dur || 1e9, (typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : Number(lastState?.position || 0) / 1000)));
      if (dur > 0 && typeof navigator.mediaSession.setPositionState === "function") {
        navigator.mediaSession.setPositionState({
          duration: dur,
          playbackRate: 1,
          position: Math.min(pos, dur)
        });
      }
    } catch (_) {}
  }

  if ("mediaSession" in navigator) {
    try {
      navigator.mediaSession.setActionHandler("seekto", d => {
        if (d && typeof d.seekTime === "number") {
          const ms = Math.max(0, Math.round(d.seekTime * 1000));
          if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(ms);
          call("seek", { ms });
        }
      });
      navigator.mediaSession.setActionHandler("seekbackward", d => {
        const cur = typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : 0;
        const ms = Math.max(0, Math.round((cur - (d?.seekOffset || 10)) * 1000));
        if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(ms);
        call("seek", { ms });
      });
      navigator.mediaSession.setActionHandler("seekforward", d => {
        const cur = typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : 0;
        const ms = Math.max(0, Math.round((cur + (d?.seekOffset || 10)) * 1000));
        if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(ms);
        call("seek", { ms });
      });
    } catch (_) {}
    setInterval(syncEnhancedMediaSession, 2000);
  }

  // Wire buttons
  for (const id of ["btnSleepTimer", "fsBtnSleepTimer"]) {
    if ($(id)) $(id).addEventListener("click", openRitualsSheet);
  }
  for (const id of ["btnFloatingPip", "fsBtnFloatingPip"]) {
    if ($(id)) $(id).addEventListener("click", toggleFloatingMiniPip);
  }
  syncRitualsUi();
