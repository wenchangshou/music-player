const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const source = require("node:fs").readFileSync(require.resolve("../src/46-cloud-playlists.js"), "utf8");
function player(callCloud) {
  const ctx = vm.createContext({ unifiedPage: false, webPlayerMode: false, libraryRevision: 1,
    callCloud, invalidateCacheAfterMutation() {} });
  vm.runInContext(source, ctx);
  return ctx;
}

test("cloud playlist retains mixed recording order and only writes to server", async () => {
  const calls = [];
  const ctx = player(async (op, body) => { calls.push([op, body]); return { ok: true }; });
  const items = ctx.cloudPlaylistItems([{id:-8}, {id:-3}, {id:5, kind:"qobuz"}, {id:-9}, {id:-3}]);
  await ctx.writeCloudPlaylist("playlist-add", "混合", items);
  assert.equal(calls[0][0], "library");
  assert.deepEqual([...calls[0][1].ids], [-8,-3,5,-9]);
  assert.deepEqual(Array.from(calls[0][1].items, item => item.kind), ["local", "local", "qobuz", "local"]);
  await ctx.writeCloudPlaylist("playlist-remove", "混合", [-3]);
  assert.equal(calls[1][1].action, "playlist-remove");
  assert.equal(calls[1][1].playlist, "混合");
  await ctx.writeCloudPlaylist("create", "新建");
  assert.equal(calls[2][1].name, "新建");
  assert.throws(() => ctx.cloudPlaylistItems([{id: 0}, {id: "invalid"}]), /没有可加入歌单的有效曲目/);
});

test("one playback queue spans pages and ignores late results", async () => {
  const ctx = player(async (op, q) => {
    assert.equal(q.sort, "added");
    assert.equal(q.includeClassical, true);
    return q.offset ? { tracks: [-4], next: -1 } : { tracks: [-7,-2], next: 2 };
  });
  const res = await ctx.readCloudPlaylist({playlist:"A"}, 1);
  assert.deepEqual([...res.tracks], [-7,-2,-4]);
  assert.equal((await ctx.readCloudPlaylist({playlist:"A"}, 0)).tracks, undefined);
});
