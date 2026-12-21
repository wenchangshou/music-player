const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { composers, cycles } = require("../../classical/guide.json");
const ctx = vm.createContext({composerGuide:composers, guideCycles:cycles});
for (const name of ["38-classical-compare", "40-classical-guide", "41-classical-recordings", "44-classical-coverage"])
  vm.runInContext(fs.readFileSync(path.join(__dirname, "../src/" + name + ".js"), "utf8"), ctx);
const work = ctx.guideEntryForRecording({key:"beethoven::cat:op67"}).work;
const take = (...titles) => ({tracks:titles.map((title,i)=>({id:-i-1,title,trackNumber:14+i}))});

test("the movement counts have direct references and agree with cycle order", () => {
  let count = 0;
  for (const c of composers) for (const w of c.works) if (w.movements) {
    assert.ok(Number.isInteger(w.movements) && w.movements > 1);
    assert.match(w.movementSource, /^https:\/\/imslp\.org\/wiki\/[^ ]+#General_Information$/);
    count++;
  }
  assert.ok(count >= 60);
  assert.equal(work.movements,4);
  for (const cycle of cycles) {
    for (const part of ctx.classicalCycleParts(cycle)) assert.equal(part.movements,part.entry.work.movements);
  }
});

test("an excerpt keeps score numbering and does not start at I", () => {
  const coverage = ctx.classicalCoverage(take("2. Andante", "3. Allegro", "4. Allegro"),work);
  assert.equal(coverage.status,"partial");
  assert.deepEqual([...coverage.numbers],[2,3,4]);
  assert.equal(coverage.label,"未见第 1 乐章");
  assert.equal(ctx.recordingAction({coverage}),"播放选段");
  assert.equal(ctx.classicalCoverage(take("II. Andante from Double Concerto Op. 102"),{movements:3}).label,"收录第 2 乐章");
  const a = ctx.classicalCoverage(take("I. Allegro","III. Menuetto","V. Menuetto"),{movements:6});
  const b = ctx.classicalCoverage(take("II. Adagio","IV. Andante","VI. Allegro"),{movements:6});
  assert.deepEqual([...a.missing],[2,4,6]);
  assert.deepEqual([...b.missing],[1,3,5]);
});

test("only a unique ordered sequence of explicit numbers qualifies", () => {
  const full = take("Ⅰ. Allegro","第二乐章 行板","III. Scherzo","4. Finale");
  const verified = ctx.classicalCoverage(full,work);
  assert.equal(verified.status,"complete");
  assert.equal(ctx.recordingAction({coverage:verified}),"播放全曲");
  assert.equal(ctx.classicalCoverage({...full,rehearsal:true},work).status,"rehearsal");
  assert.equal(ctx.classicalCoverage(full,{}),null);
  assert.equal(ctx.recordingAction({}),"播放录音");
  const copy = take("I. Allegro","II. Adagio");
  copy.tracks[1].id = copy.tracks[0].id;
  for (const bad of [copy, take("IVa-b. Presto"), take("4 Seasons: RV 269: Allegro"),
    take("I. Allegro","II. Largo","III. Presto","IV. Presto","IV. Maestoso"),
    take("I. Allegro","II. Andante","IV. Finale","IV. Allegro"),
    take("II. Allegro","I. Andante"), take("V. Presto"), take("Allegro","Adagio"), take()]) {
    assert.equal(ctx.classicalCoverage(bad,work).status,"unknown");
  }
});

test("conflicting originals or translated titles cannot supply a pair or complete track list", () => {
  const pair = take("I. Allegro","行板");
  pair.tracks[1].origTitle="Op. 67: II. Andante";
  assert.equal(ctx.classicalCoverage(pair,{movements:2}).status,"complete");
  pair.tracks[1].movementLabel="第三乐章";
  assert.equal(ctx.classicalCoverage(pair,work).status,"unknown");
  assert.equal(ctx.compareMovements([pair.tracks[1]],[{title:"II. Andante"}]).length,2);
});

test("the A to B action requires two distinct playable tracks", () => {
  const a = {id:21}, b = {id:-10};
  for (const invalid of [null, {}, {id:0}, {id:"0"}, {id:"21"}]) assert.equal(ctx.canAuditionPair(a,invalid),false);
  assert.ok(ctx.canAuditionPair(a,b));
  assert.ok(ctx.canAuditionPair(b,a));
});
