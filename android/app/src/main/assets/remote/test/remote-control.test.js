const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");

const moduleSource = name => fs.readFileSync(__dirname + "/../src/" + name + ".js", "utf8");
function controller(options = {}) {
  const controls = {}, messages = [], requests = [], renders = [];
  const ctx = vm.createContext({
    window: {}, localStorage: { getItem() { return null; } },
    location: new URL("http://localhost/remote"),
    setTimeout, clearTimeout, structuredClone,
    $: id => controls[id] ??= {
      addEventListener(event, cb) { this[event] = cb; },
    },
    key: "login", ready: true, central: true, webPlayerMode: false, unifiedPage: true,
    device: "android-a", webClientId: "tab-1",
    lastState: { nowPlaying: { id: -8 }, rawIndex: 124, revision: 5, playing: true, supportsPause: true },
    pollNow() {}, toast(msg) { messages.push(msg); },
    ...options,
  });
  for (const name of ["03-net-api", "08-playback-controls", "27-output"]) {
    vm.runInContext(moduleSource(name), ctx);
  }
  ctx.renderPlayback = res => { renders.push(res); ctx.lastState = res; };
  ctx.fetchJson = async (path, options, timeout) => {
    const body = options?.body ? JSON.parse(options.body) : null;
    requests.push({ path, body, timeout });
    return ctx.respond(path, body);
  };
  ctx.respond = () => ({ result: { ...ctx.lastState, slim: true } });
  return { ctx, controls, messages, requests, renders };
}

test("transport buttons send guarded intent to modern Android, desktop and browser players", async () => {
  for (const device of ["android-a", "web-desktop", "web-tab"]) {
    const { controls, ctx, requests } = controller({ device });
    ctx.lastState.supportsPause = device === "android-a";
    await controls.miniBtnPlay.click();
    assert.equal(requests[0].path, "/api/control?device=" + device);
    assert.deepEqual(requests[0].body, { op: "pause", expectedTrackId: -8, expectedIndex: 124, slim: true });
    ctx.lastState.playing = false;
    await controls.btnPlayHero.click();
    assert.equal(requests[1].body.op, "resume");
    await ctx.runPlaybackControl("seek", { ms: 15000 });
    assert.deepEqual(requests[2].body, { op: "seek", ms: 15000, expectedTrackId: -8, expectedIndex: 124, slim: true });
    await ctx.clearUpcomingQueue();
    assert.equal(requests[3].body.op, device === "android-a" ? "clear" : "clear-upcoming");
    assert.equal(requests[3].body.revision, 5);
  }
});

test("local play and clear never toggle twice or clear the active item", async () => {
  const immediate = [];
  const { ctx, requests } = controller({ device: "", webPlayerMode: true, central: false,
    setWebPlaybackImmediate: play => immediate.push(play) });
  ctx.respond = () => ({ ...ctx.lastState, slim: true });
  await ctx.runPlaybackControl("resume");
  await ctx.runPlaybackControl("resume");
  await ctx.clearUpcomingQueue();
  assert.deepEqual(immediate, [true, true]);
  assert.deepEqual(requests.map(r => r.body.op), ["resume", "resume", "clear-upcoming"]);
  assert.ok(requests.every(r => r.path === "/api/control"));
});

test("legacy toggle, Android quality mapping and hardware volume restrictions", async () => {
  const { controls, ctx, requests, messages } = controller();
  Object.assign(ctx.lastState, { supportsPause: false, seekable: false, volumeControllable: false });
  ctx.syncPlaybackAvailability();
  assert.equal(controls.fsVolumeSlider.disabled, true);
  assert.equal(controls.btnMute.disabled, true);
  assert.equal(controls.fsSeekSlider.disabled, true);
  await ctx.runPlaybackControl("volume", {value: 10});
  await ctx.runPlaybackControl("seek", {ms: 100});
  assert.equal(messages.length, 2);
  await ctx.runPlaybackControl("resume"); // Already playing.
  await ctx.runPlaybackControl("pause");
  await controls.qualitySelect.change({target: {value: "3"}});
  assert.deepEqual(requests.map(r => r.body.op), ["toggle", "quality"]);
  assert.equal(requests[1].body.value, "HI_RES_LOSSLESS");
  ctx.ready = false;
  ctx.syncPlaybackAvailability();
  await ctx.runPlaybackControl("next");
  assert.equal(controls.btnNext.disabled, true);
  assert.equal(requests.length, 2);
});

test("commands wait for receipts and late replies never update a new device", async () => {
  const { ctx, requests, renders } = controller();
  let release;
  ctx.respond = () => new Promise(resolve => { release = resolve; });
  const first = ctx.runPlaybackControl("next");
  const second = ctx.runPlaybackControl("previous");
  assert.equal(requests.length, 1);
  ctx.device = "web-pc";
  ctx.respond = () => ({ result: { slim: true, remotePlayer: true } });
  await ctx.runPlaybackControl("next");
  release({ result: { slim: true, deviceName: "old" } });
  assert.deepEqual(await Promise.all([first, second]), [null, null]);
  assert.deepEqual(requests.map(r => r.path), ["/api/control?device=android-a", "/api/control?device=web-pc"]);
  assert.deepEqual(renders, [{ slim: true, remotePlayer: true }]);
});

test("a zone command waits for that receiver, not the current output", async () => {
  const { ctx, requests } = controller();
  ctx.respond = (path, body) => body
    ? { ok: true, target: "android-b", receipt: { command: "command-1" } }
    : { result: { playing: false } };
  const zone = { id: "android-b", nowPlaying: { id: -4 }, rawIndex: 0, revision: 11 };
  const res = await ctx.sendZoneControl(zone.id, "pause", undefined, zone);
  assert.equal(res.playing, false);
  assert.deepEqual(requests[0].body, {
    op: "zones", action: "control", target: "android-b", cmd: "pause", expectedTrackId: -4, expectedIndex: 0, revision: 11,
  });
  assert.equal(requests[1].path, "/api/receipt?device=android-b&command=command-1&wait=1");
  ctx.respond = () => ({ok: true, target: "different", state: {playing: true}});
  await assert.rejects(ctx.sendZoneControl(zone.id, "resume"), /未确认/);
});

test("transfer preserves absolute position guards, partial-success warnings and the original track kind", async () => {
  const { ctx, requests } = controller();
  const source = { id: "web-pc", rawIndex: 0, revision: 91, nowPlaying: {id: 22} };
  const destination = {id: "browser"};
  ctx.respond = () => ({ ok: true, from: source.id, to: destination.id, pending: true, warning: "部分转移",
    state: {webPlayer: true, nowPlaying: {id: 22, title: "A"}} });
  const result = await ctx.transferZone(source, destination);
  assert.equal(result.warning, "部分转移");
  assert.equal(result.state.nowPlaying.fromCloud, undefined);
  assert.equal(requests[0].path, "/api/control");
  assert.ok(requests[0].timeout >= 30000);
  assert.deepEqual(requests[0].body, {
    op: "zones", action: "transfer", from: "web-pc", to: "browser", expectedTrackId: 22, expectedIndex: 0, revision: 91,
  });
  ctx.respond = () => ({ok: true, to: "wrong"});
  await assert.rejects(ctx.transferZone(source, destination), /未确认转移/);
});

test("browser tabs keep independent targets and queue caches, desktop restores its last target", () => {
  function loadTarget(storage, desktop = false) {
    const ctx = vm.createContext({
      window: { listeningRoomDesktop: { isDesktop: desktop } },
      document: { documentElement: {dataset: {unified: "1"}}, getElementById: () => ({addEventListener() {}}) },
      location: new URL("https://room.test/remote"), localStorage: {getItem: k => k === "listening_room_output" ? "android-a" : null},
      sessionStorage: {getItem: k => storage[k], setItem: (k,v) => storage[k] = v},
    });
    const script = moduleSource("01-state") + moduleSource("27-output") +
      'return {savedOutput, saveOutputTarget, webClientId}; })()';
    return vm.runInContext(script, ctx);
  }
  const first = {};
  const tab = loadTarget(first);
  tab.saveOutputTarget("web-pc");
  assert.equal(loadTarget(first).savedOutput, "web-pc");
  assert.equal(loadTarget(first).webClientId, tab.webClientId);
  assert.equal(loadTarget({}).savedOutput, "");
  assert.equal(loadTarget({}, true).savedOutput, "android-a");
  const {ctx} = controller({device: "", central: false, webPlayerMode: true});
  const cache = () => ctx.classifyRemoteCache("queue", {}).key;
  const a = cache();
  ctx.webClientId = "tab-2";
  assert.notEqual(a, cache());
});
