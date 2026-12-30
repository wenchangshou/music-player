  // =========================================================================
  // 34-vinyl-screensaver.js — 60fps Retina Hi-Fi Living-Room Screensaver
  // Directly aligned with Android ScreensaverVisualView.java:
  //   • Mode 1: Spinning 12-inch Vinyl Platter (real inertia + anisotropic
  //             sheen + micro-grooves + rotating cover label + gimbal tonearm
  //             with live groove-progress sweep + dynamic cover accent halo)
  //   • Mode 2: Dual Vintage Backlit Analog VU Meters (with peak LED & shadow)
  //   • Mode 3: 36-Bar Luminous Mirror-Reflection Spectrum
  //   • Mode 4: Minimalist Hi-Fi Digital Clock (breathing colon + 60s sweep)
  // Plus Oversized Synced Bilingual Lyrics, 5s Auto-Hide HUD & OLED Drift
  // =========================================================================

  const VS_MODE_KEY = "lr_vinyl_ss_mode_v2";
  const VS_LYR_KEY = "lr_vinyl_ss_lyr_v2";

  let vsOpen = false;
  let vsVisualMode = (() => {
    try {
      const v = localStorage.getItem(VS_MODE_KEY) || "vinyl";
      return ["vinyl", "vu", "spectrum", "clock"].includes(v) ? v : "vinyl";
    } catch { return "vinyl"; }
  })();
  let vsShowLyrics = (() => {
    try { return localStorage.getItem(VS_LYR_KEY) !== "0"; } catch { return true; }
  })();

  let vsIdleTimer = null;
  let vsRaf = 0;
  let vsDriftTimer = null;
  let vsDriftStep = 0;
  let vsWakeLock = null;
  let vsLastTrackId = null;
  let vsLastCoverUrl = "";
  let vsCoverImg = null;
  let vsAccentHex = "#d4a359";
  let vsAccentRgb = [212, 163, 89];
  let vsTargetRgb = [212, 163, 89];
  let vsTargetVinylRgb = [38, 30, 20];
  let vsVinylRgb = [38, 30, 20];

  // Physics state matching Android ScreensaverVisualView.java
  let vsLastFrameMs = 0;
  let vsVinylAngleDeg = 0;
  let vsVinylSpeed = 0;
  let vsTonearmProgress = 0;
  let vsSmoothVuL = 0;
  let vsSmoothVuR = 0;
  const VS_SPEC_BARS = 36;
  const vsBarLevel = new Float32Array(VS_SPEC_BARS);
  const vsBarPeak = new Float32Array(VS_SPEC_BARS);

  // Interactive scrub state (progress bar + direct tactile vinyl platter drag)
  let vsScrubbing = false;
  let vsScrubFrac = 0;
  let vsScrubDur = 0;
  let vsVinylDragActive = false;
  let vsVinylDragMoved = false;
  let vsVinylLastAng = 0;
  let vsVinylStartX = 0;
  let vsVinylStartY = 0;
  let vsVinylGeom = { cx: 0, cy: 0, maxR: 0, labelR: 0 };

  function vsCommitSeekSec(targetSec) {
    const ms = Math.max(0, Math.round(targetSec * 1000));
    runPlaybackControl("seek", { ms });
  }

  function vsShowScrubHud(text) {
    const hud = $("vsScrubBadge");
    if (!hud) return;
    if (text) {
      hud.textContent = text;
      hud.hidden = false;
    } else {
      hud.hidden = true;
    }
  }

  const CN_WEEKDAYS = ["星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"];

  function vsPlayingNow() {
    if (typeof isLiveAudioPlaying === "function") return isLiveAudioPlaying();
    return !!lastState?.playing;
  }

  function hslToRgb(h, s, l) {
    const c = (1 - Math.abs(2 * l - 1)) * s;
    const x = c * (1 - Math.abs(((h / 60) % 2) - 1));
    const m = l - c / 2;
    let r = 0, g = 0, b = 0;
    if (h < 60) { r = c; g = x; }
    else if (h < 120) { r = x; g = c; }
    else if (h < 180) { g = c; b = x; }
    else if (h < 240) { g = x; b = c; }
    else if (h < 300) { r = x; b = c; }
    else { r = c; b = x; }
    return [Math.round((r + m) * 255), Math.round((g + m) * 255), Math.round((b + m) * 255)];
  }

  function setTargetPaletteFromRgb(r, g, b) {
    // Rich luminous accent for halo, lyric highlight, needle & progress bar
    const maxC = Math.max(1, r, g, b);
    const boost = Math.max(1, 205 / maxC);
    const ar = Math.min(248, Math.round(r * boost));
    const ag = Math.min(242, Math.round(g * boost));
    const ab = Math.min(238, Math.round(b * boost));
    vsTargetRgb = [ar, ag, ab];
    // Deep jewel-toned translucent vinyl pressing tint harmonized with album cover
    vsTargetVinylRgb = [
      Math.max(16, Math.min(115, Math.round(r * 0.42))),
      Math.max(16, Math.min(115, Math.round(g * 0.42))),
      Math.max(18, Math.min(120, Math.round(b * 0.42))),
    ];
  }

  function setFallbackPaletteForTrack(tr) {
    const seed = tr ? `${tr.album || ""}${tr.artist || ""}${tr.title || ""}` : "";
    if (!seed) {
      vsTargetRgb = [212, 163, 89];
      vsTargetVinylRgb = [42, 32, 20];
      return;
    }
    const h = typeof hueOf === "function" ? hueOf(seed) : 38;
    const [r, g, b] = hslToRgb(h, 0.58, 0.56);
    setTargetPaletteFromRgb(r, g, b);
  }

  function extractAccentFromImage(img) {
    try {
      const c = document.createElement("canvas");
      c.width = 32;
      c.height = 32;
      const ctx = c.getContext("2d");
      ctx.drawImage(img, 0, 0, 32, 32);
      const data = ctx.getImageData(0, 0, 32, 32).data;
      // Weighted vibrant-color histogram across hue buckets for faithful cover color extraction
      const buckets = new Array(12).fill(null).map(() => ({ w: 0, r: 0, g: 0, b: 0 }));
      let sumR = 0, sumG = 0, sumB = 0, sumW = 0;
      for (let i = 0; i < data.length; i += 4) {
        const r = data[i], g = data[i + 1], b = data[i + 2];
        const max = Math.max(r, g, b), min = Math.min(r, g, b);
        const sat = max === 0 ? 0 : (max - min) / max;
        const lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255;
        if (lum < 0.12 || lum > 0.92) continue;
        const w = (0.25 + sat * sat * 2.8) * (1 - Math.abs(lum - 0.52) * 0.9);
        sumR += r * w; sumG += g * w; sumB += b * w; sumW += w;
        if (sat > 0.18) {
          let hue = 0;
          const d = max - min;
          if (d > 0) {
            if (max === r) hue = ((g - b) / d + (g < b ? 6 : 0)) * 60;
            else if (max === g) hue = ((b - r) / d + 2) * 60;
            else hue = ((r - g) / d + 4) * 60;
          }
          const bi = Math.floor(hue / 30) % 12;
          buckets[bi].w += w;
          buckets[bi].r += r * w;
          buckets[bi].g += g * w;
          buckets[bi].b += b * w;
        }
      }
      let best = buckets[0];
      for (const bk of buckets) { if (bk.w > best.w) best = bk; }
      if (best.w > 1.5) {
        setTargetPaletteFromRgb(best.r / best.w, best.g / best.w, best.b / best.w);
      } else if (sumW > 0) {
        setTargetPaletteFromRgb(sumR / sumW, sumG / sumW, sumB / sumW);
      }
    } catch (_) {
      vsTargetRgb = [212, 163, 89];
      vsTargetVinylRgb = [42, 32, 20];
    }
  }

  function rgbaAccent(alpha) {
    return `rgba(${Math.round(vsAccentRgb[0])}, ${Math.round(vsAccentRgb[1])}, ${Math.round(vsAccentRgb[2])}, ${alpha})`;
  }
  function rgbaVinyl(alpha) {
    return `rgba(${Math.round(vsVinylRgb[0])}, ${Math.round(vsVinylRgb[1])}, ${Math.round(vsVinylRgb[2])}, ${alpha})`;
  }

  async function requestVsWakeLock() {
    if (!("wakeLock" in navigator) || !navigator.wakeLock?.request) return;
    try {
      if (vsWakeLock) return;
      vsWakeLock = await navigator.wakeLock.request("screen");
      vsWakeLock.addEventListener?.("release", () => { vsWakeLock = null; });
    } catch (_) {}
  }

  function releaseVsWakeLock() {
    if (!vsWakeLock) return;
    try { vsWakeLock.release(); } catch (_) {}
    vsWakeLock = null;
  }

  function bumpVsHudActivity() {
    const el = $("vinylScreensaver");
    if (!el || !vsOpen) return;
    el.classList.remove("vs-idle");
    clearTimeout(vsIdleTimer);
    vsIdleTimer = setTimeout(() => {
      if (vsOpen) el.classList.add("vs-idle");
    }, 5000);
  }

  function syncVsControls() {
    const el = $("vinylScreensaver");
    if (el) {
      el.dataset.vmode = vsVisualMode;
      el.dataset.lyrics = vsShowLyrics ? "on" : "off";
    }
    document.querySelectorAll("[data-vs-mode]").forEach(btn => {
      btn.classList.toggle("active", btn.dataset.vsMode === vsVisualMode);
    });
    const lyrBtn = $("vsBtnToggleLyrics");
    if (lyrBtn) lyrBtn.classList.toggle("active", vsShowLyrics);
  }

  function getVsLyricTriplet() {
    if (typeof currentLyrics === "undefined" || !Array.isArray(currentLyrics) || !currentLyrics.length) {
      return { prev: "", cur: "", trans: "", next: "", has: false };
    }
    const curSec = typeof livePlaybackSeconds === "function"
      ? livePlaybackSeconds()
      : (Number(lastState?.position || 0) / 1000);
    let idx = -1;
    for (let i = 0; i < currentLyrics.length; i++) {
      if (currentLyrics[i].time <= curSec + 0.22) idx = i;
      else break;
    }
    if (idx < 0) {
      return {
        prev: "",
        cur: currentLyrics[0]?.text || "",
        trans: currentLyrics[0]?.translation || "",
        next: currentLyrics[1]?.text || "",
        has: true,
      };
    }
    return {
      prev: idx > 0 ? (currentLyrics[idx - 1]?.text || "") : "",
      cur: currentLyrics[idx]?.text || "",
      trans: currentLyrics[idx]?.translation || "",
      next: idx + 1 < currentLyrics.length ? (currentLyrics[idx + 1]?.text || "") : "",
      has: true,
    };
  }

  // ───────── Canvas Mode 1: High-Precision 12-inch Vinyl Turntable ─────────
  function drawHiFiVinylCanvas(ctx, w, h, progressFrac, isLight) {
    const cx = w * 0.45;
    const cy = h * 0.50;
    const maxR = Math.min(w * 0.39, h * 0.44);
    if (maxR < 52) return;
    const labelR = maxR * 0.39;
    vsVinylGeom = { cx, cy, maxR, labelR };

    // 1. Dynamic ambient breathing halo behind vinyl
    const breathe = 0.24 + 0.06 * Math.sin(performance.now() / 1600);
    const halo = ctx.createRadialGradient(cx, cy, maxR * 0.48, cx, cy, maxR * 1.26);
    halo.addColorStop(0, rgbaAccent(isLight ? breathe * 0.65 : breathe));
    halo.addColorStop(1, "rgba(0,0,0,0)");
    ctx.fillStyle = halo;
    ctx.beginPath();
    ctx.arc(cx, cy, maxR * 1.26, 0, Math.PI * 2);
    ctx.fill();

    // 2. Machined metallic platter rim & deep drop shadow
    ctx.save();
    ctx.shadowColor = isLight ? "rgba(15,23,42,0.28)" : "rgba(0,0,0,0.82)";
    ctx.shadowBlur = 34;
    ctx.shadowOffsetY = 12;
    const rimGrad = ctx.createLinearGradient(cx - maxR, cy - maxR, cx + maxR, cy + maxR);
    rimGrad.addColorStop(0, "rgba(255,255,255,0.22)");
    rimGrad.addColorStop(0.5, "rgba(42,48,60,0.92)");
    rimGrad.addColorStop(1, "rgba(12,15,20,0.98)");
    ctx.fillStyle = rimGrad;
    ctx.beginPath();
    ctx.arc(cx, cy, maxR * 1.045, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();

    // Rotating Technics-style precision strobe dots along outer platter edge
    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate((vsVinylAngleDeg * Math.PI) / 180);
    const dotCount = 72;
    const dotR = maxR * 1.022;
    for (let i = 0; i < dotCount; i++) {
      const a = (i / dotCount) * Math.PI * 2;
      ctx.fillStyle = i % 2 === 0 ? "rgba(232,204,152,0.45)" : "rgba(255,255,255,0.16)";
      ctx.beginPath();
      ctx.arc(Math.cos(a) * dotR, Math.sin(a) * dotR, i % 6 === 0 ? 1.8 : 1.1, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();

    // 3. Cover-harmonized colored vinyl pressing body (deep jewel-tinted obsidian)
    const bodyGrad = ctx.createRadialGradient(cx, cy, maxR * 0.22, cx, cy, maxR);
    bodyGrad.addColorStop(0, rgbaVinyl(0.95));
    bodyGrad.addColorStop(0.55, `rgb(${Math.round(vsVinylRgb[0] * 0.42)}, ${Math.round(vsVinylRgb[1] * 0.42)}, ${Math.round(vsVinylRgb[2] * 0.42)})`);
    bodyGrad.addColorStop(1, "#080a0e");
    ctx.fillStyle = bodyGrad;
    ctx.beginPath();
    ctx.arc(cx, cy, maxR, 0, Math.PI * 2);
    ctx.fill();

    // 4. Fixed anisotropic specular light sheen catching the cover's dominant color
    if (typeof ctx.createConicGradient === "function") {
      const sheen = ctx.createConicGradient(-0.4, cx, cy);
      sheen.addColorStop(0.00, "rgba(255,255,255,0.03)");
      sheen.addColorStop(0.11, rgbaAccent(0.30));
      sheen.addColorStop(0.17, "rgba(255,255,255,0.05)");
      sheen.addColorStop(0.48, "rgba(255,255,255,0.02)");
      sheen.addColorStop(0.61, rgbaAccent(0.28));
      sheen.addColorStop(0.69, "rgba(255,255,255,0.03)");
      sheen.addColorStop(1.00, "rgba(255,255,255,0.03)");
      ctx.fillStyle = sheen;
      ctx.beginPath();
      ctx.arc(cx, cy, maxR * 0.99, 0, Math.PI * 2);
      ctx.fill();
    }

    // 5. Dense concentric micro-grooves + realistic track gap rings
    const step = Math.max(2.6, maxR * 0.017);
    let ringIdx = 0;
    for (let r = labelR + 9; r < maxR - 5; r += step) {
      ringIdx++;
      const isGap = ringIdx === 12 || ringIdx === 26;
      ctx.strokeStyle = isGap
        ? "rgba(255,255,255,0.16)"
        : (ringIdx % 3 === 0 ? "rgba(255,255,255,0.10)" : "rgba(255,255,255,0.045)");
      ctx.lineWidth = isGap ? 1.1 : 0.7;
      ctx.beginPath();
      ctx.arc(cx, cy, r, 0, Math.PI * 2);
      ctx.stroke();
    }

    // Subtle rotating glint highlight on vinyl grooves so motion is unmistakably palpable
    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate((vsVinylAngleDeg * Math.PI) / 180);
    ctx.strokeStyle = "rgba(255,255,255,0.14)";
    ctx.lineWidth = 1.2;
    ctx.beginPath();
    ctx.arc(0, 0, maxR * 0.78, 0.2, 0.55);
    ctx.stroke();
    ctx.beginPath();
    ctx.arc(0, 0, maxR * 0.62, 3.3, 3.7);
    ctx.stroke();
    ctx.restore();

    // Outer bevel highlight ring
    ctx.strokeStyle = "rgba(255,255,255,0.22)";
    ctx.lineWidth = 1.2;
    ctx.beginPath();
    ctx.arc(cx, cy, maxR - 0.6, 0, Math.PI * 2);
    ctx.stroke();

    // 6. Rotating circular center album cover label
    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate((vsVinylAngleDeg * Math.PI) / 180);

    ctx.fillStyle = vsAccentHex;
    ctx.beginPath();
    ctx.arc(0, 0, labelR, 0, Math.PI * 2);
    ctx.fill();

    if (vsCoverImg && vsCoverImg.complete && vsCoverImg.naturalWidth > 0) {
      ctx.save();
      ctx.beginPath();
      ctx.arc(0, 0, labelR - 1.5, 0, Math.PI * 2);
      ctx.clip();
      const s = (labelR * 2) / Math.min(vsCoverImg.naturalWidth, vsCoverImg.naturalHeight);
      const dw = vsCoverImg.naturalWidth * s;
      const dh = vsCoverImg.naturalHeight * s;
      ctx.drawImage(vsCoverImg, -dw / 2, -dh / 2, dw, dh);
      ctx.restore();
    } else {
      ctx.fillStyle = "rgba(15,18,24,0.85)";
      ctx.font = `700 ${Math.round(labelR * 0.52)}px system-ui, sans-serif`;
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillText("♪", 0, 2);
    }

    // Label border ring & machined brass spindle
    ctx.strokeStyle = "rgba(255,255,255,0.34)";
    ctx.lineWidth = 1.5;
    ctx.beginPath();
    ctx.arc(0, 0, labelR, 0, Math.PI * 2);
    ctx.stroke();

    ctx.fillStyle = "#0a0c10";
    ctx.beginPath();
    ctx.arc(0, 0, Math.max(6, maxR * 0.036), 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = "rgba(235,212,162,0.85)";
    ctx.lineWidth = 1.8;
    ctx.beginPath();
    ctx.arc(0, 0, Math.max(6, maxR * 0.036), 0, Math.PI * 2);
    ctx.stroke();
    ctx.restore();

    // 7. Precision Brushed-Aluminum & Gold Tonearm (upper-right gimbal pivot)
    const armPivotX = Math.min(w - 28, cx + maxR * 1.03);
    const armPivotY = Math.max(28, cy - maxR * 0.78);
    const armLen = maxR * 1.12;

    // Gimbal base housing
    ctx.save();
    ctx.shadowColor = "rgba(0,0,0,0.55)";
    ctx.shadowBlur = 14;
    ctx.fillStyle = "rgba(255,255,255,0.16)";
    ctx.beginPath();
    ctx.arc(armPivotX, armPivotY, Math.max(15, maxR * 0.092), 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = "#191f2a";
    ctx.beginPath();
    ctx.arc(armPivotX, armPivotY, Math.max(11, maxR * 0.068), 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = "rgba(232,202,146,0.72)";
    ctx.lineWidth = 1.6;
    ctx.stroke();
    ctx.restore();

    // Arm sweep: parked = 4 deg, playing = 21 deg .. 30 deg following real track progress!
    const targetPlayAngle = 21 + Math.max(0, Math.min(1, progressFrac)) * 9;
    const armAngleDeg = 4 + (targetPlayAngle - 4) * vsTonearmProgress;
    ctx.save();
    ctx.translate(armPivotX, armPivotY);
    ctx.rotate((armAngleDeg * Math.PI) / 180);

    // Cast shadow of tonearm
    ctx.strokeStyle = "rgba(0,0,0,0.45)";
    ctx.lineWidth = 5;
    ctx.lineCap = "round";
    ctx.beginPath();
    ctx.moveTo(4, -10);
    ctx.lineTo(4, armLen * 0.85);
    ctx.stroke();

    // Counterweight cylinder at tail
    ctx.strokeStyle = "#8e99aa";
    ctx.lineWidth = 8.5;
    ctx.beginPath();
    ctx.moveTo(0, -18);
    ctx.lineTo(0, -7);
    ctx.stroke();

    // Main brushed-metal tube
    const tubeGrad = ctx.createLinearGradient(-3, 0, 3, 0);
    tubeGrad.addColorStop(0, "#9aa5b4");
    tubeGrad.addColorStop(0.5, "#f0f4fa");
    tubeGrad.addColorStop(1, "#7d8898");
    ctx.strokeStyle = tubeGrad;
    ctx.lineWidth = 4;
    ctx.beginPath();
    ctx.moveTo(0, -10);
    ctx.lineTo(0, armLen * 0.83);
    ctx.stroke();

    // Pivot cap ring
    ctx.fillStyle = vsAccentHex;
    ctx.beginPath();
    ctx.arc(0, 0, 4.5, 0, Math.PI * 2);
    ctx.fill();

    // Angled headshell & glowing MC cartridge
    ctx.translate(0, armLen * 0.83);
    ctx.rotate((20 * Math.PI) / 180);
    ctx.strokeStyle = tubeGrad;
    ctx.lineWidth = 3.6;
    ctx.beginPath();
    ctx.moveTo(0, 0);
    ctx.lineTo(0, armLen * 0.15);
    ctx.stroke();

    ctx.fillStyle = "#1c222d";
    ctx.strokeStyle = vsAccentHex;
    ctx.lineWidth = 1.6;
    ctx.beginPath();
    ctx.roundRect(-6.5, armLen * 0.08, 13, Math.max(20, armLen * 0.14), 3);
    ctx.fill();
    ctx.stroke();

    // Glowing stylus tip indicator when tracking
    if (vsTonearmProgress > 0.7) {
      ctx.fillStyle = vsAccentHex;
      ctx.shadowColor = vsAccentHex;
      ctx.shadowBlur = 10;
      ctx.beginPath();
      ctx.arc(0, armLen * 0.19, 2.6, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }

  // ───────── Canvas Mode 2: Dual Vintage Backlit Analog VU Meters ─────────
  function drawVintageDualVuCanvas(ctx, w, h, left, right, isLight) {
    const padX = 12;
    const gap = 18;
    const sideBySide = w > h * 1.15;
    const cardW = sideBySide ? (w - padX * 2 - gap) / 2 : w - padX * 2;
    const cardH = sideBySide ? Math.min(h - 24, cardW * 0.72) : Math.min((h - 32 - gap) / 2, cardW * 0.54);
    const startY = sideBySide ? (h - cardH) / 2 : (h - (cardH * 2 + gap)) / 2;

    const drawOne = (x, y, cw, ch, lvl, label) => {
      ctx.save();
      const grad = ctx.createRadialGradient(x + cw / 2, y + ch * 0.88, 12, x + cw / 2, y + ch * 0.88, Math.max(cw, ch) * 0.82);
      if (isLight) {
        grad.addColorStop(0, "rgba(255,248,230,0.96)");
        grad.addColorStop(0.6, "rgba(241,232,210,0.95)");
        grad.addColorStop(1, "rgba(226,214,186,0.95)");
      } else {
        grad.addColorStop(0, rgbaAccent(0.24));
        grad.addColorStop(0.55, "rgba(24,20,14,0.88)");
        grad.addColorStop(1, "rgba(7,9,13,0.94)");
      }
      ctx.fillStyle = grad;
      ctx.strokeStyle = isLight ? "rgba(160,115,38,0.42)" : "rgba(255,255,255,0.18)";
      ctx.lineWidth = 1.2;
      ctx.beginPath();
      ctx.roundRect(x, y, cw, ch, 18);
      ctx.fill();
      ctx.stroke();

      ctx.beginPath();
      ctx.roundRect(x, y, cw, ch, 18);
      ctx.clip();

      const px = x + cw / 2;
      const py = y + ch * 1.16;
      const sr = Math.min(cw * 0.56, ch * 0.90);
      const minDeg = -44, maxDeg = 44, redDeg = 18;
      const toRad = d => ((d - 90) * Math.PI) / 180;

      // Scale arcs
      ctx.lineWidth = 2.2;
      ctx.strokeStyle = isLight ? "rgba(60,46,24,0.62)" : "rgba(238,242,247,0.62)";
      ctx.beginPath();
      ctx.arc(px, py, sr, toRad(minDeg), toRad(redDeg));
      ctx.stroke();

      ctx.lineWidth = 3.2;
      ctx.strokeStyle = "#e04848";
      ctx.beginPath();
      ctx.arc(px, py, sr, toRad(redDeg), toRad(maxDeg));
      ctx.stroke();

      // Major ticks + dB labels
      const ticks = [-44, -31, -19, -8, 5, 18, 31, 44];
      const lbls = ["-20", "-10", "-7", "-5", "-3", "0", "+2", "+3"];
      ctx.font = "700 10.5px system-ui, sans-serif";
      ctx.textAlign = "center";
      ticks.forEach((d, i) => {
        const rad = toRad(d);
        const red = d > 18;
        ctx.strokeStyle = red ? "#e85656" : (isLight ? "#554224" : "rgba(238,242,247,0.75)");
        ctx.lineWidth = i === 5 ? 2 : 1.3;
        ctx.beginPath();
        ctx.moveTo(px + Math.cos(rad) * (sr - 7), py + Math.sin(rad) * (sr - 7));
        ctx.lineTo(px + Math.cos(rad) * (sr + 3), py + Math.sin(rad) * (sr + 3));
        ctx.stroke();
        ctx.fillStyle = red ? "#f06464" : (isLight ? "#624c28" : "rgba(238,242,247,0.72)");
        ctx.fillText(lbls[i], px + Math.cos(rad) * (sr + 15), py + Math.sin(rad) * (sr + 15) + 3);
      });

      // Serif VU watermark & channel label
      ctx.font = "700 18px Georgia, serif";
      ctx.fillStyle = rgbaAccent(0.68);
      ctx.fillText("VU", px, y + ch * 0.62);

      ctx.font = "700 10.5px system-ui, sans-serif";
      ctx.textAlign = "left";
      ctx.fillStyle = isLight ? "rgba(60,46,24,0.65)" : "rgba(220,228,240,0.58)";
      ctx.fillText(label, x + 16, y + 22);

      // Peak LED indicator
      const hot = lvl > 0.80;
      ctx.fillStyle = hot ? "#ff4d4d" : "rgba(255,255,255,0.16)";
      if (hot) { ctx.shadowColor = "#ff4d4d"; ctx.shadowBlur = 10; }
      ctx.beginPath();
      ctx.arc(x + cw - 18, y + 18, 4, 0, Math.PI * 2);
      ctx.fill();
      ctx.shadowBlur = 0;

      // Needle with cast shadow
      const nDeg = minDeg + (maxDeg - minDeg) * Math.max(0, Math.min(1, lvl));
      const nRad = toRad(nDeg);
      const tx = px + Math.cos(nRad) * (sr + 3);
      const ty = py + Math.sin(nRad) * (sr + 3);
      ctx.lineCap = "round";
      ctx.lineWidth = 3;
      ctx.strokeStyle = "rgba(0,0,0,0.38)";
      ctx.beginPath();
      ctx.moveTo(px + 2, py + 2);
      ctx.lineTo(tx + 2, ty + 2);
      ctx.stroke();

      ctx.lineWidth = 2.2;
      ctx.strokeStyle = hot ? "#ff6a5e" : (isLight ? "#8a5a12" : "#faf6ee");
      ctx.beginPath();
      ctx.moveTo(px, py);
      ctx.lineTo(tx, ty);
      ctx.stroke();

      // Machined pivot cap
      ctx.fillStyle = "rgba(0,0,0,0.45)";
      ctx.beginPath();
      ctx.arc(px, y + ch - 2, 16, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = vsAccentHex;
      ctx.beginPath();
      ctx.arc(px, y + ch - 2, 6, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
    };

    if (sideBySide) {
      drawOne(padX, startY, cardW, cardH, left, "LEFT CH");
      drawOne(padX + cardW + gap, startY, cardW, cardH, right, "RIGHT CH");
    } else {
      drawOne(padX, startY, cardW, cardH, left, "LEFT CH");
      drawOne(padX, startY + cardH + gap, cardW, cardH, right, "RIGHT CH");
    }
  }

  // ───────── Canvas Mode 3: 36-Bar Mirror-Reflection Spectrum ─────────
  function drawMirrorSpectrumCanvas(ctx, w, h, isLight) {
    const padX = 16;
    const top = 20;
    const horizon = h * 0.70;
    const maxBarH = Math.max(48, horizon - top);
    const mirrorH = Math.max(24, (h - horizon - 20) * 0.82);
    const gap = 4.5;
    const bw = (w - padX * 2 - gap * (VS_SPEC_BARS - 1)) / VS_SPEC_BARS;
    if (bw < 2) return;
    const rad = Math.min(bw / 2, 4);

    // Horizon line
    ctx.fillStyle = isLight ? "rgba(20,24,32,0.14)" : "rgba(255,255,255,0.16)";
    ctx.fillRect(padX, horizon, w - padX * 2, 1);

    const mainGrad = ctx.createLinearGradient(0, top, 0, horizon);
    mainGrad.addColorStop(0, isLight ? "#7c500d" : "#fffcf5");
    mainGrad.addColorStop(0.45, vsAccentHex);
    mainGrad.addColorStop(1, rgbaAccent(0.55));

    const mirGrad = ctx.createLinearGradient(0, horizon, 0, horizon + mirrorH);
    mirGrad.addColorStop(0, rgbaAccent(0.32));
    mirGrad.addColorStop(1, "rgba(0,0,0,0)");

    for (let i = 0; i < VS_SPEC_BARS; i++) {
      const x = padX + i * (bw + gap);
      const mag = Math.max(vsBarLevel[i], 0.025);
      const bh = mag * maxBarH;
      ctx.fillStyle = mainGrad;
      ctx.beginPath();
      ctx.roundRect(x, horizon - bh, bw, bh, rad);
      ctx.fill();

      // Mirror reflection below horizon
      ctx.fillStyle = mirGrad;
      const mh = mag * mirrorH;
      ctx.beginPath();
      ctx.roundRect(x, horizon + 2, bw, mh, rad);
      ctx.fill();

      // Floating peak cap
      const peakMag = Math.max(vsBarPeak[i], mag);
      ctx.fillStyle = isLight ? "#8c5c10" : "rgba(255,250,240,0.92)";
      ctx.beginPath();
      ctx.roundRect(x, horizon - peakMag * maxBarH - 5, bw, 2.5, 1.2);
      ctx.fill();
    }
  }

  // ───────── Canvas Mode 4: Minimalist Hi-Fi Digital Clock ─────────
  function drawHiFiClockCanvas(ctx, w, h, isLight) {
    const now = new Date();
    const hh = String(now.getHours()).padStart(2, "0");
    const mm = String(now.getMinutes()).padStart(2, "0");
    const sec = now.getSeconds();
    const ms = now.getMilliseconds();
    const cx = w / 2;
    const cy = h * 0.48;

    const glowR = Math.min(w, h) * 0.52;
    const halo = ctx.createRadialGradient(cx, cy, 10, cx, cy, glowR);
    halo.addColorStop(0, rgbaAccent(isLight ? 0.16 : 0.24));
    halo.addColorStop(1, "rgba(0,0,0,0)");
    ctx.fillStyle = halo;
    ctx.beginPath();
    ctx.arc(cx, cy, glowR, 0, Math.PI * 2);
    ctx.fill();

    // Date + Weekday
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    ctx.font = "600 15px system-ui, -apple-system, sans-serif";
    ctx.fillStyle = isLight ? "rgba(22,24,30,0.68)" : "rgba(228,234,242,0.75)";
    ctx.fillText(`${now.getMonth() + 1} 月 ${now.getDate()} 日  ·  ${CN_WEEKDAYS[now.getDay()]}`, cx, cy - 82);

    // Giant tabular digits with breathing colon
    const digitSize = Math.min(w * 0.24, h * 0.34, 124);
    ctx.font = `700 ${Math.round(digitSize)}px -apple-system, BlinkMacSystemFont, "SF Pro Display", system-ui, sans-serif`;
    const hhW = ctx.measureText(hh).width;
    const colW = ctx.measureText(":").width;
    const mmW = ctx.measureText(mm).width;
    const gap = 8;
    const startX = cx - (hhW + colW + mmW + gap * 2) / 2;

    ctx.textAlign = "left";
    ctx.fillStyle = isLight ? "#14181f" : "#faf8f4";
    ctx.fillText(hh, startX, cy);

    const pulse = 0.45 + 0.55 * Math.cos((ms / 1000) * Math.PI * 2);
    ctx.fillStyle = rgbaAccent(0.45 + pulse * 0.55);
    ctx.fillText(":", startX + hhW + gap, cy - digitSize * 0.06);

    ctx.fillStyle = isLight ? "#14181f" : "#faf8f4";
    ctx.fillText(mm, startX + hhW + gap + colW + gap, cy);

    // Continuous 60-second sweep bar
    const barW = Math.min(w * 0.56, 260);
    const barH = 3.5;
    const barY = cy + digitSize * 0.58;
    const barL = cx - barW / 2;
    ctx.fillStyle = isLight ? "rgba(20,24,32,0.12)" : "rgba(255,255,255,0.16)";
    ctx.beginPath();
    ctx.roundRect(barL, barY, barW, barH, 2);
    ctx.fill();

    const frac = (sec + ms / 1000) / 60;
    const fg = ctx.createLinearGradient(barL, 0, barL + barW, 0);
    fg.addColorStop(0, rgbaAccent(0.75));
    fg.addColorStop(1, isLight ? "#8c5c10" : "#faf8f4");
    ctx.fillStyle = fg;
    ctx.beginPath();
    ctx.roundRect(barL, barY, Math.max(6, barW * frac), barH, 2);
    ctx.fill();
  }

  // ───────── Main 60fps Update Loop ─────────
  function updateVsFrame() {
    const el = $("vinylScreensaver");
    if (!el || !vsOpen) return;

    const nowMs = performance.now();
    const dt = vsLastFrameMs ? Math.min(0.1, Math.max(0.008, (nowMs - vsLastFrameMs) / 1000)) : 0.016;
    vsLastFrameMs = nowMs;

    const tr = lastState?.nowPlaying || lastState?.queue?.[lastState?.index] || null;
    const playing = vsPlayingNow();
    el.classList.toggle("vs-playing", playing);

    // Smoothly crossfade cover-derived accent & vinyl tint palette
    const lerpC = Math.min(1, dt * 3.8);
    for (let i = 0; i < 3; i++) {
      vsAccentRgb[i] += (vsTargetRgb[i] - vsAccentRgb[i]) * lerpC;
      vsVinylRgb[i] += (vsTargetVinylRgb[i] - vsVinylRgb[i]) * lerpC;
    }
    vsAccentHex = `rgb(${Math.round(vsAccentRgb[0])}, ${Math.round(vsAccentRgb[1])}, ${Math.round(vsAccentRgb[2])})`;
    el.style.setProperty("--vs-accent", vsAccentHex);
    el.style.setProperty("--vs-accent-soft", rgbaAccent(0.22));
    el.style.setProperty("--vs-accent-glow", rgbaAccent(0.35));

    // Real turntable platter inertia & tonearm physics (matching Android ScreensaverVisualView)
    if (!vsVinylDragActive) {
      const targetSpeed = playing ? 42 : 0; // deg/sec (~33.3 RPM feel)
      vsVinylSpeed += (targetSpeed - vsVinylSpeed) * Math.min(1, dt * 4.2);
      vsVinylAngleDeg = (vsVinylAngleDeg + vsVinylSpeed * dt + 360) % 360;
    }
    const targetArm = (playing || vsScrubbing) ? 1 : 0;
    vsTonearmProgress += (targetArm - vsTonearmProgress) * Math.min(1, dt * 4.8);

    // Audio energy / VU / Spectrum physics
    const sample = typeof sampleAudioEnergy === "function"
      ? sampleAudioEnergy(nowMs / 1000)
      : { left: 0, right: 0, bins: null, env: 0.5, active: playing };
    if (sample.active) {
      vsSmoothVuL += (sample.left - vsSmoothVuL) * (sample.left > vsSmoothVuL ? 0.36 : 0.14);
      vsSmoothVuR += (sample.right - vsSmoothVuR) * (sample.right > vsSmoothVuR ? 0.36 : 0.14);
      for (let i = 0; i < VS_SPEC_BARS; i++) {
        let target = 0.03;
        if (sample.bins && sample.bins.length) {
          const idx = Math.min(sample.bins.length - 1, Math.floor(Math.pow(i / VS_SPEC_BARS, 1.32) * sample.bins.length * 0.78));
          target = Math.max(0.03, sample.bins[idx] / 255);
        } else {
          const shape = Math.exp(-Math.pow((i - VS_SPEC_BARS * 0.28) / (VS_SPEC_BARS * 0.44), 2));
          const wave = 0.55 + 0.28 * Math.sin((nowMs / 1000) * (4.1 + i * 0.35) + i * 0.58) + 0.17 * Math.cos((nowMs / 1000) * (7.9 - i * 0.13));
          target = Math.max(0.04, Math.min(0.96, (sample.env || 0.56) * (0.34 + 0.66 * shape) * wave));
        }
        vsBarLevel[i] += (target - vsBarLevel[i]) * (target > vsBarLevel[i] ? 0.42 : 0.16);
        if (vsBarLevel[i] >= vsBarPeak[i]) vsBarPeak[i] = vsBarLevel[i];
        else vsBarPeak[i] *= 0.965;
      }
    } else {
      vsSmoothVuL *= 0.86;
      vsSmoothVuR *= 0.86;
      for (let i = 0; i < VS_SPEC_BARS; i++) {
        vsBarLevel[i] *= 0.84;
        vsBarPeak[i] *= 0.92;
      }
    }

    // Track metadata, clock & cover artwork
    const clk = $("vsClock");
    if (clk) {
      const d = new Date();
      clk.textContent = `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
    }

    const tid = tr?.id || null;
    if (tid !== vsLastTrackId) {
      vsLastTrackId = tid;
      if (tr && typeof fetchAndRenderLyrics === "function") fetchAndRenderLyrics(tr);
    }
    if ($("vsTitle")) $("vsTitle").textContent = tr?.title || "等待播放…";
    if ($("vsSubtitle")) $("vsSubtitle").textContent = tr ? [tr.artist, tr.album].filter(Boolean).join(" · ") : "听音室 · Hi-Res Lossless";
    if ($("vsAudioBadge")) {
      $("vsAudioBadge").textContent = tr?.audioBadge || (tr?.audioFormat ? String(tr.audioFormat).toUpperCase() : "HI-FI LOSSLESS");
    }

    const covUrl = tr ? getArtworkUrl(tr, 640) : "";
    if (covUrl !== vsLastCoverUrl) {
      vsLastCoverUrl = covUrl;
      const bg = $("vsBackdrop");
      const knownMissing = covUrl && typeof isArtworkUrlFailed === "function" && isArtworkUrlFailed(covUrl);
      if (bg) bg.style.backgroundImage = (covUrl && !knownMissing) ? `url("${covUrl}")` : "none";
      if (covUrl && !knownMissing) {
        const img = new Image();
        img.crossOrigin = "anonymous";
        img.onload = () => {
          vsCoverImg = img;
          extractAccentFromImage(img);
        };
        img.onerror = () => {
          if (typeof markArtworkUrlFailed === "function") markArtworkUrlFailed(covUrl);
          vsCoverImg = null;
          if (bg) bg.style.backgroundImage = "none";
          setFallbackPaletteForTrack(tr);
        };
        img.src = covUrl;
      } else {
        vsCoverImg = null;
        setFallbackPaletteForTrack(tr);
      }
    }

    if ($("vsPlayIcon")) $("vsPlayIcon").setAttribute("href", playing ? "#i-pause" : "#i-play");

    // Progress bar & live elapsed / total duration
    const prog = typeof livePlaybackProgress === "function"
      ? livePlaybackProgress()
      : { pos: Number(lastState?.position || 0) / 1000, dur: Number(lastState?.duration || (tr?.duration ? tr.duration * 1000 : 0)) / 1000 };
    const durSec = Math.max(0, prog.dur || (tr?.duration ? Number(tr.duration) : 0));
    const curSec = vsScrubbing
      ? vsScrubFrac * (vsScrubDur || durSec)
      : Math.max(0, Math.min(durSec || 1e9, prog.pos));
    const frac = durSec > 0 ? Math.max(0, Math.min(1, curSec / durSec)) : 0;
    if ($("vsProgressFill")) $("vsProgressFill").style.width = `${(frac * 100).toFixed(2)}%`;
    if ($("vsProgressThumb")) $("vsProgressThumb").style.left = `${(frac * 100).toFixed(2)}%`;
    if ($("vsCurTime")) $("vsCurTime").textContent = typeof formatTime === "function" ? formatTime(curSec) : "0:00";
    if ($("vsDurTime")) $("vsDurTime").textContent = durSec > 0 && typeof formatTime === "function" ? formatTime(durSec) : "0:00";

    // Synced large bilingual lyrics
    const lyr = getVsLyricTriplet();
    if ($("vsLyricPrev")) $("vsLyricPrev").textContent = lyr.has ? lyr.prev : "";
    if ($("vsLyricCur")) {
      $("vsLyricCur").textContent = lyr.has
        ? (lyr.cur || "♪")
        : (tr ? (playing ? "沉浸聆听无损原音 · 暂无同步歌词" : "已暂停") : "在听音室挑选一张唱片开始聆听");
    }
    if ($("vsLyricTrans")) {
      $("vsLyricTrans").textContent = lyr.has ? lyr.trans : "";
      $("vsLyricTrans").hidden = !(lyr.has && lyr.trans);
    }
    if ($("vsLyricNext")) $("vsLyricNext").textContent = lyr.has ? lyr.next : "";

    // Render Main Retina Visual Canvas
    const canvas = $("vsVisualCanvas");
    if (canvas) {
      const rect = canvas.getBoundingClientRect();
      if (rect.width > 40 && rect.height > 40) {
        const dpr = Math.min(2, window.devicePixelRatio || 1);
        const tw = Math.round(rect.width * dpr);
        const th = Math.round(rect.height * dpr);
        if (canvas.width !== tw || canvas.height !== th) {
          canvas.width = tw;
          canvas.height = th;
        }
        const ctx = canvas.getContext("2d");
        if (ctx) {
          ctx.save();
          ctx.scale(dpr, dpr);
          ctx.clearRect(0, 0, rect.width, rect.height);
          const isLight = document.documentElement.dataset.theme === "light";
          if (vsVisualMode === "vinyl") {
            drawHiFiVinylCanvas(ctx, rect.width, rect.height, frac, isLight);
          } else if (vsVisualMode === "vu") {
            drawVintageDualVuCanvas(ctx, rect.width, rect.height, vsSmoothVuL, vsSmoothVuR, isLight);
          } else if (vsVisualMode === "spectrum") {
            drawMirrorSpectrumCanvas(ctx, rect.width, rect.height, isLight);
          } else {
            drawHiFiClockCanvas(ctx, rect.width, rect.height, isLight);
          }
          ctx.restore();
        }
      }
    }
  }

  function startVsLoop() {
    if (vsRaf) return;
    vsLastFrameMs = performance.now();
    const step = () => {
      vsRaf = 0;
      if (!vsOpen) return;
      updateVsFrame();
      vsRaf = requestAnimationFrame(step);
    };
    vsRaf = requestAnimationFrame(step);
  }

  function startVsBurnInDrift() {
    clearInterval(vsDriftTimer);
    const applyDrift = () => {
      const stage = $("vsStageInner");
      if (!stage) return;
      vsDriftStep = (vsDriftStep + 1) % 360;
      const rad = vsDriftStep * (Math.PI / 180) * 37;
      const dx = Math.round(Math.sin(rad) * 8);
      const dy = Math.round(Math.cos(rad * 0.7) * 6);
      stage.style.transform = `translate3d(${dx}px, ${dy}px, 0)`;
    };
    vsDriftTimer = setInterval(applyDrift, 60000);
  }

  function openVinylScreensaver() {
    const el = $("vinylScreensaver");
    if (!el) return;
    vsOpen = true;
    el.hidden = false;
    el.removeAttribute("inert");
    requestAnimationFrame(() => el.classList.add("active"));
    syncVsControls();
    updateVsFrame();
    startVsLoop();
    startVsBurnInDrift();
    bumpVsHudActivity();
    requestVsWakeLock();
  }

  function closeVinylScreensaver() {
    const el = $("vinylScreensaver");
    if (!el || !vsOpen) return;
    vsOpen = false;
    el.classList.remove("active", "vs-idle");
    el.setAttribute("inert", "");
    clearTimeout(vsIdleTimer);
    clearInterval(vsDriftTimer);
    if (vsRaf) {
      cancelAnimationFrame(vsRaf);
      vsRaf = 0;
    }
    releaseVsWakeLock();
    const stage = $("vsStageInner");
    if (stage) stage.style.transform = "";
    if (document.fullscreenElement === el) {
      document.exitFullscreen?.().catch(() => {});
    }
    setTimeout(() => { if (!vsOpen) el.hidden = true; }, 220);
  }

  function toggleVinylScreensaver() {
    if (vsOpen) closeVinylScreensaver();
    else openVinylScreensaver();
  }

  // Wire triggers & HUD controls
  for (const id of ["btnStageVinylScreensaver", "fsBtnVinylScreensaver"]) {
    if ($(id)) $(id).addEventListener("click", openVinylScreensaver);
  }
  if ($("vsBtnClose")) $("vsBtnClose").addEventListener("click", closeVinylScreensaver);
  if ($("vsBtnPrev")) $("vsBtnPrev").addEventListener("click", () => { runPlaybackControl("previous"); bumpVsHudActivity(); });
  if ($("vsBtnPlay")) $("vsBtnPlay").addEventListener("click", () => { runPlaybackControl("toggle"); bumpVsHudActivity(); });
  if ($("vsBtnNext")) $("vsBtnNext").addEventListener("click", () => { runPlaybackControl("next"); bumpVsHudActivity(); });
  if ($("vsBtnToggleLyrics")) {
    $("vsBtnToggleLyrics").addEventListener("click", () => {
      vsShowLyrics = !vsShowLyrics;
      try { localStorage.setItem(VS_LYR_KEY, vsShowLyrics ? "1" : "0"); } catch {}
      syncVsControls();
      bumpVsHudActivity();
    });
  }
  if ($("vsBtnNativeFs")) {
    $("vsBtnNativeFs").addEventListener("click", () => {
      const el = $("vinylScreensaver");
      if (!el) return;
      if (document.fullscreenElement) document.exitFullscreen?.().catch(() => {});
      else el.requestFullscreen?.().catch(() => {});
      bumpVsHudActivity();
    });
  }
  document.querySelectorAll("[data-vs-mode]").forEach(btn => {
    btn.addEventListener("click", () => {
      vsVisualMode = btn.dataset.vsMode || "vinyl";
      try { localStorage.setItem(VS_MODE_KEY, vsVisualMode); } catch {}
      syncVsControls();
      bumpVsHudActivity();
    });
  });

  const vsRoot = $("vinylScreensaver");
  if (vsRoot) {
    ["mousemove", "mousedown", "touchstart", "click"].forEach(evt => {
      vsRoot.addEventListener(evt, bumpVsHudActivity, { passive: true });
    });
  }

  // Interactive Progress Bar Scrubbing (click or drag smoothly)
  const vsProgTrack = $("vsProgressTrack");
  if (vsProgTrack) {
    const fracFromEvt = e => {
      const r = vsProgTrack.getBoundingClientRect();
      return r.width > 0 ? Math.max(0, Math.min(1, (e.clientX - r.left) / r.width)) : 0;
    };
    const updateTip = (f, show) => {
      const tip = $("vsSeekTip");
      const dur = typeof livePlaybackDuration === "function" ? livePlaybackDuration() : 0;
      if (!tip) return;
      if (!show || dur <= 0) { tip.hidden = true; return; }
      tip.textContent = formatTime(f * dur);
      tip.style.left = `${(f * 100).toFixed(2)}%`;
      tip.hidden = false;
    };
    vsProgTrack.addEventListener("pointerdown", e => {
      const dur = typeof livePlaybackDuration === "function" ? livePlaybackDuration() : 0;
      if (dur <= 0) return;
      e.preventDefault();
      vsProgTrack.setPointerCapture?.(e.pointerId);
      vsScrubbing = true;
      vsScrubDur = dur;
      vsScrubFrac = fracFromEvt(e);
      vsProgTrack.classList.add("scrubbing");
      updateTip(vsScrubFrac, true);
      bumpVsHudActivity();
    });
    vsProgTrack.addEventListener("pointermove", e => {
      const f = fracFromEvt(e);
      if (vsScrubbing) {
        vsScrubFrac = f;
        updateTip(f, true);
      } else {
        updateTip(f, true);
      }
    });
    vsProgTrack.addEventListener("pointerleave", () => {
      if (!vsScrubbing) updateTip(0, false);
    });
    const finishProgScrub = e => {
      if (!vsScrubbing) return;
      vsScrubFrac = fracFromEvt(e);
      const target = vsScrubFrac * vsScrubDur;
      vsScrubbing = false;
      vsProgTrack.classList.remove("scrubbing");
      updateTip(0, false);
      vsCommitSeekSec(target);
    };
    vsProgTrack.addEventListener("pointerup", finishProgScrub);
    vsProgTrack.addEventListener("pointercancel", () => {
      vsScrubbing = false;
      vsProgTrack.classList.remove("scrubbing");
      updateTip(0, false);
    });
  }

  // Interactive Vinyl Platter Direct Drag & Groove Drop Scrubbing
  const vsCanvasEl = $("vsVisualCanvas");
  if (vsCanvasEl) {
    const localPos = e => {
      const r = vsCanvasEl.getBoundingClientRect();
      return { x: e.clientX - r.left, y: e.clientY - r.top };
    };
    vsCanvasEl.addEventListener("pointerdown", e => {
      if (vsVisualMode !== "vinyl") return;
      const dur = typeof livePlaybackDuration === "function" ? livePlaybackDuration() : 0;
      if (dur <= 0 || vsVinylGeom.maxR < 40) return;
      const { x, y } = localPos(e);
      const d = Math.hypot(x - vsVinylGeom.cx, y - vsVinylGeom.cy);
      if (d > vsVinylGeom.maxR * 1.06) return;
      e.preventDefault();
      vsCanvasEl.setPointerCapture?.(e.pointerId);
      vsVinylDragActive = true;
      vsVinylDragMoved = false;
      vsScrubbing = true;
      vsScrubDur = dur;
      const cur = typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : 0;
      vsScrubFrac = Math.max(0, Math.min(1, cur / dur));
      vsVinylLastAng = Math.atan2(y - vsVinylGeom.cy, x - vsVinylGeom.cx);
      vsVinylStartX = x;
      vsVinylStartY = y;
      vsCanvasEl.classList.add("grabbing");
      bumpVsHudActivity();
    });
    vsCanvasEl.addEventListener("pointermove", e => {
      if (!vsVinylDragActive) return;
      const { x, y } = localPos(e);
      if (Math.hypot(x - vsVinylStartX, y - vsVinylStartY) > 6) {
        vsVinylDragMoved = true;
      }
      const ang = Math.atan2(y - vsVinylGeom.cy, x - vsVinylGeom.cx);
      let dAng = ang - vsVinylLastAng;
      if (dAng > Math.PI) dAng -= Math.PI * 2;
      if (dAng < -Math.PI) dAng += Math.PI * 2;
      vsVinylLastAng = ang;

      // Rotate vinyl platter directly under pointer & scrub (1 full turn = 45s)
      const degDelta = (dAng * 180) / Math.PI;
      vsVinylAngleDeg = (vsVinylAngleDeg + degDelta + 360) % 360;
      const secDelta = (dAng / (Math.PI * 2)) * 45;
      if (vsScrubDur > 0) {
        vsScrubFrac = Math.max(0, Math.min(1, vsScrubFrac + secDelta / vsScrubDur));
        vsShowScrubHud(`${formatTime(vsScrubFrac * vsScrubDur)} / ${formatTime(vsScrubDur)}`);
      }
    });
    const finishVinylDrag = e => {
      if (!vsVinylDragActive) return;
      const { x, y } = localPos(e);
      // Simple tap on groove (without rotational drag) drops needle onto that radial groove!
      if (!vsVinylDragMoved) {
        const d = Math.hypot(x - vsVinylGeom.cx, y - vsVinylGeom.cy);
        const outer = vsVinylGeom.maxR * 0.96;
        const inner = vsVinylGeom.labelR * 1.06;
        if (d >= inner && d <= outer) {
          vsScrubFrac = Math.max(0, Math.min(1, (outer - d) / (outer - inner)));
        }
      }
      const target = vsScrubFrac * vsScrubDur;
      vsVinylDragActive = false;
      vsScrubbing = false;
      vsCanvasEl.classList.remove("grabbing");
      vsShowScrubHud("");
      vsCommitSeekSec(target);
    };
    vsCanvasEl.addEventListener("pointerup", finishVinylDrag);
    vsCanvasEl.addEventListener("pointercancel", () => {
      vsVinylDragActive = false;
      vsScrubbing = false;
      vsCanvasEl.classList.remove("grabbing");
      vsShowScrubHud("");
    });
  }

  document.addEventListener("visibilitychange", () => {
    if (vsOpen && document.visibilityState === "visible") requestVsWakeLock();
  });

  function hasBlockingModalForVinyl() {
    const hiddenModalIds = [
      "quickSearchModal",
      "peqModal",
      "signalPathModal",
      "classicalInsightsModal",
      "artistMergeModal",
      "creditWorksModal",
    ];
    for (const id of hiddenModalIds) {
      const el = $(id);
      if (el && !el.hidden) return true;
    }
    const booklet = $("bookletOverlay");
    if (booklet && !booklet.hidden) return true;
    if ($("fullscreenPlayer")?.classList.contains("active")) return true;
    if (document.querySelector(".modal-overlay.active, .modal-overlay.open, .output-overlay, .cg-overlay, dialog[open]")) {
      return true;
    }
    return false;
  }

  window.addEventListener("keydown", e => {
    const tag = (e.target?.tagName || "").toLowerCase();
    if (tag === "input" || tag === "textarea" || tag === "select" || e.target?.isContentEditable) return;
    if (e.metaKey || e.ctrlKey || e.altKey) return;
    if (vsOpen) {
      bumpVsHudActivity();
      if (e.key === "Escape" || e.key === "v" || e.key === "V") { e.preventDefault(); closeVinylScreensaver(); return; }
      if (e.key === " ") {
        e.preventDefault();
        runPlaybackControl("toggle");
        return;
      }
      if (e.key === "ArrowRight" || e.key === "n" || e.key === "N") { e.preventDefault(); runPlaybackControl("next"); return; }
      if (e.key === "ArrowLeft" || e.key === "p" || e.key === "P") { e.preventDefault(); runPlaybackControl("previous"); return; }
      return;
    }
    if (e.key === "v" || e.key === "V") {
      if (hasBlockingModalForVinyl()) return;
      e.preventDefault();
      openVinylScreensaver();
    }
  });
