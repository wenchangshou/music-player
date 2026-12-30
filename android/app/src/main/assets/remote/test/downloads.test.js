const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const source = require("node:fs").readFileSync(require.resolve("../src/13-downloads.js"), "utf8");

function player() {
  const stub = { addEventListener() {}, setAttribute() {} };
  const context = vm.createContext({
    webPlayerMode: true, $: () => stub, applyArtwork() {},
    document: { ...stub, querySelectorAll: () => [] },
    performance: { now: () => context.time }, time: 0,
  });
  vm.runInContext(source, context);
  return context;
}

const MB = 1048576;
const track = { id: "1", state: "transferring", stage: "uploading", total: 18.5 * MB, speedBps: MB };

test("a finished byte count hides the progress bar and leaves the job active through indexing", () => {
  const ui = player();
  const row = { box: {}, title: {}, version: {}, sourcePill: {}, qualityPill: {}, meta: {}, status: {},
    streamBar: {}, streamFill: { style: {} }, lastState: "transferring" };
  ui.updateDlTrackRow(row, { ...track, bytes: track.total - 1 }, false);
  assert.equal(row.streamBar.hidden, false);
  assert.match(row.status.textContent, /^写入音频 · 99%/);

  for (const [stage, text] of Object.entries({
    uploading: "正在保存文件", sidecars: "处理封面和歌词", database: "写入曲库", indexing: "更新索引",
    tagging: "写入标签中", remuxing: "封装无损中",
  })) {
    const job = { ...track, stage, bytes: track.total };
    ui.updateDlTrackRow(row, job, true);
    assert.equal(row.streamBar.hidden, true);
    assert.equal(row.status.textContent, text);
    assert.equal(ui.dlRateSummary([job], { speedBps: MB }), "");
  }
  assert.match(ui.dlStatusText({ ...track, stage: "indexing", state: "complete" }), /^已完成/);
});

test("old and new queues report separate rates even with a partial job list", () => {
  const ui = player();
  const jobs = [
    { ...track, bytes: MB },
    { ...track, id: "2", bytes: MB, stage: undefined, speedBps: MB * 2 },
    { ...track, id: "3", bytes: MB, stage: "database" },
  ];
  assert.equal(ui.dlRateSummary(jobs, { speedBps: MB * 4 }), "下载 2.0 MB/s · 写入 1.0 MB/s");
  assert.equal(ui.dlRateSummary(jobs, { downloadBps: MB * 5, writeBps: 0 }), "下载 5.0 MB/s");
  assert.equal(ui.dlRateSummary([], { downloadBps: 0, writeBps: MB * 4 }), "写入 4.0 MB/s");
  assert.match(ui.dlStatusText({ ...track, total: 0, bytes: MB }), /已写入 1.0 MB/);
});

test("speed sampling resets when a job moves from downloading to writing", () => {
  const ui = player();
  const job = { ...track, stage: "downloading", speedBps: 0, bytes: 0 };
  ui.trackSpeeds([job]);
  ui.time = 1000;
  job.bytes = MB;
  ui.trackSpeeds([job]);
  assert.equal(ui.dlJobSpeed(job), MB);
  ui.time = 2000;
  job.stage = "uploading";
  job.bytes = 2 * MB;
  ui.trackSpeeds([job]);
  assert.equal(ui.dlJobSpeed(job), null);
  ui.time = 3000;
  job.bytes = 5 * MB;
  ui.trackSpeeds([job]);
  assert.equal(ui.dlJobSpeed(job), 3 * MB);
});

test("multi-spec albums pick matching edition per strategy and artist downloads are uncapped", () => {
  const ui = player();
  const album = {
    id: "101",
    title: "Random Access Memories",
    editions: [
      { id: "101", qualityLabel: "Max", qualityTier: "HI_RES_LOSSLESS", audioMode: "STEREO", trackCount: 13 },
      { id: "102", qualityLabel: "High", qualityTier: "LOSSLESS", audioMode: "STEREO", trackCount: 13 },
      { id: "103", qualityLabel: "Low", qualityTier: "HIGH", audioMode: "STEREO", trackCount: 13 },
      { id: "104", qualityLabel: "Dolby Atmos", qualityTier: "DOLBY_ATMOS", audioMode: "DOLBY_ATMOS", trackCount: 13 },
    ],
  };
  assert.equal(ui.pickEditionForStrategy(album, "max").id, "101");
  assert.equal(ui.pickEditionForStrategy(album, "high").id, "102");
  assert.equal(ui.pickEditionForStrategy(album, "low").id, "103");
  assert.match(ui.formatEditionDisplay(album.editions[0]), /Max/);
  assert.match(ui.formatEditionDisplay(album.editions[3]), /Dolby Atmos/);

  const many = Array.from({ length: 45 }, (_, i) => ({
    id: `alb-${i}`,
    editions: [
      { id: `alb-${i}-max`, qualityLabel: "Max", qualityTier: "HI_RES_LOSSLESS", audioMode: "STEREO" },
      { id: `alb-${i}-cd`, qualityLabel: "High", qualityTier: "LOSSLESS", audioMode: "STEREO" },
    ],
  }));
  const items = ui.buildArtistDownloadItems(many, "high");
  assert.equal(items.length, 45);
  assert.equal(items[0].id, "alb-0-cd");
  assert.equal(items[0].quality, "LOSSLESS");
  assert.equal(items[44].id, "alb-44-cd");
});

test("album checks retry transient reads twice and never replay a permission error", async () => {
  const ui = player();
  let attempts = 0;
  Object.assign(ui, {key:"demo", device:"local", setTimeout: f=>f(),
    call:async (op,payload)=>{
      assert.equal(op,"downloads");
      assert.equal(payload.action,"album-check");
      if (++attempts < 3) throw new Error("timeout");
      return {albums:[]};
    }});
  await ui.readAlbumAudit({all:true});
  assert.equal(attempts,3);
  attempts = 0;
  ui.call = async ()=>{ attempts++; throw new Error("HTTP 403"); };
  await assert.rejects(ui.readAlbumAudit({all:true}), /403/);
  assert.equal(attempts,1);
});

test("download log preserves response order and byte positions", () => {
  const rows = player().historyLines({events:[
    {at:1000,stage:"传输",event:"HTTP 206",count:3,bytes:128,total:500},
    {at:1500,stage:"传输",event:"HTTP 403",bytes:250,total:500},
    {at:1750,stage:"传输",event:"重新解析失败",bytes:250,total:500}
  ]});
  assert.equal(rows[0][2],"HTTP 206 ×3");
  assert.equal(rows[1][2],"HTTP 403");
  assert.equal(rows[2][3],"250 / 500 B");
});
