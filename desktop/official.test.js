const { test } = require("node:test");
const assert = require("node:assert/strict");
const { official, entries } = require("./official");
test("preserve API order, skip unsupported types and missing includes", () => {
  const data = [
    { type: "playlists", id: "2" },
    { type: "playlists", id: "1" },
    { type: "videos", id: "3" },
    { type: "tracks", id: "4" },
  ];
  const included = data
    .slice(0, 3)
    .reverse()
    .map((r) => ({ ...r, attributes: { name: r.id } }));
  assert.deepEqual(
    entries({ data, included }, "daily").map((r) => r.title),
    ["2", "1"],
  );
  assert.deepEqual(entries({}, "mix"), []);
});
test("official home never fills charts or releases with unrelated entries", () => {
  const ref = { type: "albums", id: "10" };
  const doc = {
    included: [
      { ...ref, attributes: { title: "Test" } },
      ...["Recommended", "Top 100", "New Releases"].map((title, id) => ({
        type: "dynamicModules",
        id,
        attributes: { title },
        relationships: { items: { data: [ref] } },
      })),
    ],
  };
  assert.deepEqual(
    entries(doc, "charts").map((r) => r.section),
    ["Top 100"],
  );
  assert.deepEqual(
    entries(doc, "releases").map((r) => r.section),
    ["New Releases"],
  );
  assert.equal(entries(doc, "home").length, 3);
});
test("no client id or authorization never returns fabricated results", async () => {
  const urls = [],
    request = official((url) => urls.push(url), "");
  await assert.rejects(request("login"), /Client ID/);
  await assert.rejects(request("daily"), /授权/);
  await request("qobuz");
  await request("tidal");
  assert.deepEqual(urls, ["https://play.qobuz.com/discover", "https://listen.tidal.com/"]);
});
