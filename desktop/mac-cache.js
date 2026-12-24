// Private, bounded range cache. Revalidate the first 64 KiB through the
// current Electron session before reusing anything from a previous play.
const fs = require("node:fs/promises");
const path = require("node:path");
const { createHash, randomUUID } = require("node:crypto");
const hash = value => createHash("sha256").update(value).digest("hex");
const prefix = 65536;
const block = 4 * 1024 * 1024;
const limit = 1024 ** 3;
function cache(directory, budget = limit) {
  let trim;
  async function prune(clear = false) {
    const entries = await fs.readdir(directory).catch(() => []);
    const files = await Promise.all(entries.filter(n => /^[a-f0-9]{64}-\d+\.part$/.test(n)).map(async name => {
      const file = path.join(directory, name);
      const info = await fs.stat(file).catch(() => null);
      return info && { file, size: info.size, time: info.mtimeMs };
    }));
    let bytes = 0;
    for (const item of files.filter(Boolean).sort((a,b) => b.time - a.time)) {
      bytes += item.size;
      if (clear || bytes > budget) await fs.unlink(item.file).catch(() => {});
    }
  }
  async function put(file, data) {
    const tmp = file + "." + randomUUID();
    try {
      await fs.mkdir(directory, { recursive: true, mode: 0o700 });
      await fs.writeFile(tmp, data, { mode: 0o600, flag: "wx" });
      await fs.rename(tmp, file);
      if (!trim) trim = setTimeout(() => { trim = null; prune().catch(() => {}); }, 1000);
    } catch { await fs.unlink(tmp).catch(() => {}); }
  }
  function track(identity, fetchTrack, report) {
    let key, size;
    return async opts => {
      const match = /^bytes=(\d+)-(\d+)$/.exec(opts.headers.Range);
      const start = Number(match[1]), end = Number(match[2]);
      if (!key && !start) {
        const probe = await fetchTrack({ ...opts, headers: { Range: 'bytes=0-65535' } });
        if (probe.status !== 206) return probe;
        const range = /^bytes 0-(\d+)\/(\d+)$/.exec(probe.headers.get("content-range"));
        if (!range || +range[1] >= prefix) return probe;
        size = +range[2];
        if (size <= prefix) return probe;
        const data = Buffer.from(await probe.arrayBuffer());
        if (data.length !== prefix) throw Object.assign(Error("原盘头部不完整"), {retryable:true});
        key = hash(JSON.stringify([identity,size,probe.headers.get("etag"),probe.headers.get("last-modified"),hash(data)]));
      }
      if (!key || start % block || end < Math.min(start + block,size)-1) return fetchTrack(opts);
      const file = path.join(directory, key + "-" + start + ".part");
      const length = Math.min(block,size-start);
      let bytes = await fs.readFile(file).catch(() => null);
      const hit = bytes?.length === length;
      if (!hit) {
        const res = await fetchTrack(opts);
        if (res.status !== 206 || res.headers.get("content-range") !==
            `bytes ${start}-${start+length-1}/${size}`) return res;
        bytes = Buffer.from(await res.arrayBuffer());
        if (bytes.length !== length) throw Object.assign(Error("原盘流中断"), {retryable:true});
        await put(file, bytes);
      } else {
        const now = new Date();
        fs.utimes(file, now, now).catch(() => {});
      }
      report?.({ cacheHit: hit });
      return new Response(bytes, { status: 206, headers: {
        "Content-Range": `bytes ${start}-${start+length-1}/${size}`
      }});
    };
  }
  return { track, clear: () => prune(true) };
}
module.exports = { cache };
