const { test } = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");

const source = readFileSync(join(__dirname, "../src/31-roon-home.js"), "utf8");

function home(overrides = {}) {
  const ctx = vm.createContext({ $: () => null, webPlayerMode: false, unifiedPage: false, ...overrides });
  vm.runInContext(source, ctx);
  return ctx;
}

const previous = { track: { id: 1 }, queueTotal: 12, positionMs: 91000, durationMs: 180000, playing: true };

test("resume targets the current output, not a stale server queue", () => {
  const { homeListeningNow } = home();
  const local = { id: 27 };
  const remote = { queue: [local], index: 0, playing: false };
  const now = homeListeningNow(remote, previous, true);
  assert.equal(now.track, local);
  assert.equal(now.playing, false);
  assert.equal(now.queued, true);
  const next = { id: 43 };
  assert.equal(homeListeningNow({ ...remote, nowPlaying: next }, previous, true).track, next);
});

test("listening history on another device or an empty queue must never trigger toggle", () => {
  const { homeListeningNow } = home();
  assert.equal(homeListeningNow(null, previous, true).queued, false);
  assert.equal(homeListeningNow({ queueTotal: 0 }, previous, false).playing, false);
  assert.equal(homeListeningNow({ queue: [] }, previous, false).queued, false);
  assert.equal(homeListeningNow(null, null, false), null);
});

test("initial server snapshot uses seconds until live playback data arrives", () => {
  const now = home().homeListeningNow(null, previous, false);
  assert.equal(now.pos, 91);
  assert.equal(now.dur, 180);
  assert.equal(now.queued, true);
});

test("older paired players fall back to albums, server errors stay visible for retry", async () => {
  const call = async (_, req) => {
    if (req.action === "home-discover") throw new Error("Unavailable");
    assert.equal(req.category, 1);
    assert.equal(req.sort, "added");
    return { groups: [{ id: "a", detail: "Bach" }], total: 13 };
  };
  const result = await home({ call }).homeLibraryData();
  assert.equal(result.recentAlbums[0].artist, "Bach");
  assert.equal(result.libraryStats.albums, 13);
  await assert.rejects(home({ call, webPlayerMode: true }).homeLibraryData(), /Unavailable/);
});
