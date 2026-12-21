const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");

// Run the real router and library transitions without starting the audio engine.
function browser(hash = "#/library?tab=classical", storage = new Map()) {
  const noop = () => {};
  const nodes = new Map();
  const $ = id => {
    if (!nodes.has(id)) nodes.set(id, {
      value: "", remove: noop, style: {}, dataset: {}, classList: { add: noop, remove: noop },
      addEventListener: noop, setAttribute: noop, replaceChildren: noop, querySelector: noop
    });
    return nodes.get(id);
  };
  const window = { scrollY: 0, scrollTo({ top }) { this.scrollY = top; }, addEventListener(name, fn) { this[name] = fn; } };
  const entries = [{ hash, state: null }];
  let index = 0;
  const location = { get hash() { return entries[index].hash; } };
  const history = {
    get state() { return entries[index].state; },
    get length() { return entries.length; },
    replaceState(state, _, hash = location.hash) { entries[index] = { hash, state }; },
    pushState(state, _, hash) { entries.splice(++index, Infinity, { hash, state }); },
    back() { assert.ok(index > 0); index--; window.hashchange(); },
    forward() { assert.ok(index + 1 < entries.length); index++; window.hashchange(); }
  };
  const context = vm.createContext({
    URLSearchParams, clearTimeout, window, history, location, $, requestAnimationFrame: fn => fn(),
    localStorage: { getItem: k => storage.get(k), setItem: (k, v) => storage.set(k, v) },
    document: { body: $("body"), documentElement: {}, querySelectorAll: () => [], querySelector: $, addEventListener: noop },
    activeView: "player", libraryTab: "local", localSubCat: "songs", libraryRevision: 0, libraryNext: -1,
    fileCurrentRoot: "", fileCurrentPath: "", dlFilter: "all", dlGrouped: true, currentPlaylist: "",
    currentCollection: null, currentGroup: null, currentDetail: null, currentDetailTracks: [], detailStack: [],
    unifiedPage: false, cloudScopeActive: () => false, sharedCode: "", isLyricsViewStage: false, webPlayerMode: false, libraryOffset: 0,
    pollFill: noop, renderAiMoodRadioChips: noop, hideLibraryAiBanner: noop, isStreamingServerMode: noop,
    getArtworkUrl: noop, applyArtwork: noop, toast: msg => assert.fail(msg),
    call: async (_, req) => ({ title: req.albumKey, tracks: [{ id: 42, duration: 120 }] })
  });
  const run = code => vm.runInContext(code, context);
  context.classicalReleases = require("../../classical/releases.json");
  for (const file of ["04-router.js", "10-library.js", "45-classical-releases.js", "46-cloud-playlists.js"]) run(readFileSync(join(__dirname, "../src", file), "utf8"));
  context.syncLocalFacetBar = context.renderClassicalAlbumTracks = context.renderClassicalWebZone = noop;
  run("applyRouteFromHash(location.hash)");
  return { run, window, history, location, storage, $, context };
}

test("catalogue → work → album, back and forward restore the exact filter, query and list offset", async () => {
  const b = browser();
  const { run, window, location, history, context } = b;
  b.$("librarySearchInput").value = "Op. 73 & 5 + 中文";
  await run('Object.assign(classicalWebState, { tab:"works", composerKey:"贝多芬", era:"古典", form:"协奏曲", label:"A&B", hiRes:true, multiOnly:true, focusOpen:true, sort:"versions" }); loadLibrary()');
  const catalogue = location.hash;
  window.scrollY = 1340;
  await run('classicalWebState.workKey = "w#2?"; loadLibrary()');
  assert.equal(window.scrollY, 0);
  await run('openClassicalAlbumDetail({key:"录音 #1"})');
  const album = location.hash;
  assert.equal(context.currentDetailTracks[0].id, 42);
  run("goBackDetail()");
  assert.equal(run("classicalWebState.workKey"), "w#2?");
  assert.equal(context.currentDetail, null);
  run('backFromClassicalDetail("work")');
  await new Promise(setImmediate);
  assert.equal(window.scrollY, 1340);
  assert.equal(location.hash, catalogue);
  assert.equal(run('buildRouteHash("library")'), catalogue);
  assert.equal(b.$("librarySearchInput").value, "Op. 73 & 5 + 中文");
  history.forward();
  history.forward();
  await new Promise(setImmediate);
  assert.equal(location.hash, album);
  assert.equal(context.currentDetail.data.title, "录音 #1");
  assert.equal(history.length, 4);
});

test("pasted album and work URLs have an in-app parent even without browser history", async () => {
  const b = browser("#/library?tab=classical&albumKey=dg&performerKey=chef&workKey=w1&sort=duration");
  await new Promise(setImmediate);
  assert.equal(b.context.currentDetail.data.title, "dg");
  b.run("goBackDetail()");
  assert.equal(b.location.hash, "#/library?tab=classical&sub=works&performerKey=chef&workKey=w1&sort=duration");
  b.run('backFromClassicalDetail("work")');
  assert.equal(b.location.hash, "#/library?tab=classical&sub=works&performerKey=chef&sort=duration");
  assert.equal(b.history.length, 1);
});

test("startup snapshots preserve role and initial, omitted fields clear stale state", async () => {
  const b = browser("#/library?tab=classical&sub=performers&role=conductor&sort=bogus");
  assert.equal(b.run("classicalWebState.sort"), "");
  await b.run('classicalWebState = {tab:"composers",alpha:"B"}; loadLibrary()');
  const restored = browser("", b.storage);
  assert.equal(restored.location.hash, "#/library?tab=classical&alpha=B");
  b.history.back();
  assert.equal(b.run("classicalWebState.role"), "conductor");
  assert.equal(b.run("classicalWebState.alpha"), "");
  b.run('applyRouteFromHash("#/library?tab=classical")');
  assert.equal(b.run('buildRouteHash("library")'), "#/library?tab=classical");
});

test("late album responses cannot restore tracks after returning to the directory", async () => {
  const b = browser();
  let resolve;
  b.context.call = () => new Promise(r => { resolve = r; });
  const pending = b.run('openClassicalAlbumDetail({key:"late"})');
  b.run("goBackDetail()");
  resolve({ title: "late", tracks: [{ id: 1 }] });
  await pending;
  assert.equal(b.context.currentDetail, null);
  assert.equal(b.context.currentDetailTracks.length, 0);
  assert.equal(b.location.hash, "#/library?tab=classical");
});

test("a copied spotlight link returns to the composer landing page", async () => {
  const original = browser();
  await original.run('classicalWebState.workKey = "spotlight"; loadLibrary()');
  const copied = browser(original.location.hash);
  copied.run('backFromClassicalDetail("work")');
  assert.equal(copied.location.hash, "#/library?tab=classical");
});

test("guide → recording → back preserves search, collection status, composer and scroll", async () => {
  const path = "#/library?tab=classical&sub=guide&composerKey=mozart&guideScope=owned&q=KV+467";
  const b = browser(path);
  assert.equal(b.run("classicalWebState.tab"), "guide");
  b.window.scrollY = 930;
  await b.run('classicalWebState.workKey="mozart::cat:k467";loadLibrary()');
  b.run('backFromClassicalDetail("work")');
  await new Promise(setImmediate);
  assert.equal(b.location.hash, path);
  assert.equal(b.window.scrollY, 930);
  assert.equal(b.run("classicalWebState.guideScope"), "owned");
});

test("cycle and selected performance survive reload, pasted links have a working parent", () => {
  const url = "#/library?tab=classical&sub=guide&workKey=vivaldi%3A%3Acat%3Aop8no4&cycleKey=four-seasons&recordingStart=-123";
  const b = browser(url);
  assert.equal(b.run("classicalWebState.recordingStart"), "-123");
  b.run('backFromClassicalDetail("work")');
  assert.equal(b.location.hash, "#/library?tab=classical&sub=guide&cycleKey=four-seasons");
  b.run('backFromClassicalDetail("cycle")');
  assert.equal(b.location.hash, "#/library?tab=classical&sub=guide");
  assert.equal(b.history.length, 1);
});

test("the expanded gallery and filters on shared recordings survive work navigation", async () => {
  const b = browser("#/library?tab=classical&gallery=1");
  assert.equal(b.run("classicalWebState.galleryOpen"), true);
  const url = "#/library?tab=classical&sub=works&performerKey=chef&partnerKey=orchestra&repertoireKey=bach";
  const page = browser(url);
  await page.run('classicalWebState.workKey="bach::cat:bwv988"; loadLibrary()');
  page.run('backFromClassicalDetail("work")');
  assert.equal(page.location.hash, url);
});

test("label and recording decade survive a deep link", () => {
  const {run} = browser("#/library?tab=classical&sub=labels&discLabel=Sony&discDecade=1980");
  assert.equal(run("classicalWebState.tab"), "labels");
  assert.equal(run("classicalWebState.discLabel"), "Sony");
  assert.equal(run("classicalWebState.discDecade"), "1980");
});

test("recording periods distinguish spans, separate sessions and unverified tags", () => {
  const {run} = browser();
  assert.equal(run("discDecades('1955、1981').join()"), "1950,1980");
  assert.equal(run("discDecades('1966–1979').join()"), "1960,1970");
  assert.equal(run("discDecades().join()"), "unknown");
  assert.equal(run("recordingDateText({releaseId:'unknown', year:'2014'})"), "标签年份 2014");
  assert.equal(run("recordingDateText({releaseId:classicalReleases.find(d=>d.recorded==='1961–1962').id, year:'2014'})"), "专辑录音 1961–1962 · 标签年份 2014");
  assert.equal(run("discIndex.size"), run("classicalReleases.length"));
});
