const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");

const song = (id, flags = {}) => ({ id, title: "Piano " + id, ...flags });
const ids = tracks => Array.from(tracks, t => t.id);

function player(overrides = {}) {
  const storage = new Map(), plays = [], cards = [], calls = [];
  const ctx = vm.createContext({
    $: id => ["searchCardsTitle", "searchCardsGrid", "searchTrackList"].includes(id) ? {} : null,
    location: new URL("http://localhost/remote"),
    localStorage: { getItem: k => storage.get(k), setItem: (k, v) => storage.set(k, v) },
    document: { querySelectorAll: () => [] },
    key: "a", webAuthUsername: "alice", cloudAccountUsername: "alice", ready: true,
    webPlayerMode: true, central: false, unifiedPage: true, device: "",
    lastState: { filesRevision: 1, personalRevision: "a" },
    searchRevision: 0, currentSearchSource: "",
    setInterval() {}, toast() {}, showView() {}, syncSearchSourceControls() {},
    resetSearchLayout() {}, searchMessage() {},
    callAiChat: async () => ({}), extractJson: data => data,
    resolveRecommendationItem: async trackObj => ({ trackObj }),
    renderAiRecommendationCards: list => cards.push(Array.from(list, c => c.trackObj?.id)),
    playTracks: (list, shuffle, index, cycle, intent) => plays.push({ ids: ids(list), intent }),
    ...overrides
  });
  for (const name of ["03-net-api", "18-ai-mood-radio", "31-personal-home", "31-personal-tuning"]) {
    vm.runInContext(readFileSync(__dirname + "/../src/" + name + ".js", "utf8"), ctx);
  }
  ctx.call = async (op, fields) => {
    calls.push(fields);
    return ctx.respond(fields);
  };
  return { ctx, plays, cards, calls, storage };
}

test("mood playback excludes feedback without hiding tracks from explicit library search", async () => {
  const now = Math.floor(Date.now() / 1000);
  const tracks = [song(-1, { archiveOnly: true }), song(-2, { disliked: true }),
    song(-3, { artistMuted: true }), song(-4, { snoozedUntil: now + 60 }),
    song(-5, { snoozedUntil: now }), song(-6)];
  const { ctx, plays, calls } = player({ respond: () => ({ tracks }) });
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays, [{ ids: [-5, -6], intent: "auto" }]);
  assert.deepEqual(ids(await ctx.getLocalTracksCache()), ids(tracks));
  assert.equal(calls.length, 1);
  ctx.personalAccount().changes.set(-6, { disliked: true });
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays.at(-1).ids, [-5]);
});

test("local edits and another player's feedback invalidate the cache even with unchanged files", async () => {
  let tracks = [song(-1), song(-2)];
  const { ctx, plays, calls } = player({ respond: () => ({ tracks }) });
  await ctx.launchAiMoodRadio("piano");
  tracks = [song(-1, { disliked: true }), song(-2)];
  ctx.lastState.personalRevision = "b";
  await ctx.launchAiMoodRadio("piano");
  tracks = [song(-1), song(-2, { artistMuted: true })];
  ctx.personalAccount().version++;
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays.map(p => p.ids), [[-1, -2], [-2], [-1]]);
  assert.equal(calls.length, 3);
});

test("a preference change during pagination restarts from the first page and supersedes a stale home snapshot", async () => {
  const { ctx, calls, plays } = player();
  ctx.respond = ({ action, offset }) => {
    if (action === "personal-home") {
      return { favoriteIds: [], archiveIds: [-2], personalRevision: "a" };
    }
    if (!offset && ctx.lastState.personalRevision === "a") return { tracks: [song(-1)], next: 500 };
    if (offset) {
      ctx.lastState.personalRevision = "b";
      return { tracks: [song(-2, { archiveOnly: true })] };
    }
    return { tracks: [song(-1, { archiveOnly: true }), song(-2, { archiveOnly: false })] };
  };
  await ctx.readPersonalHome(ctx.personalAccount());
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(calls.slice(1).map(c => c.offset), [0, 500, 0]);
  assert.deepEqual(plays.map(p => p.ids), [[-2]]);
});

test("the AI fallback cannot restore excluded local matches to the cards or automatic queue", async () => {
  const { ctx, plays, cards } = player({
    respond: () => ({ tracks: [song(-1, { archiveOnly: true })] }),
    callAiChat: async () => ({ recommendations: [
      song(-1, { archiveOnly: true }), song(-2), song(22), null
    ] })
  });
  ctx.personalAccount().changes.set(-2, { artistMuted: true });
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays, [{ ids: [22], intent: "auto" }]);
  assert.deepEqual(cards, [[22, undefined]]);
});

test("the cache and time-of-day history cannot follow a different account after a failed read", async () => {
  const { ctx, plays, storage } = player({ respond: () => ({ tracks: [song(-1)] }) });
  storage.set("tidal_mood_hours", '{"night":{"strings":3}}');
  await ctx.launchAiMoodRadio("piano");
  assert.equal(ctx.moodHistory()[ctx.moodTimeBucket()].piano, 1);
  ctx.key = "b";
  ctx.webAuthUsername = "bob";
  assert.deepEqual(Object.keys(ctx.moodHistory()), []);
  ctx.respond = () => null;
  await ctx.launchAiMoodRadio("piano");
  assert.equal(plays.length, 1);
  ctx.respond = () => ({ tracks: [song(-2)] });
  assert.deepEqual(ids(await ctx.getLocalTracksCache()), [-2]);
});

test("a late page from a previous device cannot overwrite the new cache or continue pagination", async () => {
  const { ctx, plays, calls } = player({ central: true, webPlayerMode: false, device: "first" });
  let finish;
  ctx.respond = () => new Promise(resolve => { finish = resolve; });
  const first = ctx.launchAiMoodRadio("piano");
  ctx.device = "second";
  ctx.respond = () => ({ tracks: [song(-2)] });
  ctx.personalAccount().changes.set(-2, { archiveOnly: true });
  await ctx.launchAiMoodRadio("piano");
  finish({ tracks: [song(-1)], next: 500 });
  await first;
  assert.deepEqual(ids(await ctx.getLocalTracksCache()), [-2]);
  assert.equal(calls.length, 2);
  assert.deepEqual(plays.map(p => p.ids), [[-2]]);
  ctx.setLibraryScope("cloud");
  ctx.respond = () => ({ tracks: [song(-2, { fromCloud: true }), song(-3, { fromCloud: true })] });
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays[1].ids, [-3]);
});

test("an account change during AI matching discards the old cards and queue", async () => {
  const { ctx, plays, cards } = player({
    respond: () => ({ tracks: [] }),
    callAiChat: async () => ({ recommendations: [song(10)] }),
    resolveRecommendationItem: async trackObj => {
      ctx.key = "new-session";
      return { trackObj };
    }
  });
  await ctx.launchAiMoodRadio("piano");
  assert.deepEqual(plays, []);
  assert.deepEqual(cards, []);
});
