const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");

function setup() {
  const elements = new Map();
  class Element {
    constructor(tag = "div") {
      this.tag = tag; this.children = []; this.listeners = {}; this.style = {};
      this.value = ""; this.disabled = false; this.classList = { add() {}, remove() {} };
    }
    addEventListener(event, fn) { (this.listeners[event] ||= []).push(fn); }
    fire(event) { if (event === "click" && this.disabled) return; for (const fn of this.listeners[event] || []) fn({ target: this }); }
    setAttribute() {}
    append(...items) { for (const item of items) this.appendChild(item); }
    appendChild(item) { this.children.push(item); if (item.id) elements.set(item.id, item); }
    after(item) { if (item.id) elements.set(item.id, item); }
    remove() { if (this.id) elements.delete(this.id); }
    focus() {}
    showModal() { this.open = true; }
    close() { this.open = false; this.fire("close"); }
  }
  const $ = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id); };
  const calls = [];
  const context = vm.createContext({
    $, webPlayerMode: true, key: "session", device: "", window: { addEventListener() {} }, central: false,
    unifiedPage: true, webAuthIsAdmin: true, webAuthPerms: {}, performance: { now: () => 0 }, setTimeout() {},
    document: { body: new Element(), getElementById: id => elements.get(id), createElement: tag => new Element(tag),
      createTextNode: text => ({ text }), querySelectorAll: () => [], addEventListener() {} },
    call: async (op, fields) => {
      calls.push({ op, fields });
      if (fields.action === "preview") return { preview: { summary: "古典 4 首，标准 12 首", unavailable: [], queue: 16 } };
      if (fields.action === "settings") return { settings: { sources: [
        { id: "classical", name: "古典馆", kind: "local" }, { id: "standard", name: "标准库", kind: "local" },
      ] } };
      return { queued: 16 };
    },
    loadDownloads() {}, scheduleDownloads() {},
  });
  for (const file of ["02-toast-modal.js", "13-downloads.js"]) {
    vm.runInContext(fs.readFileSync(require.resolve(`../src/${file}`), "utf8"), context);
  }
  context.toast = () => {};
  context.callCloud = async (op, fields) => {
    calls.push({ op: "cloud/" + op, fields });
    if (fields.action === "preview") return { preview: { summary: "自动分流" } };
    return { queued: 2 };
  };
  context.fetchJson = async () => ({ isAdmin: true });
  return { context, elements, calls, $ };
}

test("确认框要求人工选择，并将整张专辑指定给所选目录", async () => {
  const { context, elements, calls, $ } = setup();
  await context.previewAndDownload("专辑", { album: "qobuz:album", source: "qobuz" });
  const picker = elements.get("dlTargetPicker").children.find(child => child.tag === "select");
  assert.equal($("btnCustomModalConfirm").disabled, true);
  $("btnCustomModalConfirm").fire("click");
  assert.equal(calls.filter(x => x.op === "download").length, 0);
  assert.ok(picker.children.some(x => x.value === "source:classical" && /全部保存到 古典馆/.test(x.textContent)));
  picker.value = "source:classical";
  picker.fire("change");
  assert.equal($("btnCustomModalConfirm").disabled, false);
  $("btnCustomModalConfirm").fire("click");
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(calls.find(x => x.op === "download").fields.targetSourceId, "classical");
  assert.equal(elements.has("dlTargetPicker"), false);
});

test("手动选择自动分流时不保留先前的指定目录", async () => {
  const { context, elements, calls, $ } = setup();
  await context.previewAndDownload("专辑", { album: "a", targetSourceId: "standard" });
  const picker = elements.get("dlTargetPicker").children.find(child => child.tag === "select");
  picker.value = "auto";
  picker.fire("change");
  $("btnCustomModalConfirm").fire("click");
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(calls.find(x => x.op === "download").fields.targetSourceId, "");
});

test("取消预览不会加入队列，并清理选择控件", async () => {
  const { context, elements, calls, $ } = setup();
  await context.previewAndDownload("专辑", { album: "a" });
  $("btnCustomModalCancel").fire("click");
  assert.equal(calls.filter(x => x.op === "download").length, 0);
  assert.equal(elements.has("dlTargetPicker"), false);
  assert.equal($("btnCustomModalConfirm").disabled, false);
});

const settle = () => new Promise(resolve => setImmediate(resolve));

function choose(ui, destination) {
  const picker = ui.elements.get("dlTargetPicker").children.find(child => child.tag === "select");
  assert.ok(picker.children.some(choice => choice.value === destination));
  picker.value = destination;
  picker.fire("change");
  ui.$("btnCustomModalConfirm").fire("click");
}

test("艺人页可全选、清空并只提交勾选的专辑，保留顺序、音源及音质", async () => {
  const ui = setup();
  const albums = [1, 2, 3].map(id => ({ id, title: "专辑" + id, editions: [
    { id: id + "a", qualityTier: "HI_RES_LOSSLESS" }, { id: id + "b", qualityTier: "LOSSLESS" }
  ] }));
  ui.context.chooseArtistDownloads("艺人", [...albums, albums[0]], "qobuz");
  const [tools, rows, strategy] = ui.elements.get("dlEditionPicker").children;
  const ok = ui.$("btnCustomModalConfirm");
  assert.equal(rows.children.length, 3);
  assert.equal(ok.disabled, true);
  tools.children[1].fire("click");
  assert.equal(tools.children[0].textContent, "已选 3 / 3 张");
  tools.children[2].fire("click");
  assert.equal(ok.disabled, true);
  for (const index of [2, 0]) {
    const cb = rows.children[index].children[0];
    cb.checked = true;
    cb.fire("change");
  }
  strategy.value = "high";
  ok.fire("click");
  await settle();
  assert.equal(ui.calls.filter(c => c.op === "download").length, 0);
  choose(ui, "source:standard");
  const jobs = ui.calls.filter(c => c.op === "download");
  assert.equal(jobs.length, 1);
  assert.equal(jobs[0].fields.source, "qobuz");
  assert.deepEqual(Array.from(jobs[0].fields.albums, a => a.id), ["1b", "3b"]);
  assert.equal(jobs[0].fields.quality, "LOSSLESS");
  assert.equal(jobs[0].fields.targetSourceId, "standard");
});

test("已授权的普通用户可选本机与云端默认，不读取管理员的服务器配置", async () => {
  const ui = setup();
  const local = [];
  Object.assign(ui.context, { webAuthIsAdmin: false, webAuthPerms: { allowTidal: true, allowDownload: true },
    downloadLocalTrackFile: tr => local.push(tr.id) });
  await ui.context.previewAndDownload("单曲", { ids: [3] }, { id: 3 });
  choose(ui, "local");
  assert.deepEqual(local, [3]);
  assert.equal(ui.calls.some(c => c.op === "download" || c.fields.action === "settings"), false);
  await ui.context.previewAndDownload("专辑", { album: "3" });
  choose(ui, "auto");
  assert.equal(ui.calls.find(c => c.op === "download").fields.targetSourceId, "");
});

test("无下载或平台权限时不能选择保存方式", async () => {
  for (const perms of [{ allowTidal: true }, { allowDownload: true }]) {
    const ui = setup();
    Object.assign(ui.context, { webAuthIsAdmin: false, webAuthPerms: perms });
    await ui.context.previewAndDownload("专辑", { album: "3" });
    assert.equal(ui.elements.has("dlTargetPicker"), false);
    assert.equal(ui.calls.length, 0);
  }
});

test("遥控安卓时本机、云端与安卓队列隔离，切换设备后旧确认失效", async () => {
  for (const dest of ["local", "auto", "device", "stale"]) {
    const ui = setup();
    Object.assign(ui.context, { webPlayerMode: false, central: true, device: "android-1",
      cloudDeviceName: "随身听", window: { listeningRoomDesktop: { isDesktop: true } },
      downloadLocalTrackFile: tr => ui.calls.push({ op: "file", id: tr.id }) });
    await ui.context.previewAndDownload("单曲", { ids: [5] }, { id: 5 });
    const picker = ui.elements.get("dlTargetPicker").children[0];
    assert.match(picker.children.find(o => o.value === "local").textContent, /这台电脑/);
    assert.match(picker.children.find(o => o.value === "device").textContent, /随身听/);
    if (dest === "stale") ui.context.device = "android-2";
    choose(ui, dest === "stale" ? "device" : dest);
    await settle();
    if (dest === "device") ui.$("btnCustomModalConfirm").fire("click");
    const sent = ui.calls.filter(c => c.op === "file" || c.op.endsWith("download")).map(c => c.op);
    assert.deepEqual(sent, { local: ["file"], auto: ["cloud/download"], device: ["download"], stale: [] }[dest]);
  }
});

test("本机批量保存仅解析所选专辑，去重并忽略无效的在线曲目编号", async () => {
  const ui = setup();
  const reads = [], files = [];
  ui.context.downloadLocalTrackFile = async (tr, quality) => { files.push([tr.id, quality]); return true; };
  await ui.context.saveDownloadSelection({ albums: [{ id: "A", quality: "LOSSLESS" }, { id: "B", quality: "HIGH" }], source: "qobuz" },
    null, async (op, fields) => {
      assert.equal(op, "library");
      assert.equal(fields.action, "qobuz-collection");
      reads.push(fields.collection);
      return { tracks: [{ id: 9 }, { id: -1 }, { id: fields.collection === "A" ? 11 : 12 }] };
    }, () => true);
  assert.deepEqual(reads, ["A", "B"]);
  assert.deepEqual(files, [[9, "LOSSLESS"], [11, "LOSSLESS"], [12, "HIGH"]]);
  assert.equal(ui.calls.length, 0);
});

test("局域网遥控只提交到配对设备", async () => {
  const ui = setup();
  Object.assign(ui.context, { unifiedPage: false, webPlayerMode: false });
  await ui.context.previewAndDownload("专辑", { album: "66" });
  ui.$("btnCustomModalConfirm").fire("click");
  assert.deepEqual(ui.calls.map(c => c.op), ["downloads", "download"]);
  assert.equal("targetSourceId" in ui.calls[1].fields, false);
});

test("云端预览和提交分别转换整批和各专辑的音质，保留客户端原始值", async () => {
  const ui = setup();
  const request = { quality: "HIGH", albums: [
    { id: "a", quality: "HIGH" }, { id: "b", quality: "LOW" }, { id: "c", quality: "LOSSLESS" }, "d"
  ] };
  await ui.context.previewAndDownload("四张专辑", request);
  choose(ui, "auto");
  await settle();
  const requests = ui.calls.filter(c => c.fields.action === "preview" || c.op === "download");
  assert.equal(requests.length, 2);
  for (const { fields } of requests) {
    assert.equal(fields.quality, "LOW");
    assert.deepEqual(Array.from(fields.albums, item => item.quality || item), ["LOW", "LOW96", "LOSSLESS", "d"]);
  }
  assert.equal(request.quality, "HIGH");
  assert.equal(request.albums[1].quality, "LOW");
});
