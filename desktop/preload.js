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
  if (api.hardwareVolume) {
    // The queue controller sends warm-next even when crossfade is disabled.
    const originalFetch = window.fetch;
    window.fetch = function(input, options) {
      if (active && typeof options?.body === "string" && options.body.includes('"warm-next"')) {
        try {
          const body = JSON.parse(options.body);
          if (body.op === "warm-next" && /^-?\d+$/.test(String(body.id)) &&
              new URL(input,location.href).pathname === "/api/control")
            api.command("warm", { src: "/api/stream/" + body.id, key: active.key });
        } catch {}
      }
      return originalFetch.apply(this, arguments);
    };
  }
  function bind(el) {
    if (!el || el.__usbDeck) return;
    let src = "",
      paused = true,
      time = 0,
      duration = NaN,
      ended = false,
      failed = false;
    const emit = (name) => el.dispatchEvent(new Event(name));
    const volume = () => {
      if (el.muted) return 0;
      // The web deck includes ReplayGain and headroom. Hardware volume
      // follows the actual slider instead, including its two endpoints.
      const slider = api.hardwareVolume && document.getElementById("volumeSlider");
      return slider ? slider.valueAsNumber / 100 : el.volume;
    };
    let muted = false;
    const deck = {
      update(m) {
        if (m.error) {
          failed = true;
          paused = true;
          active = null;
          emit("pause");
          emit("lr-usb-error");
          return;
        }
        if (m.duration > 0 && !Number.isFinite(duration)) {
          duration = m.duration;
          emit("loadedmetadata");
          emit("canplay");
        }
        if ((!paused || m.seeked) && m.time != null) {
          time = m.time;
          emit("timeupdate");
          if (m.seeked) emit("seeked");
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
      load: { value: () => {
        if (api.hardwareVolume && active && active !== deck && src)
          api.command("warm", { src, key: active.key });
      } },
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
          muted = el.muted;
          deck.key = ++seq;
          api.command("play", { src, key: seq, volume: volume(), position: time });
          emit("play");
        },
      },
    });
    el.addEventListener("volumechange", () => {
      if (active !== deck) return;
      if (!api.hardwareVolume) return api.command("volume", volume());
      // Web gain changes (ReplayGain, fades and server echoes) are not
      // hardware adjustments. Only propagate actual mute transitions.
      if (muted === el.muted) return;
      muted = el.muted;
      api.command("deckMute", muted ? 0 : volume());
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

if (["linux", "darwin"].includes(process.platform) && process.isMainFrame && /^https?:$/.test(location.protocol)) {
  const info = ipcRenderer.sendSync("hifi:init");
  if (info) {
    // The shared UI sets this attribute after preload, as it restores the
    // selected output. A controller's slider belongs to the remote player.
    const controllingRemote = () => document.documentElement?.dataset.webPlayer !== "1";
    const idle = info.device ? "Hi-Fi · " + info.device : "输出 · 系统";
    let label = idle;
    let button, listener, format, level = "";
    const display = (s) => {
      label = s;
      if (button) button.textContent = s;
    };
    if (info.device) {
      const mac = process.platform === "darwin";
      const sliders = ["volumeSlider", "fsVolumeSlider", "miniVolumeSlider"];
      let activeKey, pendingVolume;
      if (mac) {
        // Only a local user interaction may raise the physical output.
        const adjust = (event) => {
          if (controllingRemote() || !event.isTrusted || !sliders.includes(event.target.id)) return;
          if (event.type === "change" && pendingVolume === event.target.valueAsNumber) return;
          pendingVolume = event.target.valueAsNumber;
          ipcRenderer.send("hifi:control", "volume", pendingVolume / 100);
        };
        document.addEventListener("input", adjust, true);
        document.addEventListener("change", adjust, true);
      }
      contextBridge.exposeInMainWorld("listeningRoomUSB", {
        hardwareVolume: mac,
        fixedVolume: !mac,
        command: (op, arg) => {
          if (controllingRemote() && op !== "stop") return;
          if (mac && op === "volume") return;
          if (op === "play") { activeKey = arg.key; pendingVolume = undefined; format = ""; level = ""; display("Hi-Fi · 连接中"); }
          if (op === "stop") display(idle);
          ipcRenderer.send("hifi:control", op, arg);
        },
        listen: (fn) => {
          listener = fn;
        },
      });
      ipcRenderer.on("hifi:state", (_, m) => {
        if (controllingRemote()) return;
        if (mac && m.key !== activeKey) return;
        if (mac && Number.isInteger(m.position) && !m.adjusting &&
            (pendingVolume === undefined || pendingVolume === m.position)) {
          pendingVolume = undefined;
          for (const id of sliders) {
            const slider = document.getElementById(id);
            if (slider) {
              slider.value = String(m.position);
              slider.style.setProperty("--pct", m.position + "%");
            }
          }
        }
        if (m.interrupted) display(m.interrupted + " · 保留进度");
        if (m.downloading) display("USB · 正在缓冲原盘");
        if (m.waiting) display("Hi-Fi · 等待 DAC 释放");
        if (m.error) display("⚠ " + m.error);
        if (m.ended) display(idle);
        if (m.muted !== undefined) {
          level = m.muted ? " · 静音" : " · " + (Number.isFinite(m.db) ? m.db.toFixed(1) : "−∞") + " dB";
          if (format) display(format + level);
        }
        if (m.rate) {
          const source = m.dop ? "DSD" + m.dop + " DoP · " :
            m.rate === m.source ? "" : m.source / 1000 + " → ";
          const bits = m.hardwareBits ? (m.dop ? "" : " · " + m.hardwareBits + " bit") + " · 独占" : "";
          format = info.device + " · " + source + m.rate / 1000 + " kHz" + bits;
          display(format + level);
        }
        listener?.(m);
      });
      require("electron").webFrame.executeJavaScript("(" + installUsbDecks.toString() + ")()");
    }
    window.addEventListener("DOMContentLoaded", () => {
      if (controllingRemote()) return;
      button = document.createElement("button");
      button.id = "lrUsbOutput";
      button.type = "button";
      button.textContent = label;
      button.title = process.platform === "darwin" ? "独占时滑块调节 DAC 硬件音量，停止后保留。" : "USB 独占使用固定 0 dB 输出，请在耳放或 DAC 上调节音量。切换时刷新页面。";
      button.style.cssText =
        "position:fixed;right:16px;bottom:104px;z-index:2147483600;background:#142524;color:#9de9d7;border:1px solid #42756c;border-radius:16px;padding:6px 12px;font:12px system-ui;cursor:pointer;-webkit-app-region:no-drag";
      button.onclick = (e) => {
        if (e.isTrusted) ipcRenderer.send("hifi:menu");
      };
      document.body.append(button);
    });
  }
}
