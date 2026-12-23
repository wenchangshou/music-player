const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const guide = require("../../classical/guide.json");
const source = ["38-classical-compare", "40-classical-guide", "41-classical-recordings"]
  .map(file => fs.readFileSync(path.join(__dirname, "../src/" + file + ".js"), "utf8")).join("\n");
function renderer(call) {
  const ctx = vm.createContext({ composerGuide: guide.composers, guideCycles: guide.cycles, call });
  vm.runInContext(source, ctx);
  return ctx;
}
const cycle = guide.cycles.find(c => c.key === "four-seasons");
const render = renderer();

function edition(tag, start, byOpus = false) {
  return cycle.parts.map(({ code }, i) => {
    const ids = [1, 2, 3].map(n => start + i * 3 + n);
    const opus = "Op. 8 No. " + (i + 1);
    const number = byOpus ? opus : code;
    const key = "vivaldi::cat:" + render.guideNumber(number);
    const tracks = ids.map((id, n) => ({
      title: number + ": " + ["I. Allegro", "II. Largo", "III. Presto"][n],
      id, duration: 120, workKey: key, fromCloud: true
    }));
    return { key, title: number, composerKey: "vivaldi", performances: [{
      performerLine: "Musician " + tag, recordingKey: "set\0" + tag, albumKey: "set", tracks
    }] };
  });
}

test("cross-references use the exact composer and number, and refuse title-only matches", () => {
  const [spring, summer] = edition("A", 0);
  const [other] = edition("B", 20, true);
  const conflict = { ...other, composerKey: "mozart" };
  const wrongComposer = { ...other, key: "bach::cat:op8no1", composerKey: "bach" };
  const titleOnly = { ...other, key: "vivaldi::title:the four seasons spring", title: "四季 · 春" };
  const { versions, joined } = render.joinedClassicalRecordings(spring, [summer, conflict, wrongComposer, titleOnly, other, other]);
  assert.equal(joined, true);
  assert.deepEqual(Array.from(versions, p => p.guideCode), ["RV 269", "Op. 8 No. 1"]);
  assert.equal(versions[1].tracks, other.performances[0].tracks);
  assert.equal(versions[1].tracks[0].workKey, other.key);
  assert.equal(versions[1].tracks[0].fromCloud, true);
  assert.equal(other.performances[0].sourceWorkKey, undefined);
  assert.equal(render.guideRecordingReference({key:"vivaldi::cat:op8#no1"}).code, "Op. 8 No. 1");
  assert.equal(render.guideRecordingReference({key:"debussy::title:la mer cd 111"}).code, "CD 111");
});

test("distinct takes sharing the same album and recording keys retain independent preferences", () => {
  const [a] = edition("A", 0);
  const [b] = edition("A", 30, true);
  const { versions } = render.joinedClassicalRecordings(a, [b]);
  assert.equal(versions.length, 2);
  const request = render.classicalPreference(versions[1]);
  assert.equal(request.workKey, b.key);
  assert.equal(request.recordingKey, "set\0A");
  assert.equal(request.albumKey, "set");
  const clear = render.classicalPreference({...versions[0], preferred:true});
  assert.equal(clear.workKey, a.key);
  assert.equal(clear.recordingKey, "");
  assert.equal(clear.albumKey, "");
});

test("deduplication needs all track identities, and selection keeps the source take", () => {
  const [a] = edition("A", 0);
  const [b] = edition("B", 0, true);
  b.performances[0].tracks.reverse();
  const duplicate = render.joinedClassicalRecordings(a, [b]);
  assert.equal(duplicate.versions.length, 1);
  assert.equal(duplicate.joined, false);
  b.performances[0].tracks[2].id = 0;
  const kept = render.joinedClassicalRecordings(a, [b]).versions;
  assert.equal(kept.length, 2);
  render.prioritizeRecording(kept, {recordingStart: "3"});
  assert.equal(kept[0].sourceWorkKey, b.key);
  assert.equal(kept[0].tracks[0].id, 3);
});

test("complete sets stay within a single take and order the original 12 tracks", () => {
  const a = edition("A", 0);
  const b = edition("B", 20, true);
  b[0].performances[0].tracks.reverse();
  const excerpt = edition("C", 40, true)[3].performances[0];
  excerpt.tracks = excerpt.tracks.slice(1, 2);
  b[3].performances.unshift(excerpt);
  const albums = render.cycleEditions(cycle, [...a, ...b].reverse());
  assert.equal(albums.length, 2);
  for (const item of albums) {
    const start = item.artist === "Musician A" ? 0 : 20;
    assert.deepEqual(Array.from(item.tracks, t => t.id), Array.from({length:12}, (_, i) => start+i+1));
    assert.equal(item.duration, 1440);
  }
  assert.equal(b[0].performances[0].tracks[0].id, 23);
});

test("missing, inferred, ambiguous and conflicting movements never become a complete set", () => {
  for (const alter of [
    (parts, p) => parts.pop(),
    (parts, p) => p.tracks.pop(),
    (parts, p) => p.tracks[1].id = p.tracks[0].id,
    (parts, p) => p.tracks[1].id = parts[1].performances[0].tracks[0].id,
    (parts, p) => p.tracks[0].title = "I. Allegro",
    (parts, p) => p.tracks[0].title = "RV 269, Op. 8 No. 2: I. Allegro",
    (parts, p) => p.tracks[1].part = "III. Presto",
    (parts, p) => p.tracks[1].title = "RV 269: I. Allegro",
    (parts, p) => p.rehearsal = true,
    (parts, p) => p.recordingKey = "set\0other take",
    (parts, p) => p.performerLine = "other musician",
    (parts, p) => parts[0].performances.push(edition("A", 40)[0].performances[0])
  ]) {
    const parts = edition("A", 0);
    alter(parts, parts[0].performances[0]);
    assert.equal(render.cycleEditions(cycle, parts).length, 0, String(alter));
  }
});

test("batch reads de-duplicate requests and support older devices with partial results", async () => {
  const [a, b] = edition("A", 0);
  const requests = [];
  const first = renderer(async (_, req) => {
    requests.push(req);
    return { workDetails: [b, a] };
  });
  const result = await first.readClassicalWorks([a.key, b.key, a.key], () => true);
  assert.equal(requests.length, 1);
  assert.deepEqual(Array.from(requests[0].workKeys), [a.key, b.key]);
  assert.deepEqual(Array.from(result.works), [a, b]);
  assert.equal(result.partial, false);
  const legacy = renderer(async (_, req) => {
    if (req.workKeys) return {works:[a,b]};
    if (req.workKey === a.key) return a;
    throw Error("offline");
  });
  const fallback = await legacy.readClassicalWorks([a.key, b.key], () => true);
  assert.deepEqual(Array.from(fallback.works), [a]);
  assert.equal(fallback.partial, true);
});

test("failed alias lookup retains the original work, unrelated works use only one request", async () => {
  let count = 0;
  const [a] = edition("A", 0);
  const bach = {...a, composerKey:"bach", key:"bach::cat:bwv988"};
  const ctx = renderer(async (_, req) => {
    count++;
    if (req.workKey) return req.workKey === a.key ? a : bach;
    throw Error("offline");
  });
  const first = await ctx.classicalWorkView(bach.key, () => true);
  assert.equal(count, 1);
  assert.equal(first.partial, false);
  const second = await ctx.classicalWorkView(a.key, () => true);
  assert.equal(second.partial, true);
  assert.equal(second.versions[0].sourceWorkKey, a.key);
  const before = count;
  await ctx.classicalWorkView(a.key, () => false);
  assert.equal(count, before + 1);
});

test("restoring an A/B selection follows stable identities after reordering, not row numbers", () => {
  const [a] = edition("A", 0);
  const [b] = edition("A", 20, true);
  const { versions } = render.joinedClassicalRecordings(a, [b]);
  const previous = versions.map(render.comparisonIdentity);
  assert.deepEqual(Array.from(render.initialComparison([...versions].reverse(), previous)), [1, 0]);
  assert.deepEqual(Array.from(render.initialComparison(versions, ["gone", previous[0]])), [0, 1]);
});

test("From My Life combines two named recordings and one JB recording without Má vlast", () => {
  const perf = start => ({ tracks: [0, 1, 2, 3].map(n => ({ id: start + n })) });
  const named = { key: "smetana::title:string quartet no 1 in e minor from my life", performances: [perf(1), perf(5)] };
  const jb = { key: "smetana::cat:jb1#no1", title: "《弦乐四重奏》第1首 e小调 JB 1", performances: [perf(9)] };
  const other = { key: "smetana::cat:jb1", title: "《我的祖国》JB 1", performances: [perf(13)] };
  for (const primary of [named, jb]) {
    const {versions} = render.joinedClassicalRecordings(primary, [jb, named, other]);
    assert.equal(versions.length, 3);
    assert.equal(new Set(versions.flatMap(v => v.tracks.map(t => t.id))).size, 12);
  }
});

test("sortClassicalRecordings sorts editions non-destructively across all modes", () => {
  const perfs = [
    { album: "A", duration: 2400, year: "1998", hiRes: false, audioBadge: "FLAC 16/44.1", userRating: 3 },
    { album: "B", duration: 1800, year: "1963", hiRes: true, audioBadge: "FLAC 24/96", userRating: 5 },
    { album: "C", duration: 0, year: "", hiRes: true, audioBadge: "DSD64", userRating: 4 },
  ];
  assert.deepEqual(render.sortClassicalRecordings(perfs, "default").map(p => p.album), ["A", "B", "C"]);
  assert.deepEqual(render.sortClassicalRecordings(perfs, "duration_asc").map(p => p.album), ["B", "A", "C"]);
  assert.deepEqual(render.sortClassicalRecordings(perfs, "duration_desc").map(p => p.album), ["A", "B", "C"]);
  assert.deepEqual(render.sortClassicalRecordings(perfs, "year_asc").map(p => p.album), ["B", "A", "C"]);
  assert.deepEqual(render.sortClassicalRecordings(perfs, "year_desc").map(p => p.album), ["A", "B", "C"]);
  assert.deepEqual(render.sortClassicalRecordings(perfs, "hires").map(p => p.album), ["C", "B", "A"]);
  // Original array untouched
  assert.deepEqual(perfs.map(p => p.album), ["A", "B", "C"]);
});

test("extractTrackSectionGroup detects opera Acts, Books, and multi-disc sections", () => {
  assert.equal(render.extractTrackSectionGroup({ part: "Act I, Scene 1: Ouverture", title: "" }), "Act I");
  assert.equal(render.extractTrackSectionGroup({ part: "Act 2: Aria", title: "" }), "Act 2");
  assert.equal(render.extractTrackSectionGroup({ part: "", title: "Well-Tempered Clavier, Book II: Prelude" }), "Book II");
  assert.equal(render.extractTrackSectionGroup({ part: "第二幕：终曲", title: "" }), "第二幕");
  assert.equal(render.extractTrackSectionGroup({ part: "Prologue", title: "" }), "序幕 · Prologue");
  assert.equal(render.extractTrackSectionGroup({ part: "I. Allegro", title: "Symphony No. 5", discNumber: 2 }), "Disc 2");
  assert.equal(render.extractTrackSectionGroup({ part: "I. Allegro", title: "Symphony No. 5" }), "");
});
