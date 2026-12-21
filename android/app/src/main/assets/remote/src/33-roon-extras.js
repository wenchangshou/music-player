  // =========================================================================
  // 33-roon-extras.js — Hi-Fi VU Meter / Spectrum Visualizer, Proactive
  // Cross-Device Handoff Banner, LAN DLNA/UPnP Casting, Timed Private Share
  // Links, and High-DPI Listening Report Poster Generator
  // =========================================================================

  // --- 1. Fullscreen Hi-Fi Analog Dual VU Meter & 48-Band Spectrum ---
  const FS_VIZ_KEY = "lr_fs_viz_mode_v1";
  let fsVizMode = (() => {
    try {
      const v = localStorage.getItem(FS_VIZ_KEY) || "off";
      return ["off", "vu", "spectrum"].includes(v) ? v : "off";
    } catch { return "off"; }
  })();
  let fsVizRaf = 0;
  let vuNeedleL = 0;
  let vuNeedleR = 0;
  const specBars = new Float32Array(44);
  const specPeaks = new Float32Array(44);
  let vizBufL = null;
  let vizBufR = null;
  let vizBufFft = null;

  function syncFsVizButton() {
    const btn = $("fsBtnVizMode");
    const box = $("fsVizBox");
    const labels = { off: "VU / 频谱", vu: "VU 表", spectrum: "频谱仪" };
    if (btn) {
      btn.classList.toggle("active", fsVizMode !== "off");
      const lbl = btn.querySelector(".viz-lbl");
      if (lbl) lbl.textContent = labels[fsVizMode] || "VU / 频谱";
    }
    if (box) box.hidden = fsVizMode === "off";
    if (fsVizMode !== "off") {
      startFsVizLoop();
    } else if (fsVizRaf) {
      cancelAnimationFrame(fsVizRaf);
      fsVizRaf = 0;
    }
  }

  function cycleFsVizMode() {
    const order = ["off", "vu", "spectrum"];
    fsVizMode = order[(order.indexOf(fsVizMode) + 1) % order.length];
    try { localStorage.setItem(FS_VIZ_KEY, fsVizMode); } catch {}
    syncFsVizButton();
    const names = { off: "已关闭频谱与 VU 表", vu: "已开启经典模拟双指针 VU 表", spectrum: "已开启 Hi-Fi 实时频谱仪" };
    toast(names[fsVizMode], "i-sliders");
  }

  function isLiveAudioPlaying() {
    if (typeof webPlayerMode !== "undefined" && webPlayerMode) {
      if (typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) return true;
      return !!lastState?.playing;
    }
    return !!lastState?.playing;
  }

  function sampleAudioEnergy(tNowSec) {
    const playing = isLiveAudioPlaying();
    if (!playing) {
      return { left: 0, right: 0, bins: null, active: false };
    }
    // 1. Prefer real Web Audio AnalyserNode data when PEQ graph is connected & producing non-zero PCM
    if (typeof peqAnalyserL !== "undefined" && peqAnalyserL && peqAnalyserR && peqAnalyserFft) {
      if (!vizBufL) vizBufL = new Uint8Array(peqAnalyserL.fftSize);
      if (!vizBufR) vizBufR = new Uint8Array(peqAnalyserR.fftSize);
      if (!vizBufFft) vizBufFft = new Uint8Array(peqAnalyserFft.frequencyBinCount);
      peqAnalyserL.getByteTimeDomainData(vizBufL);
      peqAnalyserR.getByteTimeDomainData(vizBufR);
      peqAnalyserFft.getByteFrequencyData(vizBufFft);
      let sumL = 0, sumR = 0;
      for (let i = 0; i < vizBufL.length; i++) {
        const dl = (vizBufL[i] - 128) / 128;
        const dr = (vizBufR[i] - 128) / 128;
        sumL += dl * dl;
        sumR += dr * dr;
      }
      const rmsL = Math.sqrt(sumL / vizBufL.length);
      const rmsR = Math.sqrt(sumR / vizBufR.length);
      if (rmsL > 0.002 || rmsR > 0.002) {
        return {
          left: Math.min(1, rmsL * 3.2),
          right: Math.min(1, rmsR * 3.2),
          bins: vizBufFft,
          active: true,
        };
      }
    }
    // 2. Fallback: waveform-guided smooth harmonic envelope (works cleanly on 302 CDN streams without CORS)
    let env = 0.56;
    const tid = lastState?.nowPlaying?.id;
    const wf = tid && typeof waveformCache !== "undefined" ? waveformCache.get(tid) : null;
    if (wf && Array.isArray(wf.peaks) && wf.peaks.length && lastState?.duration > 0) {
      const posMs = typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() * 1000 : (lastState.position || 0);
      const frac = Math.max(0, Math.min(0.999, posMs / lastState.duration));
      const idx = Math.floor(frac * wf.peaks.length);
      const p0 = Number(wf.peaks[idx] || 0.45);
      const p1 = Number(wf.peaks[Math.min(wf.peaks.length - 1, idx + 1)] || p0);
      env = Math.max(0.18, Math.min(0.98, (p0 + p1) * 0.52));
    }
    const pulseL = 0.62 + 0.24 * Math.sin(tNowSec * 6.3) + 0.14 * Math.cos(tNowSec * 13.7);
    const pulseR = 0.62 + 0.24 * Math.sin(tNowSec * 5.9 + 0.7) + 0.14 * Math.cos(tNowSec * 11.3 + 0.4);
    return {
      left: Math.max(0.05, Math.min(0.96, env * pulseL)),
      right: Math.max(0.05, Math.min(0.96, env * pulseR)),
      bins: null,
      env,
      active: true,
    };
  }

  function drawAnalogVuMeter(ctx, w, h, left, right, isLight) {
    ctx.clearRect(0, 0, w, h);
    const gap = 12;
    const mw = (w - gap) / 2;
    const drawDial = (ox, label, val) => {
      // Warm champagne/obsidian meter faceplate
      const bgGrad = ctx.createLinearGradient(ox, 0, ox, h);
      if (isLight) {
        bgGrad.addColorStop(0, "#fdfbf5");
        bgGrad.addColorStop(1, "#f1e8d4");
      } else {
        bgGrad.addColorStop(0, "#1c1812");
        bgGrad.addColorStop(1, "#100e0b");
      }
      ctx.fillStyle = bgGrad;
      ctx.strokeStyle = isLight ? "rgba(184,125,32,0.38)" : "rgba(212,163,89,0.34)";
      ctx.lineWidth = 1.2;
      ctx.beginPath();
      ctx.roundRect(ox + 0.5, 0.5, mw - 1, h - 1, 10);
      ctx.fill();
      ctx.stroke();

      const cx = ox + mw / 2;
      const cy = h + 16;
      const r = Math.min(mw * 0.52, h * 0.96);
      const a0 = -Math.PI * 0.76;
      const a1 = -Math.PI * 0.24;
      const aRed = a0 + (a1 - a0) * 0.72;

      // Scale arc
      ctx.lineWidth = 2;
      ctx.strokeStyle = isLight ? "rgba(120,86,28,0.45)" : "rgba(212,163,89,0.52)";
      ctx.beginPath();
      ctx.arc(cx, cy, r, a0, aRed);
      ctx.stroke();
      ctx.strokeStyle = "#e05a5a";
      ctx.lineWidth = 2.6;
      ctx.beginPath();
      ctx.arc(cx, cy, r, aRed, a1);
      ctx.stroke();

      // Tick marks & dB labels
      const marks = [
        { p: 0.0, t: "-20" }, { p: 0.22, t: "-10" }, { p: 0.44, t: "-5" },
        { p: 0.60, t: "-2" }, { p: 0.72, t: "0" }, { p: 0.88, t: "+2" }, { p: 1.0, t: "+3" }
      ];
      ctx.font = "600 9px system-ui, sans-serif";
      ctx.textAlign = "center";
      marks.forEach(m => {
        const ang = a0 + (a1 - a0) * m.p;
        const isRed = m.p >= 0.72;
        ctx.strokeStyle = isRed ? "#e05a5a" : (isLight ? "#6b5431" : "#b8965d");
        ctx.lineWidth = 1.2;
        ctx.beginPath();
        ctx.moveTo(cx + Math.cos(ang) * (r - 5), cy + Math.sin(ang) * (r - 5));
        ctx.lineTo(cx + Math.cos(ang) * (r + 2), cy + Math.sin(ang) * (r + 2));
        ctx.stroke();
        ctx.fillStyle = isRed ? "#e05a5a" : (isLight ? "#735a30" : "#c7a872");
        ctx.fillText(m.t, cx + Math.cos(ang) * (r - 14), cy + Math.sin(ang) * (r - 14) + 3);
      });

      // Channel label
      ctx.fillStyle = isLight ? "rgba(115,90,48,0.65)" : "rgba(212,163,89,0.65)";
      ctx.font = "700 10px system-ui, sans-serif";
      ctx.fillText(`VU · ${label}`, cx, h - 10);

      // Needle with warm glow
      const ang = a0 + (a1 - a0) * Math.max(0, Math.min(1, val));
      ctx.save();
      ctx.strokeStyle = val > 0.75 ? "#ff6b6b" : (isLight ? "#9f6a16" : "#f0c97e");
      ctx.lineWidth = 2;
      ctx.shadowColor = isLight ? "rgba(184,125,32,0.28)" : "rgba(212,163,89,0.65)";
      ctx.shadowBlur = 6;
      ctx.beginPath();
      ctx.moveTo(cx + Math.cos(ang) * 14, cy + Math.sin(ang) * 14);
      ctx.lineTo(cx + Math.cos(ang) * (r + 3), cy + Math.sin(ang) * (r + 3));
      ctx.stroke();
      ctx.restore();
    };
    drawDial(0, "L", left);
    drawDial(mw + gap, "R", right);
  }

  function drawSpectrumBars(ctx, w, h, sample, tNowSec, isLight) {
    ctx.clearRect(0, 0, w, h);
    const n = specBars.length;
    const padX = 6;
    const gap = 3;
    const bw = Math.max(2, (w - padX * 2 - gap * (n - 1)) / n);
    for (let i = 0; i < n; i++) {
      let target = 0.02;
      if (sample.active) {
        if (sample.bins && sample.bins.length) {
          const binIdx = Math.min(sample.bins.length - 1, Math.floor(Math.pow(i / n, 1.35) * (sample.bins.length * 0.78)));
          target = Math.max(0.03, sample.bins[binIdx] / 255);
        } else {
          const shape = Math.exp(-Math.pow((i - n * 0.28) / (n * 0.42), 2));
          const wave = 0.55 + 0.28 * Math.sin(tNowSec * (4.2 + i * 0.37) + i * 0.6) + 0.17 * Math.cos(tNowSec * (8.1 - i * 0.14));
          target = Math.max(0.04, Math.min(0.96, (sample.env || 0.5) * (0.35 + 0.65 * shape) * wave));
        }
      }
      specBars[i] += (target - specBars[i]) * (target > specBars[i] ? 0.36 : 0.14);
      if (specBars[i] > specPeaks[i]) specPeaks[i] = specBars[i];
      else specPeaks[i] = Math.max(specBars[i], specPeaks[i] - 0.012);

      const x = padX + i * (bw + gap);
      const bh = Math.max(2, specBars[i] * (h - 10));
      const y = h - 4 - bh;
      const g = ctx.createLinearGradient(0, y, 0, h - 4);
      if (isLight) {
        g.addColorStop(0, "#b87d20");
        g.addColorStop(1, "rgba(184,125,32,0.28)");
      } else {
        g.addColorStop(0, "#f2ce85");
        g.addColorStop(0.65, "#d4a359");
        g.addColorStop(1, "rgba(212,163,89,0.22)");
      }
      ctx.fillStyle = g;
      ctx.beginPath();
      ctx.roundRect(x, y, bw, bh, 2);
      ctx.fill();

      // Peak hold cap
      const py = h - 4 - Math.max(2, specPeaks[i] * (h - 10));
      ctx.fillStyle = isLight ? "#8a5a12" : "#fff1cc";
      ctx.fillRect(x, py - 2, bw, 1.8);
    }
  }

  function startFsVizLoop() {
    if (fsVizRaf) return;
    const tick = () => {
      fsVizRaf = 0;
      if (fsVizMode === "off") return;
      const fsEl = $("fullscreenPlayer");
      const canvas = $("fsVizCanvas");
      if (fsEl && fsEl.classList.contains("active") && canvas) {
        const rect = canvas.getBoundingClientRect();
        if (rect.width > 40 && rect.height > 20) {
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
            const nowSec = performance.now() / 1000;
            const s = sampleAudioEnergy(nowSec);
            // Authentic VU needle ballistics (fast attack, smooth fallback)
            vuNeedleL += (s.left - vuNeedleL) * (s.left > vuNeedleL ? 0.28 : 0.11);
            vuNeedleR += (s.right - vuNeedleR) * (s.right > vuNeedleR ? 0.28 : 0.11);
            const isLight = document.documentElement.dataset.theme === "light";
            if (fsVizMode === "vu") {
              drawAnalogVuMeter(ctx, rect.width, rect.height, vuNeedleL, vuNeedleR, isLight);
            } else {
              drawSpectrumBars(ctx, rect.width, rect.height, s, nowSec, isLight);
            }
            ctx.restore();
          }
        }
      }
      fsVizRaf = requestAnimationFrame(tick);
    };
    fsVizRaf = requestAnimationFrame(tick);
  }

  if ($("fsBtnVizMode")) $("fsBtnVizMode").addEventListener("click", cycleFsVizMode);
  syncFsVizButton();

  // --- 2. Proactive Cross-Device Handoff Banner ---
  const HANDOFF_DISMISS_KEY = "lr_handoff_dismissed_v1";
  let lastHandoffCheckMs = 0;

  async function checkProactiveHandoffBanner(force = false) {
    if (!webPlayerMode) return;
    const now = Date.now();
    if (!force && now - lastHandoffCheckMs < 90000) return;
    lastHandoffCheckMs = now;
    try {
      const res = await call("handoff", { action: "get" });
      const ho = res?.handoff;
      if (!ho || !ho.trackId || !ho.title) return;
      const ageSec = Math.max(0, Math.floor(Date.now() / 1000 - Number(ho.updatedAt || 0)));
      if (ageSec > 86400) return;
      // Skip if this browser is already actively playing that track
      if (lastState?.playing && lastState?.nowPlaying?.id === ho.trackId) return;
      const sig = `${ho.trackId}:${ho.updatedAt}`;
      try {
        if (sessionStorage.getItem(HANDOFF_DISMISS_KEY) === sig) return;
      } catch {}
      showHandoffBanner(ho, sig, ageSec);
    } catch (_) {}
  }

  function showHandoffBanner(ho, sig, ageSec) {
    let el = $("proactiveHandoffBanner");
    if (!el) {
      el = document.createElement("div");
      el.id = "proactiveHandoffBanner";
      el.className = "handoff-banner";
      const main = document.querySelector(".app-main");
      if (main) main.prepend(el);
      else document.body.prepend(el);
    }
    const ago = ageSec < 60 ? "刚刚" : ageSec < 3600 ? `${Math.floor(ageSec / 60)} 分钟前` : `${Math.floor(ageSec / 3600)} 小时前`;
    const pos = typeof formatTime === "function" ? formatTime(Number(ho.positionMs || 0) / 1000) : "0:00";
    el.hidden = false;
    el.innerHTML = `
      <div class="handoff-banner-main">
        <span class="handoff-dot"></span>
        <div class="handoff-banner-txt">
          <strong>检测到「${escapeHtml(ho.deviceName || "另一台设备")}」${ago}正在聆听</strong>
          <span>《${escapeHtml(ho.title)}》${ho.artist ? ` · ${escapeHtml(ho.artist)}` : ""} · 进度 ${pos}</span>
        </div>
      </div>
      <div class="handoff-banner-acts">
        <button type="button" class="primary" id="btnHandoffBannerResume" style="padding:5px 12px;font-size:12px;">一键接力续播</button>
        <button type="button" class="ghost" id="btnHandoffBannerClose" style="padding:5px 9px;font-size:12px;">忽略</button>
      </div>
    `;
    el.querySelector("#btnHandoffBannerResume").onclick = async () => {
      try {
        const st = await call("handoff", { action: "resume" });
        if (st && typeof renderPlayback === "function") renderPlayback(st);
        try { sessionStorage.setItem(HANDOFF_DISMISS_KEY, sig); } catch {}
        el.hidden = true;
        toast(`已接力续播《${ho.title}》`, "i-devices");
      } catch (err) {
        toast(err.message || "接力续播失败", "i-info");
      }
    };
    el.querySelector("#btnHandoffBannerClose").onclick = () => {
      try { sessionStorage.setItem(HANDOFF_DISMISS_KEY, sig); } catch {}
      el.hidden = true;
    };
  }

  setTimeout(() => checkProactiveHandoffBanner(true), 3200);
  window.addEventListener("focus", () => checkProactiveHandoffBanner(false));

  // --- 3. LAN DLNA / UPnP Renderer Discovery & Lossless Casting Modal ---
  let activeDlnaDevice = null;

  async function openDlnaCastModal() {
    $("dlnaOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "dlnaOverlay";
    ov.className = "output-overlay";
    ov.innerHTML = `
      <div class="output-sheet" role="dialog" aria-label="局域网 DLNA / UPnP 无损投射" style="max-width:460px;">
        <div class="output-head">
          <div>
            <strong>📡 局域网 DLNA / UPnP 投射</strong>
            <div class="output-sub-kicker">将无损 FLAC / Hi-Res 直推客厅功放、数播与音响</div>
          </div>
          <button type="button" class="output-close" title="关闭">✕</button>
        </div>
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:10px;">
          <span id="dlnaStatusHint" style="font-size:12px;color:var(--muted);">正在扫描局域网 DLNA 渲染器…</span>
          <button type="button" id="btnDlnaRescan" class="subtle" style="padding:4px 10px;font-size:12px;">重新扫描</button>
        </div>
        <div id="dlnaDeviceList" style="display:flex;flex-direction:column;gap:8px;max-height:260px;overflow-y:auto;"></div>
        <div id="dlnaTransportBar" class="ritual-sec" style="margin-top:12px;" hidden>
          <div class="ritual-sec-title" id="dlnaActiveTitle">正在投射</div>
          <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
            <button type="button" class="subtle" id="btnDlnaResume">▶ 播放</button>
            <button type="button" class="subtle" id="btnDlnaPause">⏸ 暂停</button>
            <button type="button" class="ghost danger" id="btnDlnaStop">⏹ 停止</button>
            <label style="display:flex;align-items:center;gap:6px;margin-left:auto;font-size:12px;color:var(--muted);">
              音量 <input id="dlnaVolSlider" type="range" min="0" max="100" value="60" style="width:90px;">
            </label>
          </div>
        </div>
      </div>
    `;
    ov.addEventListener("click", e => { if (e.target === ov) ov.remove(); });
    ov.querySelector(".output-close").onclick = () => ov.remove();
    document.body.appendChild(ov);

    const listEl = ov.querySelector("#dlnaDeviceList");
    const hintEl = ov.querySelector("#dlnaStatusHint");
    const barEl = ov.querySelector("#dlnaTransportBar");
    const syncBar = () => {
      if (!activeDlnaDevice) { barEl.hidden = true; return; }
      barEl.hidden = false;
      ov.querySelector("#dlnaActiveTitle").textContent = `当前投射设备：${activeDlnaDevice.name}`;
    };
    syncBar();

    const scan = async () => {
      hintEl.textContent = "正在通过 SSDP 扫描局域网 DLNA 设备（约 2 秒）…";
      listEl.innerHTML = `<div style="padding:20px;text-align:center;color:var(--muted);font-size:12.5px;">扫描中…</div>`;
      try {
        const res = await call("dlna", { action: "discover" });
        const devs = Array.isArray(res.devices) ? res.devices : [];
        hintEl.textContent = devs.length
          ? `发现 ${devs.length} 台 DLNA 设备${res.lanIp ? ` · 本机 LAN ${res.lanIp}` : ""}`
          : `未发现局域网 DLNA 设备（请确保数播/功放与服务器在同一局域网）`;
        listEl.replaceChildren();
        if (!devs.length) {
          listEl.innerHTML = `<div style="padding:18px;text-align:center;color:var(--muted);font-size:12px;border:1px dashed var(--border);border-radius:10px;">未检测到 UPnP MediaRenderer 设备。<br>注：公网云服务器无法发现家庭内网设备，在本地服务器（如本机/NAS）访问即可直推客厅硬件。</div>`;
          return;
        }
        devs.forEach(dev => {
          const row = document.createElement("div");
          row.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:10px;padding:10px 12px;border-radius:10px;border:1px solid var(--border);background:var(--surface-raised);";
          row.innerHTML = `
            <div style="min-width:0;">
              <div style="font-size:13.5px;font-weight:650;">${escapeHtml(dev.name)}</div>
              <div style="font-size:11.5px;color:var(--muted);">${escapeHtml([dev.manufacturer, dev.model].filter(Boolean).join(" · ") || "UPnP MediaRenderer")}</div>
            </div>
            <button type="button" class="primary" style="padding:5px 12px;font-size:12px;flex-shrink:0;">投射当前曲目</button>
          `;
          row.querySelector("button").onclick = async () => {
            const cur = lastState?.nowPlaying;
            if (!cur || !cur.id) {
              toast("请先选择一首歌曲后再投射", "i-info");
              return;
            }
            try {
              await call("dlna", {
                action: "cast",
                avTransportUrl: dev.avTransportUrl,
                trackId: cur.id,
                title: cur.title,
                artist: cur.artist,
                album: cur.album,
                duration: cur.duration || 0,
                audioFormat: cur.audioFormat || "",
                origin: location.origin,
              });
              activeDlnaDevice = dev;
              syncBar();
              if (typeof webAudioEl !== "undefined" && webAudioEl && !webAudioEl.paused) {
                try { webAudioEl.pause(); } catch {}
              }
              toast(`📡 已将《${cur.title}》无损投射到「${dev.name}」`, "i-devices");
            } catch (err) {
              toast(err.message || "DLNA 投射失败", "i-info");
            }
          };
          listEl.appendChild(row);
        });
      } catch (err) {
        hintEl.textContent = `扫描失败：${err.message || ""}`;
      }
    };

    ov.querySelector("#btnDlnaRescan").onclick = scan;
    ov.querySelector("#btnDlnaResume").onclick = () => activeDlnaDevice && call("dlna", { action: "resume", avTransportUrl: activeDlnaDevice.avTransportUrl }).catch(e => toast(e.message));
    ov.querySelector("#btnDlnaPause").onclick = () => activeDlnaDevice && call("dlna", { action: "pause", avTransportUrl: activeDlnaDevice.avTransportUrl }).catch(e => toast(e.message));
    ov.querySelector("#btnDlnaStop").onclick = () => {
      if (!activeDlnaDevice) return;
      call("dlna", { action: "stop", avTransportUrl: activeDlnaDevice.avTransportUrl }).then(() => {
        toast("已停止 DLNA 投射");
        activeDlnaDevice = null;
        syncBar();
      }).catch(e => toast(e.message));
    };
    ov.querySelector("#dlnaVolSlider").onchange = e => {
      if (!activeDlnaDevice || !activeDlnaDevice.renderingControlUrl) {
        toast("该设备未暴露音量控制接口");
        return;
      }
      call("dlna", { action: "volume", renderingControlUrl: activeDlnaDevice.renderingControlUrl, volume: Number(e.target.value) }).catch(err => toast(err.message));
    };
    scan();
  }

  // --- 4. Timed Private Share Link Modal ---
  async function openShareLinkModal(opts = {}) {
    const cur = lastState?.nowPlaying;
    const trackIds = Array.isArray(opts.trackIds) && opts.trackIds.length
      ? opts.trackIds
      : (cur?.id ? [cur.id] : []);
    const defaultTitle = opts.title || (cur ? cur.title : "听音室精选分享");
    const defaultSub = opts.subtitle || (cur ? [cur.artist, cur.album].filter(Boolean).join(" · ") : "");

    $("shareOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "shareOverlay";
    ov.className = "output-overlay";
    ov.innerHTML = `
      <div class="output-sheet" role="dialog" aria-label="私密试听分享链" style="max-width:480px;">
        <div class="output-head">
          <div>
            <strong>🔗 私密限时试听分享 · 听音海报</strong>
            <div class="output-sub-kicker">无需账号即可试听所选无损曲目，到期自动失效</div>
          </div>
          <button type="button" class="output-close" title="关闭">✕</button>
        </div>

        <div class="ritual-sec">
          <div class="ritual-sec-title">创建新分享链接</div>
          <div style="display:flex;flex-direction:column;gap:8px;">
            <input id="shareTitleInp" type="text" placeholder="分享标题" value="${escapeHtml(defaultTitle)}">
            <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center;">
              <select id="shareScopeSel" style="flex:1;">
                <option value="current" ${trackIds.length === 1 ? "selected" : ""}>当前曲目 (${trackIds.length ? 1 : 0} 首)</option>
                <option value="queue">当前播放队列 (${Math.min(120, (lastState?.queue || []).length)} 首)</option>
              </select>
              <select id="shareTtlSel">
                <option value="24">24 小时有效</option>
                <option value="168">7 天有效</option>
                <option value="720">30 天有效</option>
              </select>
              <button type="button" class="primary" id="btnCreateShareLink">生成并复制链接</button>
            </div>
            <div id="shareCreatedBox" style="display:none;padding:9px 11px;border-radius:8px;background:var(--accent-tint);border:1px solid var(--border-focus);font-size:12px;word-break:break-all;"></div>
          </div>
        </div>

        <div class="ritual-sec">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px;">
            <span class="ritual-sec-title" style="margin:0;">我创建的有效分享链</span>
            <button type="button" class="subtle" id="btnJumpToPoster" style="padding:4px 10px;font-size:12px;">✨ 生成黑金听音报告海报</button>
          </div>
          <div id="shareActiveList" style="display:flex;flex-direction:column;gap:6px;max-height:170px;overflow-y:auto;"></div>
        </div>
      </div>
    `;
    ov.addEventListener("click", e => { if (e.target === ov) ov.remove(); });
    ov.querySelector(".output-close").onclick = () => ov.remove();
    ov.querySelector("#btnJumpToPoster").onclick = () => { ov.remove(); openListeningPosterModal(); };
    document.body.appendChild(ov);

    const loadList = async () => {
      const box = ov.querySelector("#shareActiveList");
      try {
        const res = await call("share-link", { action: "list" });
        const list = Array.isArray(res.shares) ? res.shares : [];
        box.replaceChildren();
        if (!list.length) {
          box.innerHTML = `<div style="font-size:12px;color:var(--muted);padding:8px 0;">暂无有效分享链接</div>`;
          return;
        }
        list.forEach(s => {
          const url = `${location.origin}/share/${s.token}`;
          const leftH = Math.max(1, Math.ceil((Number(s.expiresAt || 0) - Date.now() / 1000) / 3600));
          const row = document.createElement("div");
          row.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:8px;padding:8px 10px;border-radius:8px;background:var(--surface-raised);border:1px solid var(--border);";
          row.innerHTML = `
            <div style="min-width:0;">
              <div style="font-size:12.5px;font-weight:650;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escapeHtml(s.title || "分享")}</div>
              <div style="font-size:11px;color:var(--muted);">${(s.trackIds || []).length} 首 · 剩余约 ${leftH} 小时</div>
            </div>
            <div style="display:flex;gap:5px;flex-shrink:0;">
              <button type="button" class="subtle" data-copy style="padding:3px 8px;font-size:11.5px;">复制</button>
              <button type="button" class="ghost danger" data-rev style="padding:3px 8px;font-size:11.5px;">撤销</button>
            </div>
          `;
          row.querySelector("[data-copy]").onclick = () => {
            navigator.clipboard?.writeText(url).catch(() => {});
            toast("已复制私密试听链接", "i-check");
          };
          row.querySelector("[data-rev]").onclick = async () => {
            await call("share-link", { action: "revoke", token: s.token });
            toast("已撤销该分享链接");
            loadList();
          };
          box.appendChild(row);
        });
      } catch (_) {}
    };
    loadList();

    ov.querySelector("#btnCreateShareLink").onclick = async () => {
      const scope = ov.querySelector("#shareScopeSel").value;
      const ids = scope === "queue"
        ? (lastState?.queue || []).map(t => t.id).filter(Boolean).slice(0, 120)
        : trackIds;
      if (!ids.length) {
        toast("当前没有可分享的曲目，请先播放一首歌", "i-info");
        return;
      }
      const title = ov.querySelector("#shareTitleInp").value.trim() || defaultTitle;
      const ttlHours = Number(ov.querySelector("#shareTtlSel").value || 24);
      try {
        const res = await call("share-link", {
          action: "create",
          kind: ids.length > 1 ? "playlist" : "track",
          title,
          subtitle: defaultSub,
          trackIds: ids,
          ttlHours,
        });
        const fullUrl = `${location.origin}${res.path}`;
        const box = ov.querySelector("#shareCreatedBox");
        box.style.display = "block";
        box.innerHTML = `✅ 已生成并复制：<a href="${escapeHtml(fullUrl)}" target="_blank" rel="noopener" style="color:var(--accent);font-weight:650;">${escapeHtml(fullUrl)}</a>`;
        navigator.clipboard?.writeText(fullUrl).catch(() => {});
        toast("私密试听链接已复制到剪贴板", "i-check");
        loadList();
      } catch (err) {
        toast(err.message || "生成分享链失败", "i-info");
      }
    };
  }

  // --- 5. High-DPI Editorial Listening Report Poster Generator ---
  async function openListeningPosterModal(initialDays = 30) {
    $("posterOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "posterOverlay";
    ov.className = "output-overlay";
    ov.innerHTML = `
      <div class="output-sheet" role="dialog" aria-label="听音报告海报" style="max-width:520px;max-height:92dvh;overflow-y:auto;">
        <div class="output-head">
          <div>
            <strong>✦ 黑金听音报告海报</strong>
            <div class="output-sub-kicker">高解析 1080×1680 杂志排版 · 支持一键保存 PNG 分享</div>
          </div>
          <button type="button" class="output-close" title="关闭">✕</button>
        </div>
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin-bottom:10px;">
          <div style="display:flex;gap:6px;" id="posterRangeBtns">
            <button type="button" class="subtle" data-days="30">近 30 天</button>
            <button type="button" class="ghost" data-days="365">年度报告</button>
            <button type="button" class="ghost" data-days="0">全部累计</button>
          </div>
          <button type="button" class="primary" id="btnDownloadPoster">📥 保存 PNG 海报</button>
        </div>
        <div style="display:flex;justify-content:center;background:#07090c;border-radius:12px;padding:10px;border:1px solid var(--border);">
          <canvas id="listeningPosterCanvas" width="1080" height="1680" style="width:100%;max-width:340px;height:auto;border-radius:8px;box-shadow:0 16px 40px rgba(0,0,0,0.55);"></canvas>
        </div>
      </div>
    `;
    ov.addEventListener("click", e => { if (e.target === ov) ov.remove(); });
    ov.querySelector(".output-close").onclick = () => ov.remove();
    document.body.appendChild(ov);

    const canvas = ov.querySelector("#listeningPosterCanvas");
    const loadImgSafe = src => new Promise(resolve => {
      if (!src) return resolve(null);
      const img = new Image();
      img.crossOrigin = "anonymous";
      img.onload = () => resolve(img);
      img.onerror = () => resolve(null);
      img.src = src;
      setTimeout(() => resolve(null), 2500);
    });

    const renderPoster = async days => {
      ov.querySelectorAll("#posterRangeBtns button").forEach(b => {
        const on = Number(b.dataset.days) === days;
        b.className = on ? "subtle" : "ghost";
        b.style.borderColor = on ? "var(--accent)" : "";
      });
      const ctx = canvas.getContext("2d");
      ctx.fillStyle = "#090c10";
      ctx.fillRect(0, 0, 1080, 1680);
      ctx.fillStyle = "#d4a359";
      ctx.font = "600 28px system-ui, sans-serif";
      ctx.fillText("正在绘制你的黑金听音报告…", 80, 180);

      let data = {};
      try {
        data = await call("library", { action: "history-insights", days });
      } catch (_) {}

      const stats = data.stats || data || {};
      const totalSec = Number(stats.totalSeconds || 0);
      const hrs = (totalSec / 3600).toFixed(1);
      const plays = Number(stats.totalPlays || 0);
      const hiresRatio = Number(stats.hiresRatio || 0);
      const losslessRatio = Number(stats.losslessRatio || 0);
      const topArtists = Array.isArray(stats.topArtists) ? stats.topArtists.slice(0, 5) : [];
      const topComposers = Array.isArray(stats.topComposers) ? stats.topComposers.slice(0, 5) : [];
      const topAlbums = Array.isArray(stats.topAlbums) ? stats.topAlbums.slice(0, 6) : [];

      const imgs = await Promise.all(topAlbums.map(al => loadImgSafe(al.cover || (al.artworkId ? `/api/artwork/${al.artworkId}` : ""))));

      // Background radial gold glow
      ctx.fillStyle = "#090c10";
      ctx.fillRect(0, 0, 1080, 1680);
      const glow = ctx.createRadialGradient(540, 120, 40, 540, 260, 760);
      glow.addColorStop(0, "rgba(212,163,89,0.22)");
      glow.addColorStop(1, "rgba(9,12,16,0)");
      ctx.fillStyle = glow;
      ctx.fillRect(0, 0, 1080, 900);

      // Frame border
      ctx.strokeStyle = "rgba(212,163,89,0.34)";
      ctx.lineWidth = 2;
      ctx.strokeRect(42, 42, 996, 1596);

      // Header
      const rangeTitle = days === 30 ? "月度听音报告 · LAST 30 DAYS" : days === 365 ? "年度听音报告 · YEAR IN SOUND" : "全时听音档案 · ALL TIME";
      ctx.fillStyle = "#d4a359";
      ctx.font = "700 24px system-ui, sans-serif";
      ctx.fillText(`LISTENING ROOM  ·  ${rangeTitle}`, 82, 118);

      ctx.fillStyle = "#f2f5f9";
      ctx.font = "800 58px system-ui, -apple-system, sans-serif";
      ctx.fillText("听音室 · 声学记忆", 82, 198);

      ctx.fillStyle = "#8b949e";
      ctx.font = "500 24px system-ui, sans-serif";
      const dateStr = new Date().toLocaleDateString("zh-CN", { year: "numeric", month: "long", day: "numeric" });
      ctx.fillText(`生成于 ${dateStr}  ·  Hi-Fi Lossless Edition`, 82, 246);

      // KPI Cards row
      const drawKpi = (x, y, w, label, val, sub) => {
        ctx.fillStyle = "#12171f";
        ctx.strokeStyle = "rgba(255,255,255,0.09)";
        ctx.lineWidth = 1.5;
        ctx.beginPath();
        ctx.roundRect(x, y, w, 178, 20);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = "#8b949e";
        ctx.font = "600 22px system-ui, sans-serif";
        ctx.fillText(label, x + 28, y + 48);
        ctx.fillStyle = "#e8c07a";
        ctx.font = "800 52px system-ui, sans-serif";
        ctx.fillText(val, x + 28, y + 118);
        ctx.fillStyle = "#8b949e";
        ctx.font = "500 20px system-ui, sans-serif";
        ctx.fillText(sub, x + 28, y + 154);
      };
      drawKpi(82, 290, 290, "累计聆听", `${hrs}h`, `${plays.toLocaleString()} 次完整播放`);
      drawKpi(395, 290, 290, "Hi-Res 占比", `${hiresRatio}%`, `无损总占比 ${losslessRatio}%`);
      drawKpi(708, 290, 290, "探索广度", `${stats.uniqueArtists || 0}`, `${stats.uniqueTracks || 0} 首不同曲目`);

      // Top Artists & Composers side-by-side
      const drawRankBox = (x, y, w, title, items) => {
        ctx.fillStyle = "#12171f";
        ctx.strokeStyle = "rgba(255,255,255,0.08)";
        ctx.beginPath();
        ctx.roundRect(x, y, w, 380, 20);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = "#d4a359";
        ctx.font = "700 24px system-ui, sans-serif";
        ctx.fillText(title, x + 28, y + 48);
        if (!items.length) {
          ctx.fillStyle = "#6e7781";
          ctx.font = "500 22px system-ui, sans-serif";
          ctx.fillText("暂无足够听音数据", x + 28, y + 110);
          return;
        }
        items.forEach((it, i) => {
          const ry = y + 104 + i * 56;
          ctx.fillStyle = i === 0 ? "#e8c07a" : "#8b949e";
          ctx.font = "800 24px system-ui, sans-serif";
          ctx.fillText(String(i + 1).padStart(2, "0"), x + 28, ry);
          ctx.fillStyle = "#f0f4f8";
          ctx.font = "600 24px system-ui, sans-serif";
          ctx.fillText(String(it.name || "").slice(0, 14), x + 78, ry);
          ctx.fillStyle = "#8b949e";
          ctx.font = "500 20px system-ui, sans-serif";
          ctx.textAlign = "right";
          ctx.fillText(`${it.plays || 0} 次`, x + w - 28, ry);
          ctx.textAlign = "left";
        });
      };
      drawRankBox(82, 504, 444, "常听艺人 TOP 5", topArtists);
      drawRankBox(554, 504, 444, "古典作曲家 TOP 5", topComposers);

      // Favorite Albums 3x2 Cover Wall
      ctx.fillStyle = "#d4a359";
      ctx.font = "700 24px system-ui, sans-serif";
      ctx.fillText("高频珍藏唱片墙 · HEAVY ROTATION", 82, 944);
      const cell = 286;
      const cgap = 28;
      for (let i = 0; i < 6; i++) {
        const col = i % 3;
        const row = Math.floor(i / 3);
        const ax = 82 + col * (cell + cgap);
        const ay = 976 + row * (cell + 44);
        ctx.fillStyle = "#161c26";
        ctx.beginPath();
        ctx.roundRect(ax, ay, cell, cell, 16);
        ctx.fill();
        if (imgs[i]) {
          ctx.save();
          ctx.beginPath();
          ctx.roundRect(ax, ay, cell, cell, 16);
          ctx.clip();
          ctx.drawImage(imgs[i], ax, ay, cell, cell);
          ctx.restore();
        } else {
          ctx.fillStyle = "rgba(212,163,89,0.28)";
          ctx.font = "700 72px system-ui, sans-serif";
          ctx.textAlign = "center";
          ctx.fillText("♪", ax + cell / 2, ay + cell / 2 + 24);
          ctx.textAlign = "left";
        }
        const al = topAlbums[i];
        if (al) {
          ctx.fillStyle = "#e6edf3";
          ctx.font = "600 20px system-ui, sans-serif";
          ctx.fillText(String(al.album || "").slice(0, 14), ax + 4, ay + cell + 28);
        }
      }

      // Footer signature
      ctx.fillStyle = "rgba(212,163,89,0.45)";
      ctx.fillRect(82, 1556, 916, 1.5);
      ctx.fillStyle = "#8b949e";
      ctx.font = "600 22px system-ui, sans-serif";
      ctx.fillText("听音室 · Hi-Res Lossless Listening Room", 82, 1602);
      ctx.textAlign = "right";
      ctx.fillStyle = "#d4a359";
      ctx.fillText(location.host || "stream.5ifly.art", 998, 1602);
      ctx.textAlign = "left";
    };

    ov.querySelectorAll("#posterRangeBtns button").forEach(b => {
      b.onclick = () => renderPoster(Number(b.dataset.days));
    });
    ov.querySelector("#btnDownloadPoster").onclick = () => {
      const a = document.createElement("a");
      a.download = `listening-room-report-${new Date().toISOString().slice(0, 10)}.png`;
      a.href = canvas.toDataURL("image/png");
      a.click();
      toast("已保存黑金听音报告高清 PNG 海报", "i-check");
    };
    renderPoster(initialDays);
  }

  // Wire buttons
  for (const id of ["btnDlnaCast", "fsBtnDlnaCast"]) {
    if ($(id)) $(id).addEventListener("click", openDlnaCastModal);
  }
  for (const id of ["btnShareTrack", "fsBtnShareTrack"]) {
    if ($(id)) $(id).addEventListener("click", () => openShareLinkModal());
  }
