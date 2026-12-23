const { test } = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const { composers } = require("../../classical/guide.json");
const ctx = vm.createContext({ composerGuide: composers });
vm.runInContext(readFileSync(join(__dirname, "../src/40-classical-guide.js"), "utf8"), ctx);
const lookup = (key, title = "") => ctx.guideEntryForRecording({ key, title })?.work;
const search = (query, filter = {}, links = new Map()) => ctx.findGuideEntries(filter, query, links);

test("packaged work numbers, portraits and timelines are complete and unambiguous", () => {
  assert.equal(new Set(composers.map(c => c.key)).size, composers.length);
  assert.ok(composers.length >= 27);
  assert.equal(search("").length, composers.reduce((n, c) => n + c.works.length, 0));
  for (const c of composers) {
    const image = readFileSync(join(__dirname, "../../classical/portraits", c.key + ".jpg"));
    assert.equal(image.readUInt16BE(), 0xffd8);
    assert.ok(c.bio && c.years && c.era && c.timeline.length && c.works.length);
    for (const w of c.works) {
      assert.ok(w.title && w.english && w.note && w.form && w.code);
      const code = ctx.guideNumber(w.code);
      const key = c.key + (code ? "::cat:" + code : "::title:" + w.code.toLowerCase());
      assert.equal(lookup(key), w, key);
      assert.ok(search(w.code, { composerKey: c.key }).some(e => e.work === w), key);
    }
  }
});

test("matches the composer and exact set member, never a neighbouring work or a nickname alone", () => {
  assert.equal(lookup("bach::cat:bwv1007#no1").code, "BWV 1007");
  assert.equal(lookup("chopin::cat:op28#no15").code, "Op. 28 No. 15");
  assert.equal(lookup("chopin::cat:op28#no1"), undefined);
  assert.equal(lookup("chopin::cat:op28"), undefined);
  assert.equal(lookup("beethoven::cat:op27no2").code, "Op. 27 No. 2");
  assert.equal(lookup("beethoven::cat:op27no1", "月光奏鸣曲"), undefined);
  assert.equal(lookup("bach::cat:op67"), undefined);
  assert.equal(lookup("debussy::title:clair de lune", "月光"), undefined);
  assert.equal(lookup("debussy::title:la mer cd 111").code, "L. 109");
  assert.equal(lookup("mahler::title:symphony no 5 in c sharp minor").title, "第五交响曲");
  assert.equal(lookup("mozart::cat:kv525").code, "K. 525");
  assert.equal(lookup("haydn::title:trumpet concerto hob viie 1").code, "Hob. VIIe:1");
  assert.equal(ctx.guideDisplayTitle({key:"other::cat:bwv988",title:"原题"}), "原题");
});

test("multiple references preserve each recording ID without double counting the piece", () => {
  const works = [{key:"vivaldi::cat:op8no1"}, {key:"vivaldi::cat:rv269"}];
  const links = ctx.guideRecordings(works);
  assert.equal(links.size, 1);
  const [entry] = search("四季", { guideScope: "owned" }, links);
  assert.equal(entry.work.code, "RV 269");
  assert.equal(links.get(entry.work)[1], works[1]);
  assert.equal(search("四季", { guideScope: "missing" }, links).length, 3);
  assert.equal(search("四季", { guideScope: "owned" }).length, 0);
  assert.equal(search("四季").length, 4);
});

test("bilingual queries support catalogue punctuation, aliases and combined filters", () => {
  for (const [q, code] of [["KV. 525", "K. 525"], ["Bach BWV988", "BWV 988"], ["Op. 28 No. 15", "Op. 28 No. 15"],
    ["Mozart 安魂曲", "K. 626"], ["Hob. I:94", "Hob. I:94"], ["WoO 59", "WoO 59"], ["李斯特 S. 178", "S. 178"],
    ["S. 541/3", "S. 541 No. 3"], ["D.960", "D. 960"], ["Debussy 月光", "L. 75"], ["OP.8 NO. 1", "RV 269"]]) {
    const entries = search(q);
    assert.equal(entries.length, 1, q);
    assert.equal(entries[0].work.code, code);
  }
  assert.equal(search("Op. 28 No. 1").length, 0);
  assert.equal(search("月光", { era:"古典主义", form:"奏鸣曲" }).length, 1);
  assert.equal(search("月光", { composerKey:"schumann" }).length, 0);
});

test("extended catalogues use composer-specific references and retain the library keys", () => {
  assert.equal(lookup("field::cat:h24#no1").code, "H. 24");
  assert.equal(lookup("ravel::cat:m81").title, "波莱罗");
  assert.equal(lookup("saint-saens::title:carnival of the animals r 125").code, "R. 125");
  assert.equal(lookup("saint_saens::cat:op33").code, "Op. 33");
  assert.equal(lookup("bruckner::title:symphony no 7 in e major").code, "WAB 107");
  assert.equal(lookup("bruckner::title:symphony no 7 in e major wab 104").code, "WAB 104");
  assert.equal(lookup("smetana::cat:jb1"), undefined);
  assert.equal(lookup("smetana::cat:jb1", "《我的祖国》JB 1").code, "JB 1:112");
  assert.equal(search("Ravel M. 81").length, 1);
});

test("Smetana's first quartet links the named and abbreviated catalogue entries only", () => {
  const quartet = lookup("smetana::title:z mého života");
  assert.equal(quartet.english, "From My Life");
  assert.equal(lookup("smetana::title:string quartet no 1 in e minor from my life"), quartet);
  assert.equal(lookup("smetana::cat:jb1#no1", "《弦乐四重奏》第1首 e小调 JB 1"), quartet);
  assert.equal(lookup("smetana::cat:jb1:105"), quartet);
  assert.equal(lookup("smetana::cat:jb1#no1"), undefined);
  assert.equal(lookup("smetana::cat:jb1#no1", "《弦乐四重奏》第2首 d小调 JB 1"), undefined);
  assert.equal(lookup("smetana::title:string quartet no 2 in d minor"), undefined);
});

test("server introduction overrides update work introduction by composerKey::code without altering note", () => {
  const spring = lookup("vivaldi::cat:rv269");
  const origNote = spring.note;
  const origIntro = spring.introduction;
  const changed = ctx.applyClassicalGuideIntroductions({
    guideRevision: 5,
    introductions: { "vivaldi::RV 269": "在线更新后的《四季·春》作品介绍" }
  });
  assert.equal(changed, true);
  assert.equal(spring.introduction, "在线更新后的《四季·春》作品介绍");
  assert.equal(spring.note, origNote);
  // Restore original intro for isolation
  ctx.applyClassicalGuideIntroductions({
    guideRevision: 6,
    introductions: { "vivaldi::RV 269": origIntro }
  });
  assert.equal(spring.introduction, origIntro);
});
