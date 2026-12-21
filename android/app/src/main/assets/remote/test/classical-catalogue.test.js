const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");

const source = readFileSync(join(__dirname, "../src/39-classical-catalogue.js"), "utf8");
const dom = {};
const ctx = vm.createContext({ composerGuide: require("../../classical/guide.json").composers, $: id => dom[id] ||= {}, URLSearchParams });
vm.runInContext(source, ctx);
for (const name of ["38-classical-compare", "40-classical-guide"])
  vm.runInContext(readFileSync(join(__dirname, "../src/" + name + ".js"), "utf8"), ctx);

test("compact playback resolves exact recording, never falls through to a sibling on the same release", async () => {
  const first = { recordingKey: "album\0cycle1", albumKey: "album", tracks: [{ id: 1 }] };
  const second = { recordingKey: "album\0cycle2", albumKey: "album", tracks: Array.from({length: 90}, (_, i) => ({id: i + 2})) };
  const detail = { performances: [first, second] };
  const work = { key: "work", primaryAlbumKey: "album", recordingKey: second.recordingKey };
  const button = { setAttribute() {}, removeAttribute() {} };
  let count = 0;
  ctx.call = async (_, query) => {
    assert.equal(query.workKey, "work");
    count++;
    return detail;
  };
  ctx.playTracks = (tracks, shuffle, offset) => {
    assert.equal(tracks, second.tracks);
    assert.equal(shuffle, false);
    assert.equal(offset, 0);
  };
  await Promise.all([1, 2].map(() => ctx.playClassicalWork(button, () => work)));
  assert.equal(count, 1);
  assert.equal(button.disabled, false);
  assert.equal(ctx.classicalRecordingTracks(work, {performances: [first]}).length, 0);
  assert.equal(ctx.classicalRecordingTracks({}, detail), first.tracks);
});

test("sorts summaries without mutating cached results and keeps unknown durations last", () => {
  const missing = {title:"No. 11", duration:0, versionCount:1, preferredAlbumKey:"a"};
  const long = {title:"No. 9", duration:3000, versionCount:3};
  const short = {title:"No. 10", duration:1500, versionCount:2};
  const works = [missing, long, short];
  assert.equal(ctx.orderedClassicalWorks(works, "duration")[0], short);
  assert.equal(ctx.orderedClassicalWorks(works, "duration")[2], missing);
  assert.equal(ctx.orderedClassicalWorks(works, "title")[0], long);
  assert.equal(ctx.orderedClassicalWorks(works, "versions")[0], long);
  assert.equal(ctx.orderedClassicalWorks([long, missing], "preferred")[0], missing);
  assert.equal(works[0], missing);
});

test("now playing links back to the canonical work and clears on non-classical tracks", () => {
  ctx.restoreClassicalRoute = params => ctx.params = params;
  ctx.showView = view => ctx.view = view;
  ctx.renderClassicalStage({workKey:"bwv988", workTitle:"Goldberg", composer:"Bach", composerKey:"bach",
    movementIndex:2, movementCount:32, movementLabel:"Variation 1", versionCount:6}, "title");
  assert.equal(dom.trackTitle.textContent, "Goldberg");
  assert.equal(dom.stageMovement.textContent, "2 / 32 · Variation 1");
  dom.stageVersions.onclick();
  assert.equal(ctx.params.get("workKey"), "bwv988");
  assert.equal(ctx.view, "library");
  dom.stageComposer.onclick();
  assert.equal(ctx.params.get("composerKey"), "bach");
  ctx.renderClassicalStage(null, "未播放");
  assert.equal(dom.trackTitle.textContent, "未播放");
  assert.ok(dom.stageComposer.hidden && dom.stageMovement.hidden && dom.stageVersions.hidden);
});

test("stage uses score numbering for an excerpt, and identifies uncertain positions as tracks", () => {
  const track = { workKey: "beethoven::cat:op67", workTitle: "Symphony No. 5", movementCount: 3,
    movementIndex: 1, title: "2. Andante con moto", movementLabel: "稍快的行板" };
  ctx.renderClassicalStage(track);
  assert.equal(dom.stageMovement.textContent, "2 / 4 · 稍快的行板");
  ctx.renderClassicalStage({ ...track, title: "Andante con moto" });
  assert.equal(dom.stageMovement.textContent, "音轨 1 / 3 · 稍快的行板");
});
