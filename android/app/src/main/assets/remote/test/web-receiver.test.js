const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const { webcrypto } = require("node:crypto");

function receiver({ desktop = false, usb = false, central = false } = {}) {
  const calls = [];
  const messages = [];
  const timers = [];
  let now = 0;
  const audio = () => Object.assign(new EventTarget(), {
    paused: true, currentTime: 0, duration: 180, readyState: 0, __usbDeck: usb,
    seekable: { length: 1, start: () => 0, end: () => 180 },
    pause() { if (!this.paused) { this.paused = true; this.emit("pause"); } },
    async play() { this.paused = false; this.ended = false; this.emit("play"); },
    set src(value) { this.url = value; this.currentTime = 0; },
    get src() { return this.url; },
    load() {},
    removeAttribute() { this.src = ""; },
    emit(event) { this.dispatchEvent(new Event(event)); },
  });
  const deck = audio(), standby = audio();
  const advance = (elapsed, seconds = elapsed, target = deck) => {
    now += 1000 * elapsed;
    target.currentTime += seconds;
    target.emit("timeupdate");
  };
  const records = () => calls.map(c => c.body).filter(body => body?.op === "listening-stats");
  const pairPanel = {};
  const ctx = vm.createContext({
    crypto: webcrypto, performance: { now: () => now },
    Date: class extends Date { static now() { return 1800000000000 + now; } },
    window: Object.assign(new EventTarget(), {
      listeningRoomDesktop: desktop && { isDesktop: true },
      listeningRoomUSB: usb && { hardwareVolume: true },
    }),
    document: {
      documentElement: { classList: { toggle() {} } },
      querySelectorAll: () => [], addEventListener() {}, hidden: true,
    },
    navigator: {},
    location: new URL("https://example.test/remote#/player"),
    localStorage: { getItem: () => null },
    URL, URLSearchParams,
    $: id => ({ webLosslessAudio: deck, webLosslessAudioB: standby, pairPanel }[id]),
    setTimeout(fn, delay) { timers.push({ fn, delay }); return timers.length; },
    clearTimeout() {},
    setInterval(fn, delay) { timers.push({ fn, delay }); return timers.length; },
    clearInterval() {},
    central, webPlayerMode: !central, device: central ? "web-1" : "",
    webClientId: "test-player", key: "session", lastState: null,
    activeView: "player", pollActive: false, volumeDragging: false, seeking: false,
    toast: message => messages.push(message),
    async fetchJson(path, options) {
      calls.push({ path, headers: options.headers, keepalive: options.keepalive, body: options.body && JSON.parse(options.body) });
      return ctx.lastState;
    },
    renderPlayback(state) { ctx.lastState = state; ctx.syncWebPlayerAudio(state); },
  });
  for (const file of ["15-polling", "26-web-player"]) {
    vm.runInContext(fs.readFileSync(__dirname + "/../src/" + file + ".js", "utf8"), ctx);
  }
  ctx.mountWebPlayer();
  const receive = (rev, extra) => ctx.renderPlayback({
    webPlayer: true, nowPlaying: { id: -5 }, playing: true, volume: 30, position: 0,
    remoteSeekRevision: rev, ...extra,
  });
  return { ctx, deck, standby, calls, timers, messages, receive, advance, records };
}

test("PC and browser advertise only while receiving and acknowledge actual playback", async () => {
  for (const desktop of [true, false]) {
    const { ctx, deck, receive, calls, timers } = receiver({ desktop, usb: desktop });
    receive(0);
    await ctx.pollState();
    const first = calls[0].headers;
    assert.equal(first["X-Player-Platform"], desktop ? "desktop" : "web");
    assert.equal(first["X-Player-Volume"], desktop ? "local" : undefined);
    assert.equal(first["X-Player-Playing"], undefined);
    assert.ok(timers.at(-1).delay <= (desktop ? 1500 : 3000));
    deck.emit("timeupdate");
    assert.equal(ctx.webPlaybackReceipt(), null);
    deck.currentTime = 0.5;
    deck.emit("timeupdate");
    assert.equal(calls.at(-1).headers["X-Player-Playing"], "0");
    await Promise.resolve();
    receive(1, { playing: false });
    assert.equal(deck.paused, true);
    assert.equal(ctx.webPlaybackReceipt(), null);
    receive(2);
    assert.equal(deck.paused, false);
    assert.equal(ctx.webPlaybackReceipt(), null);
  }
});

test("remote seek applies once while playing and cannot be undone by periodic client-sync", () => {
  const { receive, deck, calls, timers, ctx } = receiver();
  receive(1);
  deck.readyState = 4;
  deck.currentTime = 1.5;
  receive(2, { position: 20000, volume: 50 });
  assert.equal(deck.currentTime, 20);
  assert.equal(deck.volume, 0.465);
  deck.currentTime = 20.1;
  receive(2, { position: 22500 });
  assert.equal(deck.currentTime, 20.1);
  timers.find(t => t.delay === 5000).fn();
  assert.deepEqual(calls.at(-1).body, {
    op: "client-sync", trackId: -5, remoteSeekRevision: 2, position: 20100, duration: 180000,
  });
  receive(3, { position: 0, playing: false });
  assert.equal(deck.currentTime, 0);
  assert.equal(deck.paused, true);
  ctx.stopWebReceiver();
  assert.equal(deck.src, "");
  assert.equal(ctx.webPlaybackReceipt(), null);
});

test("newer seeks supersede a pending start and USB decks start from the requested offset", () => {
  const { receive, deck, calls } = receiver();
  receive(3, { position: 7000 });
  receive(4, { position: 42000 });
  deck.readyState = 4;
  deck.emit("loadedmetadata");
  assert.equal(deck.currentTime, 42);
  assert.deepEqual(calls.at(-1).body, {
    op: "client-sync", trackId: -5, remoteSeekRevision: 4, duration: 180000,
  });
  const usb = receiver({ desktop: true, usb: true });
  usb.receive(1, { position: 35000 });
  assert.equal(usb.deck.currentTime, 35);
});

test("browser autoplay refusal does not claim a successful transfer or repeatedly start", async () => {
  const { receive, ctx, deck, calls, messages } = receiver();
  receive(1, { playing: false });
  deck.play = async () => { throw new DOMException("Denied", "NotAllowedError"); };
  receive(2);
  await Promise.resolve();
  receive(2);
  await Promise.resolve();
  assert.equal(messages.length, 1);
  assert.equal(ctx.webPlaybackReceipt(), null);
  assert.deepEqual(calls.map(c => c.body), [
    { op: "client-sync", trackId: -5, remoteSeekRevision: 2, playing: false },
  ]);
});

test("a failed USB output revokes playback confirmation once and does not retry on stale polls", () => {
  const { receive, deck, ctx, calls } = receiver({ desktop: true, usb: true });
  receive(6);
  deck.emit("timeupdate");
  deck.currentTime = 0.5;
  deck.emit("timeupdate");
  assert.equal(ctx.webPlaybackReceipt(), "6");
  deck.pause();
  deck.emit("lr-usb-error");
  deck.emit("lr-usb-error");
  receive(6);
  assert.equal(ctx.webPlaybackReceipt(), null);
  assert.equal(deck.paused, true);
  assert.deepEqual(calls.map(c => c.body).filter(Boolean), [
    { op: "client-sync", trackId: -5, remoteSeekRevision: 6, playing: false },
  ]);
});

test("slow controller polls cannot replace a freshly selected device or start local playback", async () => {
  const { ctx, deck } = receiver({ central: true, desktop: true });
  const pending = [];
  ctx.fetchJson = (path, { headers }) => new Promise((resolve, reject) => {
    assert.equal(headers["X-Player-Platform"], undefined);
    pending.push({ path, resolve, reject });
  });
  const first = ctx.pollState();
  ctx.device = "web-2";
  const second = ctx.pollState();
  assert.equal(pending.length, 2);
  assert.match(pending[1].path, /device=web-2/);
  pending[1].resolve({ playing: true, nowPlaying: { id: 2 }, webPlayer: true });
  await second;
  pending[0].resolve({ playing: true, nowPlaying: { id: 1 }, webPlayer: true });
  await first;
  assert.equal(ctx.lastState.nowPlaying.id, 2);
  assert.equal(deck.paused, true);
  assert.equal(ctx.pollActive, false);
});

test("state received before a local control reply cannot roll back that reply", async () => {
  const { receive, ctx, deck } = receiver();
  receive(1);
  const pending = ctx.pollState();
  receive(2, { playing: false });
  await pending;
  assert.equal(ctx.lastState.remoteSeekRevision, 2);
  assert.equal(deck.paused, true);
});

test("web and desktop count advancing audio only, preserving a single play through pause and seek", () => {
  for (const desktop of [false, true]) {
    const { ctx, deck, receive, records, advance, calls } = receiver({ desktop, usb: desktop });
    const session = { username: "alice", playRevision: 5, playIntent: "search" };
    receive(1, { ...session, position: 60000 });
    deck.readyState = 4;
    deck.emit("loadedmetadata");
    advance(12, 0); // buffering at the handoff offset
    advance(2);
    assert.equal(records().length, 0);
    ctx.seekWebAudioMs(150000);
    advance(1);
    const [first] = records();
    assert.equal(first.device, desktop ? "desktop" : "web");
    assert.equal(first.expectedUsername, "alice");
    assert.equal(first.action, "record");
    assert.equal(first.trackId, -5);
    assert.equal(first.track, undefined);
    assert.equal(first.playedAt, 1800000012);
    assert.match(first.playId, /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/);
    assert.equal(first.playedMs, 3000);
    advance(2);
    receive(2, { ...session, playing: false, position: 153000 });
    advance(40, 0);
    receive(3, { ...session, position: 153000 });
    ctx.seekWebAudioMs(1000);
    advance(25);
    advance(2);
    ctx.window.dispatchEvent(new Event("pagehide"));
    ctx.stopWebReceiver();
    assert.deepEqual(records().map(r => r.playedMs), [3000, 5000, 30000, 32000]);
    assert.ok(records().every(r => r.playId === first.playId && r.playedAt === first.playedAt));
    assert.ok(records().every(r => r.intent === "search" && !("ended" in r)));
    assert.ok(calls.filter(c => c.body?.op === "listening-stats").every(c => c.keepalive && c.path === "/api/control"));
  }
});

test("web and desktop checkpoint both legacy and long-form thresholds on one play", () => {
  for (const desktop of [false, true]) {
    for (const [duration, split, delay] of [[360, 30, 6], [1800, 118, 2]]) {
      const { deck, receive, records, advance } = receiver({ desktop, usb: desktop });
      deck.duration = duration;
      receive(1, { username: "alice", playIntent: "manual" });
      advance(3);
      advance(27);
      if (split > 30) advance(split - 30);
      advance(delay - 1);
      assert.equal(records().at(-1).playedMs, split * 1000);
      advance(1);
      assert.equal(records().at(-1).playedMs, (split + delay) * 1000);
      assert.equal(records()[1].playedMs, 30000);
      assert.ok(records().every(item => item.playId === records()[0].playId));
    }
  }
});

test("switching track flushes time; selecting the same track again starts a new listen", () => {
  const { receive, deck, records, advance } = receiver();
  receive(1, { playRevision: 1 });
  advance(2);
  receive(2, { playRevision: 2, playIntent: "manual", nowPlaying: { id: -6 } });
  advance(4);
  advance(1);
  deck.readyState = 4;
  receive(3, { playRevision: 3, playIntent: "replay", nowPlaying: { id: -6 } });
  advance(4);
  receive(4, { nowPlaying: { id: -7 } });
  assert.deepEqual(records().map(r => [r.trackId, r.playedMs]), [[-6, 4000], [-6, 5000], [-6, 4000]]);
  assert.equal(records()[0].playId, records()[1].playId);
  assert.notEqual(records()[0].playId, records()[2].playId);
  assert.deepEqual(records().map(r => r.intent), ["manual", "manual", "replay"]);
  assert.ok(records().every(r => !("ended" in r)));
});

test("online history keeps source metadata, skips stream URLs, and checkpoints at half a short song", () => {
  const { ctx, deck, receive, records, advance } = receiver();
  ctx.crypto = { getRandomValues: webcrypto.getRandomValues.bind(webcrypto) };
  deck.duration = 20;
  receive(1, { nowPlaying: { id: 56, kind: "tidal", source: "TIDAL", title: "Song", streamUrl: "/private" } });
  advance(3);
  advance(7);
  advance(2, 90); // jump with no seeking event
  advance(1);
  deck.paused = deck.ended = true;
  deck.emit("ended");
  const [first] = records();
  assert.deepEqual(records().map(r => r.playedMs), [3000, 10000, 11000]);
  assert.deepEqual(first.track, { id: 56, kind: "tidal", source: "TIDAL", title: "Song", duration: 20 });
  assert.equal(first.trackId, 56);
  assert.match(first.playId, /^[a-f\d]{8}-[a-f\d]{4}-4[a-f\d]{3}-[89ab][a-f\d]{3}-[a-f\d]{12}$/);
});

test("a natural repeat opens a fresh play and a standby deck never reports early", async () => {
  const { ctx, deck, standby, receive, records, advance } = receiver();
  deck.duration = 8;
  deck.readyState = 4;
  receive(1, { repeat: 2, playRevision: 1, playIntent: "manual" });
  advance(4);
  standby.play();
  advance(12, 12, standby);
  advance(4);
  deck.ended = deck.paused = true;
  ctx.lastState = { ...ctx.lastState, playRevision: 2, playIntent: "auto", remoteSeekRevision: 2, position: 0 };
  await ctx.performGaplessOrEndedHandoff(-5);
  advance(4);
  assert.deepEqual(records().map(r => r.playedMs), [4000, 8000, 4000]);
  assert.deepEqual(records().map(r => r.intent), ["manual", "manual", "auto"]);
  assert.deepEqual(records().map(r => r.ended), [undefined, true, undefined]);
  assert.notEqual(records()[0].playId, records()[2].playId);
});

test("gapless swaps attribute each interval to its audible deck, even before the server reply", async () => {
  const { ctx, deck, standby, receive, records, advance } = receiver();
  const next = { id: -8 };
  receive(1, { nextTrack: next, playRevision: 1, playIntent: "search" });
  advance(168);
  standby.readyState = 4;
  standby.emit("canplay");
  advance(4);
  const fetchJson = ctx.fetchJson;
  ctx.fetchJson = async (url, options) => {
    const reply = await fetchJson(url, options);
    return { ...reply, nowPlaying: next, nextTrack: null, playRevision: 2, playIntent: "auto", remoteSeekRevision: 2 };
  };
  const swap = ctx.performGaplessOrEndedHandoff(-5, true);
  advance(3, 3, standby);
  await swap;
  advance(2, 2, deck);
  advance(2, 2, standby);
  ctx.stopWebReceiver();
  assert.deepEqual(records().map(r => [r.trackId, r.playedMs]),
    [[-5, 168000], [-5, 172000], [-8, 3000], [-8, 5000]]);
  assert.equal(records()[2].playId, records()[3].playId);
  assert.deepEqual(records().map(r => r.intent), ["search", "search", "auto", "auto"]);
  assert.ok(records().every(r => !("ended" in r)));
});

test("account changes never transfer listening time and remote controllers never submit it", () => {
  const { ctx, deck, receive, records, advance } = receiver();
  receive(1, { username: "alice" });
  advance(2);
  ctx.key = "new-account";
  advance(6);
  // The new login restores its own queue at the server position.
  receive(2, { username: "bob" });
  deck.emit("loadedmetadata");
  advance(3);
  assert.deepEqual(records().map(r => [r.expectedUsername, r.playedMs]), [["bob", 3000]]);
  const remote = receiver({ desktop: true, central: true });
  remote.receive(1);
  remote.deck.play();
  remote.advance(10);
  remote.ctx.stopWebReceiver();
  assert.equal(remote.records().length, 0);
});

test("rate changes and offset streams count wall listening time and retain their play ID after a failed write", async () => {
  const { ctx, deck, receive, advance, records, timers } = receiver();
  const fetchJson = ctx.fetchJson;
  let fail = true;
  ctx.fetchJson = async (url, options) => {
    const reply = await fetchJson(url, options);
    if (fail && options.body?.includes("listening-stats")) {
      fail = false;
      throw new Error("offline");
    }
    return reply;
  };
  receive(1, { nowPlaying: { id: -5, duration: 180 } });
  deck.playbackRate = 2;
  deck.emit("ratechange");
  advance(3, 6);
  await new Promise(resolve => setImmediate(resolve));
  deck.pause();
  assert.deepEqual(records().map(r => r.playedMs), [3000, 3000]);
  deck.readyState = 4;
  deck.seekable = { length: 0 };
  ctx.seekWebAudioMs(120000);
  advance(3, 6);
  timers.find(t => t.delay === 5000).fn();
  ctx.stopWebReceiver();
  assert.equal(records().at(-1).playedMs, 6000);
  assert.equal(records().at(-1).durationMs, 180000);
  assert.ok(records().every(r => r.playId === records()[0].playId));
});

test("natural end is reported once, even when the final progress sample was already sent", () => {
  for (const desktop of [false, true]) {
    const { deck, receive, records, advance } = receiver({ desktop, usb: desktop });
    deck.duration = 30;
    receive(1, { playRevision: 7, playIntent: "manual" });
    advance(30);
    assert.equal(records()[0].ended, undefined);
    deck.ended = deck.paused = true;
    deck.emit("timeupdate");
    deck.emit("pause");
    deck.emit("ended");
    const final = records().filter(r => r.ended);
    assert.equal(final.length, 1);
    assert.equal(final[0].playId, records()[0].playId);
    assert.equal(final[0].playedMs, 30000);
    assert.equal(final[0].intent, "manual");
  }
});

test("seek-to-end and unrecognized or missing intents never fabricate preference signals", () => {
  for (const playIntent of [undefined, "sensitive query", { query: "private search" }]) {
    const { ctx, deck, receive, records, advance } = receiver();
    deck.readyState = 4;
    receive(1, { playRevision: 1, playIntent, nowPlaying: { id: -5, intent: "search" } });
    advance(4);
    ctx.seekWebAudioMs(180000);
    deck.ended = deck.paused = true;
    deck.emit("ended");
    assert.equal(records().length, 1);
    assert.equal(records()[0].playedMs, 4000);
    assert.ok(!("intent" in records()[0]) && !("ended" in records()[0]));
  }
});

test("Spotlight tags explicit song and lyric selections as search while keeping recent plays ordinary", async () => {
  const plays = [];
  const element = () => ({
    classList: { add() {} }, dataset: {}, addEventListener() {}, appendChild() {}, replaceChildren() {},
  });
  const body = element();
  const ctx = vm.createContext({
    $: name => name === "quickSearchResults" ? body : null,
    document: {
      createElement: element, createDocumentFragment: element, addEventListener() {}, querySelectorAll: () => [],
    },
    escapeHtml: s => s, getArtworkUrl: () => "", toast() {},
    call: async () => ({ tracks: [{ id: -1 }], lyrics: [{ id: -2 }] }),
    playTracks: (...args) => plays.push(args),
  });
  vm.runInContext(fs.readFileSync(__dirname + "/../src/30-roon-discovery.js", "utf8"), ctx);
  ctx.loadSmartPlaylists = async () => [];
  await ctx.runQuickSearch("sensitive query");
  vm.runInContext("quickSearchItems[0](); quickSearchItems[1]();", ctx);
  await ctx.runQuickSearch("");
  vm.runInContext("quickSearchItems[0]();", ctx);
  assert.deepEqual(plays.map(p => p[4]), ["search", "search", ""]);
  assert.ok(!JSON.stringify(plays).includes("sensitive query"));
});

test("local web and desktop next votes only on a confirmed change, including sub-three-second plays", async () => {
  for (const desktop of [true, false]) {
    const { ctx, receive, records, advance } = receiver({ desktop, usb: desktop });
    const original = ctx.fetchJson;
    Object.assign(ctx, { localStorage: { getItem: () => null }, unifiedPage: true });
    vm.runInContext(fs.readFileSync(__dirname + "/../src/03-net-api.js", "utf8"), ctx);
    const track = { id: -8, recSection: "now", recBucket: "explore", recBatch: "b_1-42" };
    receive(1, { username: "alice", playRevision: 1, playIntent: "auto", nowPlaying: track });
    advance(0.7);
    const next = { webPlayer: true, username: "alice", playing: true, position: 0,
      nowPlaying: { id: -9 }, slim: true, remoteSeekRevision: 2, playRevision: 2 };
    ctx.fetchJson = async () => { throw Error("network"); };
    await assert.rejects(ctx.requestControl("next", {}), /network/);
    assert.equal(records().length, 0);
    ctx.fetchJson = (url, options) => JSON.parse(options.body).op === "next" ? next : original(url, options);
    await ctx.requestControl("next", {});
    const first = records()[0];
    assert.equal(first.trackId, -8);
    assert.equal(first.endReason, "skip");
    assert.equal(first.playedMs, 700);
    assert.equal(first.recSection, "now");
    assert.equal(first.recBucket, "explore");
    assert.equal(first.recBatch, "b_1-42");
    assert.equal(first.utcOffset, -new Date(first.playedAt * 1000).getTimezoneOffset() || 0);
    assert.equal(first.ended, undefined);
    advance(6);
    assert.equal(records().length, 2);
    assert.equal(records()[1].recBatch, undefined);
    assert.equal(records()[1].endReason, undefined);
  }
});

test("progress checkpoints merge an explicit queue selection, never a pause, transfer or changed login", () => {
  const { ctx, receive, records, advance, deck } = receiver();
  receive(1, { username: "alice", playRevision: 1, nowPlaying: { id: -1 } });
  advance(5);
  const switched = { username: "alice", nowPlaying: { id: -99 } };
  for (const [op, fields] of [["pause", {}], ["seek", {}], ["ended", {}], ["library", { action: "song", mode: "next" }]]) {
    assert.equal(ctx.prepareWebSkip(op, fields), undefined);
  }
  ctx.prepareWebSkip("next", {})({ ...switched, nowPlaying: { id: -1 } });
  ctx.prepareWebSkip("next", {})({ ...switched, username: "bob" });
  const late = ctx.prepareWebSkip("next", {});
  deck.pause();
  late(switched);
  assert.equal(records().length, 1);
  assert.equal(records()[0].endReason, undefined);
  deck.play();
  ctx.prepareWebSkip("play", { index: 3 })(switched);
  assert.equal(records()[1].endReason, "skip");
  assert.equal(records()[1].playId, records()[0].playId);
  receive(2, { playRevision: 2, nowPlaying: { id: -99 } });
  advance(1);
  const obsolete = ctx.prepareWebSkip("library", { action: "play-list" });
  receive(3, { playRevision: 3, nowPlaying: { id: -100 } });
  obsolete(switched);
  ctx.stopWebReceiver();
  assert.equal(records().length, 2);
});

test("only complete structured recommendation context is propagated to local queue and playback", async () => {
  const { ctx, advance, receive, records } = receiver();
  const requests = [];
  ctx.call = async (op, req) => { requests.push(req); return {}; };
  const source = fs.readFileSync(__dirname + "/../src/10-library.js", "utf8");
  vm.runInContext(source.slice(source.indexOf("  async function playTracks("),
    source.indexOf("  function renderStreamingSignInPrompt(")), ctx);
  const valid = { id: -4, recSection: "fromTrack", recBatch: "batch_1", recBucket: "rediscover" };
  const bad = { ...valid, id: -6, recBatch: "sensitive query" };
  await ctx.playTracks([valid, bad], false, 0, "", "auto", "fromTrack");
  await ctx.playTracks([valid], false, 0, "", "search");
  await ctx.playTracks([{ ...valid, recSection: "gems", sound: { bpm: 78 } }], false, 0, "", "auto", "gems");
  assert.equal(requests[2].tracks[0].recSection, "gems");
  assert.equal(requests[2].tracks[0].sound, undefined);
  assert.equal(requests[0].tracks[0].recBatch, "batch_1");
  assert.equal(requests[0].tracks[1].recBatch, undefined);
  assert.equal(requests[1].tracks[0].recBatch, undefined);
  receive(1, { nowPlaying: bad });
  advance(5);
  assert.equal(records()[0].recBatch, undefined);
  assert.equal(records()[0].recSection, undefined);
  assert.equal(records()[0].recBucket, undefined);
});

test("radio recommendations keep their batch on the actual desktop/web deck and clear on manual library playback", () => {
  for (const desktop of [false, true]) {
    const { ctx, receive, advance, records } = receiver({ desktop });
    const observed = [];
    ctx.noteRadioListen = (listen, body) => observed.push([listen.radioSession, body.trackId]);
    receive(1, { username: "alice", playRevision: 1, playIntent: "auto", radioSession: "station1",
      nowPlaying: { id: -15, recSection: "radio", recBatch: "s034", recBucket: "explore" } });
    advance(4);
    const first = records()[0];
    assert.equal(first.recSection, "radio");
    assert.equal(first.recBatch, "s034");
    assert.equal(first.device, desktop ? "desktop" : "web");
    assert.deepEqual(observed, [["station1", -15]]);
    receive(2, { username: "alice", playRevision: 2, playIntent: "manual", radioSession: "", nowPlaying: { id: -29 } });
    advance(4);
    assert.equal(records().at(-1).recBatch, undefined);
    assert.ok(observed.every(([,track]) => track === -15));
  }
});
