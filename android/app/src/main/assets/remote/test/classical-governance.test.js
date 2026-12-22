const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");

function setup(admin = true, conflict = false) {
  class Node {
    constructor(tag) { this.tag = tag; this.children = []; this.style = {}; this.attributes = {}; this.value = ""; this.textContent = ""; this.events = {}; }
    setAttribute(k, v) { this.attributes[k] = v; }
    appendChild(n) { this.children.push(n); if (this.tag === "select" && this.children.length === 1) this.value = n.value; return n; }
    append(...nodes) { nodes.forEach(n => this.appendChild(n)); }
    replaceChildren(...nodes) { this.children = []; this.append(...nodes); }
    addEventListener(k, fn) { this.events[k] = fn; }
    focus() {}
    remove() { this.removed = true; }
  }
  const body = new Node("body");
  const doc = { body, activeElement: null, createElement: tag => new Node(tag), getElementById: () => null, addEventListener() {}, removeEventListener() {} };
  const calls = [];
  const rows = [{ id: -21, sourceId: "classical", title: "<img src=x>", artist: "A", album: "B", albumArtist: "Artist", conductor: "Conductor", ensemble: "Orchestra", sourceName: "C", composer: "", work: "old", part: "II", issues: ["missingComposer"] }];
  const ctx = vm.createContext({ document: doc, webPlayerMode: true, webAuthIsAdmin: admin,
    callArtistMergeApi: async (action, args) => { calls.push({ action, args });
      if (action === "classical-governance-audit") return { summary: { tracks: 100 }, issues: args.issue === "allTracks" ? rows.map(r => ({...r, issues: []})) : rows, total: 45 };
      if (action === "classical-directory-preview") return { summary: { directories: 40, files: 25 }, directories: [{ sourceName: "源", relDir: "<script>", trackCount: 2, fileCount: 1, albums: ["专辑"], composers: ["巴赫"], flags: ["mixedAlbums"] }], total: 40 };
      if (action === "classical-physical-manifest-sources") return { sources: [{ id: "s1", name: "古典", path: "/music/music/Classical" }] };
      if (action === "classical-physical-manifest-start") return { status: "running" };
      if (action === "classical-physical-manifest-cancel") return { status: "cancelling" };
      if (action === "classical-physical-manifest-status") return { status: "complete", summary: { complete: false, fileCount: 3, directoryCount: 1, errorCount: 1 }, items: [{ path: "broken.cue", error: "missing reference" }], total: 1, nextOffset: null };
      if (conflict && action === "library-edit-track") { const error = new Error("conflict"); error.status = 409; throw error; }
      return { ok: true }; } });
  vm.runInContext(readFileSync(join(__dirname, "../src/47-classical-governance.js"), "utf8"), ctx);
  const walk = (n, pred) => [n, ...n.children.flatMap(x => walk(x, pred))].filter(pred);
  return { ctx, body, calls, walk };
}
const tick = () => new Promise(setImmediate);

test("requires administrator and sends only explicitly changed index fields", async () => {
  const denied = setup(false);
  denied.ctx.openClassicalGovernance();
  assert.equal(denied.body.children.length, 0);
  assert.equal(denied.calls.length, 0);
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  assert.equal(b.calls[0].action, "classical-governance-audit");
  const inputs = b.walk(b.body, n => n.tag === "input");
  const composer = inputs.find(n => n.attributes["aria-label"]?.startsWith("作曲家："));
  assert.ok(composer);
  // The title is placed in textContent, so markup remains literal.
  assert.ok(b.walk(b.body, n => n.tag === "strong" && n.textContent === "<img src=x>").length);
  composer.value = " Bach ";
  const save = b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引")[0];
  await save.onclick();
  assert.deepEqual(JSON.parse(JSON.stringify(b.calls[1])), { action: "library-edit-track", args: { id: -21, composer: "Bach", expected: {composer: ""} } });
  assert.equal(b.calls[2].action, "classical-governance-audit");
});

test("physical inventory is scoped, cancellable, read-only and reports incomplete results", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  b.walk(b.body, n => n.tag === "button" && n.textContent === "实际文件清单")[0].onclick();
  await tick();
  assert.equal(b.calls[1].action, "classical-physical-manifest-sources");
  assert.ok(b.walk(b.body, n => n.textContent.includes("不会移动文件或修改标签")).length);
  await b.walk(b.body, n => n.tag === "button" && n.textContent === "开始只读盘点")[0].onclick();
  assert.deepEqual(JSON.parse(JSON.stringify(b.calls[2])), { action: "classical-physical-manifest-start", args: { sourceId: "s1" } });
  b.walk(b.body, n => n.tag === "button" && n.textContent === "刷新进度")[0].onclick();
  await tick();
  assert.equal(b.calls[3].action, "classical-physical-manifest-status");
  assert.ok(b.walk(b.body, n => n.textContent.includes("清单不完整") && n.textContent.includes("问题 1")).length);
  assert.ok(b.walk(b.body, n => n.textContent.includes("broken.cue") && n.textContent.includes("missing reference")).length);
  await b.walk(b.body, n => n.tag === "button" && n.textContent === "取消盘点")[0].onclick();
  assert.equal(b.calls[4].action, "classical-physical-manifest-cancel");
});

test("batch sends only selected changed fields, original values and source identity", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  const check = b.walk(b.body, n => n.tag === "input" && n.attributes["aria-label"]?.startsWith("批量选择："))[0];
  const composer = b.walk(b.body, n => n.tag === "input" && n.attributes["aria-label"]?.startsWith("作曲家："))[0];
  composer.value = "Bach";
  const save = b.walk(b.body, n => n.tag === "button" && n.textContent === "保存所选索引")[0];
  await save.onclick();
  assert.equal(b.calls.length, 1);
  check.checked = true;
  await save.onclick();
  assert.deepEqual(JSON.parse(JSON.stringify(b.calls[1])), { action: "classical-batch-edit-index", args: { items: [{ id: -21, sourceId: "classical", fields: { composer: "Bach" }, expected: { composer: "" } }] } });
  assert.ok(b.walk(b.body, n => n.textContent.includes("请另行核对古典馆展示")).length);
});

test("filters and paginates audit without writing to the library", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  const next = b.walk(b.body, n => n.tag === "button" && n.textContent === "下一页")[0];
  next.onclick();
  await tick();
  assert.equal(b.calls[1].args.offset, 30);
  const select = b.walk(b.body, n => n.tag === "select")[0];
  select.value = "genericComposer";
  select.onchange();
  await tick();
  assert.equal(b.calls[2].args.offset, 0);
  assert.equal(b.calls[2].args.issue, "genericComposer");
  assert.ok(b.calls.every(c => c.action === "classical-governance-audit"));
});

test("all classical tracks includes editable rows with no flagged issue", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  const select = b.walk(b.body, n => n.tag === "select")[0];
  select.value = "allTracks";
  select.onchange();
  await tick();
  assert.equal(b.calls[1].args.issue, "allTracks");
  assert.ok(b.walk(b.body, n => n.textContent === "字段已填写").length);
  assert.ok(b.walk(b.body, n => n.textContent === "共 45 首索引曲目").length);
  const work = b.walk(b.body, n => n.tag === "input" && n.attributes["aria-label"]?.startsWith("作品名："))[0];
  work.value = "corrected";
  const save = b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引")[0];
  await save.onclick();
  assert.deepEqual(JSON.parse(JSON.stringify(b.calls[2])), { action: "library-edit-track", args: { id: -21, work: "corrected", expected: {work: "old"} } });
});

test("album and performer edits send only the fields actually changed", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  const input = label => b.walk(b.body, n => n.tag === "input" && n.attributes["aria-label"]?.startsWith(label + "："))[0];
  input("专辑名").value = "New album";
  input("指挥").value = "New conductor";
  input("乐团／演奏团").value = "New ensemble";
  const save = b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引")[0];
  await save.onclick();
  assert.deepEqual(JSON.parse(JSON.stringify(b.calls[1])), {
    action: "library-edit-track",
    args: { id: -21, album: "New album", conductor: "New conductor", ensemble: "New ensemble", expected: {album: "B", conductor: "Conductor", ensemble: "Orchestra"} }
  });
  assert.ok(!("albumArtist" in b.calls[1].args));
  assert.ok(!("artist" in b.calls[1].args));
  input("专辑艺人").value = "New album artist";
  await b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引")[0].onclick();
  assert.equal(b.calls[3].action, "library-edit-track");
  assert.equal(b.calls[3].args.albumArtist, "New album artist");
  assert.equal(b.calls[3].args.expected.albumArtist, "Artist");
  assert.ok(!("artist" in b.calls[3].args));
});

test("conflicting changes keep user input and advise a fresh query", async () => {
  const b = setup(true, true);
  b.ctx.openClassicalGovernance();
  await tick();
  const input = b.walk(b.body, n => n.tag === "input" && n.attributes["aria-label"]?.startsWith("作曲家："))[0];
  input.value = "My input";
  await b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引")[0].onclick();
  assert.equal(b.calls.length, 2);
  assert.equal(input.value, "My input");
  assert.ok(b.walk(b.body, n => n.textContent.includes("本次未保存") && n.textContent.includes("重新查询")).length);
});

test("admin API exposes HTTP conflict status to the editor", async () => {
  const source = readFileSync(join(__dirname, "../src/10-library.js"), "utf8");
  const begin = source.indexOf("  async function callArtistMergeApi(");
  const end = source.indexOf("  function renderArtistMergeManualList()", begin);
  assert.ok(begin >= 0 && end > begin);
  const ctx = vm.createContext({ key: "", fetch: async () => ({ ok: false, status: 409, json: async () => ({error: "changed"}) }) });
  vm.runInContext(source.slice(begin, end), ctx);
  await assert.rejects(ctx.callArtistMergeApi("library-edit-track", {}), e => e.status === 409 && e.message === "changed");
});

test("directory review is read-only, explains limitations, filters and paginates", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  b.walk(b.body, n => n.tag === "button" && n.textContent === "目录复核")[0].onclick();
  await tick();
  assert.equal(b.calls[1].action, "classical-directory-preview");
  assert.equal(b.calls[1].args.issue, "all");
  assert.ok(b.walk(b.body, n => n.textContent.includes("并非目录中的完整文件数") && n.textContent.includes("不代表没有 CUE")).length);
  assert.ok(b.walk(b.body, n => n.tag === "strong" && n.textContent === "<script>").length);
  assert.ok(b.walk(b.body, n => n.textContent === "索引曲目 2 · 独立音频路径 1").length);
  assert.equal(b.walk(b.body, n => n.tag === "button" && n.textContent === "保存索引").length, 0);
  const select = b.walk(b.body, n => n.tag === "select")[0];
  select.value = "mixedAlbums";
  select.onchange();
  await tick();
  assert.equal(b.calls[2].args.issue, "mixedAlbums");
  b.walk(b.body, n => n.tag === "button" && n.textContent === "下一页")[0].onclick();
  await tick();
  assert.equal(b.calls[3].args.offset, 30);
  assert.ok(b.calls.every(c => c.action === "classical-governance-audit" || c.action === "classical-directory-preview"));
});

test("both views identify raw enabled-source scope and distinguish grouped hall totals", async () => {
  const b = setup();
  b.ctx.openClassicalGovernance();
  await tick();
  const scope = () => b.walk(b.body, n => n.tag === "p" && n.textContent.includes("启用的古典来源原始索引"));
  assert.ok(scope().some(n => n.textContent.includes("展示数量可能不同")));
  assert.ok(scope().some(n => n.textContent.includes("100 首")));
  b.walk(b.body, n => n.tag === "button" && n.textContent === "目录复核")[0].onclick();
  await tick();
  assert.ok(scope().some(n => n.textContent.includes("展示数量可能不同")));
  assert.ok(scope().some(n => n.textContent.includes("目录 40 个")));
});
