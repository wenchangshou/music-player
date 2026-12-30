// Decoder requests aligned 256 KiB pages over a private socket. Network reads
// run one to four blocks ahead; neither a file path nor credentials go to the decoder.
// Also supports server stream URL construction (?native=alac,aiff,aif) and graceful
// sequential streaming fallback when Content-Length is absent on live FFmpeg streams.
const BLOCK = 4 * 1024 * 1024;
const PAGE = 256 * 1024;
const MAX_SEQ_BLOCKS = 6; // Keep block 0 + up to 5 recent 4 MiB blocks in sequential mode

function buildStreamUrl(rawSrc, origin, opts = {}) {
  const { dsd = true, native = "alac,aiff,aif", maxSr = 0 } = opts;
  let url;
  try {
    url = new URL(rawSrc, origin);
  } catch {
    return null;
  }
  if (url.origin !== origin || !/^\/api\/stream\/-?\d+$/.test(url.pathname)) return null;
  const target = new URL(url.pathname, origin);
  target.searchParams.set("q", "3");
  target.searchParams.set("proxy", "1");
  if (dsd) target.searchParams.set("dsd", "1");
  else if (maxSr > 0) target.searchParams.set("maxSr", String(Math.round(maxSr)));
  if (native) target.searchParams.set("native", native);
  for (const k of ["cid", "start"]) {
    if (url.searchParams.has(k)) target.searchParams.set(k, url.searchParams.get(k));
  }
  return target;
}

async function openStream(fetchTrack, signal, report) {
  let size, active, sequential;
  const ahead = new Map();
  const seqBlocks = new Map();
  let seqNextOffset = 0;
  let seqDone = false;
  let depth = 1, lastRead = 0, pending = Promise.resolve();

  function inferHeaderSize(buf) {
    if (buf.length >= 20 && buf.toString("ascii", 0, 4) === "DSD ") {
      const s = Number(buf.readBigUInt64LE(12));
      if (Number.isSafeInteger(s) && s > 0) return s;
    }
    if (buf.length >= 12 && buf.toString("ascii", 0, 4) === "FRM8") {
      const s = Number(buf.readBigUInt64BE(4)) + 12;
      if (Number.isSafeInteger(s) && s > 12) return s;
    }
    if (buf.length >= 12 && buf.toString("ascii", 0, 4) === "RIFF" && buf.toString("ascii", 8, 12) === "WAVE") {
      const chunk = buf.readUInt32LE(4);
      if (chunk > 36 && chunk !== 0xffffffff) return chunk + 8;
    }
    return 0;
  }

  async function request(offset) {
    for (let attempt = 0; ; attempt++) {
      signal?.throwIfAborted();
      try {
        const result = await readBlock(offset);
        if (attempt) report?.({ retry: 0 });
        return result;
      } catch (err) {
        signal?.throwIfAborted();
        if (attempt >= 2 || !(err.retryable || err instanceof TypeError ||
            /^(ECONNRESET|ETIMEDOUT|EPIPE|ERR_NETWORK_CHANGED|ERR_INTERNET_DISCONNECTED)$/.test(err.code) ||
            /^net::ERR_/.test(err.message))) throw err;
        // Never continue a partially consumed response at the wrong offset.
        const old = sequential;
        sequential = null;
        old?.reader.cancel().catch(() => {});
        report?.({ retry: attempt + 1 });
        await require("node:timers/promises").setTimeout(250 * 3 ** attempt, undefined, { signal });
      }
    }
  }

  async function readBlock(offset) {
    const end = Math.min(size ?? Infinity, offset + BLOCK) - 1;
    if (sequential && sequential.offset !== offset) {
      await sequential.reader.cancel().catch(() => {});
      sequential = null;
    }
    let input = sequential;
    if (!input) {
      const res = await fetchTrack({ signal, method: "GET", headers: { Range: `bytes=${offset}-${end}` } });
      if (!res.ok || !res.body) {
        res.body?.cancel().catch(() => {});
        throw Object.assign(Error("原盘请求失败 HTTP " + res.status),
          { retryable: [408, 500, 502, 503, 504].includes(res.status) });
      }
      const range = /^bytes (\d+)-(\d+)\/(\d+)$/.exec(res.headers.get("content-range"));
      if (res.status === 206 && (!range || Number(range[1]) !== offset))
        throw Error("服务器返回的原盘位置错误");
      const total = Number(range?.[3] || res.headers.get("content-length"));
      if (size && total && size !== total) throw Error("播放期间原盘大小改变");
      if (!size && Number.isSafeInteger(total) && total > 0) size = total;
      input = { reader: res.body.getReader(), offset: range ? offset : 0 };
      if (res.status === 200) sequential = input;
    }
    const buf = Buffer.allocUnsafe(Math.min(BLOCK, size ? size - offset : BLOCK));
    let used = 0;
    while (used < buf.length) {
      const value = input.tail || (await input.reader.read()).value;
      if (!value) break;
      const start = Math.min(offset - input.offset, value.length);
      const count = Math.min(value.length - start, buf.length - used);
      buf.set(value.subarray(start, start + count), used);
      used += count;
      input.offset += start;
      input.tail = start + count < value.length ? value.subarray(start + count) : null;
    }
    input.offset += used;
    if (!sequential || (size && input.offset === size)) {
      await input.reader.cancel().catch(() => {});
      if (sequential === input) sequential = null;
    }
    if (size && used !== buf.length) throw Object.assign(Error("原盘流中断或数据不完整"), { retryable: true });
    if (!size && used < BLOCK) {
      size = offset + used;
      seqDone = true;
      if (sequential === input) {
        await input.reader.cancel().catch(() => {});
        sequential = null;
      }
    }
    if (!size && offset === 0) {
      const inferred = inferHeaderSize(buf.subarray(0, used));
      if (inferred) size = inferred;
    }
    return { offset, bytes: buf.subarray(0, used) };
  }

  function storeSeqBlock(blockOffset, bytes) {
    seqBlocks.set(blockOffset, bytes);
    seqNextOffset = Math.max(seqNextOffset, blockOffset + bytes.length);
    if (seqBlocks.size > MAX_SEQ_BLOCKS) {
      // Always retain block 0 (container header); evict oldest non-zero block
      for (const k of seqBlocks.keys()) {
        if (k !== 0) {
          seqBlocks.delete(k);
          break;
        }
      }
    }
  }

  function prefetch() {
    if (signal?.aborted || !size) return;
    for (let i = 1; i <= depth; i++) {
      const offset = active.offset + i * BLOCK;
      if (offset >= size || ahead.has(offset)) continue;
      const result = pending.then(async () => {
        signal?.throwIfAborted();
        const before = performance.now();
        const part = await request(offset);
        part.elapsed = performance.now() - before;
        return part;
      }).catch(error => ({ error }));
      ahead.set(offset, result);
      pending = result;
    }
    report?.({ bufferMiB: depth * 4 });
  }

  active = await request(0);
  if (active.bytes.length === 0) throw Error("原盘流为空");

  const sequentialFallback = !size || !Number.isSafeInteger(size);
  if (sequentialFallback) {
    // Graceful sequential streaming fallback for unbounded FFmpeg/live streams
    // (e.g. first-play TIDAL Hi-Res DASH / APE / WV without Content-Length).
    storeSeqBlock(0, active.bytes);
    report?.({ sequential: true, bufferMiB: Math.max(1, Math.round(active.bytes.length / (1024 * 1024))) });
  } else {
    lastRead = performance.now();
    prefetch();
  }

  async function readSequential(offset) {
    if (!Number.isSafeInteger(offset) || offset < 0) throw Error("原盘定位越界");
    if (size && offset >= size) return Buffer.alloc(0);
    const start = Math.floor(offset / BLOCK) * BLOCK;
    while (!seqBlocks.has(start)) {
      if (seqDone || (size && start >= size)) return Buffer.alloc(0);
      if (start < seqNextOffset) throw Error("顺序流不支持向后大跨度跳转");
      if (!sequential) {
        seqDone = true;
        if (!size) size = seqNextOffset;
        return Buffer.alloc(0);
      }
      const nextBlock = await readBlock(seqNextOffset);
      if (nextBlock.bytes.length === 0) {
        seqDone = true;
        if (!size) size = seqNextOffset;
        return Buffer.alloc(0);
      }
      storeSeqBlock(nextBlock.offset, nextBlock.bytes);
      if (nextBlock.bytes.length < BLOCK) {
        seqDone = true;
        if (!size) size = nextBlock.offset + nextBlock.bytes.length;
      }
    }
    const blk = seqBlocks.get(start);
    const i = offset - start;
    if (i >= blk.length) return Buffer.alloc(0);
    return blk.subarray(i, Math.min(blk.length, i + PAGE));
  }

  async function read(offset) {
    if (sequentialFallback) return readSequential(offset);
    if (!Number.isSafeInteger(offset) || offset < 0 || offset >= size) throw Error("原盘定位越界");
    if (offset < active.offset || offset >= active.offset + active.bytes.length) {
      const start = Math.floor(offset / BLOCK) * BLOCK;
      const buffered = ahead.get(start);
      for (const key of ahead.keys()) if (key <= start || key > start + depth * BLOCK) ahead.delete(key);
      const before = performance.now();
      if (!buffered) await pending;
      active = buffered ? await buffered : await request(start);
      if (active.error) throw active.error;
      const consumed = before - lastRead;
      if (buffered && report && consumed > 100) {
        if (active.elapsed > consumed * 0.55 || performance.now() - before > 100) depth = Math.min(4, depth + 1);
        else if (active.elapsed < consumed * 0.2) depth = Math.max(1, depth - 1);
      }
      lastRead = performance.now();
      prefetch();
    }
    const i = offset - active.offset;
    return active.bytes.subarray(i, i + PAGE);
  }

  function close() {
    const old = sequential;
    sequential = null;
    old?.reader.cancel().catch(() => {});
  }

  return {
    get size() { return size || 0; },
    get unbounded() { return sequentialFallback && !seqDone && !size; },
    sequential: sequentialFallback,
    read,
    close,
  };
}

module.exports = { openStream, buildStreamUrl };
