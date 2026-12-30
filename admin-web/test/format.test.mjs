import assert from "node:assert/strict";
import test from "node:test";

import { fmtAudioSpec, fmtBytes, fmtDuration, fmtEta, fmtSpeed, fmtTrackTime, qualityLabel } from "../src/utils/format.ts";

test("fmtBytes formats human readable units", () => {
  assert.equal(fmtBytes(0), "0 B");
  assert.equal(fmtBytes(512), "512 B");
  assert.equal(fmtBytes(1536), "1.50 KB");
  assert.equal(fmtBytes(10 * 1024 * 1024), "10.0 MB");
});

test("fmtAudioSpec formats lossless and hi-res audio specs", () => {
  assert.equal(fmtAudioSpec("flac", 24, 96000), "FLAC · 24bit · 96kHz");
  assert.equal(fmtAudioSpec("flac", 16, 44100), "FLAC · 16bit · 44.1kHz");
  assert.equal(fmtAudioSpec("", 0, 0), "-");
});

test("time and speed formatters handle boundaries", () => {
  assert.equal(fmtTrackTime(185), "3:05");
  assert.equal(fmtEta(3665), "1:01:05");
  assert.equal(fmtDuration(90061), "1天 1小时 1分");
  assert.equal(fmtSpeed(2.5 * 1024 * 1024), "2.50 MB/s");
  assert.equal(qualityLabel(3), "原盘 302 直通");
});
