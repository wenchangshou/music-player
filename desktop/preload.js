const { contextBridge, ipcRenderer } = require("electron");
if(process.isMainFrame) contextBridge.exposeInIsolatedWorld(1001,"lrOfficial",{request:(feed,id)=>ipcRenderer.invoke("lr:official",feed,id)});

contextBridge.exposeInMainWorld("listeningRoomDesktop", {
  isDesktop: true,
  platform: process.platform,
  getConfig: () => ipcRenderer.invoke("desktop:get-config"),
  windowControl: (action) => ipcRenderer.invoke("desktop:window-control", action),
  setServerOrigin: (url) => ipcRenderer.invoke("desktop:set-server", url),
  toggleLyricsWindow: (forceState) => ipcRenderer.invoke("desktop:toggle-lyrics", forceState),
  setLyricsLock: (locked) => ipcRenderer.invoke("desktop:set-lyrics-lock", locked),
  setLyricsFontSize: (size) => ipcRenderer.invoke("desktop:set-lyrics-font", size),
  pushPlaybackState: (state) => ipcRenderer.send("desktop:playback-state", state),
  onDesktopCommand: (cb) => {
    if (typeof cb !== "function") return;
    ipcRenderer.on("desktop-command", (_ev, data) => cb(data));
  },
  onWindowState: (cb) => {
    if (typeof cb !== "function") return;
    ipcRenderer.on("window-state", (_ev, data) => cb(data));
  },
});

// Run in the page world so the existing two-deck controller keeps its DOM API.
// Only the two Listening Room audio elements participate. Standby decks never
// open the DAC. Their lack of a canplay event suppresses crossfade handoff.
function installUsbDecks() {
  const api = window.listeningRoomUSB;
  let active,
    seq = 0;
  api.listen((m) => {
    if (active && active.key === m.key) active.update(m);
  });
  function bind(el) {
    if (!el || el.__usbDeck) return;
    let src = "",
      paused = true,
      time = 0,
      duration = NaN,
      ended = false,
      failed = false;
    const emit = (name) => el.dispatchEvent(new Event(name));
    const volume = () => (el.muted ? 0 : el.volume);
    const deck = {
      update(m) {
        if (m.error) {
          failed = true;
          paused = true;
          active = null;
          emit("pause");
          return;
        }
        if (m.duration > 0 && !Number.isFinite(duration)) {
          duration = m.duration;
          emit("loadedmetadata");
          emit("canplay");
        }
        if (!paused && m.time != null) {
          time = m.time;
          emit("timeupdate");
        }
        if (m.ended) {
          ended = true;
          paused = true;
          active = null;
          emit("ended");
        }
      },
    };
    function reset(value) {
      if (active === deck) {
        active = null;
        api.command("stop");
      }
      src = value;
      time = 0;
      duration = NaN;
      paused = true;
      failed = false;
      ended = false;
    }
    const remove = el.removeAttribute.bind(el);
    const get = el.getAttribute.bind(el);
    Object.defineProperties(el, {
      __usbDeck: { value: true },
      src: { get: () => src, set: (v) => reset(String(v)) },
      currentSrc: { get: () => src },
      paused: { get: () => paused },
      ended: { get: () => ended },
      duration: { get: () => duration },
      readyState: { get: () => (duration > 0 ? 4 : 0) },
      seekable: { get: () => ({ length: duration > 0 ? 1 : 0, start: () => 0, end: () => duration }) },
      currentTime: {
        get: () => time,
        set: (v) => {
          if (!Number.isFinite(v)) return;
          time = Math.max(0, v);
          if (active === deck) api.command("seek", time);
        },
      },
      removeAttribute: { value: (k) => (k === "src" ? reset("") : remove(k)) },
      getAttribute: { value: (k) => (k === "src" ? src || null : get(k)) },
      load: { value: () => {} },
      pause: {
        value: () => {
          if (active === deck && !paused) {
            paused = true;
            api.command("pause", true);
            emit("pause");
          }
        },
      },
      play: {
        value: async () => {
          if (!src || src.startsWith("data:")) return;
          if (failed) {
            if (!navigator.userActivation.isActive) throw new DOMException("USB DAC", "NotAllowedError");
            failed = false;
          }
          if (active === deck) {
            paused = false;
            api.command("pause", false);
            emit("play");
            return;
          }
          if (ended) time = 0;
          ended = false;
          paused = false;
          active = deck;
          deck.key = ++seq;
          api.command("play", { src, key: seq, volume: volume(), position: time });
          emit("play");
        },
      },
    });
    el.addEventListener("volumechange", () => {
      if (active === deck) api.command("volume", volume());
    });
  }
  const attach = () => {
    bind(document.getElementById("webLosslessAudio"));
    bind(document.getElementById("webLosslessAudioB"));
  };
  attach();
  if (document.readyState === "loading") {
    const observer = new MutationObserver(attach);
    observer.observe(document, { childList: true, subtree: true });
    document.addEventListener(
      "DOMContentLoaded",
      () => {
        attach();
        observer.disconnect();
      },
      { once: true },
    );
  }
}

if (process.platform === "linux" && process.isMainFrame && /^https?:$/.test(location.protocol)) {
  const info = ipcRenderer.sendSync("hifi:init");
  if (info) {
    let label = info.device ? "Hi-Fi · " + info.device : "输出 · 系统";
    let button, listener;
    const display = (s) => {
      label = s;
      if (button) button.textContent = s;
    };
    if (info.device) {
      contextBridge.exposeInMainWorld("listeningRoomUSB", {
        command: (op, arg) => {
          if (op === "play") display("Hi-Fi · 连接中");
          if (op === "stop") display("Hi-Fi · " + info.device);
          ipcRenderer.send("hifi:control", op, arg);
        },
        listen: (fn) => {
          listener = fn;
        },
      });
      ipcRenderer.on("hifi:state", (_, m) => {
        if (m.waiting) display("Hi-Fi · 等待 DAC 释放");
        if (m.error) display("⚠ " + m.error);
        if (m.ended) display("Hi-Fi · " + info.device);
        if (m.rate)
          display(
            info.device +
              " · " +
              (m.rate === m.source ? "" : m.source / 1000 + " → ") +
              m.rate / 1000 +
              " kHz",
          );
        listener?.(m);
      });
      require("electron").webFrame.executeJavaScript("(" + installUsbDecks.toString() + ")()");
    }
    window.addEventListener("DOMContentLoaded", () => {
      button = document.createElement("button");
      button.id = "lrUsbOutput";
      button.type = "button";
      button.textContent = label;
      button.title = "音频输出 · USB 独占使用原盘流，绕过网页 EQ 和淡入淡出，保留音量控制。切换时刷新页面。";
      button.style.cssText =
        "position:fixed;right:16px;bottom:104px;z-index:2147483600;background:#142524;color:#9de9d7;border:1px solid #42756c;border-radius:16px;padding:6px 12px;font:12px system-ui;cursor:pointer;-webkit-app-region:no-drag";
      button.onclick = (e) => {
        if (e.isTrusted) ipcRenderer.send("hifi:menu");
      };
      document.body.append(button);
    });
  }
}
