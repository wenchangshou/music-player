const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");

test("relay thumbnails defer offscreen loads and recover from transient errors", () => {
  let now = 0;
  const ctx = { URL, location: { href: "https://example.org/" }, Date: { now: () => now } };
  vm.runInNewContext(fs.readFileSync(__dirname + "/../src/06-utils.js", "utf8"), ctx);
  const url = "/artwork/m/example.jpg";
  for (const thumbnail of [true, false]) {
    const img = { getAttribute: () => null };
    const box = { matches: () => thumbnail, dataset: {}, style: { setProperty() {} } };
    ctx.applyArtwork(box, img, url, "Test");
    assert.equal(img.loading, thumbnail ? "lazy" : "eager");
  }
  ctx.markArtworkUrlFailed(url);
  assert.ok(ctx.isArtworkUrlFailed(url));
  now += 16000;
  assert.ok(!ctx.isArtworkUrlFailed(url));
});
