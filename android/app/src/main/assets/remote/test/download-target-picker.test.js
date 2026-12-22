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
  }
  const $ = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id); };
  const calls = [];
  const context = vm.createContext({
    $, webPlayerMode: true, performance: { now: () => 0 }, setTimeout() {},
    document: { getElementById: id => elements.get(id), createElement: tag => new Element(tag),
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
