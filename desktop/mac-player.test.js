const { test } = require("node:test");
const assert = require("node:assert/strict");
const { PassThrough } = require("node:stream");
const { EventEmitter, once } = require("node:events");
const { readFileSync } = require("node:fs");
const { createContext, runInContext } = require("node:vm");

function loadMockedPlayer(overrides = {}) {
  const events = new EventEmitter(), launches = [];
  const mocks = {
    electron: { app: { getPath: () => "/unused", isPackaged: false } },
    "./mac-cache": { cache: () => ({ track: (_id, fn) => fn, clear: async () => {} }) },
    "./mac-stream": {
      openStream: overrides.openStream || (async () => ({
        size: 1234,
        unbounded: false,
        read: async () => Buffer.alloc(16, 0x42),
        close: () => {},
      })),
    },
    "node:child_process": {
      execFileSync: () => JSON.stringify({ devices: [{ id: "test", name: "Test DAC" }] }),
      spawn(_, args) {
        launches.push(args);
        const child = Object.assign(new EventEmitter(), {
          exitCode: null,
          stdin: new PassThrough(),
          stdout: new PassThrough(),
          stdio: { 3: new PassThrough() },
        });
        child.stdin.on("finish", () => {
          child.exitCode = 0;
          child.emit("close", 0);
        });
        queueMicrotask(() => events.emit("started", child));
        return child;
      },
    },
  };
  const context = createContext({
    module: {},
    require: (id) => mocks[id] ?? require(id),
    __dirname,
    AbortController,
    Buffer,
    queueMicrotask,
  });
  runInContext(readFileSync(require.resolve("./mac-player"), "utf8"), context);
  return { player: context.module.exports.player(), events, launches };
}

test("paused seek ignores stale timestamps and resumes on the last confirmed position", async () => {
  const updates = [];
  const { player, events, launches } = loadMockedPlayer();
  const finished = player.start({ id: "test" }, () => {}, (m) => updates.push(m), 0, 0);
  const [child] = await once(events, "started");
  const tick = (m) => child.stdout.write(JSON.stringify(m) + "\n");
  let commands = "";
  child.stdin.on("data", (chunk) => (commands += chunk));
  player.control("pause", true);
  player.control("seek", 5);
  player.control("seek", 3.5);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(commands, "pause\nseek 5 1\nseek 3.5 2\n");
  tick({ time: 1 });
  tick({ time: 5, seeked: true, serial: 1 });
  tick({ time: 3.5, seeked: true, serial: 2 });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(updates.filter((m) => m.time).map((m) => m.time), [3.5]);
  player.interrupt("睡眠暂停");
  await finished;
  player.recover();
  await once(events, "started");
  assert.deepEqual(Array.from(launches[1]), ["test", "1234", "3.5", "0", "1"]);
  player.shutdown();
});

test("opt-in fixedVolume passes --fixed-volume and preserves it on recover", async () => {
  const updates = [];
  const { player, events, launches } = loadMockedPlayer();
  const finished = player.start({ id: "test" }, () => {}, (m) => updates.push(m), 0.5, 0, "track-1", false, false, { fixedVolume: true });
  await once(events, "started");
  assert.deepEqual(Array.from(launches[0]), ["test", "1234", "0", "0.5", "0", "--fixed-volume"]);
  player.interrupt("DAC 已断开");
  await finished;
  player.recover();
  await once(events, "started");
  assert.deepEqual(Array.from(launches[1]), ["test", "1234", "0", "0.5", "0", "--fixed-volume"]);
  player.shutdown();
});

test("persistent daemon queues next track gaplessly and switches tracks without respawning", async () => {
  const updatesA = [], updatesB = [], updatesC = [];
  const { player, events, launches } = loadMockedPlayer();
  const finished = player.start({ id: "test" }, () => {}, (m) => updatesA.push(m), 0.8, 0, "id-A");
  const [child] = await once(events, "started");
  let commands = "";
  child.stdin.on("data", (chunk) => (commands += chunk));

  await player.warm("id-B", () => {});
  assert.match(commands, /queue_next 1 1234 0\n/);
  assert.ok(updatesA.some((m) => m.warmed && m.gaplessQueued));

  // Daemon crosses gapless boundary into track 1 (id-B)
  child.stdout.write(JSON.stringify({ gaplessSwitched: true, trackId: 1, duration: 240, rate: 96000, owner: 99 }) + "\n");
  await new Promise((resolve) => setImmediate(resolve));
  assert.ok(updatesA.some((m) => m.ended && m.gapless));

  // Renderer immediately calls start() for id-B -> adopted with ZERO respawn and ZERO switch command!
  player.start({ id: "test" }, () => {}, (m) => updatesB.push(m), 0.8, 0, "id-B");
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(launches.length, 1);
  assert.ok(updatesB.some((m) => m.duration === 240 && m.gapless === true));

  // Manual skip to unrelated id-C uses persistent `switch` command on the SAME child!
  player.start({ id: "test" }, () => {}, (m) => updatesC.push(m), 0.8, 10, "id-C");
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(launches.length, 1);
  assert.match(commands, /switch 2 1234 10 0 0\n/);

  player.shutdown();
  await finished;
});
