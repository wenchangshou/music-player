  // =========================================================================
  // 28. ROON-STYLE WAVEFORM SEEKBAR (Deck + Fullscreen Hi-Res Waveform)
  // =========================================================================
  const waveformCache = new Map();
  let waveformTrackId = null;
  let waveformPeaks = null;
  let waveformIsReal = false;
  let waveformPct = 0;
  let waveformRetryTimer = null;

  function synthFallbackWaveform(seedStr, bins = 120) {
    let h = 2166136261;
    const s = String(seedStr || "listening-room");
    for (let i = 0; i < s.length; i++) {
      h ^= s.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    const out = new Array(bins);
    for (let i = 0; i < bins; i++) {
      const t = i / bins;
      const env = Math.sin(t * Math.PI) * 0.55 + 0.35;
      h ^= h << 13; h ^= h >>> 17; h ^= h << 5;
      const n = ((h >>> 0) % 1000) / 1000;
      const wave = 0.55 + 0.45 * Math.sin(i * 0.42 + (h & 7));
      out[i] = Math.round(Math.max(12, Math.min(82, (env * 0.65 + n * 0.35 * wave) * 76)));
    }
    return out;
  }

  function fetchWaveformForTrack(track) {
    clearTimeout(waveformRetryTimer);
    const tid = track?.id;
    if (!tid) {
      waveformTrackId = null;
      waveformPeaks = null;
      waveformIsReal = false;
      drawAllWaveforms();
      return;
    }
    if (tid === waveformTrackId && waveformIsReal && waveformPeaks?.length) return;
    const changed = tid !== waveformTrackId;
    waveformTrackId = tid;
    if (waveformCache.has(tid)) {
      const cached = waveformCache.get(tid);
      waveformPeaks = cached.peaks;
      waveformIsReal = cached.real;
      drawAllWaveforms();
      return;
    }
    if (changed) {
      waveformPeaks = synthFallbackWaveform(`${tid}:${track.title || ""}`, 120);
      waveformIsReal = false;
      drawAllWaveforms();
    }
    const load = async (attempt = 0) => {
      if (waveformTrackId !== tid) return;
      try {
        const res = await fetchJson(`/api/waveform/${encodeURIComponent(tid)}`, {}, 15000);
        if (waveformTrackId !== tid) return;
        if (Array.isArray(res?.peaks) && res.peaks.length >= 16) {
          waveformPeaks = res.peaks;
          waveformIsReal = Boolean(res.real);
          waveformCache.set(tid, { peaks: res.peaks, real: waveformIsReal });
          if (waveformCache.size > 120) {
            const firstKey = waveformCache.keys().next().value;
            waveformCache.delete(firstKey);
          }
          drawAllWaveforms();
          return;
        }
        if (res?.pending && attempt < 2) {
          waveformRetryTimer = setTimeout(() => load(attempt + 1), 3500);
          return;
        }
        // Cache fallback so state polls do not repeatedly re-request unavailable waveforms
        waveformCache.set(tid, { peaks: waveformPeaks, real: false });
        if (waveformCache.size > 120) {
          const firstKey = waveformCache.keys().next().value;
          waveformCache.delete(firstKey);
        }
      } catch (_) {
        waveformCache.set(tid, { peaks: waveformPeaks, real: false });
      }
    };
    load(0);
  }

  const waveformWidgets = [];

  function drawSingleWaveform(w) {
    const { canvas, hoverPct, isFs } = w;
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    if (rect.width < 16 || rect.height < 8) return;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const cw = Math.round(rect.width * dpr);
    const ch = Math.round(rect.height * dpr);
    if (canvas.width !== cw || canvas.height !== ch) {
      canvas.width = cw;
      canvas.height = ch;
    }
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, rect.width, rect.height);

    const isLight = document.documentElement.dataset.theme === "light";
    const goldColor = isLight ? "#b87d20" : "#d4a359";
    const goldBright = isLight ? "#9f6a16" : "#ecc17a";
    const unplayedColor = isFs
      ? (isLight ? "rgba(20, 24, 31, 0.16)" : "rgba(255, 255, 255, 0.18)")
      : (isLight ? "rgba(20, 24, 31, 0.15)" : "rgba(240, 244, 248, 0.18)");
    const hoverFill = isLight ? "rgba(184, 125, 32, 0.45)" : "rgba(212, 163, 89, 0.48)";

    const peaks = waveformPeaks || synthFallbackWaveform("idle", 96);
    const step = isFs ? 4 : 3.5;
    const barW = isFs ? 2.2 : 2;
    const barCount = Math.max(24, Math.min(peaks.length, Math.floor(rect.width / step)));
    const actualStep = rect.width / barCount;
    const midY = rect.height * 0.56;
    const maxUp = rect.height * 0.46;
    const maxDown = rect.height * 0.34;
    const activePct = w.draggingPct != null ? w.draggingPct : waveformPct;

    for (let i = 0; i < barCount; i++) {
      const srcIdx = Math.min(peaks.length - 1, Math.floor((i / barCount) * peaks.length));
      const amp = Math.max(0.08, Math.min(1, (Number(peaks[srcIdx]) || 12) / 100));
      const x = i * actualStep + (actualStep - barW) * 0.5;
      const posFrac = (i + 0.5) / barCount;
      const hUp = Math.max(1.5, amp * maxUp);
      const hDn = Math.max(1, amp * maxDown);

      let fill = unplayedColor;
      if (posFrac <= activePct) {
        fill = waveformIsReal ? goldColor : (isLight ? "rgba(184, 125, 32, 0.72)" : "rgba(212, 163, 89, 0.72)");
      } else if (hoverPct != null && posFrac <= hoverPct) {
        fill = hoverFill;
      }

      // Upper bar
      ctx.fillStyle = fill;
      ctx.beginPath();
      ctx.roundRect ? ctx.roundRect(x, midY - hUp, barW, hUp, 1) : ctx.fillRect(x, midY - hUp, barW, hUp);
      ctx.fill();

      // Subtle mirrored lower reflection
      ctx.globalAlpha = posFrac <= activePct ? 0.42 : 0.35;
      ctx.beginPath();
      ctx.roundRect ? ctx.roundRect(x, midY + 1, barW, hDn, 1) : ctx.fillRect(x, midY + 1, barW, hDn);
      ctx.fill();
      ctx.globalAlpha = 1;
    }

    // Playhead needle
    const px = Math.max(1, Math.min(rect.width - 1, activePct * rect.width));
    ctx.fillStyle = goldBright;
    ctx.fillRect(px - 0.75, 2, 1.5, rect.height - 4);

    // Hover ghost cursor
    if (hoverPct != null) {
      const hx = Math.max(1, Math.min(rect.width - 1, hoverPct * rect.width));
      ctx.fillStyle = isLight ? "rgba(20, 24, 31, 0.38)" : "rgba(255, 255, 255, 0.50)";
      ctx.fillRect(hx - 0.5, 2, 1, rect.height - 4);
    }
  }

  function drawAllWaveforms() {
    for (const w of waveformWidgets) drawSingleWaveform(w);
  }

  function updateWaveformProgress(pct) {
    const next = Math.max(0, Math.min(1, Number(pct) || 0));
    if (Math.abs(next - waveformPct) < 0.0004) return;
    waveformPct = next;
    drawAllWaveforms();
  }

  function bindWaveformWidget(wrapId, canvasId, tipId, sliderId, isFs) {
    const wrap = $(wrapId);
    const canvas = $(canvasId);
    const tip = $(tipId);
    if (!wrap || !canvas) return;
    const widget = { wrap, canvas, tip, sliderId, isFs, hoverPct: null, draggingPct: null };
    waveformWidgets.push(widget);

    const getEffDurationSec = () => {
      if (webPlayerMode && typeof getWebAudioDurationMs === "function" && getWebAudioDurationMs() > 0) {
        return getWebAudioDurationMs() / 1000;
      }
      return (lastState?.duration || 0) / 1000;
    };

    const pctFromEvent = e => {
      const rect = canvas.getBoundingClientRect();
      if (rect.width <= 0) return 0;
      const x = (e.clientX ?? e.touches?.[0]?.clientX ?? 0) - rect.left;
      return Math.max(0, Math.min(1, x / rect.width));
    };

    const showTip = pct => {
      if (!tip) return;
      const dur = getEffDurationSec();
      if (dur <= 0) { tip.hidden = true; return; }
      tip.textContent = formatTime(pct * dur);
      tip.style.left = `${(pct * 100).toFixed(1)}%`;
      tip.hidden = false;
    };

    const commitSeek = pct => {
      const dur = getEffDurationSec();
      waveformPct = pct;
      const slider = $(sliderId);
      if (slider) {
        slider.value = pct;
        slider.style.setProperty("--pct", `${(pct * 100).toFixed(2)}%`);
      }
      drawAllWaveforms();
      if (dur > 0) {
        const ms = Math.round(pct * dur * 1000);
        if (webPlayerMode && typeof seekWebAudioMs === "function") seekWebAudioMs(ms);
        call("seek", { ms });
      }
    };

    wrap.addEventListener("pointerdown", e => {
      if (e.button !== undefined && e.button !== 0) return;
      e.preventDefault();
      wrap.setPointerCapture?.(e.pointerId);
      seeking = true;
      const pct = pctFromEvent(e);
      widget.draggingPct = pct;
      widget.hoverPct = pct;
      showTip(pct);
      drawSingleWaveform(widget);
    });

    wrap.addEventListener("pointermove", e => {
      const pct = pctFromEvent(e);
      widget.hoverPct = pct;
      if (widget.draggingPct != null) {
        widget.draggingPct = pct;
      }
      showTip(pct);
      drawSingleWaveform(widget);
    });

    const finishDrag = e => {
      if (widget.draggingPct == null) return;
      const pct = e ? pctFromEvent(e) : widget.draggingPct;
      widget.draggingPct = null;
      seeking = false;
      commitSeek(pct);
    };

    wrap.addEventListener("pointerup", finishDrag);
    wrap.addEventListener("pointercancel", () => {
      widget.draggingPct = null;
      seeking = false;
      drawSingleWaveform(widget);
    });
    wrap.addEventListener("pointerleave", () => {
      if (widget.draggingPct == null) {
        widget.hoverPct = null;
        if (tip) tip.hidden = true;
        drawSingleWaveform(widget);
      }
    });
  }

  bindWaveformWidget("deckWaveformWrap", "deckWaveform", "deckWaveformTip", "seekSlider", false);
  bindWaveformWidget("fsWaveformWrap", "fsWaveform", "fsWaveformTip", "fsSeekSlider", true);
  window.addEventListener("resize", () => requestAnimationFrame(drawAllWaveforms));
