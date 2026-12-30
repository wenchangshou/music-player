const { BrowserWindow, ipcMain, screen, powerMonitor, app, session: electronSession } = require("electron");
const { spawn } = require("node:child_process");
const fs = require("node:fs/promises");
const readline = require("node:readline");
const path = require("node:path");
const crypto = require("node:crypto");

const MAX_ART_BYTES = 4 * 1024 * 1024;

function normalizeSeconds(val) {
  const n = Number(val);
  if (!Number.isFinite(n) || n < 0) return 0;
  return n;
}

function resolveCoverUrl(rawUrl, origin) {
  const s = String(rawUrl || "").trim();
  if (!s) return "";
  if (/^[a-f\d-]{36}$/i.test(s)) {
    return "https://resources.tidal.com/images/" + s.replace(/-/g, "/") + "/640x640.jpg";
  }
  if (/^https?:\/\//i.test(s) || /^data:image\//i.test(s)) return s;
  if (s.startsWith("/") && origin) {
    try {
      return new URL(s, origin).href;
    } catch {}
  }
  return "";
}

function engineLabel(platform) {
  if (platform === "darwin") return "CoreAudio";
  if (platform === "linux") return "ALSA";
  if (platform === "win32") return "WASAPI";
  return "Audio";
}

function desktop({
  binary,
  player,
  config,
  command,
  show,
  tray,
  playback,
  enableBridge = process.platform === "darwin",
  fetchArtwork,
}) {
  let panel, bridge, retry, wake, quitting = false, sleeping = false, devices, lastSent = "";
  let status = {}, lastPanel = 0, session = 1, trackKey;
  let currentArtUrl = "", currentArtPath = "", artFetchAbort = null;

  function isExclusiveActive(pb) {
    return !pb.remote && Boolean(status.owner);
  }

  function resolveTiming(pb) {
    if (isExclusiveActive(pb)) {
      return {
        time: normalizeSeconds(status.time),
        duration: normalizeSeconds(status.duration),
      };
    }
    const rawPos = pb.position != null ? pb.position : (pb.positionMs != null ? Number(pb.positionMs) / 1000 : 0);
    const rawDur = pb.duration != null ? pb.duration : (pb.durationMs != null ? Number(pb.durationMs) / 1000 : 0);
    return {
      time: normalizeSeconds(rawPos),
      duration: normalizeSeconds(rawDur),
    };
  }

  function canSeek(pb = playback()) {
    if (sleeping || pb.seekable === false) return false;
    if (isExclusiveActive(pb)) {
      return Boolean(
        Number.isFinite(status.duration) &&
        status.duration > 0 &&
        !status.error &&
        !status.ended &&
        !status.interrupted,
      );
    }
    const { duration } = resolveTiming(pb);
    return Boolean(pb.title && duration > 0);
  }

  function seek(seconds, id) {
    const pb = playback();
    if ((id != null && id !== session) || !canSeek(pb) || !Number.isFinite(seconds)) return;
    const { duration } = resolveTiming(pb);
    const clamped = Math.max(0, Math.min(duration, seconds));
    // Old servers have no seek handler in their renderer. Updated players
    // also sync local DAC seeks to their session for the other controllers.
    if (!pb.trackKey && isExclusiveActive(pb)) {
      player.control("seek", clamped);
    } else {
      command("seek", { seconds: clamped, trackKey: pb.trackKey });
    }
  }

  async function syncArtworkFile(resolvedUrl) {
    if (!enableBridge) return;
    if (!resolvedUrl) {
      currentArtUrl = "";
      currentArtPath = "";
      return;
    }
    if (resolvedUrl === currentArtUrl) return;
    currentArtUrl = resolvedUrl;
    currentArtPath = "";
    artFetchAbort?.abort();
    const ac = artFetchAbort = new AbortController();
    try {
      let buf;
      if (resolvedUrl.startsWith("data:image/")) {
        const idx = resolvedUrl.indexOf(",");
        if (idx > 0) buf = Buffer.from(resolvedUrl.slice(idx + 1), "base64");
      } else {
        const doFetch = fetchArtwork || ((u, opts) => electronSession.defaultSession.fetch(u, opts));
        const res = await doFetch(resolvedUrl, { signal: ac.signal, credentials: "include" });
        if (!res.ok) return;
        const arr = await res.arrayBuffer();
        buf = Buffer.from(arr);
      }
      if (ac.signal.aborted || !buf || buf.length === 0 || buf.length > MAX_ART_BYTES) return;
      const hash = crypto.createHash("sha1").update(resolvedUrl).digest("hex").slice(0, 12);
      const dir = path.join(app.getPath("userData"), "NowPlayingArt");
      await fs.mkdir(dir, { recursive: true });
      const file = path.join(dir, `art-${hash}.img`);
      await fs.writeFile(file, buf);
      // Clean up older files in NowPlayingArt
      const entries = await fs.readdir(dir).catch(() => []);
      for (const name of entries) {
        if (name !== `art-${hash}.img`) fs.unlink(path.join(dir, name)).catch(() => {});
      }
      if (currentArtUrl === resolvedUrl && !quitting) {
        currentArtPath = file;
        push(true);
      }
    } catch {}
  }

  function buildPayload() {
    const pb = playback() || {};
    const cfg = config() || {};
    const nativeActive = isExclusiveActive(pb);
    const { time, duration } = resolveTiming(pb);
    const coverUrl = resolveCoverUrl(pb.coverUrl || pb.cover || "", cfg.serverOrigin || "");
    if (enableBridge && coverUrl !== currentArtUrl) {
      syncArtworkFile(coverUrl);
    }
    const playing = Boolean(pb.playing) && (!nativeActive || (!status.interrupted && !status.error && !status.ended));
    const audio = {
      title: String(pb.title || ""),
      artist: String(pb.artist || ""),
      album: String(pb.album || ""),
      playing,
      session,
      seekable: canSeek(pb),
      time: Math.floor(time),
      duration,
      artworkPath: enableBridge && currentArtUrl === coverUrl ? currentArtPath : "",
    };
    const panelState = {
      ...audio,
      time,
      coverUrl,
      lyric: String(pb.lyric || ""),
      nextLyric: String(pb.nextLyric || ""),
      qualityBadge: String(pb.qualityBadge || pb.audioBadge || ""),
      canControl: pb.canControl !== false,
      mode: pb.remote ? "remote" : nativeActive ? "exclusive" : "shared",
      volume: pb.volume,
      volumeControllable: pb.volumeControllable,
      engine: engineLabel(process.platform),
      platform: process.platform,
      clearable: !pb.remote && typeof player?.clearCache === "function",
      fixedVolume: !pb.remote && Boolean(status.fixedVolume ?? cfg.fixedVolume),
      status: pb.remote ? {} : status,
      device: pb.remote ? pb.deviceName : cfg.usbName || cfg.usbCard || "",
      connected: !pb.remote && devices ? devices.some((d) => d.id === cfg.usbCard) : undefined,
    };
    return { audio, panelState };
  }

  function push(force = false) {
    const nextKey = playback()?.trackKey;
    if (trackKey !== nextKey) {
      trackKey = nextKey;
      session++;
      force = true;
    }
    const { audio, panelState } = buildPayload();
    if (enableBridge && bridge?.stdin.writable) {
      const json = JSON.stringify(audio);
      if (json !== lastSent) {
        bridge.stdin.write(json + "\n");
        lastSent = json;
      }
    }
    if (panel && !panel.isDestroyed() && panel.isVisible() && (force || Date.now() - lastPanel >= 250)) {
      lastPanel = Date.now();
      panel.webContents.send("mini:state", panelState);
    }
  }

  function probe() {
    if (enableBridge && bridge?.stdin.writable) bridge.stdin.write('{"probe":true}\n');
  }

  function processEvent(m) {
    if (m.devices) {
      devices = m.devices;
      if (!sleeping && config().usbCard) {
        if (devices.some((d) => d.id === config().usbCard)) player.recover?.();
        else player.interrupt?.("DAC 已断开");
      }
      push(true);
    }
    if (m.command === "seek") return seek(m.seconds, m.session);
    if (m.command === "play" || m.command === "pause") {
      if (trackKey) command(m.command, { trackKey });
      else if (!!playback().playing !== (m.command === "play")) command("toggle");
    } else if (["toggle", "next", "previous"].includes(m.command)) {
      command(m.command);
    }
  }

  function launch() {
    if (!enableBridge || !binary) return;
    bridge = spawn(binary, ["--bridge"], { stdio: ["pipe", "pipe", "ignore"] });
    bridge.stdin.on("error", () => {});
    bridge.on("error", () => {});
    readline.createInterface({ input: bridge.stdout }).on("line", (line) => {
      try { processEvent(JSON.parse(line)); } catch {}
    });
    bridge.on("close", () => { if (!quitting) retry = setTimeout(launch, 5000); });
    lastSent = "";
    push(true);
  }

  function suspend() {
    sleeping = true;
    clearTimeout(wake);
    player.interrupt?.("睡眠暂停");
  }

  function resume() {
    clearTimeout(wake);
    wake = setTimeout(() => { sleeping = false; probe(); push(true); }, 1200);
  }

  function positionPanel() {
    if (!panel || panel.isDestroyed()) return;
    const width = 368, height = 528;
    const t = tray?.();
    let b = { x: 0, y: 0, width: 0, height: 0 };
    try { if (t && typeof t.getBounds === "function") b = t.getBounds(); } catch {}
    const hasTrayBounds = b && (b.width > 0 || b.height > 0);
    const display = hasTrayBounds
      ? screen.getDisplayMatching(b)
      : screen.getPrimaryDisplay();
    const work = display.workArea;
    let x, y;
    if (hasTrayBounds) {
      x = Math.min(work.x + work.width - width - 8, Math.max(work.x + 8, Math.round(b.x + b.width / 2 - width / 2)));
      // macOS menu bar is at top; Windows/Linux taskbar is usually at bottom
      const trayNearTop = b.y < work.y + work.height / 2;
      y = trayNearTop ? work.y + 6 : Math.max(work.y + 8, work.y + work.height - height - 8);
    } else {
      x = work.x + work.width - width - 16;
      y = process.platform === "darwin" ? work.y + 8 : Math.max(work.y + 12, work.y + work.height - height - 16);
    }
    panel.setPosition(x, y);
  }

  function toggle() {
    if (panel && !panel.isDestroyed() && panel.isVisible()) return panel.hide();
    if (!panel || panel.isDestroyed()) {
      panel = new BrowserWindow({
        width: 368,
        height: 528,
        frame: false,
        resizable: false,
        show: false,
        alwaysOnTop: true,
        skipTaskbar: true,
        backgroundColor: "#151916",
        webPreferences: {
          sandbox: true,
          contextIsolation: true,
          nodeIntegration: false,
          preload: path.join(__dirname, "mini-preload.js"),
        },
      });
      panel.webContents.setWindowOpenHandler(() => ({ action: "deny" }));
      panel.webContents.on("will-navigate", (ev) => ev.preventDefault());
      panel.webContents.on("did-finish-load", () => push(true));
      panel.on("blur", () => { if (panel && !panel.isDestroyed()) panel.hide(); });
      panel.on("closed", () => { panel = null; });
      panel.loadFile(path.join(__dirname, "mini.html"));
    }
    positionPanel();
    panel.show();
    push(true);
  }

  const onMiniAction = (ev, action, seconds, id) => {
    if (!panel || panel.isDestroyed() || ev.sender !== panel.webContents || ev.senderFrame !== ev.sender.mainFrame) return;
    if (action === "seek") return seek(seconds, id);
    if (action === "open") { panel.hide(); show(); }
    if (action === "hide") panel.hide();
    if (["toggle", "next", "previous"].includes(action) && id === session) command(action, { trackKey });
    if (action === "clear" && !playback().remote && typeof player?.clearCache === "function") {
      Promise.resolve(player.clearCache()).then(() => {
        if (panel && !panel.isDestroyed()) panel.webContents.send("mini:cleared");
      }).catch(() => {});
    }
  };
  ipcMain.on("mini:action", onMiniAction);

  if (enableBridge) {
    powerMonitor.on("suspend", suspend);
    powerMonitor.on("resume", resume);
    launch();
  }

  return {
    toggle,
    push,
    state(m) {
      if (m.downloading || m.reset) { session++; status = {}; }
      Object.assign(status, m);
      if (m.interrupted) status.owner = null;
      if (m.rate) status.waiting = status.downloading = false;
      if (m.ended || m.error) status.owner = null;
      push(m.time === undefined || m.seeked || m.reset);
    },
    close() {
      quitting = true;
      clearTimeout(retry);
      clearTimeout(wake);
      artFetchAbort?.abort();
      ipcMain.off("mini:action", onMiniAction);
      bridge?.stdin.end();
      if (panel && !panel.isDestroyed()) panel.destroy();
      if (enableBridge) {
        powerMonitor.off("suspend", suspend);
        powerMonitor.off("resume", resume);
      }
    },
  };
}

module.exports = { desktop, resolveCoverUrl };
