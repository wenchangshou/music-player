const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");

function element(tag) {
  const classes = new Set();
  return {
    tag, children: [], dataset: {}, attrs: {}, isConnected: true, style: { setProperty() {} },
    append(...items) { this.children.push(...items); },
    remove() { this.isConnected = false; },
    replaceChildren(...items) { this.children = items; },
    setAttribute(name, value) { this.attrs[name] = String(value); },
    querySelector() { return null; }, scrollIntoView() {},
    classList: {
      add(name) { classes.add(name); },
      remove(name) { classes.delete(name); },
      toggle(name, on) { if (on) classes.add(name); else classes.delete(name); }
    }
  };
}

function player(overrides = {}) {
  const calls = [], messages = [], plays = [], buttons = [];
  const ctx = vm.createContext({
    $: () => null, location: new URL("http://localhost/remote"),
    localStorage: { getItem() { return null; } },
    document: {
      createElement: element, addEventListener() {},
      querySelector(selector) { return this.querySelectorAll(selector)[0]; },
      querySelectorAll(selector) {
        return buttons.filter(b => selector === "[data-personal-id]" || selector.includes('"' + b.dataset.personalId + '"'));
      }
    },
    key: "session-a", webAuthUsername: "alice", webPlayerMode: true, unifiedPage: true,
    cloudAccountUsername: "alice", central: false, device: "", lastState: { filesRevision: 123 },
    activeView: "home", toast: msg => messages.push(msg), playTracks: (...p) => plays.push(p),
    ...overrides
  });
  for (const name of ["03-net-api", "30-roon-discovery", "31-personal-dna", "31-personal-feedback", "31-personal-home", "31-personal-profile", "31-personal-radio", "31-personal-sync", "31-personal-tuning", "31-roon-home", "31-track-versions"]) {
    vm.runInContext(readFileSync(__dirname + "/../src/" + name + ".js", "utf8"), ctx);
  }
  ctx.homeCover = () => element("img");
  ctx.fetchJson = async (url, options) => {
    const body = JSON.parse(options.body);
    calls.push({ url, body });
    return ctx.respond(body);
  };
  function bind(track) {
    const heart = element("button"), archive = element("button");
    buttons.push(heart);
    ctx.bindPersonalControls(heart, archive, track);
    return { heart, archive };
  }
  return { ctx, calls, plays, messages, bind };
}

const song = (id, favorite = false) => ({ id, title: "Song " + id, favorite, archiveOnly: false, reason: "听过两天" });
const snapshot = () => ({
  ok: true, favoriteIds: [-2], archiveIds: [], mix: [song(-1), song(-2, true)],
  favorites: [song(-2, true)], recent: [], frequent: [], rediscover: []
});

test("the mix and its reasons use the server account, including while controlling a different device", async () => {
  const { ctx, calls, plays } = player({ central: true, device: "android-a", webPlayerMode: false });
  ctx.respond = snapshot;
  const host = element("section");
  await ctx.loadPersonalHome(host);
  assert.deepEqual(calls[0], { url: "/api/control", body: { op: "library", action: "personal-home", expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 } });
  const [head, grid] = host.children;
  head.children[0].onclick();
  assert.deepEqual(plays[0][0].map(t => t.id), [-1, -2]);
  assert.equal(plays[0][0][1].fromCloud, true);
  const start = grid.children[1].children[0];
  assert.equal(start.children[1].children.at(-1).textContent, "听过两天");
  start.onclick();
  assert.equal(plays[1][2], 1);
  assert.equal(ctx.personalTrackId({ id: -1, isLocal: true }), 0);
  assert.equal(ctx.personalTrackId({ id: 123, cloudId: -3 }), -3);
  assert.equal(ctx.personalTrackId({ id: 100, fromCloud: true }), 0);
  await ctx.loadPersonalHome(host);
  assert.equal(calls.length, 2);
});

test("preference writes only change the chosen field, render the confirmed state and suppress double taps", async () => {
  const { ctx, calls, bind, messages } = player();
  const track = song(-2, true);
  const { heart, archive } = bind(track);
  const other = bind({ ...track });
  let done;
  ctx.respond = () => new Promise(resolve => { done = resolve; });
  const writing = archive.onclick();
  await heart.onclick();
  assert.equal(calls.length, 1);
  assert.equal(heart.disabled, true);
  assert.equal(heart.attrs["aria-pressed"], "true");
  assert.deepEqual(calls[0].body, { op: "library", action: "personal-preference", id: -2, archiveOnly: true, expectedUsername: "alice" });
  done({ ok: true, id: -2, archiveOnly: true, favorite: false });
  await writing;
  assert.equal(heart.disabled, false);
  assert.equal(other.heart.attrs["aria-pressed"], "false");
  assert.equal(archive.textContent, "恢复推荐");
  ctx.respond = () => { throw Error("Service unavailable"); };
  await archive.onclick();
  assert.equal(messages.at(-1), "Service unavailable");
  assert.equal(archive.textContent, "恢复推荐");
  ctx.respond = () => ({ ok: true, id: -2, archiveOnly: false, favorite: true });
  await heart.onclick();
  assert.equal(calls.at(-1).body.favorite, true);
  assert.equal("archiveOnly" in calls.at(-1).body, false);
  assert.equal(other.heart.attrs["aria-pressed"], "true");
  assert.equal(other.archive.textContent, "仅收录");
  assert.equal(ctx.classifyRemoteCache("library", { action: "local", offset: 0 }), null);
});

test("paging favorites is independent of the mix and starting over refreshes account data", async () => {
  const { ctx, calls } = player();
  const favorites = Array.from({ length: 30 }, (_, i) => song(-i - 1, true));
  ctx.respond = p => ({
    ...snapshot(), counts: { favorites: 31 }, favorites,
    ...(p.section ? { tracks: [song(-31, true)], total: 31 } : {})
  });
  const host = element("section");
  await ctx.loadPersonalHome(host);
  host.children[0].children[1].children[2].onclick();
  host.children[2].children.at(-1).onclick();
  await new Promise(setImmediate);
  assert.deepEqual(calls.at(-1).body, {
    op: "library", action: "personal-home", expectedUsername: "alice", section: "favorites", offset: 30, limit: 30,
    utcOffset: -new Date().getTimezoneOffset() || 0
  });
  assert.equal(host.children[1].children[0].children[1].dataset.personalId, "-31");
  host.children[0].children[1].children[0].onclick();
  assert.equal(host.children[1].children.length, 2);
  ctx.respond = () => ({ ...snapshot(), favoriteIds: [-1] });
  await ctx.loadPersonalHome(host);
  assert.equal(host.children[1].children[0].children[1].attrs["aria-pressed"], "true");
});

test("switching accounts invalidates preferences, smart playlists and late replies even for cookie sessions", async () => {
  const { ctx, bind, calls } = player({ key: "" });
  ctx.respond = () => ({ playlists: [{ id: "favorites", count: 17 }] });
  assert.equal((await ctx.loadSmartPlaylists())[0].count, 17);
  assert.deepEqual(calls[0].body, { op: "library", action: "smart-playlists" });
  let done;
  ctx.respond = () => new Promise(resolve => { done = resolve; });
  const host = element("section");
  const loading = ctx.loadPersonalHome(host);
  const { heart } = bind(song(-1));
  ctx.webAuthUsername = "bob";
  done(snapshot());
  await loading;
  assert.equal(host.children.length, 0);
  assert.equal(ctx.personalFlags(song(-2)).favorite, false);
  await heart.onclick();
  assert.equal(calls.length, 2);
  ctx.respond = () => ({ playlists: [] });
  assert.equal((await ctx.loadSmartPlaylists()).length, 0);
  assert.equal(calls.length, 3);
});

test("legacy server and paired device only receive their existing favorite operation", async () => {
  const { ctx, calls, bind } = player();
  ctx.respond = req => req.action === "personal-home" ? { ok: true } : { ok: true, favorite: true };
  const host = element("section");
  await ctx.loadPersonalHome(host);
  assert.equal(host.children.length, 0);
  const { heart, archive } = bind({ id: -4 });
  assert.equal(archive.hidden, true);
  await heart.onclick();
  assert.equal(calls[1].body.action, "local-favorite");
  assert.equal(heart.attrs["aria-pressed"], "true");

  const lan = player({ webPlayerMode: false, unifiedPage: false });
  lan.ctx.respond = () => ({ ok: true });
  const local = lan.bind({ id: -1, kind: "local" });
  assert.equal(local.archive.hidden, true);
  await local.heart.onclick();
  assert.deepEqual(lan.calls.map(c => c.body.action), ["local-favorite"]);
  assert.equal(lan.messages[0], "已更新设备上的喜欢状态");
});

test("polling refreshes one account page only once and preserves the expanded section and offset", async () => {
  const host = element("section");
  const { ctx, calls } = player({ $: id => id === "homeDiscoverBody" ? { querySelector: () => host } : null });
  const favorites = Array.from({ length: 42 }, (_, i) => song(-i - 1, true));
  const page = (revision, req) => ({
    ...snapshot(), personalRevision: revision, counts: { favorites: 42 }, favorites: favorites.slice(0, 30),
    ...(req.section ? { tracks: favorites.slice(req.offset), total: 42 } : {})
  });
  ctx.respond = req => page("first", req);
  await ctx.loadPersonalHome(host);
  host.children[0].children[1].children[2].onclick();
  host.children[2].children.at(-1).onclick();
  await new Promise(setImmediate);
  assert.equal(host.children[1].children.length, 12);
  const grid = host.children[1];
  await ctx.refreshPersonalRevision("first");
  assert.equal(calls.length, 2);
  let release;
  ctx.respond = req => new Promise(done => { release = () => done(page("second", req)); });
  const refresh = ctx.refreshPersonalRevision("second");
  await ctx.refreshPersonalRevision("second");
  assert.equal(calls.length, 3);
  assert.equal(calls.at(-1).body.section, "favorites");
  assert.equal(calls.at(-1).body.offset, 30);
  release();
  await refresh;
  assert.equal(host.children[1], grid, "unrelated changes keep current rows and artwork");
  ctx.respond = req => page("third", req);
  favorites[30] = song(-48, true);
  await ctx.refreshPersonalRevision("third");
  assert.equal(host.children[1].children.length, 12);
  assert.equal(host.children[1].children[0].children[1].dataset.personalId, "-48");
  assert.equal(host.children[0].children[1].children[2].attrs["aria-pressed"], "true");
  assert.equal(calls.length, 4);
  ctx.respond = () => { throw Error("offline"); };
  const before = host.children[1];
  await ctx.refreshPersonalRevision("fourth");
  assert.equal(host.children[1], before, "a polling failure leaves the previous selection in place");
});

test("a newer listening revision refreshes the library and fullscreen together, with no LAN or legacy polling", async () => {
  const fs = element("button");
  const { ctx, bind, calls } = player({
    $: id => id === "fsBtnFavorite" ? fs : null,
    activeView: "library", lastState: { nowPlaying: { id: -1 } }
  });
  const row = bind(song(-1));
  const other = bind(song(-2, true));
  ctx.respond = () => ({ ...snapshot(), personalRevision: "b", favoriteIds: [-1], archiveIds: [-2] });
  await ctx.refreshPersonalRevision(undefined);
  await ctx.refreshPersonalRevision("a");
  await ctx.refreshPersonalRevision("a");
  assert.equal(calls.length, 0);
  ctx.document.hidden = true;
  await ctx.refreshPersonalRevision("b");
  assert.equal(calls.length, 0);
  ctx.document.hidden = false;
  await ctx.refreshPersonalRevision("b");
  await ctx.refreshPersonalRevision("b");
  assert.equal(calls.length, 1);
  assert.equal(row.heart.attrs["aria-pressed"], "true");
  assert.equal(fs.attrs["aria-pressed"], "true");
  assert.equal(other.heart.attrs["aria-pressed"], "false");
  assert.equal(other.archive.textContent, "恢复推荐");
  ctx.webPlayerMode = ctx.unifiedPage = false;
  await ctx.refreshPersonalRevision("c");
  assert.equal(calls.length, 1);
});

test("account caches use separate namespaces, and local group metadata also checks personal revisions", () => {
  const { ctx } = player();
  const albums = () => ctx.classifyRemoteCache("library", { action: "local", category: 1 });
  assert.equal(albums(), null);
  ctx.lastState.personalRevision = "rev-a";
  const first = albums();
  assert.equal(ctx.classifyRemoteCache("library", { action: "recent" }), null);
  assert.equal(ctx.classifyRemoteCache("library", { action: "local" }), null);
  ctx.lastState.personalRevision = "rev-b";
  assert.notEqual(albums().rev, first.rev);
  ctx.webAuthUsername = "bob";
  assert.notEqual(albums().key, first.key);
  assert.equal(albums().key.includes(ctx.key), false);
  ctx.webAuthUsername = "";
  assert.equal(albums(), null);
});

const mixedCatalog = () => ({
  ...snapshot(), familiar: [song(-2, true)], explore: [song(-3)],
  daily: [song(-4)], repeat: [song(-5)], gems: [song(-6)], newPicks: [song(-7)],
  night: [song(-8)], hifi: [song(-9)], oldAlbums: [
    { ...song(-10), album: "A", artist: "One", albumArtist: "Band" },
    { ...song(-11), album: "A", artist: "Two", albumArtist: "Band" },
    { ...song(-12), album: "B", artist: "Two", albumArtist: "Band" }
  ],
  excluded: [song(-13), song(-14)], dislikedIds: [-13], mutedArtistIds: [-14],
  similarIds: [-2], snoozedUntil: { "-14": 4099686000 }
});

test("listening modes, seven smart playlists and exclusion management have independent playback contexts", async () => {
  const { ctx, plays } = player();
  ctx.respond = mixedCatalog;
  const host = element("section");
  await ctx.loadPersonalHome(host);
  const head = () => host.children[0];
  const grid = () => host.children[1];
  const [modes] = head().children;
  assert.deepEqual(modes.children.map(t => t.dataset.section), ["familiar", "mix", "explore"]);
  assert.equal(modes.children[1].attrs["aria-pressed"], "true");
  modes.children[2].onclick();
  head().children[1].onclick();
  assert.equal(plays[0][0][0].id, -3);
  assert.equal(plays[0][4], "auto");
  grid().children[0].children[0].onclick();
  assert.equal(plays[1][4], undefined);
  const expected = ["daily", "repeat", "gems", "newPicks", "night", "hifi", "oldAlbums"];
  assert.deepEqual(head().children[2].children.map(opt => opt.value), ["", ...expected]);
  for (const value of expected) {
    const select = head().children[2];
    select.value = value;
    select.onchange();
    assert.equal(ctx.personalAccount().section, value);
    assert.equal(head().children[2].value, value);
  }
  assert.deepEqual(grid().children.filter(x => x.tag === "h4").map(h => h.textContent), ["A · Band", "B · Band"]);
  const shortcuts = head().children[4].children;
  assert.deepEqual(shortcuts.map(t => t.dataset.section), ["frequent", "favorites", "rediscover", "recent", "excluded"]);
  shortcuts.at(-1).onclick();
  assert.equal(head().children[1].hidden, true);
  grid().children[1].children[0].onclick();
  assert.equal(plays.at(-1)[0].length, 1);
  assert.equal(plays.at(-1)[0][0].id, -14);
  assert.match(grid().children[1].children[2].title, /暂停推荐.*屏蔽歌手/);
});

test("advanced feedback is explicit and reversible, re-reading the server snapshot after each write", async () => {
  const { ctx, calls, bind } = player({ activeView: "library" });
  const track = { ...song(-8), artist: "A" };
  const state = ctx.personalAccount();
  const catalogue = mixedCatalog();
  ctx.respond = () => catalogue;
  await ctx.readPersonalHome(state);
  const { archive } = bind(track);
  assert.equal(archive.attrs["aria-haspopup"], "dialog");
  for (const [field, value] of [
    ["snoozeDays", 30], ["snoozeDays", 0], ["similar", true], ["similar", false],
    ["disliked", true], ["disliked", false], ["artistMuted", true], ["artistMuted", false],
    ["archiveOnly", true], ["archiveOnly", false]
  ]) {
    const flags = ctx.personalFlags(track);
    const entry = ctx.personalFeedbackOptions(track, flags).find(action => action[0] === field);
    assert.equal(entry[1], value);
    ctx.respond = req => {
      if (req.action === "personal-home") return catalogue;
      const targets = { similar: "similarIds", disliked: "dislikedIds", artistMuted: "mutedArtistIds", archiveOnly: "archiveIds" };
      if (field === "snoozeDays") catalogue.snoozedUntil = value ? { "-8": 4099686000 } : {};
      else catalogue[targets[field]] = value ? [-8] : [];
      return { ok: true, id: -8, ...flags, [field]: value, snoozedUntil: catalogue.snoozedUntil["-8"] || 0 };
    };
    await ctx.changePersonalPreference(track, field, value);
    assert.deepEqual(calls.at(-2).body, {
      op: "library", expectedUsername: "alice", action: "personal-preference", id: -8, [field]: value
    });
    assert.equal(calls.at(-1).body.action, "personal-home");
    assert.equal(!!ctx.personalFlags(track)[field === "snoozeDays" ? "snoozedUntil" : field], !!value);
  }
});

test("album and batch changes require an explicit confirmation, authenticated account and new server fields", async () => {
  let accept, question;
  const { ctx, calls } = player({
    activeView: "library",
    openConfirmModal(title, lead, approve) { accept = approve; question = title + lead; }
  });
  const tracks = [{ ...song(-1), album: "Album", artist: "Artist" }, song(-2, true)];
  const state = ctx.personalAccount();
  ctx.respond = snapshot;
  await ctx.readPersonalHome(state);
  ctx.confirmPersonalArchive(state, tracks, true);
  assert.equal(accept, undefined, "legacy servers ignore scope and must never receive bulk actions");
  ctx.respond = mixedCatalog;
  await ctx.readPersonalHome(state);
  ctx.confirmPersonalArchive(state, tracks, true);
  assert.match(question, /2 首歌.*取消.*红心/);
  assert.equal(calls.length, 2);
  ctx.respond = req => req.action === "personal-home" ? mixedCatalog() :
    { ok: true, id: -1, favorite: false, archiveOnly: true, affected: 2 };
  await accept();
  assert.deepEqual(calls[2].body, {
    op: "library", expectedUsername: "alice", action: "personal-preference", id: -1, ids: [-1, -2], archiveOnly: true
  });
  ctx.confirmPersonalArchive(state, [tracks[0]], false, true);
  assert.match(question, /整张专辑.*Album/);
  await accept();
  assert.deepEqual(calls[4].body, {
    op: "library", expectedUsername: "alice", action: "personal-preference", id: -1, scope: "album", archiveOnly: false
  });
  ctx.confirmPersonalArchive(state, tracks, true);
  ctx.webAuthUsername = "bob";
  await accept();
  assert.equal(calls.length, 6);
  accept = null;
  ctx.confirmPersonalArchive(ctx.personalAccount(), [song(13)], true);
  assert.equal(accept, null);
});

test("a mixed device/cloud song list includes only eligible server IDs in the multi-select dialog", async () => {
  const { ctx, bind } = player({ central: true, webPlayerMode: false, device: "phone" });
  ctx.respond = mixedCatalog;
  const account = ctx.personalAccount();
  await ctx.readPersonalHome(account);
  const server = { ...song(-4), fromCloud: true };
  const rows = [server, server, song(-7), { ...song(-8), cloudId: -2 }].map(t => bind(t).heart);
  const trigger = { closest: () => ({ querySelectorAll: () => rows }) };
  assert.deepEqual([...ctx.personalListTracks(trigger, account).keys()], [-4, -2]);
  ctx.cloudAccountUsername = "bob";
  assert.equal(ctx.personalListTracks(trigger, ctx.personalAccount()).size, 0);
});

test("only server song searches opt into grouping and keep explicit filters, sort and pagination", () => {
  const { ctx } = player();
  const req = { action: "local", category: 0, query: "夜曲", genre: "Jazz", sort: "hires", offset: 40 };
  const expected = { ...req, groupVersions: true };
  ctx.groupLocalSongSearch(req);
  assert.deepEqual(req, expected);
  for (const fields of [{ category: 1 }, { action: "tidal-search" }, { query: " " }, { playlist: "夜曲" }, { group: "artist" }]) {
    const other = { action: "local", query: "夜曲", ...fields };
    ctx.groupLocalSongSearch(other);
    assert.equal(other.groupVersions, undefined);
  }
  ctx.webPlayerMode = false;
  ctx.central = true;
  ctx.setLibraryScope("device");
  const device = { action: "local", query: "夜曲" };
  ctx.groupLocalSongSearch(device);
  assert.equal(device.groupVersions, undefined);
  ctx.setLibraryScope("cloud");
  ctx.groupLocalSongSearch(device);
  assert.equal(device.groupVersions, true);
});

function versionCatalogue(preferredId, personalRevision) {
  return { ...mixedCatalog(), personalRevision, versionGroups: [{ ids: [-1, -2], preferredId }] };
}

test("the account version index overrides stale home flags without touching remote private or third-party songs", async () => {
  const { ctx, calls } = player({ central: true, webPlayerMode: false, device: "speaker" });
  ctx.respond = () => versionCatalogue(-2, "v1");
  const state = ctx.personalAccount();
  await ctx.readPersonalHome(state);
  const version = { ...song(-2), kind: "local", fromCloud: true, preferredId: -1, isPreferredVersion: false };
  assert.equal(ctx.trackVersionInfo(version).selected, true);
  assert.equal(ctx.trackVersionInfo(version).count, 2);
  assert.equal(ctx.trackVersionInfo({ ...version, kind: "tidal" }).count, 0);
  assert.equal(ctx.trackVersionInfo({ ...version, fromCloud: false }).count, 0);
  assert.equal(ctx.trackVersionInfo({ ...version, id: 123, versionCount: 2 }).count, 0);
  ctx.cloudAccountUsername = "bob";
  assert.equal(ctx.trackVersionInfo(version).selected, false);
  assert.equal(ctx.trackVersionInfo(version).count, 0);
  await ctx.savePreferredVersion(state, -2, false);
  assert.equal(calls.length, 1);
});

test("version picker plays an explicit alternate without updating the preference and clears only the chosen version", async () => {
  const { ctx, calls, plays } = player({ central: true, webPlayerMode: false, device: "speaker" });
  const createElement = tag => ({
    ...element(tag), querySelectorAll() { return []; }, showModal() { this.open = true; },
    close() { this.open = false; this.onclose(); }, remove() {}
  });
  ctx.document.createElement = createElement;
  ctx.document.body = element("body");
  const versions = [-1, -2].map(id => ({ ...song(id), versionCount: 2, versionLabel: "版本 " + id }));
  let preferredId = -1;
  ctx.respond = req => {
    if (req.action === "personal-home") return versionCatalogue(preferredId, String(preferredId));
    if (req.action === "preferred-version") preferredId = req.preferred ? req.id : 0;
    return { ok: true, preferredId, tracks: versions, total: 2 };
  };
  const first = { ...versions[0], fromCloud: true };
  await ctx.openTrackVersions(first);
  const rows = () => ctx.personalAccount().dialog.children[2].children;
  assert.equal(rows()[0].children[1].attrs["aria-pressed"], "true");
  rows()[1].children[0].onclick();
  assert.equal(calls.length, 1);
  assert.deepEqual(calls[0], { url: "/api/control", body: {
    op: "library", action: "track-versions", id: -1, expectedUsername: "alice"
  } });
  assert.equal(plays[0][0][0].id, -2);
  assert.equal(plays[0][0][0].fromCloud, true);
  assert.equal(preferredId, -1);
  await ctx.openTrackVersions(first);
  await rows()[1].children[1].onclick();
  assert.equal(ctx.trackVersionInfo(first).preferredId, -2);
  await rows()[1].children[1].onclick();
  assert.equal(ctx.trackVersionInfo(first).preferredId, 0);
  assert.deepEqual(calls.filter(c => c.body.action === "preferred-version"), [true, false].map(preferred => ({
    url: "/api/control", body: { op: "library", action: "preferred-version", id: -2, preferred, expectedUsername: "alice" }
  })));
  assert.equal(plays.length, 1);
});

test("a cross-device version change refreshes loaded search pages and a stale global refresh cannot supersede a new query", async () => {
  const elements = { librarySearchInput: { value: "歌" }, btnLibMore: {}, libraryCountText: {}, globalSearchInput: { value: "歌" } };
  const rendered = [];
  const { ctx, calls, bind } = player({
    libraryRevision: 9, activeView: "library", libraryTab: "local", localSubCat: "songs", currentPlaylist: "",
    lyricsMissingOnly: false, currentCollection: null, detailStack: [], libraryNext: -1,
    searchRevision: 4, searchDetail: null,
    hasActiveLocalFilters: () => true,
    renderTrackRows(tracks, list, append) { rendered.push([tracks[0].id, append]); }
  });
  ctx.$ = name => elements[name] || null;
  bind(song(-1));
  const state = ctx.personalAccount();
  ctx.respond = () => versionCatalogue(-1, "v1");
  await ctx.readPersonalHome(state);
  const req = { action: "local", query: "歌", groupVersions: true, sort: "artist", genre: "Jazz", limit: 1 };
  ctx.watchLibraryVersionResults({ ...req, offset: 0 }, { tracks: [song(-1)] }, 8);
  ctx.watchLibraryVersionResults({ ...req, offset: 1 }, { tracks: [song(-3)] }, 9);
  ctx.respond = req => req.action === "personal-home" ? versionCatalogue(-2, "v2") : {
    tracks: [song(req.offset ? -3 : -2)], total: 2, next: -1
  };
  await ctx.refreshPersonalRevision("v2");
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(rendered, [[-2, false], [-3, true]]);
  assert.deepEqual(calls.slice(-2).map(c => c.body), [0, 1].map(offset => ({ op: "library", ...req, offset })));
  assert.equal(elements.libraryCountText.textContent, "筛选结果 2 首");
  await ctx.refreshPersonalRevision("v2");
  assert.equal(calls.length, 4);
  ctx.activeView = "search";
  let complete;
  const updates = [];
  ctx.watchGlobalVersionResults(req, 4, updated => updates.push(updated));
  ctx.respond = () => new Promise(resolve => { complete = resolve; });
  const refresh = state.refreshSearchVersions(() => true);
  await new Promise(resolve => setImmediate(resolve));
  ctx.searchRevision++;
  complete({ tracks: [song(-2)] });
  await refresh;
  assert.equal(updates.length, 0);
});

test("a pending preferred version write cannot update a different user, and double taps only submit once", async () => {
  const { ctx, calls } = player();
  const account = ctx.personalAccount();
  let complete;
  ctx.respond = () => new Promise(resolve => { complete = resolve; });
  const write = ctx.savePreferredVersion(account, -1, true);
  await ctx.savePreferredVersion(account, -1, true);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].body.expectedUsername, "alice");
  ctx.webAuthUsername = "bob";
  complete({ ok: true, preferredId: -1, tracks: [song(-1), song(-2)] });
  assert.equal(await write, undefined);
  assert.equal(ctx.personalAccount().version, 0);
  assert.equal(ctx.personalAccount().versionIndex, undefined);
  assert.equal(account.pending.size, 0);
});

test("a hidden global search refetches its local batch only on return and ignores obsolete revisions", async () => {
  const { ctx, calls } = player({ activeView: "home", searchRevision: 1, searchDetail: null });
  ctx.$ = name => name === "globalSearchInput" ? { value: "曲" } : null;
  const state = ctx.personalAccount();
  const refreshed = [];
  const request = { action: "local", query: "曲", groupVersions: true };
  ctx.watchGlobalVersionResults(request, 1, songs => refreshed.push(songs[0].id));
  ctx.respond = () => ({ tracks: [song(-2)] });
  ctx.syncTrackVersionIndex(state, versionCatalogue(-1, "v1"));
  const old = state.deferredVersionSearch;
  ctx.syncTrackVersionIndex(state, versionCatalogue(-2, "v2"));
  assert.equal(calls.length, 0);
  ctx.activeView = "search";
  const latest = state.deferredVersionSearch;
  await old();
  assert.equal(calls.length, 0);
  await latest();
  assert.deepEqual(refreshed, [-2]);
  assert.deepEqual(calls[0].body, { op: "library", ...request });
  ctx.syncTrackVersionIndex(state, versionCatalogue(-2, "v2"));
  assert.equal(calls.length, 1);
});

const tuningSettings = (extra = {}) => ({
  familiar: 60, rediscover: 20, explore: 20, taste: "balanced", fatigue: "balanced",
  pauseUntil: 0, version: 0, ...extra
});
const tuningCatalogue = tuning => ({
  ...mixedCatalog(), memories: [song(-16)], tuning, personalRevision: "v" + tuning.version
});

test("balancing the mix keeps all percentages integral and preserves intentionally disabled pools", () => {
  const { ctx } = player();
  const base = tuningSettings();
  for (const field of ["familiar", "rediscover", "explore"]) {
    for (let value = 0; value <= 100; value++) {
      const next = ctx.balancePersonalMix(base, field, value);
      assert.equal(ctx.validPersonalMix(next), true);
      assert.equal(next[field], value);
    }
  }
  assert.deepEqual({ ...ctx.balancePersonalMix({ ...base, familiar: 100, rediscover: 0, explore: 0 }, "familiar", 70) },
    tuningSettings({ familiar: 70, rediscover: 15, explore: 15 }));
  assert.equal(ctx.balancePersonalMix({ ...base, explore: 0 }, "familiar", 17).explore, 0);
  for (const invalid of [
    { familiar: 0 }, { rediscover: 20.2, explore: 19.8 }, { familiar: -1, rediscover: 81 },
    { explore: "20" }, { taste: "other" }, { fatigue: "constructor" }, { version: -1 }, { pauseUntil: NaN }
  ]) assert.equal(ctx.validPersonalTuning(tuningSettings(invalid)), false);
});

test("newer servers expose tuning and memories, but old profiles retain their existing smart playlists", async () => {
  const { ctx, plays } = player();
  const host = element("section");
  ctx.respond = mixedCatalog;
  await ctx.loadPersonalHome(host);
  const shortcuts = () => host.children[0].children[4].children;
  const picker = () => host.children[0].children[2];
  assert.equal(shortcuts().at(-1).dataset.section, "excluded");
  assert.equal(picker().children.length, 8);
  ctx.respond = () => tuningCatalogue(tuningSettings());
  await ctx.loadPersonalHome(host, true);
  assert.equal(shortcuts().at(-1).attrs["aria-haspopup"], "dialog");
  assert.equal(picker().children.length, 9);
  assert.equal(picker().children.find(e => e.value === "memories").textContent, "智能重温");
  picker().value = "memories";
  picker().onchange();
  host.children[0].children[1].onclick();
  assert.equal(plays.at(-1)[0][0].id, -16);
});

test("tuning writes target the signed-in server even when a receiver is active, and validate before sending", async () => {
  const host = element("section");
  const { ctx, calls } = player({ central: true, device: "a-peer", webPlayerMode: false,
    $: name => name === "homeDiscoverBody" ? { querySelector: () => host } : null });
  const state = ctx.personalAccount();
  let latest = tuningSettings();
  ctx.respond = req => {
    if (req.action === "personal-home") return tuningCatalogue(latest);
    latest = tuningSettings({ ...latest, ...req.tuning, version: latest.version + 1 });
    return { ok: true, tuning: latest, personalRevision: "v1" };
  };
  await ctx.loadPersonalHome(host);
  await ctx.updatePersonalTuning(state, 0, { tuning: latest });
  await assert.rejects(ctx.updatePersonalTuning(state, 0, { tuning: { ...latest, familiar: 22 } }), /100%/);
  assert.equal(calls.length, 1);
  const settings = { familiar: 10, rediscover: 0, explore: 90, taste: "recent", fatigue: "strong" };
  await ctx.updatePersonalTuning(state, 0, { tuning: { ...latest, ...settings, pauseUntil: 1111 } });
  assert.deepEqual(calls[1], { url: "/api/control", body: { op: "library", action: "personal-tuning",
    expectedUsername: "alice", expectedVersion: 0, tuning: settings } });
  assert.equal(calls[2].body.action, "personal-home");
  assert.equal(state.tuning.version, 1);
  assert.equal(state.tuning.taste, "recent");
  await assert.rejects(ctx.updatePersonalTuning(state, 0, { tuning: tuningSettings() }), /其他设备/);
  assert.equal(calls.length, 3);
});

test("the temporary pause is an independent write, refreshes on another device and clears on logout", async () => {
  const host = element("section"), badge = element("button");
  const { ctx, calls } = player({
    $: name => name === "homeDiscoverBody" ? { querySelector: () => host } : name === "miniLearningPaused" ? badge : null
  });
  let latest = tuningSettings({ taste: "longTerm" });
  ctx.respond = req => {
    if (req.action === "personal-home") return tuningCatalogue(latest);
    latest = { ...latest, pauseUntil: req.pauseLearning ? 4099686000 : 0, version: latest.version + 1 };
    return { ok: true, tuning: latest };
  };
  await ctx.loadPersonalHome(host);
  const state = ctx.personalAccount();
  assert.equal(badge.hidden, true);
  await ctx.updatePersonalTuning(state, 0, { pauseLearning: true });
  assert.deepEqual(calls[1].body, { op: "library", action: "personal-tuning",
    expectedUsername: "alice", expectedVersion: 0, pauseLearning: true });
  assert.equal(badge.hidden, false);
  assert.equal(state.tuning.taste, "longTerm");
  const resume = host.children[0].children.at(-1).children.at(-1);
  await resume.onclick();
  assert.equal(badge.hidden, true);
  assert.equal(calls[3].body.pauseLearning, false);
  latest = { ...latest, pauseUntil: 4099686000, version: 3 };
  await ctx.refreshPersonalRevision("v3");
  assert.equal(badge.hidden, false);
  assert.equal(host.children[0].children.at(-1).className, "tuning-notice");
  ctx.webAuthUsername = "bob";
  ctx.personalAccount();
  assert.equal(badge.hidden, true);
  assert.equal(badge.onclick, null);
  await resume.onclick();
  assert.equal(calls.length, 6);
});

test("a pending tuning update ignores repeats and replies arriving after an account switch", async () => {
  const { ctx, calls } = player();
  const state = ctx.personalAccount();
  ctx.syncPersonalTuning(state, tuningSettings());
  let finish;
  ctx.respond = () => new Promise(resolve => { finish = resolve; });
  const pending = ctx.updatePersonalTuning(state, 0, { pauseLearning: true });
  await ctx.updatePersonalTuning(state, 0, { pauseLearning: true });
  assert.equal(calls.length, 1);
  ctx.webAuthUsername = "bob";
  finish({ ok: true, tuning: tuningSettings({ pauseUntil: 4099686000, version: 1 }) });
  assert.equal(await pending, undefined);
  assert.equal(ctx.personalAccount().tuning, undefined);
  assert.equal(state.tuningPending, false);
});

test("a tuning conflict reads fresh settings and never retries a stale edit against the new version", async () => {
  const { ctx, calls } = player();
  const state = ctx.personalAccount();
  const fresh = tuningSettings({ version: 2, fatigue: "off", taste: "recent" });
  ctx.syncPersonalTuning(state, tuningSettings());
  ctx.respond = req => {
    if (req.action === "personal-home") return tuningCatalogue(fresh);
    throw Object.assign(Error("conflict"), { status: 409 });
  };
  await assert.rejects(ctx.updatePersonalTuning(state, 0, { pauseLearning: true }), /其他设备/);
  assert.equal(state.tuning.version, 2);
  assert.equal(state.tuning.fatigue, "off");
  assert.equal(state.tuningPending, false);
  assert.deepEqual(calls.map(x => x.body.action), ["personal-tuning", "personal-home"]);
  ctx.syncPersonalTuning(state, tuningSettings({ version: 1 }));
  assert.equal(state.tuning.version, 2);
});

test("a newer mix arriving with the post-pause refresh cannot inherit an older unsaved draft", async () => {
  const { ctx } = player();
  const state = ctx.personalAccount();
  const paused = tuningSettings({ version: 1, pauseUntil: 4099686000 });
  const fresh = { ...paused, version: 2, familiar: 0, rediscover: 0, explore: 100 };
  ctx.syncPersonalTuning(state, tuningSettings());
  ctx.respond = req => req.action === "personal-home" ? tuningCatalogue(fresh) : { ok: true, tuning: paused };
  await assert.rejects(ctx.updatePersonalTuning(state, 0, { pauseLearning: true }), /其他设备/);
  assert.equal(state.tuning.version, 2);
  assert.equal(state.tuning.explore, 100);
});

function syncPanel(overrides = {}) {
  const host = element("section");
  const { ctx, calls, bind, plays } = player({
    clearTimeout() { ctx.expire = null; }, setTimeout(fn) { ctx.expire = fn; },
    $: id => id === "homeDiscoverBody" ? { querySelector: () => host } : null,
    ...overrides
  });
  function nodes(root) {
    return [root, ...root.children.filter(item => item.tag).flatMap(nodes)];
  }
  ctx.document.createElement = tag => ({
    ...element(tag), get firstChild() { return this.children[0]; },
    showModal() { this.open = true; }, close() { this.open = false; this.onclose(); },
    querySelectorAll() { return nodes(this).filter(n => n.tag === "button" || n.tag === "input"); },
    remove() {}, focus() {}
  });
  ctx.document.body = element("body");
  const fresh = { username: "alice", role: "unlinked", linked: false, cloudOrigin: "https://cloud.example" };
  const paired = { ...fresh, role: "home", linked: true, lastSync: 1735689600, pending: 3 };
  const profile = { ...tuningCatalogue(tuningSettings()), personalSyncSupported: true };
  ctx.reply = () => fresh;
  ctx.respond = body => body.action === "personal-home" ? profile : ctx.reply(body);
  const state = ctx.personalAccount();
  const entry = () => nodes(host).find(n => n.className?.includes("personal-sync-entry"));
  const find = label => nodes(state.dialog).find(n => n.tag === label || n.children.includes(label));
  const text = () => nodes(state.dialog).map(n => n.textContent || "").join(" ");
  async function open() {
    await ctx.loadPersonalHome(host);
    entry().onclick();
    await new Promise(setImmediate);
  }
  return { ctx, calls, state, open, host, fresh, paired, profile, entry, find, text, nodes, bind, plays };
}

test("cross-server sync needs the server capability, a signed-in account and the current server origin", async () => {
  const { ctx, host, profile, entry, calls, open } = syncPanel({ central: true, device: "android", webPlayerMode: false });
  profile.personalSyncSupported = undefined;
  await ctx.loadPersonalHome(host);
  assert.equal(entry(), undefined);
  profile.personalSyncSupported = true;
  await ctx.loadPersonalHome(host, true);
  assert.equal(entry().attrs["aria-haspopup"], "dialog");
  await open();
  assert.deepEqual(calls.at(-1), {
    url: "/account/personal-sync", body: { action: "status", expectedUsername: "alice" }
  });
  ctx.cloudAccountUsername = "";
  await ctx.loadPersonalHome(host);
  assert.equal(entry(), undefined);
});

test("Home accepts a formatted binding code once, refreshes the account, and confirms unlink explicitly", async () => {
  const { ctx, calls, profile, paired, fresh, open, state, find, text } = syncPanel();
  await open();
  const input = find("input");
  input.value = "too short";
  await find("绑定并同步").onclick();
  assert.match(text(), /12 位/);
  assert.equal(calls.length, 2);
  input.value = "abcD-1234 EFGH";
  let finish;
  ctx.reply = () => new Promise(resolve => { finish = resolve; });
  const linking = find("绑定并同步").onclick();
  assert.equal(input.disabled, true);
  await find("绑定并同步").onclick();
  assert.equal(calls.length, 3);
  assert.deepEqual(calls.at(-1), {
    url: "/account/personal-sync", body: { action: "link", expectedUsername: "alice", code: "ABCD1234EFGH" }
  });
  profile.favoriteIds = [-1];
  finish(paired);
  await linking;
  assert.match(text(), /待匹配 3 项/);
  assert.equal(state.favorites.has(-1), true);
  assert.equal(find("input"), undefined);
  assert.equal(calls.at(-1).body.action, "personal-home");
  ctx.reply = () => ({ ...paired, pending: 0, error: "暂时离线" });
  await find("立即同步").onclick();
  assert.match(text(), /暂时离线/);
  assert.equal(calls.at(-2).body.action, "sync");
  find("解除绑定").onclick();
  find("取消").onclick();
  assert.equal(calls.some(r => r.body.action === "unlink"), false);
  find("解除绑定").onclick();
  ctx.reply = () => fresh;
  await find("确认解绑").onclick();
  assert.equal(calls.at(-1).body.action, "unlink");
  assert.ok(find("input"));
});

test("cloud code expires, disappears on close, and a cloud link cannot initiate a Home sync", async () => {
  const { ctx, fresh, paired, state, open, find, text } = syncPanel();
  await open();
  ctx.reply = () => ({ ...fresh, code: "A1B2C3D4E5F6", expiresAt: 4099686000 });
  await find("生成绑定码").onclick();
  assert.equal(find("output").textContent, "A1B2 C3D4 E5F6");
  assert.equal(find("input"), undefined);
  ctx.expire();
  assert.equal(find("output"), undefined);
  assert.match(text(), /过期/);
  ctx.reply = () => ({ ...paired, role: "cloud" });
  await find("刷新状态").onclick();
  assert.equal(find("立即同步"), undefined);
  assert.ok(find("解除绑定"));
  state.dialog.close();
  assert.equal(ctx.expire, null);
});

test("account switches, missing routes and mismatched accounts never display someone else's pairing code", async () => {
  const { ctx, fresh, open, state, find, text } = syncPanel({ key: "" });
  ctx.reply = () => { throw Object.assign(new Error("missing"), { status: 404 }); };
  await open();
  assert.match(text(), /升级/);
  assert.equal(find("input"), undefined);
  state.dialog.close();
  ctx.reply = () => ({ ...fresh, username: "bob", code: "A1B2C3D4E5F6" });
  await open();
  assert.equal(find("output"), undefined);
  ctx.reply = () => fresh;
  await find("刷新状态").onclick();
  let finish;
  ctx.reply = () => new Promise(resolve => { finish = resolve; });
  const pending = find("生成绑定码").onclick();
  ctx.webAuthUsername = "bob";
  finish({ ...fresh, code: "A1B2C3D4E5F6", expiresAt: 4099686000 });
  await pending;
  assert.equal(state.dialog, null);
  assert.equal(ctx.expire, null);
});

test("a lost link response clears the code and checks the current binding before another claim", async () => {
  const { ctx, calls, paired, open, find } = syncPanel();
  await open();
  ctx.reply = () => { throw Object.assign(new Error("timeout"), { name: "AbortError" }); };
  find("input").value = "A1B2C3D4E5F6";
  await find("绑定并同步").onclick();
  assert.equal(find("input"), undefined);
  ctx.reply = () => paired;
  await find("刷新状态").onclick();
  assert.ok(find("立即同步"));
  assert.equal(calls.filter(r => r.body.action === "link").length, 1);
});

function learningHome(overrides = {}) {
  const env = syncPanel(overrides);
  const { ctx, profile, host } = env;
  const window = { plays: 4, days: 2, artists: [{ name: "甲", count: 3 }], genres: [{ name: "爵士", count: 2 }] };
  const model = {
    windows: { week: { plays: 1, days: 1, albums: [{ name: "乙", count: 1 }] }, quarter: window, lifetime: window },
    hours: [{ name: "晚间", count: 3 }], period: "午后", muted: [], discoveries: [song(-8)],
    stats: { seen: 10, recommended: 4, liked: 1, eligible: 2, replayed: 1, replayRate: 50, likeRate: 25 }
  };
  const pick = (recSection, id) => ({ ...song(id), recSection, recBucket: "explore", recBatch: "batch-7" });
  Object.assign(profile, {
    learningSupported: true, batchId: "batch-7", tuning: tuningSettings({ smartMix: false }),
    now: [pick("now", -4)], forYou: [pick("forYou", -9)], rising: [], fromTrack: [pick("fromTrack", -8)],
    mix: [pick("mix", -1), pick("mix", -2)]
  });
  ctx.respond = req => {
    if (req.action === "personal-home") return profile;
    if (req.action === "personal-seen") return { ok: true, recorded: req.ids.length };
    if (req.action === "personal-tuning") {
      profile.tuning = { ...profile.tuning, ...req.tuning, version: req.expectedVersion + 1 };
      return { ok: true, tuning: profile.tuning };
    }
    if (req.edit === "mute") model.muted.push({ dimension: req.dimension, name: req.name });
    if (req.edit === "unmute" || req.edit === "reset") model.muted = [];
    return { ok: true, profile: model, tuning: profile.tuning };
  };
  function children(root) {
    return [root, ...root.children.filter(c => c.tag).flatMap(children)];
  }
  const entry = () => children(host).find(el => el.className?.includes("personal-profile-entry"));
  const dialogItems = () => children(env.state.dialog);
  return { ...env, model, entry, dialogItems };
}

test("profile windows, feedback, reversible corrections and double confirmation target the authenticated server", async () => {
  const { ctx, model, calls, host, entry, text, find, dialogItems } = learningHome({ central: true, device: "remote", webPlayerMode: false });
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  assert.deepEqual(calls.at(-1), { url: "/api/control", body: {
    op: "library", action: "personal-profile", expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0
  } });
  assert.match(text(), /甲/);
  find("近 7 天").onclick();
  assert.match(text(), /乙/);
  find("近 90 天").onclick();
  const choose = find("select");
  choose.value = "genres";
  choose.onchange();
  assert.match(text(), /爵士/);
  await find("忽略").onclick();
  assert.deepEqual(model.muted, [{ dimension: "genres", name: "爵士" }]);
  assert.equal(calls.at(-2).body.edit, "mute");
  assert.equal(calls.at(-1).body.action, "personal-home");
  find("推荐反馈").onclick();
  assert.match(text(), /50%/);
  assert.match(text(), /25%/);
  assert.match(text(), /Song -8/);
  find("学习管理").onclick();
  await find("恢复").onclick();
  assert.equal(model.muted.length, 0);
  assert.equal(calls.at(-2).body.edit, "unmute");
  const previous = calls.length;
  find("重置音乐画像").onclick();
  find("取消").onclick();
  assert.equal(calls.length, previous);
  for (const [label, edit] of [["清除近 7 天学习", "clearWeek"], ["重置音乐画像", "reset"]]) {
    find(label).onclick();
    const confirmed = dialogItems().find(el => el.children.includes("确认" + label));
    await confirmed.onclick();
    assert.equal(calls.at(-2).body.edit, edit);
    assert.equal(calls.at(-2).body.expectedUsername, "alice");
    assert.equal(calls.at(-1).body.action, "personal-home");
  }
});

function deepHome(overrides = {}) {
  const env = learningHome(overrides);
  const { ctx, profile, host, nodes, dialogItems } = env;
  const scene = { enabled: true, label: "工作日 · 下午", days: 4, hint: "你常听 <爵士>" };
  const deep = {
    scene, links: [{ from: "甲", to: "<img src=x>", days: 4 }], feedback: [],
    trends: { current: { total: 9, accepted: 5, skipped: 2, fresh: 3, liked: 1, eligible: 0 }, previous: {} }
  };
  const respond = ctx.respond;
  ctx.respond = body => {
    if (body.action !== "personal-profile") return respond(body);
    if (body.edit === "scene") scene.enabled = body.enabled;
    if (body.edit === "deep") deep.feedback = [{ key: "deep:test", version: 497, label: "反馈 " + body.signal }];
    if (body.edit === "undoDeep") deep.feedback = [];
    return { ...respond(body), deepSupported: true, deep };
  };
  Object.assign(profile, { deepSupported: true, scene });
  const sceneLink = () => nodes(host).find(el => el.className?.includes("personal-scene"));
  const signal = name => dialogItems().find(el => el.dataset.signal === name);
  return { ...env, deep, sceneLink, signal };
}

test("scene changes repaint the home, daily links are text, and each trend uses its own denominator", async () => {
  const { ctx, sceneLink, deep, host, text, find, dialogItems, calls, state, signal } = deepHome();
  await ctx.loadPersonalHome(host);
  assert.equal(sceneLink().children[1].textContent, deep.scene.hint);
  await sceneLink().onclick();
  assert.match(text(), /工作日 · 下午/);
  assert.match(text(), /甲 → <img src=x> 4 天/);
  assert.equal(find("img"), undefined);
  const toggle = () => dialogItems().find(el => el.attrs.role === "switch");
  assert.equal(toggle().attrs["aria-checked"], "true");
  await toggle().onclick();
  assert.equal(toggle().attrs["aria-checked"], "false");
  assert.deepEqual(calls.at(-2).body, {
    action: "personal-profile", op: "library", expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0,
    edit: "scene", enabled: false
  });
  assert.equal(sceneLink(), undefined);
  find("推荐反馈").onclick();
  const trends = text().replace(/\s+/g, " ");
  assert.match(trends, /56% 5 \/ 9 首 待观察/);
  assert.match(trends, /22% 2 \/ 9 首 待观察/);
  assert.match(trends, /7 天内主动重听 待观察 待观察/);
  assert.match(trends, /33% 1 \/ 3 首 待观察/);
  ctx.openSongLearning(song(-1), state);
  assert.equal(signal("sceneMore"), undefined);
  assert.equal(signal("sceneLess"), undefined);
  await find("管理反馈").onclick();
  find("场景偏好").onclick();
  await toggle().onclick();
  assert.ok(sceneLink());
});

test("all song corrections refresh the account snapshot and can be undone with their server version", async () => {
  const { ctx, signal, host, profile, find, text, calls, state, entry, dialogItems } = deepHome();
  await ctx.loadPersonalHome(host);
  const track = { ...profile.mix[0], title: "春 <夜>", artist: "Sample", genre: "爵士" };
  const trigger = element("button");
  trigger.closest = () => null;
  for (const name of ["more", "later", "tired", "lessArtist", "lessStyle", "sceneMore", "sceneLess", "ignorePlay"]) {
    ctx.openPersonalFeedback(track, trigger, state);
    const option = dialogItems().find(el => el.tag === "button" &&
      el.children.some(c => c.textContent === "为什么推荐这首歌"));
    option.onclick();
    assert.match(text(), /春 <夜>.*听过两天/);
    await signal(name).onclick();
    assert.equal(state.dialog, null);
    assert.deepEqual(calls.at(-2).body, {
      op: "library", action: "personal-profile", edit: "deep", signal: name, id: -1, expectedUsername: "alice",
      utcOffset: -new Date().getTimezoneOffset() || 0
    });
    assert.equal(calls.at(-1).body.action, "personal-home");
    await entry().onclick();
    find("学习管理").onclick();
    assert.ok(text().includes("反馈 " + name));
    await find("撤销").onclick();
    assert.deepEqual(calls.at(-2).body, {
      op: "library", action: "personal-profile", edit: "undoDeep", key: "deep:test", version: 497,
      expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0
    });
    assert.equal(find("撤销"), undefined);
    assert.equal(calls.at(-1).body.action, "personal-home");
  }
});

test("deep feedback is isolated across accounts and devices and ignores stale completions or repeated taps", async () => {
  const { ctx, signal, host, state, calls } = deepHome({ central: true, webPlayerMode: false, device: "android-a" });
  await ctx.loadPersonalHome(host);
  ctx.openSongLearning({ id: -1, isLocal: true }, state);
  assert.equal(state.dialog, undefined);
  ctx.openSongLearning({ id: -2, cloudId: -73 }, state);
  let done;
  ctx.respond = () => new Promise(resolve => { done = resolve; });
  const pending = signal("more").onclick();
  await signal("tired").onclick();
  assert.equal(calls.at(-1).body.id, -73);
  assert.equal(calls.at(-1).url, "/api/control");
  assert.equal(calls.length, 2);
  ctx.cloudAccountUsername = "bob";
  const next = ctx.personalAccount();
  done({ ok: true, deepSupported: true, profile: { windows: {} }, deep: {} });
  await pending;
  assert.equal(calls.length, 2);
  assert.equal(state.dialog, null);
  assert.equal(host.children.length, 0);
  assert.equal(next.scene, undefined);
  assert.equal(next.profilePending, undefined);
  assert.equal(state.profilePending, false);
});

test("opening a song directly in the library probes capabilities once and never posts on the first tap", async () => {
  const { ctx, bind, state, calls, dialogItems } = deepHome({ activeView: "library" });
  const { archive } = bind({ ...song(-1), disliked: false, artistMuted: false });
  archive.closest = () => null;
  await archive.onclick();
  assert.equal(state.deepSupported, true);
  assert.ok(dialogItems().some(item => item.textContent === "调整这首歌的推荐"));
  state.dialog.close();
  await archive.onclick();
  assert.deepEqual(calls.map(c => c.body.action), ["personal-home"]);
});

test("deep feedback is absent on older servers and stale undo never overwrites a newer edit", async () => {
  const { ctx, deep, host, entry, sceneLink, calls, state, find, text, profile } = deepHome();
  deep.feedback = [{ label: "少推荐", version: 80, key: "deep:test" }];
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  find("学习管理").onclick();
  const respond = ctx.respond;
  ctx.respond = req => {
    if (req.edit) throw Object.assign(Error("conflict"), { status: 409 });
    return respond(req);
  };
  await find("撤销").onclick();
  assert.match(text(), /其他设备/);
  assert.equal(calls.at(-1).body.version, 80);
  await find("重新加载").onclick();
  assert.equal(calls.filter(c => c.body.edit).length, 1);
  state.dialog.close();
  delete profile.deepSupported;
  await ctx.loadPersonalHome(host);
  assert.equal(sceneLink(), undefined);
  ctx.openSongLearning(profile.mix[0], state);
  assert.equal(state.dialog, null);
  await entry().onclick();
  assert.equal(find("场景偏好").hidden, true);
  find("学习管理").onclick();
  assert.equal(find("撤销"), undefined);
});

test("profile state cannot leak through stale requests, and old servers have no profile entry", async () => {
  const { ctx, host, profile, entry, state } = learningHome();
  profile.learningSupported = false;
  await ctx.loadPersonalHome(host);
  assert.equal(entry(), undefined);
  profile.learningSupported = true;
  await ctx.loadPersonalHome(host, true);
  let finish;
  ctx.respond = () => new Promise(resolve => { finish = resolve; });
  const pending = entry().onclick();
  ctx.webAuthUsername = "bob";
  const next = ctx.personalAccount();
  finish({ ok: true, profile: { windows: {} } });
  await pending;
  assert.equal(state.dialog, null);
  assert.equal(next.profileDialog, undefined);
  assert.equal(next.learning, undefined);
});

function soundHome(overrides) {
  const env = deepHome(overrides);
  const { ctx, profile, state, dialogItems } = env;
  const feature = { bpm: 93, energy: 36, bass: 82, tags: ["音色柔和", "<低频>"] };
  const sound = { analyzed: 4, total: 18, transition: "natural", feedback: [],
    profiles: [{ label: "工作日", tags: ["动态宽广", "节奏舒缓"], days: 3 }] };
  const trigger = { closest() { return null; } };
  Object.assign(profile, { soundSupported: true, sound, seedSound: feature,
    soundGems: [{ ...profile.mix[0], id: -53, recSection: "gems", sound: feature }] });
  const respond = ctx.respond;
  ctx.respond = body => {
    if (body.action !== "personal-profile") return respond(body);
    if (body.edit === "transition") sound.transition = body.mode;
    if (body.edit === "sound") sound.feedback = [{ key: "sound:test", version: 124, label: "反馈 " + body.signal }];
    if (body.edit === "undoSound") sound.feedback = [];
    return { ...respond(body), soundSupported: true, sound };
  };
  const menu = (track = profile.soundGems[0]) => ctx.openPersonalFeedback(track, trigger, state);
  const action = label => dialogItems().find(n => n.tag === "button" && n.children.some(c => c.textContent === label));
  return { ...env, sound, feature, menu, action };
}

test("sound portraits and transitions require capability, server confirmation and the signed-in owner", async () => {
  const { ctx, calls, text, state, find, host, entry, profile, dialogItems } = soundHome({ webAuthIsAdmin: true });
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  find("听感画像").onclick();
  assert.match(text(), /已分析 4 \/ 18 首.*工作日.*3 天.*动态宽广 · 节奏舒缓/);
  assert.equal(find("a").href, "/admin/sound");
  const choice = mode => dialogItems().find(n => n.dataset.transition === mode);
  for (const mode of ["steady", "rise", "relax", "natural"]) {
    await choice(mode).onclick();
    assert.equal(choice(mode).attrs["aria-pressed"], "true");
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", expectedUsername: "alice",
      edit: "transition", mode, utcOffset: -new Date().getTimezoneOffset() || 0 });
    assert.equal(calls.at(-1).body.action, "personal-home");
  }
  ctx.respond = () => ({ ok: true, profile: { windows: {} } });
  await choice("relax").onclick();
  assert.match(text(), /未确认听感偏好/);
  state.dialog.close();
  profile.soundSupported = false;
  ctx.respond = body => body.action === "personal-home" ? profile : { ok: true, profile: { windows: {} } };
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  assert.equal(find("听感画像").hidden, true);
  await assert.rejects(ctx.requestMusicProfile(state, { edit: "transition", mode: "rise" }), /不支持/);
});

test("sound corrections are opt-in and reversible by exact server key and version", async () => {
  const { ctx, calls, text, signal, state, find, host, entry, menu, action, dialogItems, sound } = soundHome();
  await ctx.loadPersonalHome(host);
  for (const name of ["tempo", "tone", "bass", "dynamics", "quiet", "overall", "noisy", "fast", "heavy", "flat", "today"]) {
    menu();
    await action("听感反馈").onclick();
    assert.match(text(), /93 BPM · 音色柔和 · <低频>/);
    assert.equal(dialogItems().filter(el => el.dataset.signal).length, 11);
    await signal(name).onclick();
    assert.equal(state.dialog, null);
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", edit: "sound", signal: name, id: -53,
      expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 });
    await entry().onclick();
    find("听感画像").onclick();
    assert.equal(find("a"), undefined);
    assert.ok(text().includes("反馈 " + name));
    await find("撤销").onclick();
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", edit: "undoSound",
      key: "sound:test", version: 124, expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 });
    assert.equal(find("撤销"), undefined);
  }
  menu();
  await action("听感反馈").onclick();
  await signal("bass").onclick();
  await entry().onclick();
  find("听感画像").onclick();
  const respond = ctx.respond;
  sound.feedback[0] = { key: "sound:test", version: 125, label: "其他设备的低频反馈" };
  ctx.respond = req => {
    if (req.edit === "undoSound") throw Object.assign(Error("conflict"), { status: 409 });
    return respond(req);
  };
  await find("撤销").onclick();
  assert.match(text(), /其他设备已调整反馈/);
  assert.equal(calls.at(-1).body.version, 124);
  await find("重新加载").onclick();
  assert.match(text(), /其他设备的低频反馈/);
  assert.equal(calls.at(-1).body.edit, undefined);
});

test("unmeasured tracks cannot submit audio feedback, and a late analysis never crosses accounts", async () => {
  const { ctx, state, host, text, menu, action, signal, calls, profile, feature } =
    soundHome({ central: true, device: "android-a", webPlayerMode: false });
  await ctx.loadPersonalHome(host);
  const track = { ...song(-1), cloudId: -42 };
  menu(track);
  assert.equal(action("以此歌开台"), undefined);
  profile.seedSound = null;
  await action("听感反馈").onclick();
  assert.equal(calls.at(-1).body.seedId, -42);
  assert.equal(calls.at(-1).url, "/api/control");
  assert.match(text(), /还没有听感分析/);
  assert.equal(signal("tempo"), undefined);
  profile.seedSound = { ...feature, bpm: 0 };
  menu(track);
  await action("听感反馈").onclick();
  assert.doesNotMatch(text(), /BPM/);
  assert.ok(signal("tempo"));
  menu(track);
  let finish;
  ctx.respond = () => new Promise(resolve => { finish = resolve; });
  const reading = action("听感反馈").onclick();
  ctx.cloudAccountUsername = "bob";
  const next = ctx.personalAccount();
  finish(profile);
  await reading;
  assert.equal(next.dialog, undefined);
  assert.equal(state.dialog, null);
  assert.equal(host.children.length, 0);
  assert.ok(calls.every(c => c.body.action === "personal-home"));
});

test("sound discovery supports gems and four seed filters, explains fallback and hides unavailable actions", async () => {
  const { ctx, state, host, nodes, menu, action, calls, profile, dialogItems, plays } = soundHome();
  await ctx.loadPersonalHome(host);
  const pick = nodes(host).find(el => el.tag === "select" && el.className === "personal-playlists");
  assert.ok(pick.children.some(el => el.value === "soundGems"));
  pick.value = "soundGems";
  pick.onchange();
  assert.equal(state.section, "soundGems");
  nodes(host).find(el => el.className === "personal-start").onclick();
  assert.equal(plays.at(-1)[5], "gems");
  assert.equal(plays.at(-1)[0][0].id, -53);
  profile.soundFallback = true;
  ctx.showView = page => assert.equal(page, "home");
  menu();
  action("找听感相似的歌").onclick();
  await ctx.loadPersonalHome(host);
  assert.equal(calls.at(-1).body.soundFilter, "all");
  assert.ok(nodes(host).some(el => el.className === "sound-fallback"));
  for (const filter of ["artist", "fresh", "hifi", "all"]) {
    await nodes(host).find(el => el.dataset.soundFilter === filter).onclick();
    assert.equal(calls.at(-1).body.seedId, -53);
    assert.equal(calls.at(-1).body.section, "fromTrack");
    assert.equal(calls.at(-1).body.soundFilter, filter);
  }
  menu();
  dialogItems().find(el => el.dataset.soundFilter === "artist").onclick();
  await ctx.loadPersonalHome(host);
  assert.equal(calls.at(-1).body.soundFilter, "artist");
  profile.soundSupported = false;
  await ctx.loadPersonalHome(host);
  menu();
  assert.ok(action("从这首歌出发"));
  assert.equal(action("听感反馈"), undefined);
  assert.ok(!nodes(host).some(el => el.value === "soundGems"));
});

function dnaHome(overrides = {}) {
  const app = soundHome(overrides);
  const { ctx, profile, dialogItems } = app;
  const group = { key: "jazz", label: "安静 · 爵士", days: 5, reason: "在晚间主动播放过 <曲目>", signal: "" };
  const dna = { analyzed: 13, total: 19, adaptive: true, exploration: "manual", status: "等待更多反馈",
    groups: [group], feedback: [], longTerm: [{ label: "蓝调", days: 28 }], recent: [{ label: "器乐", days: 4 }],
    weights: [{ key: "timbre", label: "音色", percent: 15, base: 12, samples: 6 }],
    metrics: { starts: 8, quickSkips: 1, sessions: 7, fivePlays: 2, discoveries: 9, newLikes: 3, eligible: 0 } };
  const shelves = ["potential", "missed", "years", "newVoices", "secondChance"];
  const attribution = ["forYou", "gems", "memories", "fromTrack", "rediscover"];
  profile.dnaSupported = true;
  for (const [i, id] of shelves.entries()) {
    profile[id] = [{ ...profile.mix[0], id: -70 - i, recSection: attribution[i], enhanced: { tags: ["温暖", "通透"] } }];
  }
  const respond = ctx.respond;
  ctx.respond = req => {
    if (req.action === "personal-home" && req.section === "dnaGroup") return { ...profile, tracks: profile.potential };
    if (req.action !== "personal-profile") return respond(req);
    if (req.edit === "dnaExploration") dna.exploration = req.mode;
    if (req.edit === "dnaAdaptive") dna.adaptive = req.enabled;
    if (req.edit === "dna") {
      group.signal = req.signal;
      dna.feedback = [{ label: "组合调整 " + req.signal, key: "dna:group:jazz", version: 502 }];
      if (req.signal === "mute") dna.groups = [];
    }
    if (req.edit === "undoDna") { group.signal = ""; dna.feedback = []; dna.groups = [group]; }
    return { ...respond(req), dnaSupported: true, dna };
  };
  const tab = id => dialogItems().find(el => el.dataset.dnaTab === id);
  const vote = signal => dialogItems().find(el => el.dataset.dnaSignal === signal);
  return { ...app, dna, group, shelves, attribution, tab, vote };
}

test("DNA shelves retain the server's legacy listening attribution and display enhanced labels", async () => {
  const { ctx, host, profile, plays, nodes, state, menu, action, text, shelves, attribution } = dnaHome();
  await ctx.loadPersonalHome(host);
  for (const [i, id] of shelves.entries()) {
    nodes(host).find(el => el.dataset.section === id).onclick();
    assert.equal(state.section, id);
    nodes(host).find(el => el.className === "personal-start").onclick();
    assert.equal(plays.at(-1)[5], attribution[i]);
    assert.equal(plays.at(-1)[0][0].id, -70 - i);
  }
  menu(profile.potential[0]);
  action("为什么推荐这首歌").onclick();
  assert.match(text(), /温暖 · 通透/);
});

test("DNA groups explain their evidence and let users reverse each vote, even after a group is hidden", async () => {
  const { ctx, host, entry, text, vote, calls, find, tab } = dnaHome();
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  assert.equal(tab("groups").attrs["aria-pressed"], "true");
  assert.match(text(), /蓝调.*28 天.*器乐.*4 天.*安静 · 爵士.*5 天.*<曲目>/);
  assert.equal(find("img"), undefined);
  for (const signal of ["more", "less", "mute"]) {
    await vote(signal).onclick();
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", edit: "dna", dnaKey: "jazz",
      signal, expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 });
    if (signal === "mute") {
      assert.equal(vote(signal), undefined);
      tab("effects").onclick();
    }
    await find("撤销").onclick();
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", edit: "undoDna",
      key: "dna:group:jazz", version: 502, expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 });
    tab("groups").onclick();
    assert.equal(vote(signal).attrs["aria-pressed"], "false");
  }
});

test("DNA weights, exploration and 30-day effects use server data and separate denominators", async () => {
  const { ctx, host, entry, calls, text, dialogItems, tab } = dnaHome({ isDesktopExclusiveUsbDeck: () => true });
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  tab("weights").onclick();
  assert.match(text(), /等待更多反馈.*音色.*15%.*初始 12% · 6 条记录/);
  const adaptive = () => dialogItems().find(el => el.attrs["aria-label"] === "自动学习推荐权重");
  await adaptive().onclick();
  assert.equal(adaptive().attrs["aria-checked"], "false");
  assert.equal(calls.at(-2).body.edit, "dnaAdaptive");
  assert.equal(calls.at(-2).body.enabled, false);
  const modeButton = mode => dialogItems().find(el => el.dataset.exploration === mode);
  for (const mode of ["auto", "steady", "curious", "manual"]) {
    await modeButton(mode).onclick();
    assert.equal(modeButton(mode).attrs["aria-pressed"], "true");
    assert.deepEqual(calls.at(-2).body, { op: "library", action: "personal-profile", edit: "dnaExploration",
      mode, hiFi: true, expectedUsername: "alice", utcOffset: -new Date().getTimezoneOffset() || 0 });
  }
  tab("effects").onclick();
  assert.match(text(), /13% 1 \/ 8 首.*29% 2 \/ 7 场.*33% 3 \/ 9 首.*待观察/);
});

test("group playback uses the current server and discards a late selection after an account change", async () => {
  const { ctx, host, entry, find, state, plays, calls, profile } = dnaHome({ central: true, webPlayerMode: false, device: "android-a" });
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  assert.equal(find("开电台"), undefined);
  await find("播放组合").onclick();
  assert.equal(plays[0][0][0].fromCloud, true);
  assert.equal(plays[0][5], "forYou");
  assert.equal(state.section, "mix");
  assert.equal(calls.at(-1).body.dnaKey, "jazz");
  assert.equal(calls.at(-1).body.section, "dnaGroup");
  assert.ok(calls.every(c => c.url === "/api/control" && c.body.expectedUsername === "alice"));
  await entry().onclick();
  let finish;
  ctx.respond = () => new Promise(resolve => { finish = resolve; });
  const pending = find("播放组合").onclick();
  await find("播放组合").onclick();
  ctx.cloudAccountUsername = "bob";
  const next = ctx.personalAccount();
  finish({ ...profile, tracks: profile.potential });
  await pending;
  assert.equal(plays.length, 1);
  assert.equal(state.dialog, null);
  assert.equal(next.dnaSupported, undefined);
  assert.equal(host.children.length, 0);
});

test("an older or downgraded server retains the taste profile and never receives unsupported DNA edits", async () => {
  const { ctx, state, host, entry, nodes, profile, find, dialogItems } = dnaHome();
  profile.dnaSupported = false;
  await ctx.loadPersonalHome(host);
  await entry().onclick();
  assert.equal(find("听歌口味").attrs["aria-pressed"], "true");
  assert.ok(!nodes(host).some(el => el.value === "potential"));
  assert.ok(!dialogItems().some(el => el.dataset.dnaTab));
  await assert.rejects(ctx.requestMusicProfile(state, { edit: "dnaAdaptive", enabled: false }), /不支持/);
});

test("smart ratios are opt-in and reversible, and a seeded discovery uses the selected track", async () => {
  const { ctx, host, calls, state, profile } = learningHome({ isDesktopExclusiveUsbDeck: () => true });
  await ctx.loadPersonalHome(host);
  assert.equal(calls[0].body.hiFi, true);
  await ctx.updatePersonalTuning(state, 0, { tuning: { ...profile.tuning, smartMix: true } });
  assert.equal(calls.at(-2).body.tuning.smartMix, true);
  assert.equal(state.tuning.smartMix, true);
  await ctx.updatePersonalTuning(state, 1, { tuning: { ...profile.tuning, smartMix: false } });
  assert.equal(calls.at(-2).body.tuning.smartMix, false);
  assert.equal(calls.at(-2).body.expectedVersion, 1);
  assert.equal(state.tuning.smartMix, false);
  ctx.lastState = { nowPlaying: song(-21) };
  const head = host.children[0];
  assert.equal(head.children[0].children[0].dataset.section, "now");
  const picker = head.children[2];
  picker.value = "fromTrack";
  await picker.onchange();
  assert.equal(calls.at(-1).body.seedId, -21);
  assert.equal(calls.at(-1).body.section, "fromTrack");
  assert.equal(state.section, "fromTrack");
});

test("only recommendations in the viewport are reported once per batch, never while hidden or paused", async () => {
  let observer, notify, fire;
  class Viewport {
    constructor(fn) { observer = this; notify = fn; this.targets = []; }
    observe(row) { this.targets.push(row); }
    disconnect() { this.targets.length = 0; }
  }
  const { ctx, calls, host, state } = learningHome({
    IntersectionObserver: Viewport,
    setTimeout(fn) { fire = fn; return 1; }, clearTimeout() { fire = null; }
  });
  ctx.document.removeEventListener = () => {};
  await ctx.loadPersonalHome(host);
  assert.equal(observer.targets.length, 2);
  const see = () => notify(observer.targets.map((target, i) => ({ target, isIntersecting: true, intersectionRatio: i ? .3 : 1 })));
  ctx.document.hidden = true;
  see();
  assert.equal(fire, null);
  ctx.document.hidden = false;
  state.tuning.pauseUntil = 4099686000;
  see(); fire();
  assert.equal(calls.length, 1);
  state.tuning.pauseUntil = 0;
  see(); fire(); see(); fire();
  assert.equal(calls.length, 2);
  assert.deepEqual(calls[1].body, {
    op: "library", action: "personal-seen", section: "mix", batchId: "batch-7", ids: [-1], expectedUsername: "alice"
  });
  ctx.webAuthUsername = "bob";
  ctx.personalAccount();
  assert.equal(observer.targets.length, 0);
});

function radioHome(mode = "smart", version = 1) {
  return { ...snapshot(), learningSupported: true, radioSupported: true, radio: { mode, version } };
}
const radioSong = id => ({ ...song(id), recSection: "radio", recBatch: "batch_1", recBucket: "explore" });
const radioBatch = (mode = "smart", ids = [-20, -21, -22, -23, -24, -25]) =>
  ({ ok: true, mode, tracks: ids.map(radioSong), batchId: "batch_1" });
const idleRadio = () => ({ queue: [song(-1), song(-2), song(-3)], revision: 8, rawIndex: 1, index: 1,
  username: "alice", nowPlaying: song(-2), radioMode: "", radioSession: "", playing: true });
const activeRadio = () => ({ ...idleRadio(), queue: radioBatch().tracks, index: 0, rawIndex: 0,
  nowPlaying: radioSong(-20), radioSession: "active", radioMode: "smart" });
async function station(lastState = idleRadio(), overrides = {}) {
  const app = player({ lastState, prepareWebSkip: () => null, webRecommendation: t => !!t.recBatch,
    listenUuid: () => "local_slot", ...overrides });
  const { ctx } = app;
  ctx.invalidateRemoteCacheGroup = () => {};
  ctx.renderPlayback = s => { ctx.lastState = s; ctx.syncRadioPlayback(s); };
  ctx.respond = () => radioHome();
  const host = element("section");
  await ctx.loadPersonalHome(host);
  const account = ctx.personalAccount();
  return { ...app, account, host, radio: account.radio };
}

test("radio is absent on old servers and controllers, with one local start action and seven folded modes", async () => {
  const paired = await station(idleRadio(), { central: true, device: "other", webPlayerMode: false });
  assert.equal(paired.account.radio, undefined);
  assert.equal(paired.host.children.length, 3);
  const { ctx, host, account, radio } = await station();
  assert.equal(host.children[0], radio.panel);
  assert.equal(radio.panel.children.length, 1);
  const [start,, picker] = radio.panel.children[0].children;
  assert.equal(start.children[0], "播放懂我电台");
  picker.onclick();
  assert.equal(radio.panel.children[1].children.length, 7);
  ctx.respond = snapshot;
  await ctx.loadPersonalHome(host);
  assert.equal(account.radio, null);
  assert.equal(host.children.length, 3);
});

test("radio default edits carry owner/version, survive stale reads and refresh on conflict", async () => {
  const { account, radio, ctx, calls } = await station();
  ctx.respond = b => radioHome(b.mode, 7);
  await ctx.saveRadioDefault(account, "night");
  const body = calls.at(-1).body;
  assert.equal(body.action, "personal-radio");
  assert.equal(body.edit, "default");
  assert.equal(body.expectedUsername, "alice");
  assert.equal(body.expectedVersion, 1);
  assert.equal(radio.pref.mode, "night");
  assert.equal(radio.run, null);
  ctx.syncPersonalRadio(account, radioHome("smart", 3));
  assert.equal(radio.pref.mode, "night");
  ctx.respond = b => {
    if (b.edit === "default") throw Object.assign(Error("changed"), { status: 409 });
    return radioHome("classical", 8);
  };
  await ctx.saveRadioDefault(account, "gems");
  assert.equal(calls.at(-1).body.action, "personal-home");
  assert.equal(radio.pref.mode, "classical");
});

test("start binds the batch and complete movements to one queue revision and local session", async () => {
  const { ctx, calls, radio } = await station();
  const batch = radioBatch();
  batch.tracks[0].radioWork = batch.tracks[1].radioWork = "a.work";
  ctx.respond = body => body.edit === "queue" ? { ...activeRadio(), radioSession: body.radioSession } : batch;
  const start = radio.panel.children[0].children[0];
  await Promise.all([start.onclick(), start.onclick()]);
  assert.equal(calls.length, 3);
  const [, fetch, commit] = calls.map(c => c.body);
  assert.deepEqual(fetch.excludeIds.sort(), [-2, -3]);
  assert.equal(fetch.seedId, -2);
  assert.equal(fetch.transitionId, undefined);
  assert.equal(fetch.soundSeedId, undefined);
  assert.equal(fetch.utcOffset, -new Date().getTimezoneOffset() || 0);
  assert.equal(commit.operation, "start");
  assert.equal(commit.expectedTrackId, -2);
  assert.equal(commit.expectedIndex, 1);
  assert.equal(commit.revision, 8);
  assert.equal(commit.radioSession, "local_slot");
  assert.equal(commit.tracks[0].radioWork, commit.tracks[1].radioWork);
  assert.equal(commit.tracks[0].recSection, "radio");
  assert.equal(commit.tracks[0].reason, "听过两天");
  assert.equal(radio.run.id, "local_slot");
  assert.ok(calls.every(c => c.url === "/api/control" && c.body.expectedUsername === "alice"));
});

test("the original sound seed survives steering and refills, explicit station changes clear it", async () => {
  const { ctx, account, radio, calls } = await station();
  account.soundSupported = true;
  const s = { ...activeRadio(), queue: [radioSong(-20), song(-7), { ...radioSong(-26), radioSession: "local_slot" }] };
  ctx.respond = body => body.edit === "queue" ? { ...s, revision: ++s.revision, radioSession: body.radioSession,
    radioMode: body.mode } : radioBatch(body.mode);
  await ctx.startSeededRadio(account, { soundSeedId: -11 });
  assert.equal(radio.run.soundSeedId, -11);
  assert.equal(calls.at(-2).body.transitionId, -2);
  assert.equal(calls.at(-2).body.soundSeedId, -11);
  assert.equal(calls.at(-1).body.operation, "start");
  assert.equal(calls.at(-1).body.soundSeedId, undefined);
  await ctx.requestRadio(account, "fill", "smart");
  assert.equal(calls.at(-2).body.transitionId, -26);
  assert.equal(calls.at(-2).body.soundSeedId, -11);
  assert.equal(calls.at(-2).body.seedId, -20);
  await ctx.requestRadio(account, "replace", "smart", "more");
  assert.equal(calls.at(-2).body.transitionId, -7);
  assert.equal(calls.at(-2).body.soundSeedId, -11);
  await ctx.requestRadio(account, "replace", "smart");
  assert.equal(calls.at(-2).body.soundSeedId, undefined);
  assert.equal(radio.run.soundSeedId, 0);
  await ctx.startSeededRadio(account, { soundSeedId: -15 });
  assert.equal(radio.run.soundSeedId, -15);
  await ctx.requestRadio(account, "replace", "gems");
  assert.equal(calls.at(-2).body.soundSeedId, undefined);
  assert.equal(radio.run.soundSeedId, 0);
});

test("a slim queue resolves its transition from pending pages and protects an unfinished work", async () => {
  const s = activeRadio();
  const { ctx } = await station(s);
  const opening = { ...s.nowPlaying, radioWork: "A", radioSession: s.radioSession };
  const list = [song(-34), { ...opening, id: -43 }, { ...opening, id: -55, radioWork: "B" }];
  ctx.call = async () => ({ revision: s.revision, offset: 1, items: list });
  const fields = {};
  const slim = { ...s, queueTotal: 4, queue: [opening], nowPlaying: opening };
  const ids = await ctx.radioExclusions(slim, null, () => true, true, "replace", fields);
  assert.deepEqual(Array.from(ids), [-43, -34, -20]);
  assert.equal(fields.transitionId, -43);
  await ctx.radioExclusions(slim, null, () => true, false, "fill", fields);
  assert.equal(fields.transitionId, -55);
});

test("combination radio keeps its group during fills, but never reuses the previous sound or station seed", async () => {
  const { ctx, account, radio, calls } = await station();
  account.dnaSupported = account.soundSupported = true;
  const s = activeRadio();
  ctx.respond = body => body.edit === "queue" ? { ...s, revision: ++s.revision, radioSession: body.radioSession,
    radioMode: body.mode } : radioBatch(body.mode);
  await ctx.startSeededRadio(account, { soundSeedId: -11 });
  await ctx.startSeededRadio(account, { dnaKey: "jazz" });
  assert.equal(calls.at(-2).body.dnaKey, "jazz");
  assert.equal(calls.at(-2).body.soundSeedId, undefined);
  assert.equal(radio.run.soundSeedId, 0);
  await ctx.requestRadio(account, "fill", "smart");
  assert.equal(calls.at(-2).body.dnaKey, "jazz");
  assert.equal(calls.at(-2).body.transitionId, -25);
  await ctx.requestRadio(account, "replace", "smart", "more");
  assert.equal(calls.at(-2).body.dnaKey, "jazz");
  await ctx.requestRadio(account, "replace", "smart");
  assert.equal(calls.at(-2).body.dnaKey, undefined);
  assert.equal(radio.run.dnaKey, "");
});

test("pending radio work cannot overwrite an edited queue, a changed account or a newer stop", async () => {
  for (const change of ["queue", "account", "stop"]) {
    const { ctx, account, radio, calls } = await station(activeRadio());
    let release;
    ctx.respond = b => b.edit === "queue" ? idleRadio() : new Promise(resolve => { release = resolve; });
    const old = ctx.requestRadio(account, "replace", "smart", "more");
    await new Promise(setImmediate);
    assert.ok(release);
    if (change === "queue") ctx.lastState.revision++;
    if (change === "account") ctx.webAuthUsername = "bob";
    if (change === "stop") await ctx.requestRadio(account, "stop", "smart");
    release(radioBatch());
    await old;
    const commits = calls.map(c => c.body).filter(b => b.edit === "queue");
    assert.deepEqual(commits.map(b => b.operation), change === "stop" ? ["stop"] : []);
    if (change === "stop") assert.equal(radio.run, null);
    if (change === "account") assert.equal(ctx.personalAccount().radio, undefined);
  }
});

test("a transport change ahead of a queued commit wins even if generation finished first", async () => {
  const { ctx, calls, account } = await station();
  let release;
  const manual = ctx.withPlaybackCommand(() => new Promise(resolve => {
    release = () => { ctx.lastState.revision++; resolve(); };
  }));
  ctx.respond = () => radioBatch();
  const radio = ctx.requestRadio(account, "start", "smart");
  await new Promise(setImmediate);
  release();
  await Promise.all([manual, radio]);
  assert.equal(calls.length, 2);
  assert.ok(calls.every(c => !c.body.edit));
});

test("stale radio receipts never redraw after logout, including a replacement cookie session", async () => {
  const { ctx, account } = await station();
  let release;
  ctx.respond = b => b.edit === "queue" ? new Promise(resolve => { release = resolve; }) : radioBatch();
  const saving = ctx.requestRadio(account, "start", "smart");
  await new Promise(setImmediate);
  ctx.webAuthUsername = "bob";
  release({ ...activeRadio(), radioSession: "local_slot" });
  await saving;
  assert.equal(ctx.lastState.radioSession, "");
  assert.equal(ctx.personalAccount().username, "bob");
});

test("three remaining triggers just one fill and an empty response never causes a request loop", async () => {
  const { ctx, calls, radio } = await station(activeRadio());
  ctx.respond = () => radioBatch("smart", []);
  const state = ctx.lastState;
  state.index = state.rawIndex = 1;
  ctx.syncRadioPlayback(state);
  assert.equal(calls.length, 1);
  state.index = state.rawIndex = 2;
  state.nowPlaying = state.queue[2];
  for (let i = 0; i < 4; ++i) ctx.syncRadioPlayback(state);
  await new Promise(setImmediate);
  assert.equal(calls.length, 2);
  assert.equal(radio.run.exhausted, true);
  assert.ok(calls[1].body.excludeIds.includes(-25));
  state.index = state.rawIndex = 3;
  ctx.syncRadioPlayback(state);
  await new Promise(setImmediate);
  assert.equal(calls.length, 2);
});

test("a playing session uses true short skips, not valid listens, and sends confirmed hearts and manual replays", async () => {
  const { ctx, calls, account, radio } = await station(activeRadio());
  let active = {};
  const hear = (trackId, playedMs, intent, endReason, durationMs = 180000) => {
    active.radioSession = "active";
    ctx.noteRadioListen(active, { trackId, playedMs, durationMs, intent, endReason });
    if (endReason) active = {};
  };
  hear(-20, 1100, "auto", "skip");
  hear(-21, 10000, "auto", "skip", 20000);
  assert.equal(radio.run.streak, 0);
  hear(-22, 7000, "replay");
  hear(-22, 29000, "replay", "skip");
  hear(-23, 800, "auto", "skip");
  ctx.noteRadioFavorite(account, -24, true);
  ctx.respond = b => b.edit === "queue" ? { ...activeRadio(), revision: 9 } : radioBatch();
  ctx.syncRadioPlayback(ctx.lastState);
  await new Promise(setImmediate);
  assert.equal(calls[1].body.steer, "switch");
  assert.deepEqual(calls[1].body.recentIds, [-21,-22]);
  assert.deepEqual(calls[1].body.skipIds, [-20,-22,-23]);
  assert.deepEqual(calls[1].body.boostIds, [-22,-24]);
  assert.equal(calls[2].body.operation, "replace");
  ctx.syncRadioPlayback(ctx.lastState);
  assert.equal(calls.length, 3);
  account.tuning = { pauseUntil: 2100000000 };
  hear(-25, 550, "auto", "skip");
  ctx.noteRadioFavorite(account, -25, true);
  await ctx.requestRadio(account, "replace", "smart", "explore");
  const payload = calls.at(-2).body;
  assert.equal(payload.steer, "explore");
  for (const key of ["skipIds", "recentIds", "boostIds"]) assert.equal(payload[key], undefined);
  assert.ok(!radio.run.skip.includes(-25));
});

test("pausing learning and synchronized profile resets discard temporary votes and cancel pending recommendations", async () => {
  const { ctx, account, radio, calls } = await station(activeRadio());
  const tuning = { familiar: 60, rediscover: 20, explore: 20, fatigue: "balanced", taste: "balanced", pauseUntil: 0, version: 4 };
  ctx.syncPersonalRadio(account, { ...radioHome(), learningResetVersion: 0 });
  for (const action of ["reset", "pause"]) {
    const run = radio.run;
    Object.assign(run, { recent: [-19], skip: [-21], boost: [-18], streak: 1 });
    let release;
    ctx.respond = () => new Promise(resolve => { release = resolve; });
    const pending = ctx.requestRadio(account, "replace", "night");
    await new Promise(setImmediate);
    if (action === "pause") ctx.syncPersonalTuning(account, { ...tuning, pauseUntil: 2100000000 });
    else ctx.syncPersonalRadio(account, { ...radioHome(), learningResetVersion: 82 });
    release(radioBatch("night"));
    await pending;
    assert.deepEqual([...run.recent, ...run.skip, ...run.boost], []);
    assert.equal(run.streak, 0);
    assert.equal(run.mode, "smart");
    assert.equal(radio.job, null);
  }
  assert.ok(calls.every(c => !c.body.edit));
});

test("an empty station never clears music for a manual switch, but an explicit block can prune the automatic tail", async () => {
  const s = activeRadio();
  s.queue = s.queue.map(t => ({ ...t, radioSession: "active" }));
  s.queue.splice(1, 0, song(-444));
  const { ctx, account, radio, calls } = await station(s);
  ctx.respond = b => b.edit === "queue" ? { ...s, revision: 9, queue: s.queue.slice(0, 2) } : radioBatch(b.mode, []);
  await ctx.requestRadio(account, "replace", "night");
  assert.equal(calls.length, 2);
  assert.equal(ctx.lastState, s);
  ctx.checkRadioFilters(account, { ...radioHome(), dislikedIds: [-22] });
  ctx.syncRadioPlayback(s);
  await new Promise(setImmediate);
  assert.equal(calls[3].body.operation, "replace");
  assert.deepEqual(calls[3].body.tracks, []);
  assert.deepEqual(calls[2].body.excludeIds, [-444, -20]);
  assert.equal(radio.run.exhausted, true);
  assert.equal(ctx.lastState.queue[1].id, -444);
});

test("a slim receiver loads missing pending IDs and never includes another output's tracks", async () => {
  const s = activeRadio();
  const { ctx } = await station(s);
  const list = [song(-43), song(99), song(-44)];
  ctx.call = async (op, args) => {
    assert.equal(op, "queue");
    assert.equal(args.offset, 1);
    return { revision: s.revision, offset: args.offset, items: list };
  };
  const ids = await ctx.radioExclusions({ ...s, queueTotal: 4, queue: [s.nowPlaying] }, null, () => true);
  assert.deepEqual(Array.from(ids), [-44,-43,-20]);
  ctx.call = async () => ({ revision: 128, offset: 1, items: list });
  await assert.rejects(ctx.radioExclusions({ ...s, queueTotal: 4, queue: [s.nowPlaying] }, null, () => true), /队列/);
});
