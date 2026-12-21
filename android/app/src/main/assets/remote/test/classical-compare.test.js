const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

// Remote sources are concatenated into an IIFE, not importable modules.
const source = fs.readFileSync(path.join(__dirname, "../src/38-classical-compare.js"), "utf8");
const compare = vm.runInNewContext(source + "\ncompareMovements");

test("pairs unique movement numbers across translated labels, missing and reordered tracks", () => {
  const rows = compare([
    { title: "Symphony No. 5, Op. 67: I. Allegro", movementLabel: "快板", duration: 370 },
    { title: "Symphony No. 5, Op. 67: II. Andante", movementLabel: "行板", duration: 300 },
    { part: "Ⅲ. Scherzo", duration: 340 }
  ], [
    { movementLabel: "第三乐章 谐谑曲", duration: 330 },
    { part: "1. Allegro con brio", duration: 383 }
  ]);
  assert.equal(rows.length, 3);
  assert.equal(rows[0].delta, 13);
  assert.equal(rows[1].b, undefined);
  assert.equal(rows[1].delta, null);
  assert.equal(rows[2].delta, -10);
});

test("pairs only unique titles, ignoring punctuation, with no track-position fallback", () => {
  const a = { movementLabel: "Presto – Finale", trackNumber: 1, duration: 180 };
  const b = { movementLabel: "presto finale", trackNumber: 7, duration: 180 };
  const rows = compare([a, { title: "Lento" }], [{ title: "Overture" }, b]);
  assert.equal(rows.length, 3);
  assert.equal(rows[0].b, b);
  assert.equal(rows[0].delta, 0);
  assert.equal(rows[1].b, undefined);
  assert.equal(rows[2].a, undefined);
});

test("keeps ambiguous, conflicting and unlabelled tracks separate", () => {
  const ambiguous = [{ title: "I. Allegro" }, { title: "I. Allegro" }, {}];
  assert.equal(compare(ambiguous, ambiguous).length, 6);
  assert.equal(compare([{ part: "II. Andante" }], [{ part: "III. Andante" }]).length, 2);
  assert.equal(compare([{ trackNumber: 1 }], [{ trackNumber: 1 }]).length, 2);
});

test("keeps original playable tracks when timings are missing", () => {
  const a = { id: -31, part: "Finale", duration: 0 };
  const b = { id: -61, part: "Finale", duration: 250 };
  const rows = compare([a], [b]);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].a, a);
  assert.equal(rows[0].b, b);
  assert.equal(rows[0].delta, null);
});

test("rejects contradictory tags and preserves titles with multiple tempo markings", () => {
  const conflict = { part: "II. Allegro", title: "Op. 5: III. Allegro" };
  assert.equal(compare([conflict], [{ part: "II. Allegro" }]).length, 2);
  const rows = compare([{ title: "I. Adagio — Allegro" }], [{ part: "1. Adagio - Allegro" }]);
  assert.equal(rows.length, 1);
  assert.match(rows[0].title, /Adagio.*Allegro/);
  assert.match(compare([], [conflict])[0].title, /Allegro/);
});

test("rejects swapped titles even when both recordings carry the same numbers", () => {
  const a = [{ part: "I. Allegro" }, { part: "II. Largo" }];
  const b = [{ part: "I. Largo" }, { part: "II. Allegro" }];
  assert.equal(compare(a, b).filter(row => row.a && row.b).length, 0);
});

test("a number in the work title cannot take precedence over a movement number", () => {
  const a = { title: "4 Seasons: Concerto No. 1, RV 269: III. Allegro: Danza" };
  const b = { title: "Op. 8, No. 1: 3. Danza pastorale" };
  const rows = compare([a], [b]);
  assert.equal(rows.length, 1);
  assert.match(rows[0].title, /第 3 乐章/);
});

const chooseB = vm.runInNewContext(source + "\nchooseComparisonB");
const first = { title: "I. Allegro" };
const second = { title: "II. Largo" };
const complete = { guideCode: "RV 297", tracks: [first, second] };
const alias = { guideCode: "Op. 8 No. 4", tracks: [second, first] };
const excerpt = { guideCode: "Op. 8 No. 4", tracks: [second] };

test("prefers a fully aligned non-rehearsal take from a different catalogue", () => {
  const recordings = [
    complete,
    { ...complete, guideCode: "rv.297" },
    { ...alias, rehearsal: true },
    excerpt,
    alias
  ];
  assert.equal(chooseB(recordings), 4);
  assert.equal(chooseB(recordings.slice(0, 4)), 1);
  assert.equal(recordings[0], complete);
});

test("never chooses an unpaired alias over an aligned excerpt and preserves order on ties", () => {
  const unrelated = { ...alias, tracks: [{ title: "IV. Finale" }] };
  assert.equal(chooseB([complete, unrelated, excerpt]), 2);
  assert.equal(chooseB([complete, { ...alias, guideCode: "" }, alias]), 2);
  assert.equal(chooseB([complete, alias, { ...alias }]), 1);
  assert.equal(chooseB([complete, { ...complete, rehearsal: true }, complete]), 2);
  assert.equal(chooseB([complete, unrelated]), 1);
});

test("places a numbered excerpt in context on either side of the comparison", () => {
  const movements = [first, second, { title: "III. Allegro" }];
  for (const rows of [compare([second], movements), compare(movements, [second])]) {
    assert.equal(rows[1].a, second);
    assert.equal(rows[1].b, second);
    assert.match(rows[0].title, /第 1 乐章/);
    assert.match(rows[2].title, /第 3 乐章/);
  }
});
