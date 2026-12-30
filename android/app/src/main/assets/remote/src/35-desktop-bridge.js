  // =========================================================================
  // 35-desktop-bridge.js — Unified Linux / Windows / macOS Electron Desktop
  // Bespoke SVG Titlebar, Server Switcher, Global Shortcut Receiver & Live
  // Lyrics Overlay IPC Bridge (activates ONLY inside Listening Room Desktop)
  // =========================================================================
  (function initListeningRoomDesktopBridge() {
    const desk = window.listeningRoomDesktop;
    if (!desk || !desk.isDesktop) return;

    document.documentElement.classList.add("is-desktop-app");
    document.body.classList.add("is-desktop-app");

    const svgIcon = (pathD, view = "0 0 24 24", size = 14) =>
      `<svg width="${size}" height="${size}" viewBox="${view}" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${pathD}</svg>`;

    const ICONS = {
      emblem: `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden="true"><circle cx="12" cy="12" r="9.5" stroke="currentColor" stroke-width="1.6" opacity="0.9"/><circle cx="12" cy="12" r="5.8" stroke="currentColor" stroke-width="0.9" opacity="0.45"/><circle cx="12" cy="12" r="2.8" fill="currentColor"/><circle cx="12" cy="12" r="1" fill="#0d1117"/></svg>`,
      chevron: svgIcon(`<polyline points="6 9 12 15 18 9"/>`, "0 0 24 24", 12),
      lyrics: svgIcon(`<rect x="3" y="5" width="18" height="14" rx="2.5"/><line x1="7" y1="10" x2="17" y2="10"/><line x1="7" y1="14" x2="13" y2="14"/>`, "0 0 24 24", 14),
      vinyl: svgIcon(`<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/>`, "0 0 24 24", 14),
      reload: svgIcon(`<polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/>`, "0 0 24 24", 13),
      min: svgIcon(`<line x1="5" y1="12" x2="19" y2="12"/>`, "0 0 24 24", 13),
      max: svgIcon(`<rect x="5" y="5" width="14" height="14" rx="1.5"/>`, "0 0 24 24", 12),
      restore: svgIcon(`<rect x="4" y="8" width="12" height="12" rx="1.5"/><path d="M8 8V5.5A1.5 1.5 0 0 1 9.5 4H18.5A1.5 1.5 0 0 1 20 5.5V14.5A1.5 1.5 0 0 1 18.5 16H16"/>`, "0 0 24 24", 12),
      close: svgIcon(`<line x1="6" y1="6" x2="18" y2="18"/><line x1="18" y1="6" x2="6" y2="18"/>`, "0 0 24 24", 13),
    };

    const isMacPlatform = desk.platform === "darwin";
    const lyricsShortcutText = isMacPlatform ? "Cmd + Alt + L" : "Ctrl + Shift + Alt + L";
    const vinylShortcutText = isMacPlatform ? "Cmd + Alt + V" : "Ctrl + Alt + V";
    const showShortcutText = isMacPlatform ? "Cmd + Alt + S" : "Ctrl + Alt + S";

    const bar = document.createElement("header");
    bar.id = "desktopTitlebar";
    bar.className = "desktop-titlebar";
    bar.innerHTML = `
      <div class="dtb-left">
        <span class="dtb-brand">${ICONS.emblem}<span>听音室</span></span>
        <button type="button" id="dtbServerBtn" class="dtb-server-pill" title="切换云端 / 家庭 NAS / 局域网服务器地址">
          <i class="dtb-status-dot"></i>
          <span id="dtbServerLabel">连接中</span>
          ${ICONS.chevron}
        </button>
      </div>
      <div class="dtb-drag-center" id="dtbCenterWrap">
        <span class="dtb-eq" id="dtbEq" hidden><i></i><i></i><i></i></span>
        <span id="dtbNowPlaying" class="dtb-now-text">Listening Room · Hi-Res Lossless</span>
      </div>
      <div class="dtb-right">
        <div id="desktopUsbSlot" class="dtb-usb-slot"></div>
        <button type="button" id="dtbLyricsBtn" class="dtb-tool-btn" title="桌面置顶透明歌词窗 (${lyricsShortcutText})">
          ${ICONS.lyrics}<span>歌词窗</span>
        </button>
        <button type="button" id="dtbVinylBtn" class="dtb-tool-btn" title="黑胶唱片机与仪表屏保 (V)">
          ${ICONS.vinyl}<span>黑胶屏保</span>
        </button>
        <button type="button" id="dtbReloadBtn" class="dtb-icon-btn" title="刷新界面">${ICONS.reload}</button>
        <span class="dtb-sep"></span>
        <button type="button" id="dtbMinBtn" class="dtb-win-btn" title="最小化">${ICONS.min}</button>
        <button type="button" id="dtbMaxBtn" class="dtb-win-btn" title="最大化 / 还原">${ICONS.max}</button>
        <button type="button" id="dtbCloseBtn" class="dtb-win-btn close" title="隐藏到系统托盘后台播放">${ICONS.close}</button>
      </div>
    `;
    document.body.prepend(bar);

    // Mount Electron's #lrUsbOutput button cleanly inside #desktopUsbSlot (follows theme vars & never floats over overlays)
    function adoptDesktopUsbButton() {
      const slot = $("desktopUsbSlot");
      const btn = $("lrUsbOutput");
      if (!slot || !btn || btn.parentElement === slot) return;
      btn.style.cssText = "";
      slot.appendChild(btn);
    }
    adoptDesktopUsbButton();
    window.addEventListener("DOMContentLoaded", () => setTimeout(adoptDesktopUsbButton, 0));
    if (typeof MutationObserver === "function") {
      const usbObserver = new MutationObserver(() => {
        if ($("lrUsbOutput") && $("lrUsbOutput").parentElement !== $("desktopUsbSlot")) {
          adoptDesktopUsbButton();
        }
      });
      usbObserver.observe(document.body, { childList: true });
    }

    let deskCfg = null;
    const syncDesktopUi = (patch = {}) => {
      if (deskCfg) deskCfg = { ...deskCfg, ...patch };
      else deskCfg = { ...patch };
      const srvLbl = $("dtbServerLabel");
      if (srvLbl && deskCfg?.serverOrigin) {
        const isLocal = /127\.0\.0\.1|localhost/i.test(deskCfg.serverOrigin);
        const isHome = /home\.wcs\.icu/i.test(deskCfg.serverOrigin);
        srvLbl.textContent = isLocal ? "本机 8880" : (isHome ? "家庭 NAS" : deskCfg.serverOrigin.replace(/^https?:\/\//, ""));
      }
      const lyrBtn = $("dtbLyricsBtn");
      if (lyrBtn && deskCfg) {
        lyrBtn.classList.toggle("active", !!deskCfg.lyricsVisible);
        const sp = lyrBtn.querySelector("span");
        if (sp) sp.textContent = deskCfg.lyricsVisible ? (deskCfg.lyricsLocked ? "穿透中" : "歌词开") : "歌词窗";
      }
      const maxBtn = $("dtbMaxBtn");
      if (maxBtn && deskCfg) {
        maxBtn.innerHTML = deskCfg.maximized ? ICONS.restore : ICONS.max;
      }
      syncBridgeTimer();
    };

    desk.getConfig().then(c => {
      deskCfg = c || {};
      syncDesktopUi();
      pushLiveDesktopState();
    }).catch(() => {});

    $("dtbMinBtn").onclick = () => desk.windowControl("minimize");
    $("dtbMaxBtn").onclick = () => desk.windowControl("maximize");
    $("dtbCloseBtn").onclick = () => desk.windowControl("close");
    $("dtbReloadBtn").onclick = () => desk.windowControl("reload");
    $("dtbLyricsBtn").onclick = async () => {
      const r = await desk.toggleLyricsWindow();
      syncDesktopUi({ lyricsVisible: !!r?.visible });
    };
    $("dtbVinylBtn").onclick = () => {
      if (typeof toggleVinylScreensaver === "function") toggleVinylScreensaver();
    };
    $("dtbServerBtn").onclick = () => openDesktopServerModal();

    function openDesktopServerModal() {
      $("deskServerOverlay")?.remove();
      const ov = document.createElement("div");
      ov.id = "deskServerOverlay";
      ov.className = "output-overlay";
      const cur = deskCfg?.serverOrigin || location.origin;
      const defProd = deskCfg?.defaultOrigin || "https://stream.5ifly.art";
      const defHome = deskCfg?.homeOrigin || "http://home.wcs.icu:8880";
      const defLocal = deskCfg?.localOrigin || "http://127.0.0.1:8880";
      const modalIsMac = (deskCfg?.platform || desk.platform) === "darwin";
      const modalLyrKbd = modalIsMac ? "Cmd + Alt + L" : "Ctrl + Shift + Alt + L";
      const modalVinKbd = modalIsMac ? "Cmd + Alt + V" : "Ctrl + Alt + V";
      const modalShowKbd = modalIsMac ? "Cmd + Alt + S" : "Ctrl + Alt + S";
      ov.innerHTML = `
        <div class="output-sheet" role="dialog" aria-label="切换听音室服务器" style="max-width:480px;">
          <div class="output-head">
            <div>
              <strong>服务器与桌面快捷键</strong>
              <div class="output-sub-kicker">Linux / Windows / macOS 统一内核 · 自动同步最新界面</div>
            </div>
            <button type="button" class="output-close" title="关闭">✕</button>
          </div>
          <div class="ritual-sec">
            <div class="ritual-sec-title">快速切换服务器</div>
            <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px;">
              <button type="button" class="${cur === defProd ? "primary" : "subtle"}" id="dtbPickProd">线上云端 · stream.5ifly.art</button>
              <button type="button" class="${cur === defHome ? "primary" : "subtle"}" id="dtbPickHome">家庭 NAS · home.wcs.icu:8880</button>
              <button type="button" class="${cur === defLocal ? "primary" : "subtle"}" id="dtbPickLocal">本机服务 · 127.0.0.1:8880</button>
            </div>
            <div style="display:flex;gap:8px;">
              <input id="dtbCustomUrl" type="url" value="${escapeHtml(cur)}" placeholder="https://..." style="flex:1;">
              <button type="button" class="primary" id="dtbApplyUrl">连接</button>
            </div>
          </div>
          <div class="ritual-sec" style="font-size:12px;color:var(--muted);line-height:1.75;">
            <div class="ritual-sec-title">全局快捷键</div>
            <div><kbd>${modalLyrKbd}</kbd> 开关置顶透明桌面歌词窗</div>
            <div><kbd>${modalVinKbd}</kbd> 呼出窗口并切换黑胶屏保</div>
            <div><kbd>${modalShowKbd}</kbd> 一键显示 / 隐藏到系统托盘</div>
            <div><kbd>媒体键</kbd> 全局播放 / 暂停 / 上下曲</div>
          </div>
        </div>
      `;
      ov.addEventListener("click", e => { if (e.target === ov) ov.remove(); });
      ov.querySelector(".output-close").onclick = () => ov.remove();
      ov.querySelector("#dtbPickProd").onclick = () => desk.setServerOrigin(defProd);
      ov.querySelector("#dtbPickHome").onclick = () => desk.setServerOrigin(defHome);
      ov.querySelector("#dtbPickLocal").onclick = () => desk.setServerOrigin(defLocal);
      ov.querySelector("#dtbApplyUrl").onclick = () => {
        const v = ov.querySelector("#dtbCustomUrl").value.trim();
        if (v) desk.setServerOrigin(v);
      };
      document.body.appendChild(ov);
    }

    const accountRemote = typeof central !== "undefined" && central;
    const remote = accountRemote || (typeof webPlayerMode !== "undefined" && !webPlayerMode);
    function desktopState() {
      if ((typeof ready !== "undefined" && !ready) || (accountRemote && !device)) return null;
      return lastState;
    }

    function desktopTrackKey(state) {
      const tr = state?.nowPlaying || state?.queue?.[state?.index];
      const index = state?.rawIndex ?? ((state?.queueOffset || 0) + (state?.index ?? -1));
      return JSON.stringify([accountRemote ? device : remote ? "lan" : "browser", index, tr?.id ?? tr?.title]);
    }

    desk.onDesktopCommand(msg => {
      if (!msg || !msg.cmd) return;
      if (msg.cmd === "vinyl-screensaver") {
        if (typeof toggleVinylScreensaver === "function") toggleVinylScreensaver();
      } else if (msg.cmd === "lyrics-state") {
        syncDesktopUi({ lyricsVisible: !!msg.visible, lyricsLocked: !!msg.locked });
      } else {
        // A delayed menu click or drag must not reach a newly selected output.
        const state = desktopState();
        if (!state || (msg.trackKey && msg.trackKey !== desktopTrackKey(state))) return;
        if (msg.cmd === "seek") {
          if (!Number.isFinite(msg.seconds) || msg.seconds < 0 || state.seekable === false) return;
          return runPlaybackControl("seek", { ms: Math.round(msg.seconds * 1000) });
        }
        if (["toggle", "play", "resume", "pause", "next", "previous"].includes(msg.cmd)) {
          return runPlaybackControl(msg.cmd === "play" ? "resume" : msg.cmd);
        }
      }
    });
    desk.onWindowState(st => syncDesktopUi(st || {}));

    let lastPushSig = "";
    let bridgeInterval = null;

    function isDesktopBridgePlaying() {
      if (!desktopState()) return false;
      return typeof isLiveAudioPlaying === "function" ? isLiveAudioPlaying() : !!lastState?.playing;
    }

    function syncBridgeTimer() {
      const needFastPoll = Boolean(isDesktopBridgePlaying() || deskCfg?.lyricsVisible);
      if (needFastPoll && !bridgeInterval) {
        bridgeInterval = setInterval(pushLiveDesktopState, 160);
      } else if (!needFastPoll && bridgeInterval) {
        clearInterval(bridgeInterval);
        bridgeInterval = null;
      }
    }

    function pushLiveDesktopState() {
      const state = desktopState();
      const tr = state?.nowPlaying || state?.queue?.[state?.index] || null;
      const trackKey = desktopTrackKey(state);
      const deviceName = remote ? ((accountRemote && cloudDeviceName) || state?.deviceName || "远程设备") : "";
      const playing = isDesktopBridgePlaying();
      const live = (tr && typeof webPlayerMode !== "undefined" && webPlayerMode && typeof getWebAudioProgress === "function")
        ? getWebAudioProgress()
        : null;
      const curSec = !tr ? 0 : live
        ? live.pos
        : (typeof livePlaybackSeconds === "function"
          ? livePlaybackSeconds()
          : (Number(state?.position || 0) / 1000));
      const durSec = (live && live.dur > 0)
        ? live.dur
        : (Number(state?.duration || 0) / 1000) || Number(tr?.duration || 0) || 0;
      const position = Number.isFinite(curSec) ? Math.max(0, Math.round(curSec * 100) / 100) : 0;
      const duration = Number.isFinite(durSec) && durSec > 0 ? Math.round(durSec * 100) / 100 : 0;
      const seekable = Boolean(tr && duration && state.seekable !== false);
      const volume = Number.isFinite(state?.volume) ? state.volume : null;
      const volumeControllable = state?.volumeControllable !== false;

      let lyric = "";
      let translation = "";
      if (tr && typeof currentLyricsTrackId !== "undefined" && currentLyricsTrackId !== tr.id) {
        // The main player's lyrics view may be closed while the overlay is visible.
        if (deskCfg?.lyricsVisible) void fetchAndRenderLyrics(tr);
      } else if (tr && typeof getActiveLyricEntry === "function") {
        const activeLyr = getActiveLyricEntry(position, 0.22);
        if (activeLyr) {
          lyric = activeLyr.text || "";
          translation = activeLyr.translation || "";
        }
      } else if (tr && typeof currentLyrics !== "undefined" && Array.isArray(currentLyrics) && currentLyrics.length) {
        let idx = -1;
        for (let i = 0; i < currentLyrics.length; i++) {
          if (currentLyrics[i].time <= position + 0.22) idx = i;
          else break;
        }
        if (idx >= 0) {
          lyric = currentLyrics[idx]?.text || "";
          translation = currentLyrics[idx]?.translation || "";
        }
      }

      const eqEl = $("dtbEq");
      if (eqEl) eqEl.hidden = !playing;
      const centerEl = $("dtbNowPlaying");
      if (centerEl) {
        const now = tr
          ? `${tr.title}${tr.artist ? " — " + tr.artist : ""}`
          : "Listening Room · Hi-Res Lossless";
        centerEl.textContent = remote ? `遥控 · ${deviceName}${tr ? " · " + now : ""}` : now;
      }

      const rawCover = tr
        ? (typeof getArtworkUrl === "function" ? getArtworkUrl(tr, 480) : (tr.coverUrl || tr.cover || ""))
        : "";
      const coverUrl = rawCover && typeof artworkHref === "function" ? artworkHref(rawCover) : (rawCover || "");
      const qualityBadgeEl = $("qualityBadge");
      const qualityBadge = (tr && qualityBadgeEl && !qualityBadgeEl.hidden && qualityBadgeEl.textContent.trim())
        ? qualityBadgeEl.textContent.trim()
        : (tr?.audioBadge || "");
      const audioSummary = state?.audioSummary || tr?.audioSummary || tr?.audioBadge || "";

      const posBucket = playing ? Math.floor(position) : Math.round(position);
      const sig = JSON.stringify([trackKey, deviceName, Boolean(state), tr?.title, tr?.artist, tr?.album, playing, seekable, volume, volumeControllable,
        posBucket, duration, coverUrl, qualityBadge, audioSummary, lyric, translation]);
      syncBridgeTimer();
      if (sig === lastPushSig) return;
      lastPushSig = sig;
      desk.pushPlaybackState({
        trackKey,
        remote,
        deviceName,
        canControl: Boolean(state),
        seekable,
        volume,
        volumeControllable,
        title: tr?.title || "",
        artist: tr?.artist || "",
        album: tr?.album || "",
        audioBadge: tr?.audioBadge || "",
        qualityBadge,
        audioSummary,
        coverUrl,
        position,
        duration,
        playing,
        lyric,
        translation,
      });
    }

    window.__notifyDesktopBridge = () => {
      pushLiveDesktopState();
    };
    window.addEventListener("DOMContentLoaded", () => {
      for (const id of ["webLosslessAudio", "webLosslessAudioB"]) {
        const el = $(id);
        if (!el) continue;
        for (const ev of ["play", "pause", "loadedmetadata", "ended", "seeked"]) {
          el.addEventListener(ev, pushLiveDesktopState);
        }
      }
      pushLiveDesktopState();
    });
    pushLiveDesktopState();
  })();
