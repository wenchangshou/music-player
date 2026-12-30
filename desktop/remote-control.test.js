const { test } = require("node:test");
const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const { readFileSync } = require("node:fs");
const { PassThrough } = require("node:stream");
const { runInNewContext } = require("node:vm");

const source = file => readFileSync(require.resolve(file), "utf8");

test("desktop commands use the shared transport, reject stale targets and clear on disconnect", () => {
  let dispatch;
  const commands = [], updates = [];
  const desk = {
    isDesktop: true,
    getConfig: async () => ({}),
    onDesktopCommand(fn) { dispatch = fn; },
    onWindowState() {},
    pushPlaybackState(state) { updates.push(state); },
  };
  const elements = {};
  const ctx = {
    window: { listeningRoomDesktop: desk, addEventListener() {} },
    document: {
      documentElement: { classList: { add() {} } },
      body: { classList: { add() {} }, prepend() {} },
      createElement: () => ({}),
    },
    $: id => id === "lrUsbOutput" || id === "qualityBadge" ? null :
      elements[id] ??= { classList: { toggle() {} }, querySelector() {} },
    central: true, webPlayerMode: false, ready: true,
    device: "android-a", cloudDeviceName: "客厅",
    lastState: {
      nowPlaying: { id: -8, title: "A" }, rawIndex: 7, playing: true,
      duration: 120000, position: 18000, volume: 75, volumeControllable: false,
    },
    setInterval: () => 1, clearInterval() {},
    runPlaybackControl(op, data = {}) { commands.push([op, data.ms]); },
  };
  runInNewContext(source("../android/app/src/main/assets/remote/src/35-desktop-bridge"), ctx);
  const old = updates.at(-1);
  assert.equal(old.remote, true);
  assert.equal(old.position, 18);
  assert.equal(old.volumeControllable, false);
  assert.match(elements.dtbNowPlaying.textContent, /遥控 · 客厅/);
  for (const cmd of ["play", "pause", "next", "previous", "toggle"]) dispatch({ cmd });
  dispatch({ cmd: "seek", seconds: 3.125, trackKey: old.trackKey });
  dispatch({ cmd: "seek", seconds: NaN });
  assert.deepEqual(commands.splice(0), [
    ["resume", undefined], ["pause", undefined], ["next", undefined],
    ["previous", undefined], ["toggle", undefined], ["seek", 3125],
  ]);

  // Local song ids on another device can collide, even at the same index.
  ctx.device = "web-1";
  ctx.cloudDeviceName = "浏览器";
  ctx.lastState.nowPlaying.title = "B";
  ctx.window.__notifyDesktopBridge();
  assert.notEqual(updates.at(-1).trackKey, old.trackKey);
  assert.equal(updates.at(-1).title, "B");
  dispatch({ cmd: "next", trackKey: old.trackKey });
  ctx.lastState.seekable = false;
  ctx.window.__notifyDesktopBridge();
  assert.equal(updates.at(-1).seekable, false);
  dispatch({ cmd: "seek", seconds: 2 });
  ctx.ready = false;
  ctx.window.__notifyDesktopBridge();
  assert.equal(updates.at(-1).canControl, false);
  assert.equal(updates.at(-1).title, "");
  assert.equal(updates.at(-1).playing, false);
  dispatch({ cmd: "toggle" });
  assert.equal(commands.length, 0);
});

test("mini player and OS media keys target the remote output even with stale local DAC telemetry", t => {
  let panel;
  const commands = [], updates = [];
  const ipcMain = new EventEmitter();
  class BrowserWindow extends EventEmitter {
    constructor() {
      super();
      panel = this;
      this.webContents = Object.assign(new EventEmitter(), {
        mainFrame: {}, setWindowOpenHandler() {}, send: (_, msg) => updates.push(msg),
      });
    }
    loadFile() {}
    isVisible() { return true; }
    isDestroyed() { return false; }
    setPosition() {}
    show() {}
    destroy() {}
  }
  const electron = {
    BrowserWindow, ipcMain, powerMonitor: new EventEmitter(),
    screen: { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 980, height: 640 } }) },
  };
  const child = Object.assign(new EventEmitter(), { stdin: new PassThrough(), stdout: new PassThrough() });
  const mocks = { electron, "node:child_process": { spawn: () => child } };
  const module = {};
  runInNewContext(source("./mac-desktop"), {
    module, __dirname, process, clearTimeout, require: id => mocks[id] ?? require(id),
  });
  const pb = {
    remote: true, deviceName: "安卓", title: "B", position: 43, duration: 90,
    playing: true, trackKey: "android-a/2", volumeControllable: false,
  };
  const controller = module.exports.desktop({
    binary: "test", enableBridge: true,
    player: { control() { assert.fail("must not seek the local DAC"); } },
    config: () => ({ usbName: "local DAC" }), playback: () => pb,
    command: (cmd, fields) => commands.push([cmd, fields?.seconds, fields?.trackKey]),
  });
  t.after(() => controller.close());
  controller.toggle();
  controller.state({ owner: 11, time: 1, duration: 300 });
  const state = updates.at(-1);
  assert.equal(state.mode, "remote");
  assert.equal(state.device, "安卓");
  assert.equal(state.status.owner, undefined);
  assert.equal(state.time, 43);
  assert.equal(state.seekable, true);
  const ev = { sender: panel.webContents, senderFrame: panel.webContents.mainFrame };
  ipcMain.emit("mini:action", ev, "seek", 100, state.session);
  for (const command of ["play", "pause"])
    child.stdout.write(JSON.stringify({ command }) + "\n");
  assert.deepEqual(commands.splice(0), [
    ["seek", 90, "android-a/2"], ["play", undefined, "android-a/2"], ["pause", undefined, "android-a/2"],
  ]);

  pb.trackKey = "web-4/2";
  controller.push();
  const next = updates.at(-1);
  assert.notEqual(next.session, state.session);
  ipcMain.emit("mini:action", ev, "seek", 10, state.session);
  ipcMain.emit("mini:action", ev, "next", null, state.session);
  pb.seekable = false;
  controller.push(true);
  assert.equal(updates.at(-1).seekable, false);
  ipcMain.emit("mini:action", ev, "seek", 10, next.session);
  assert.equal(commands.length, 0);
});

test("remote sliders cannot adjust a Mac DAC and Linux exclusive reports fixed volume", () => {
  for (const platform of ["darwin", "linux"]) {
    const hooks = {}, sent = [], exposed = {};
    const ipcRenderer = Object.assign(new EventEmitter(), {
      sendSync: () => ({ device: "DAC" }),
      send: (...args) => sent.push(args),
    });
    const electron = {
      ipcRenderer,
      contextBridge: {
        exposeInIsolatedWorld() {},
        exposeInMainWorld(key, val) { exposed[key] = val; },
      },
      webFrame: { executeJavaScript() {} },
    };
    const dataset = {};
    runInNewContext(source("./preload"), {
      require: () => electron, process: { platform, isMainFrame: true },
      location: { protocol: "https:" },
      document: { documentElement: { dataset }, addEventListener: (key, fn) => { hooks[key] = fn; } },
      window: { addEventListener: (key, fn) => { hooks[key] = fn; } },
    });
    const usb = exposed.listeningRoomUSB;
    assert.equal(usb.fixedVolume, platform === "linux");
    assert.equal(usb.hardwareVolume, platform === "darwin");
    dataset.central = "1";
    const event = { isTrusted: true, target: { id: "volumeSlider", valueAsNumber: 53 } };
    hooks.input?.(event);
    hooks.DOMContentLoaded();
    usb.command("play", { key: 1 });
    assert.deepEqual(sent, []);
    delete dataset.central;
    hooks.input?.(event); // Direct Android LAN page has neither attribute.
    assert.deepEqual(sent, []);
    dataset.webPlayer = "1";
    if (platform === "darwin") {
      hooks.input(event);
      assert.deepEqual(sent, [["hifi:control", "volume", 0.53]]);
    }
  }
});

test("a remote mini-player seek unlocks on the next state, and a drag never jumps to another song", () => {
  const sent = [], elements = {};
  const ipcRenderer = Object.assign(new EventEmitter(), { send: (...args) => sent.push(args) });
  const el = id => elements[id] ??= { setAttribute() {} };
  runInNewContext(source("./mini-preload"), {
    require: () => ({ ipcRenderer }),
    window: { addEventListener(_, fn) { fn(); } },
    document: { getElementById: el, querySelectorAll: () => [] },
  });
  const state = {
    mode: "remote", session: 1, status: {}, time: 18, duration: 100, seekable: true,
    canControl: true, device: "客厅", volumeControllable: false,
  };
  const show = update => ipcRenderer.emit("mini:state", null, { ...state, ...update });
  show();
  assert.equal(el("device").textContent, "客厅");
  assert.equal(el("volume").textContent, "请在设备上调节");
  el("forward").onclick();
  assert.deepEqual(sent.pop(), ["mini:action", "seek", 28, 1]);
  show({ time: 29 });
  assert.equal(el("bar").value, 29);
  el("bar").valueAsNumber = 55;
  el("bar").oninput();
  show({ session: 2, time: 0 });
  el("bar").onchange();
  assert.equal(sent.length, 0);
  assert.equal(el("bar").value, 0);
});

test("a failed USB start signals the receiver so it can report paused", async () => {
  const deck = Object.assign(new EventTarget(), { removeAttribute() {}, getAttribute() {} });
  let script, notify;
  const electron = {
    ipcRenderer: Object.assign(new EventEmitter(), { sendSync: () => ({ device: "DAC" }) }),
    contextBridge: { exposeInIsolatedWorld() {}, exposeInMainWorld() {} },
    webFrame: { executeJavaScript(js) { script = js; } },
  };
  runInNewContext(source("./preload"), {
    require: () => electron, process: { platform: "linux", isMainFrame: true },
    location: { protocol: "https:" }, window: { addEventListener() {} },
  });
  runInNewContext(script, {
    Event,
    window: { listeningRoomUSB: { listen(fn) { notify = fn; }, command() {} } },
    document: { getElementById: id => id === "webLosslessAudio" ? deck : null },
  });
  let failed = 0;
  deck.addEventListener("lr-usb-error", () => { failed++; });
  deck.src = "/api/stream/2";
  await deck.play();
  notify({ key: 0, error: "stale" });
  assert.equal(deck.paused, false);
  notify({ key: 1, error: "DAC offline" });
  assert.equal(failed, 1);
  assert.equal(deck.paused, true);
});
