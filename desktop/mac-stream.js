// Decoder requests aligned 256 KiB pages over a private socket. Network reads
// run one to four blocks ahead; neither a file path nor credentials go to the decoder.
const BLOCK = 4 * 1024 * 1024;
const PAGE = 256 * 1024;

async function openStream(fetchTrack, signal, report) {
  let size, active, sequential;
  const ahead = new Map();
  let depth = 1, lastRead = 0, pending = Promise.resolve();
  async function request(offset) {
    for (let attempt=0; ; attempt++) {
      signal?.throwIfAborted();
      try {
        const result = await readBlock(offset);
        if (attempt) report?.({ retry: 0 });
        return result;
      } catch (err) {
        signal?.throwIfAborted();
        if (attempt>=2 || !(err.retryable || err instanceof TypeError ||
            /^(ECONNRESET|ETIMEDOUT|EPIPE|ERR_NETWORK_CHANGED|ERR_INTERNET_DISCONNECTED)$/.test(err.code) ||
            /^net::ERR_/.test(err.message))) throw err;
        // Never continue a partially consumed response at the wrong offset.
        const old = sequential;
        sequential = null;
        old?.reader.cancel().catch(()=>{});
        report?.({ retry: attempt+1 });
        await require("node:timers/promises").setTimeout(250 * 3**attempt, undefined, {signal});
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
        res.body?.cancel().catch(()=>{});
        throw Object.assign(Error("原盘请求失败 HTTP " + res.status),
          { retryable: [408,500,502,503,504].includes(res.status) });
      }
      const range = /^bytes (\d+)-(\d+)\/(\d+)$/.exec(res.headers.get("content-range"));
      if (res.status === 206 && (!range || Number(range[1]) !== offset))
        throw Error("服务器返回的原盘位置错误");
      const total = Number(range?.[3] || res.headers.get("content-length"));
      if (size && total && size !== total) throw Error("播放期间原盘大小改变");
      if (!size) size = total;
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
    if (!sequential || input.offset === size) await input.reader.cancel().catch(() => {});
    if (size && used !== buf.length) throw Object.assign(Error("原盘流中断或数据不完整"), {retryable:true});
    if (!size && used < BLOCK) size = offset + used;
    if (!size && buf.toString("ascii", 0, 4) === "DSD ") size = Number(buf.readBigUInt64LE(12));
    if (!size && buf.toString("ascii", 0, 4) === "FRM8") size = Number(buf.readBigUInt64BE(4)) + 12;
    return { offset, bytes: buf.subarray(0, used) };
  }
  function prefetch() {
    if (signal?.aborted) return;
    for (let i=1; i<=depth; i++) {
      const offset = active.offset + i*BLOCK;
      if (offset>=size || ahead.has(offset)) continue;
      const result = pending.then(async () => {
        signal?.throwIfAborted();
        const before = performance.now();
        const part = await request(offset);
        part.elapsed = performance.now()-before;
        return part;
      }).catch(error => ({ error }));
      ahead.set(offset,result);
      pending = result;
    }
    report?.({ bufferMiB: depth*4 });
  }
  active = await request(0);
  if (!size || !Number.isSafeInteger(size)) throw Error("原盘缺少文件长度，无法定位");
  lastRead = performance.now();
  prefetch();
  async function read(offset) {
    if (!Number.isSafeInteger(offset) || offset < 0 || offset >= size) throw Error("原盘定位越界");
    if (offset < active.offset || offset >= active.offset + active.bytes.length) {
      const start = Math.floor(offset / BLOCK) * BLOCK;
      const buffered = ahead.get(start);
      for (const key of ahead.keys()) if (key<=start || key>start+depth*BLOCK) ahead.delete(key);
      const before = performance.now();
      if (!buffered) await pending;
      active = buffered ? await buffered : await request(start);
      if (active.error) throw active.error;
      const consumed = before-lastRead;
      if (buffered && report && consumed>100) {
        if (active.elapsed>consumed*0.55 || performance.now()-before>100) depth=Math.min(4,depth+1);
        else if (active.elapsed<consumed*0.2) depth=Math.max(1,depth-1);
      }
      lastRead=performance.now();
      prefetch();
    }
    const i = offset - active.offset;
    return active.bytes.subarray(i, i + PAGE);
  }
  return { size, read };
}
module.exports = { openStream };
