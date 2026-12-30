// Run with node --experimental-strip-types --test test/qnap-update.test.mjs
import { strict as assert } from "node:assert";
import test from "node:test";
import { createPinia, setActivePinia } from "pinia";
import { useQnapUpdate } from "../src/stores/qnapUpdate.ts";

const ready = { enabled: true, currentVersion: "0.8.6", state: "ready", version: "0.8.7", sha256: "a".repeat(64) };
const reply = (value, status = 200) => new Response(JSON.stringify(value), { status });

function harness(t, handler) {
  setActivePinia(createPinia());
  const store = useQnapUpdate();
  const commands = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, "/admin/api/qnap-update");
    assert.equal(init.cache, "no-store");
    assert.equal(init.redirect, "error");
    assert.equal(init.credentials, "same-origin");
    if (init.method === "POST") {
      assert.equal(init.headers["X-QNAP-Update"], "1");
      assert.equal(init.headers["Content-Type"], "application/json");
      commands.push(JSON.parse(init.body));
    }
    return handler(init.method || "GET");
  });
  t.after(store.stop);
  return { store, commands };
}

test("the updater is hidden and polling stops for cloud and old servers", async t => {
  for (const result of [reply({ enabled: false }), reply({}, 404), new Response("<html>old page</html>")]) {
    const { store } = harness(t, () => result);
    await store.start();
    await store.refresh();
    assert.equal(store.info, null);
    assert.equal(store.canUpgrade, false);
    assert.equal(fetch.mock.callCount(), 1);
    t.mock.restoreAll();
  }
});

test("only a verified, uniquely identified new version on an idle server is actionable", async t => {
  let value = ready;
  const { store, commands } = harness(t, () => reply(value));
  await store.start();
  for (const patch of [
    { busy: true }, { sha256: "" }, { sha256: "bad" }, { version: "" }, { version: ready.currentVersion },
    { version: "0.8.5" }, { version: "0.8.07" }, { version: "0.8.8-beta" }, { version: "65536.0.0" },
    ...["checking", "downloading", "verifying", "error", "rollback", "incompatible", "idle"].map(state => ({ state })),
  ]) {
    value = { ...ready, ...patch };
    await store.refresh();
    assert.equal(store.canUpgrade, false, JSON.stringify(patch));
    await store.upgrade();
  }
  assert.deepEqual(commands, []);
  value = { ...ready, version: "0.8.10" };
  await store.refresh();
  assert.equal(store.canUpgrade, true);
  await store.check();
  assert.deepEqual(commands, [{ action: "check" }]);
});

test("an unpublished feed allows a manual check but cannot trigger an upgrade", async t => {
  const { store, commands } = harness(t, method =>
    reply({ ...ready, state: method === "POST" ? "checking" : "unpublished" }));
  await store.start();
  assert.equal(store.info.state, "unpublished");
  assert.equal(store.error, "");
  assert.equal(store.offline, false);
  await store.upgrade();
  await store.check();
  assert.deepEqual(commands, [{ action: "check" }]);
  assert.equal(store.checking, true);
});

test("three minutes offline during backup slows read-only polling until recovery", async t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  const timers = t.mock.method(globalThis, "setTimeout");
  let value = ready;
  const { store, commands } = harness(t, method => {
    if (method === "POST") value = null;
    return value ? reply(value) : reply({}, 502);
  });
  await store.start();
  await store.upgrade();
  now += 179999;
  await store.refresh();
  assert.equal(store.longWait, false);
  assert.equal(timers.mock.calls.at(-1).arguments[1], 1800);
  now += 1;
  await store.refresh();
  assert.equal(store.longWait, true);
  assert.equal(timers.mock.calls.at(-1).arguments[1], 15000);
  assert.equal(store.installing, true);
  assert.equal(store.canUpgrade, false);
  value = { ...ready, state: "rollback" };
  await store.refresh();
  assert.equal(store.longWait, false);
  assert.equal(store.installing, false);
  assert.equal(store.info.state, "rollback");
  assert.equal(commands.length, 1);
});

test("upgrade posts the displayed version and digest once and polls after restart", async t => {
  let value = ready;
  const { store, commands } = harness(t, method => {
    if (method === "POST") throw new Error("Server restarting");
    return reply(value);
  });
  await store.start();
  assert.equal(store.canUpgrade, true);
  await Promise.all([store.upgrade(), store.upgrade()]);
  assert.equal(store.installing, true);
  assert.equal(store.offline, true);
  assert.equal(store.canUpgrade, false);
  value = { ...ready, state: "installing", currentVersion: ready.version };
  await store.refresh();
  assert.equal(store.installing, true);
  assert.equal(store.installed, "");
  value.state = "idle";
  await store.refresh();
  assert.equal(store.installing, false);
  assert.equal(store.installed, ready.version);
  assert.deepEqual(commands, [{ action: "upgrade", version: ready.version, sha256: ready.sha256 }]);
  value.state = "rollback";
  await store.refresh();
  assert.equal(store.installed, "");
});

test("rollback is not success, and stale package rejection is not retried", async t => {
  let state = "ready";
  const { store, commands } = harness(t, method =>
    method === "POST" ? reply({ error: "正在扫描" }, 409) : reply({ ...ready, state }));
  await store.start();
  await store.upgrade();
  assert.equal(store.installing, false);
  assert.equal(store.error, "正在扫描");
  assert.equal(store.canUpgrade, false);
  state = "installing";
  await store.refresh();
  state = "rollback";
  await store.refresh();
  assert.equal(store.installing, false);
  assert.equal(store.installed, "");
  assert.equal(store.info.state, "rollback");
  assert.equal(store.error, "");
  assert.equal(commands.length, 1);
});

test("logout cancels polling and ignores even an unabortable stale response", async t => {
  let resolve;
  const { store } = harness(t, () => new Promise(done => { resolve = done; }));
  const request = store.start();
  store.stop();
  resolve(reply(ready));
  await request;
  assert.equal(store.info, null);
  assert.equal(store.canUpgrade, false);
});
