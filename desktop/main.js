const {
  app,
  BrowserWindow,
  Tray,
  Menu,
  ipcMain,
  globalShortcut,
  shell,
  nativeImage,
  screen,
} = require("electron");
const fs = require("fs");
const path = require("path");

const DEFAULT_ORIGIN = "https://stream.5ifly.art";
const HOME_ORIGIN = "http://home.wcs.icu:8880";
const LOCAL_ORIGIN = "http://127.0.0.1:8880";

let mainWindow = null;
let lyricsWindow = null;
let tray = null;
let isQuitting = false;
const emptyPlayback = {
  title: "",
  artist: "",
  album: "",
  playing: false,
  lyric: "",
  translation: "",
  audioBadge: "",
};
let lastPlayback = { ...emptyPlayback, canControl: false };

// Keep audio playing smoothly even when minimized to tray
app.commandLine.appendSwitch("autoplay-policy", "no-user-gesture-required");
app.commandLine.appendSwitch("disable-renderer-backgrounding");
app.commandLine.appendSwitch("disable-background-timer-throttling");

function configPath() {
  return path.join(app.getPath("userData"), "config.json");
}

function loadConfig() {
  const defaults = {
    serverOrigin: DEFAULT_ORIGIN,
    minimizeToTray: true,
    windowBounds: { width: 1360, height: 860 },
    lyricsVisible: false,
    lyricsLocked: false,
    lyricsFontSize: 22,
    lyricsBounds: null,
  };
  try {
    const raw = fs.readFileSync(configPath(), "utf8");
    const parsed = JSON.parse(raw);
    return { ...defaults, ...parsed };
  } catch {
    return defaults;
  }
}

let cfg = null;
const macUSB = process.platform === "darwin";
const hifi = macUSB ? require("./mac-player") : require("./hifi");
const nativePlayer = hifi.player();
let desktopPanel;
function resetPlayback() {
  nativePlayer.shutdown();
  if (isQuitting) return;
  updatePlayback({ ...emptyPlayback, canControl: false });
  desktopPanel?.state({ reset: true });
}
const official = require("./official").official(url => shell.openExternal(url), process.env.LISTENING_ROOM_TIDAL_CLIENT_ID);
ipcMain.handle("lr:official", async (ev,feed,id) => {
  if(ev.sender !== mainWindow?.webContents || ev.senderFrame !== ev.sender.mainFrame || !isTrustedMainSender(ev) || !/^https?:/.test(ev.senderFrame.url)) return {error:"请先连接听音室"};
  try { return await official(feed,id); } catch(e) {return {error:e.message};}
});
function hifiSender(ev) {
  return (
    (macUSB || process.platform === "linux") &&
    ev.sender === mainWindow?.webContents &&
    ev.senderFrame === ev.sender.mainFrame &&
    isTrustedMainSender(ev) &&
    /^https?:/.test(ev.senderFrame.url)
  );
}
ipcMain.on("hifi:init", (ev) => {
  ev.returnValue = hifiSender(ev) ? { device: cfg.usbName || cfg.usbCard || "" } : null;
});
ipcMain.on("hifi:menu", (ev) => {
  if (!hifiSender(ev)) return;
  const choose = (usbCard, usbName = "") => {
    if (macUSB && usbCard && require("electron").dialog.showMessageBoxSync(mainWindow, {
      type: "warning", buttons: ["取消", "启用独占"], defaultId: 0, cancelId: 0,
      message: "请先调低耳放或 DAC 音量",
      detail: "音量滑块会调节 DAC 硬件音量，停止后保留设置。DoP 播放前请先确认耳放音量。",
    }) !== 1) return;
    resetPlayback();
    saveConfig({ usbCard, usbName });
    mainWindow.reload();
  };
  Menu.buildFromTemplate([
    { label: "音频信号路径…", click: () => desktopPanel?.toggle() },
    { type: "separator" },
    { label: "系统共享输出", type: "radio", checked: !cfg.usbCard, click: () => choose("") },
    ...hifi
      .devices()
      .map((d) => ({
        label: d.name + (macUSB ? " · USB 独占 · 原采样率" : " · ALSA 独占"),
        type: "radio",
        checked: cfg.usbCard === d.id,
        click: () => choose(d.id, macUSB ? d.name : ""),
      })),
    { type: "separator" },
    { label: "切换将刷新页面。独占前请降低音量，关闭其他播放。", enabled: false },
  ]).popup({ window: mainWindow });
});
ipcMain.on("hifi:control", (ev, op, arg) => {
  if (!hifiSender(ev) || !cfg.usbCard) return;
  const warm = macUSB && op === "warm";
  if (op !== "play" && !warm) {
    if (op === "stop") desktopPanel?.state({ reset:true });
    return nativePlayer.control(op, arg);
  }
  if (!arg || typeof arg.src !== "string" || !Number.isSafeInteger(arg.key)) return;
  const send = (m) => {
    if (warm) return;
    desktopPanel?.state(m);
    if (!ev.sender.isDestroyed()) ev.sender.send("hifi:state", { ...m, key: arg.key });
  };
  // The Mac helper resolves the saved UID and validates USB transport before playback.
  if (!warm) {
    nativePlayer.stop();
    desktopPanel?.state({ reset: true });
  }
  const dev = macUSB ? { id: cfg.usbCard } : hifi.devices().find((d) => d.id === cfg.usbCard);
  if (!dev) return send({ error: "USB DAC 未连接，请重新选择" });
  if (!macUSB && !fs.existsSync("/usr/bin/mpv")) return send({ error: "请安装 mpv 后重试" });
  const origin = normalizeOrigin(cfg.serverOrigin);
  let url;
  try {
    url = new URL(arg.src, origin);
  } catch {
    return;
  }
  if (url.origin !== origin || !/^\/api\/stream\/-?\d+$/.test(url.pathname))
    return send({ error: "此音源不支持独占播放" });
  const target = new URL(url.pathname, origin);
  target.searchParams.set("q", "3");
  target.searchParams.set("proxy", "1");
  if (macUSB) target.searchParams.set("dsd", "1");
  for (const k of ["cid", "start"])
    if (url.searchParams.has(k)) target.searchParams.set(k, url.searchParams.get(k));
  const session = ev.sender.session;
  const fetchTrack = opts => session.fetch(target.href, { ...opts, credentials: "include", cache: "no-store" });
  const identity = origin + target.pathname + ":" + (target.searchParams.get("start") || "0");
  if (warm) return nativePlayer.warm(identity, fetchTrack);
  nativePlayer.start(
    dev,
    fetchTrack,
    send,
    arg.volume,
    arg.position,
    identity,
    false,
    !(arg.volume > 0),
  );
});

function saveConfig(patch = {}) {
  cfg = { ...cfg, ...patch };
  try {
    fs.mkdirSync(path.dirname(configPath()), { recursive: true });
    fs.writeFileSync(configPath(), JSON.stringify(cfg, null, 2), "utf8");
  } catch (_) {}
}

function normalizeOrigin(raw) {
  let s = String(raw || "")
    .trim()
    .replace(/\/+$/, "");
  if (!s) return DEFAULT_ORIGIN;
  if (!/^https?:\/\//i.test(s)) s = `https://${s}`;
  try {
    const u = new URL(s);
    if (u.protocol !== "http:" && u.protocol !== "https:") return DEFAULT_ORIGIN;
    if (!u.hostname || u.username || u.password) return DEFAULT_ORIGIN;
    return `${u.protocol}//${u.host}`;
  } catch {
    return DEFAULT_ORIGIN;
  }
}

function isTrustedMainSender(ev) {
  const url = ev?.senderFrame?.url || "";
  if (!url) return false;
  if (url.startsWith("file://") && url.includes("offline.html")) return true;
  try {
    const u = new URL(url);
    return `${u.protocol}//${u.host}` === normalizeOrigin(cfg.serverOrigin);
  } catch {
    return false;
  }
}

function isTrustedLyricsSender(ev) {
  const url = ev?.senderFrame?.url || "";
  return url.startsWith("file://") && url.includes("lyrics.html");
}

function sendToMain(cmd, payload = {}) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send("desktop-command", { cmd, ...payload });
  }
}

function showMainWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) {
    createMainWindow();
    return;
  }
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
}

function clampBoundsToDisplays(saved, fallback, minW, minH) {
  const displays = screen.getAllDisplays();
  const primary = screen.getPrimaryDisplay().workArea;
  const src = saved && typeof saved === "object" ? saved : {};
  const width = Math.max(minW, Math.min(Number(src.width) || fallback.width, primary.width));
  const height = Math.max(minH, Math.min(Number(src.height) || fallback.height, primary.height));
  let x = typeof src.x === "number" && Number.isFinite(src.x) ? Math.round(src.x) : fallback.x;
  let y = typeof src.y === "number" && Number.isFinite(src.y) ? Math.round(src.y) : fallback.y;

  if (typeof x === "number" && typeof y === "number") {
    const visibleOnAny = displays.some((d) => {
      const wa = d.workArea;
      const overlapX = Math.min(x + width, wa.x + wa.width) - Math.max(x, wa.x);
      const overlapY = Math.min(y + height, wa.y + wa.height) - Math.max(y, wa.y);
      return overlapX >= 80 && overlapY >= 60;
    });
    if (!visibleOnAny) {
      x = fallback.x;
      y = fallback.y;
    }
  }
  return { width, height, x, y, maximized: Boolean(src.maximized) };
}

function createMainWindow() {
  const primary = screen.getPrimaryDisplay().workArea;
  const defW = Math.min(1360, primary.width);
  const defH = Math.min(860, primary.height);
  const b = clampBoundsToDisplays(
    cfg.windowBounds,
    {
      width: defW,
      height: defH,
      x: Math.round(primary.x + (primary.width - defW) / 2),
      y: Math.round(primary.y + (primary.height - defH) / 2),
    },
    960,
    640
  );
  const iconPath = path.join(__dirname, "assets", "icon.png");

  mainWindow = new BrowserWindow({
    width: b.width,
    height: b.height,
    x: b.x,
    y: b.y,
    minWidth: 900,
    minHeight: 600,
    frame: false,
    backgroundColor: "#090c10",
    title: "听音室 · Listening Room",
    icon: fs.existsSync(iconPath) ? iconPath : undefined,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      backgroundThrottling: false,
    },
  });

  const contents = mainWindow.webContents;
  contents.on("dom-ready", () => {
    if (!/^https?:/.test(contents.getURL())) return;
    const layout = fs.readFileSync(path.join(__dirname, "desktop-layout.css"), "utf8");
    contents.insertCSS(layout).catch((error) => console.warn("Desktop layout", error.message));
    const shared = app.isPackaged ? path.join(__dirname,"shared") :
      path.join(__dirname,"../android/app/src/main/assets/remote/src");
    const badges = fs.readFileSync(path.join(shared,"06-local-badges.js"),"utf8");
    const artwork = fs.readFileSync(path.join(shared,"06-remote-art.js"),"utf8");
    const compat = fs.readFileSync(path.join(__dirname,"remote-compat.js"),"utf8");
    if (new URL(contents.getURL()).origin === normalizeOrigin(cfg.serverOrigin)) {
      contents.executeJavaScript("(() => {\n"+badges+artwork+compat+"\n})()")
        .catch(error=>console.warn("Remote display",error.message));
    }
    const discovery = badges + fs.readFileSync(path.join(__dirname, "discovery.js"), "utf8");
    contents.executeJavaScriptInIsolatedWorld(1001, [{code: discovery}])
      .catch((error) => console.warn("Discovery", error.message));
  });
  mainWindow.webContents.on("did-start-navigation", (_event,_url,inPlace,main)=>{
    if(main && !inPlace)resetPlayback();
  });
  mainWindow.webContents.on("render-process-gone", resetPlayback);
  mainWindow.on("closed",resetPlayback);
  if (b.maximized) mainWindow.maximize();

  let boundsTimer = null;
  const saveBounds = () => {
    clearTimeout(boundsTimer);
    boundsTimer = setTimeout(() => {
      if (!mainWindow || mainWindow.isDestroyed()) return;
      const maximized = mainWindow.isMaximized();
      const bounds = maximized ? (cfg.windowBounds || { width: 1360, height: 860 }) : mainWindow.getBounds();
      saveConfig({ windowBounds: { ...bounds, maximized } });
    }, 300);
  };
  mainWindow.on("resize", saveBounds);
  mainWindow.on("move", saveBounds);
  mainWindow.on("maximize", () => {
    saveBounds();
    mainWindow.webContents.send("window-state", { maximized: true });
  });
  mainWindow.on("unmaximize", () => {
    saveBounds();
    mainWindow.webContents.send("window-state", { maximized: false });
  });

  mainWindow.once("ready-to-show", () => {
    mainWindow.show();
  });

  mainWindow.on("close", (e) => {
    if (!isQuitting && cfg.minimizeToTray) {
      e.preventDefault();
      mainWindow.hide();
    } else {
      isQuitting = true;
    }
  });

  // Restrict in-app navigation to the configured server origin or bundled offline.html
  mainWindow.webContents.on("will-navigate", (ev, targetUrl) => {
    if (targetUrl && targetUrl.startsWith("file://") && targetUrl.includes("offline.html")) return;
    try {
      const u = new URL(targetUrl);
      if (`${u.protocol}//${u.host}` === normalizeOrigin(cfg.serverOrigin)) return;
    } catch {}
    ev.preventDefault();
    if (targetUrl && /^https?:\/\//i.test(targetUrl)) {
      shell.openExternal(targetUrl).catch(() => {});
    }
  });

  // External links & /admin open in system browser
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (url && /^https?:\/\//i.test(url)) {
      shell.openExternal(url).catch(() => {});
    }
    return { action: "deny" };
  });

  contents.on("did-fail-load", (_ev, code, desc, url, isMainFrame) => {
    if (!isMainFrame) return;
    if (code === -3) return; // aborted navigation
    if (url && url.startsWith("file://")) return;
    const origin = cfg.serverOrigin;
    // Leave Chromium's failure callback before starting a new navigation.
    setImmediate(() => {
      if (contents.isDestroyed() || cfg.serverOrigin !== origin) return;
      contents.loadFile(path.join(__dirname, "offline.html"), {
        query: { origin, error: `${desc} (${code})` },
      }).catch((err) => {
        if (err.code !== "ERR_ABORTED") console.error("Offline page failed", err);
      });
    });
  });

  loadConfiguredServer();
}

function loadConfiguredServer() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  const target = normalizeOrigin(cfg.serverOrigin);
  // did-fail-load handles the fallback, including reloads.
  mainWindow.loadURL(target).catch(() => {});
}

function createLyricsWindow() {
  if (lyricsWindow && !lyricsWindow.isDestroyed()) {
    lyricsWindow.show();
    return;
  }
  const primary = screen.getPrimaryDisplay().workArea;
  const defW = 760;
  const defH = 128;
  const lb = clampBoundsToDisplays(
    cfg.lyricsBounds,
    {
      width: defW,
      height: defH,
      x: Math.round(primary.x + (primary.width - defW) / 2),
      y: Math.round(primary.y + primary.height - defH - 28),
    },
    420,
    96
  );

  lyricsWindow = new BrowserWindow({
    width: lb.width,
    height: lb.height,
    x: lb.x,
    y: lb.y,
    minWidth: 380,
    minHeight: 92,
    maxHeight: 240,
    frame: false,
    transparent: true,
    alwaysOnTop: true,
    skipTaskbar: true,
    hasShadow: false,
    resizable: true,
    webPreferences: {
      preload: path.join(__dirname, "lyrics-preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  lyricsWindow.setAlwaysOnTop(true, "screen-saver");
  lyricsWindow.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  lyricsWindow.loadFile(path.join(__dirname, "lyrics.html"));

  let lyrBoundsTimer = null;
  const saveLyrBounds = () => {
    clearTimeout(lyrBoundsTimer);
    lyrBoundsTimer = setTimeout(() => {
      if (!lyricsWindow || lyricsWindow.isDestroyed()) return;
      saveConfig({ lyricsBounds: lyricsWindow.getBounds() });
    }, 300);
  };
  lyricsWindow.on("move", saveLyrBounds);
  lyricsWindow.on("resize", saveLyrBounds);
  lyricsWindow.on("closed", () => {
    lyricsWindow = null;
    if (!isQuitting) {
      saveConfig({ lyricsVisible: false });
      rebuildTrayMenu();
      sendToMain("lyrics-state", { visible: false, locked: false });
    }
  });
  lyricsWindow.webContents.on("did-finish-load", () => {
    if (cfg.lyricsLocked) {
      lyricsWindow.setIgnoreMouseEvents(true, { forward: true });
    }
    lyricsWindow.webContents.send("lyrics-update", {
      ...lastPlayback,
      fontSize: cfg.lyricsFontSize || 22,
      locked: !!cfg.lyricsLocked,
    });
  });
}

function toggleLyricsWindow(forceState = null) {
  const show = forceState !== null ? Boolean(forceState) : !(lyricsWindow && !lyricsWindow.isDestroyed() && lyricsWindow.isVisible());
  if (show) {
    createLyricsWindow();
    saveConfig({ lyricsVisible: true });
  } else if (lyricsWindow && !lyricsWindow.isDestroyed()) {
    lyricsWindow.close();
    saveConfig({ lyricsVisible: false });
  }
  rebuildTrayMenu();
  sendToMain("lyrics-state", { visible: show, locked: !!cfg.lyricsLocked });
}

function setLyricsLocked(locked) {
  saveConfig({ lyricsLocked: Boolean(locked) });
  if (lyricsWindow && !lyricsWindow.isDestroyed()) {
    lyricsWindow.setIgnoreMouseEvents(Boolean(locked), { forward: true });
    lyricsWindow.webContents.send("lyrics-update", {
      ...lastPlayback,
      fontSize: cfg.lyricsFontSize || 22,
      locked: Boolean(locked),
    });
  }
  rebuildTrayMenu();
  sendToMain("lyrics-state", { visible: Boolean(lyricsWindow && !lyricsWindow.isDestroyed()), locked: Boolean(locked) });
}

function rebuildTrayMenu() {
  if (!tray) return;
  const { trackKey, remote, deviceName, playing } = lastPlayback;
  const enabled = lastPlayback.canControl !== false;
  const trackLabel = lastPlayback.title
    ? `${lastPlayback.playing ? "正在播放：" : "已暂停："}${lastPlayback.title}${lastPlayback.artist ? " - " + lastPlayback.artist : ""}`.slice(0, 48)
    : enabled ? "听音室 · 等待播放" : "等待连接";
  const nowLabel = remote ? `遥控 · ${deviceName} · ${trackLabel}` : trackLabel;
  const lyrOpen = Boolean(lyricsWindow && !lyricsWindow.isDestroyed() && lyricsWindow.isVisible());
  const menu = Menu.buildFromTemplate([
    { label: nowLabel, enabled: false },
    { type: "separator" },
    { label: "打开听音室主窗口", click: showMainWindow },
    { label: "迷你播放器", click: () => desktopPanel?.toggle() },
    { label: playing ? "暂停播放" : "继续播放", enabled, click: () => sendToMain(trackKey ? (playing ? "pause" : "resume") : "toggle", { trackKey }) },
    { label: "上一首", enabled, click: () => sendToMain("previous", { trackKey }) },
    { label: "下一首", enabled, click: () => sendToMain("next", { trackKey }) },
    { type: "separator" },
    {
      label: "桌面悬浮歌词",
      type: "checkbox",
      checked: lyrOpen,
      click: () => toggleLyricsWindow(),
    },
    ...(lyrOpen
      ? [
          {
            label: "锁定悬浮歌词（鼠标穿透）",
            type: "checkbox",
            checked: !!cfg.lyricsLocked,
            click: () => setLyricsLocked(!cfg.lyricsLocked),
          },
        ]
      : []),
    {
      label: "黑胶唱盘与仪表屏保",
      click: () => {
        showMainWindow();
        sendToMain("vinyl-screensaver");
      },
    },
    { type: "separator" },
    {
      label: "服务器切换",
      submenu: [
        {
          label: `线上云端 (${DEFAULT_ORIGIN})`,
          type: "radio",
          checked: normalizeOrigin(cfg.serverOrigin) === DEFAULT_ORIGIN,
          click: () => {
            saveConfig({ serverOrigin: DEFAULT_ORIGIN });
            loadConfiguredServer();
            rebuildTrayMenu();
          },
        },
        {
          label: `家庭 NAS (${HOME_ORIGIN})`,
          type: "radio",
          checked: normalizeOrigin(cfg.serverOrigin) === HOME_ORIGIN,
          click: () => {
            saveConfig({ serverOrigin: HOME_ORIGIN });
            loadConfiguredServer();
            rebuildTrayMenu();
          },
        },
        {
          label: `本机服务 (${LOCAL_ORIGIN})`,
          type: "radio",
          checked: normalizeOrigin(cfg.serverOrigin) === LOCAL_ORIGIN,
          click: () => {
            saveConfig({ serverOrigin: LOCAL_ORIGIN });
            loadConfiguredServer();
            rebuildTrayMenu();
          },
        },
      ],
    },
    { type: "separator" },
    {
      label: "退出听音室",
      click: () => {
        isQuitting = true;
        app.quit();
      },
    },
  ]);
  if (macUSB) tray.lrMenu = menu;
  else tray.setContextMenu(menu);
  tray.setToolTip(nowLabel);
}

function createTray() {
  const trayIconPath = path.join(__dirname, "assets", "icon-tray.png");
  const img = fs.existsSync(trayIconPath)
    ? nativeImage.createFromPath(trayIconPath)
    : nativeImage.createEmpty();
  tray = new Tray(macUSB ? img.resize({width:18,height:18}) : img);
  tray.on("click", () => macUSB ? desktopPanel?.toggle() : showMainWindow());
  if (macUSB) tray.on("right-click", () => tray.popUpContextMenu(tray.lrMenu));
  tray.on("double-click", showMainWindow);
  rebuildTrayMenu();
}

function registerShortcuts() {
  const bind = (acc, fn) => {
    try {
      globalShortcut.register(acc, fn);
    } catch (_) {}
  };
  if (!macUSB) bind("MediaPlayPause", () => sendToMain("toggle"));
  if (!macUSB) bind("MediaNextTrack", () => sendToMain("next"));
  if (!macUSB) bind("MediaPreviousTrack", () => sendToMain("previous"));
  // Avoid Ctrl+Alt+L on Linux/Windows where it collides with the OS screen-lock shortcut.
  const lyricsShortcut = process.platform === "darwin" ? "Command+Alt+L" : "Control+Shift+Alt+L";
  bind(lyricsShortcut, () => toggleLyricsWindow());
  bind("CommandOrControl+Alt+V", () => {
    showMainWindow();
    sendToMain("vinyl-screensaver");
  });
  bind("CommandOrControl+Alt+S", () => {
    if (mainWindow && !mainWindow.isDestroyed() && mainWindow.isVisible()) {
      mainWindow.hide();
    } else {
      showMainWindow();
    }
  });
}

// IPC handlers (strictly gated by senderFrame origin)
ipcMain.handle("desktop:get-config", (ev) => {
  if (!isTrustedMainSender(ev)) return null;
  return {
    serverOrigin: cfg.serverOrigin,
    defaultOrigin: DEFAULT_ORIGIN,
    homeOrigin: HOME_ORIGIN,
    localOrigin: LOCAL_ORIGIN,
    platform: process.platform,
    version: app.getVersion(),
    maximized: mainWindow && !mainWindow.isDestroyed() ? mainWindow.isMaximized() : false,
    lyricsVisible: Boolean(lyricsWindow && !lyricsWindow.isDestroyed() && lyricsWindow.isVisible()),
    lyricsLocked: !!cfg.lyricsLocked,
    minimizeToTray: !!cfg.minimizeToTray,
  };
});

ipcMain.handle("desktop:window-control", (ev, action) => {
  if (!isTrustedMainSender(ev)) return;
  if (!mainWindow || mainWindow.isDestroyed()) return;
  if (action === "minimize") mainWindow.minimize();
  else if (action === "maximize") {
    if (mainWindow.isMaximized()) mainWindow.unmaximize();
    else mainWindow.maximize();
  } else if (action === "close") {
    if (cfg.minimizeToTray) mainWindow.hide();
    else {
      isQuitting = true;
      app.quit();
    }
  } else if (action === "reload") {
    loadConfiguredServer();
  }
});

ipcMain.handle("desktop:set-server", (ev, url) => {
  if (!isTrustedMainSender(ev)) return { ok: false };
  const clean = normalizeOrigin(url);
  saveConfig({ serverOrigin: clean });
  loadConfiguredServer();
  rebuildTrayMenu();
  return { ok: true, serverOrigin: clean };
});

ipcMain.handle("desktop:toggle-lyrics", (ev, forceState) => {
  if (!isTrustedMainSender(ev)) return { visible: false };
  toggleLyricsWindow(typeof forceState === "boolean" ? forceState : null);
  return { visible: Boolean(lyricsWindow && !lyricsWindow.isDestroyed()) };
});

ipcMain.handle("desktop:set-lyrics-lock", (ev, locked) => {
  if (!isTrustedMainSender(ev)) return { locked: !!cfg.lyricsLocked };
  setLyricsLocked(locked);
  return { locked: !!cfg.lyricsLocked };
});

ipcMain.handle("desktop:set-lyrics-font", (ev, size) => {
  if (!isTrustedMainSender(ev)) return { fontSize: cfg.lyricsFontSize || 22 };
  const clamped = Math.max(14, Math.min(40, Math.round(Number(size) || 22)));
  saveConfig({ lyricsFontSize: clamped });
  if (lyricsWindow && !lyricsWindow.isDestroyed()) {
    lyricsWindow.webContents.send("lyrics-update", {
      ...lastPlayback,
      fontSize: clamped,
      locked: !!cfg.lyricsLocked,
    });
  }
  return { fontSize: clamped };
});

ipcMain.on("desktop:playback-state", (ev, data) => {
  if (!isTrustedMainSender(ev) || ev.sender !== mainWindow?.webContents || ev.senderFrame !== ev.sender.mainFrame) return;
  if (!data || typeof data !== "object") return;
  updatePlayback(data);
});

function updatePlayback(data) {
  const changedMeta =
    data.trackKey !== lastPlayback.trackKey ||
    data.deviceName !== lastPlayback.deviceName ||
    data.canControl !== lastPlayback.canControl ||
    data.title !== lastPlayback.title ||
    data.artist !== lastPlayback.artist ||
    Boolean(data.playing) !== Boolean(lastPlayback.playing);
  lastPlayback = { ...emptyPlayback, ...data };
  if (changedMeta) rebuildTrayMenu();
  desktopPanel?.push(changedMeta || !lastPlayback.playing);
  if (lyricsWindow && !lyricsWindow.isDestroyed()) {
    lyricsWindow.webContents.send("lyrics-update", {
      ...lastPlayback,
      fontSize: cfg.lyricsFontSize || 22,
      locked: !!cfg.lyricsLocked,
    });
  }
}

ipcMain.on("lyrics:action", (ev, action) => {
  if (!isTrustedLyricsSender(ev)) return;
  if (action === "toggle" || action === "next" || action === "previous") {
    sendToMain(action);
  } else if (action === "close") {
    toggleLyricsWindow(false);
  } else if (action === "lock") {
    setLyricsLocked(!cfg.lyricsLocked);
  } else if (action === "font-up") {
    const n = Math.min(40, (cfg.lyricsFontSize || 22) + 2);
    saveConfig({ lyricsFontSize: n });
    if (lyricsWindow && !lyricsWindow.isDestroyed()) {
      lyricsWindow.webContents.send("lyrics-update", { ...lastPlayback, fontSize: n, locked: !!cfg.lyricsLocked });
    }
  } else if (action === "font-down") {
    const n = Math.max(14, (cfg.lyricsFontSize || 22) - 2);
    saveConfig({ lyricsFontSize: n });
    if (lyricsWindow && !lyricsWindow.isDestroyed()) {
      lyricsWindow.webContents.send("lyrics-update", { ...lastPlayback, fontSize: n, locked: !!cfg.lyricsLocked });
    }
  }
});

// Single-instance enforcement
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on("second-instance", () => showMainWindow());
  app.whenReady().then(() => {
    cfg = loadConfig();
    const { session } = require("electron");
    session.defaultSession.setPermissionRequestHandler((_wc, permission, cb) => {
      cb(permission === "media" || permission === "fullscreen" || permission === "clipboard-sanitized-write");
    });
    createMainWindow();
    createTray();
    desktopPanel = require("./mac-desktop").desktop({
      binary:hifi.binary, player:nativePlayer, config:()=>cfg, command:sendToMain,
      show:showMainWindow, tray:()=>tray, playback:()=>lastPlayback,
    });
    registerShortcuts();
    if (cfg.lyricsVisible) createLyricsWindow();
  });
}

app.on("activate", () => showMainWindow());
app.on("before-quit", () => {
  isQuitting = true;
});
app.on("will-quit", () => {
  desktopPanel?.close();
  nativePlayer.shutdown();
  globalShortcut.unregisterAll();
});
app.on("window-all-closed", () => {
  if (process.platform !== "darwin" && isQuitting) app.quit();
});
