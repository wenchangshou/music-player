// Run with node --experimental-strip-types --test test/download-progress.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { jobPercent, rateSummary, stageLabel } from "../src/utils/downloadProgress.ts";

const job = { state: "transferring", stage: "uploading", bytes: 999, total: 1000, speedBps: 1024 };

test("admin transfer percentages stop before the final file and database stages", () => {
  assert.equal(jobPercent(job), 99);
  assert.equal(stageLabel(job), "写入音频");
  for (const [stage, expected] of Object.entries({
    uploading: "正在保存文件", sidecars: "处理封面和歌词", database: "写入曲库", indexing: "更新索引",
    tagging: "写入标签中", remuxing: "封装无损中",
  })) {
    const current = { ...job, stage, bytes: job.total };
    assert.equal(stageLabel(current), expected);
    assert.equal(jobPercent(current), null);
    assert.equal(rateSummary([current], { speedBps: 1024 }), "");
  }
  assert.equal(jobPercent({ ...job, total: 0 }), null);
});

test("admin uses queue direction totals or computes them from jobs for old servers", () => {
  const jobs = [job, { ...job, stage: undefined, speedBps: 2048 }, { ...job, stage: "database" }];
  assert.equal(rateSummary(jobs, { speedBps: 4096 }), "下载 2 KB/s · 写入 1 KB/s");
  assert.equal(rateSummary(jobs, { downloadBps: 3072, writeBps: 0 }), "下载 3 KB/s");
  assert.equal(rateSummary([], { downloadBps: 0, writeBps: 5120 }), "写入 5 KB/s");
});
