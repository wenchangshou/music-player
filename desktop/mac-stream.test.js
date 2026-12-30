const { test } = require("node:test");
const assert = require("node:assert/strict");
const { openStream, buildStreamUrl } = require("./mac-stream");
const block = 4 * 1024 * 1024;
const page = 256 * 1024;

test("seeks beyond 1 GiB without reading intervening data", async () => {
  const size = 3 * 1024 ** 3 + 92;
  const offsets = [];
  const stream = await openStream(async ({ headers }) => {
    const [, a, b] = /bytes=(\d+)-(\d+)/.exec(headers.Range);
    const start = Number(a), end = Math.min(size - 1, Number(b));
    offsets.push(start);
    return new Response(Buffer.alloc(end - start + 1, start / block % 251), {
      status: 206, headers: { "Content-Range": `bytes ${start}-${end}/${size}` },
    });
  });
  assert.equal(stream.size, size);
  assert.equal((await stream.read(block))[0], 1);
  assert.equal((await stream.read(size - 92)).length, 92);
  assert.deepEqual(offsets, [0, block, block * 2, size - 92]);
});

test("one continuous response preserves bytes across unaligned block boundaries", async () => {
  const data = Buffer.alloc(block * 2 + 99);
  data[block] = 45;
  data[block * 2] = 66;
  let requests = 0;
  const stream = await openStream(async () => {
    requests++;
    return new Response(new ReadableStream({
      start(c) {
        c.enqueue(data.subarray(0, block - 10));
        c.enqueue(data.subarray(block - 10));
        c.close();
      }
    }), { headers: { "Content-Length": String(data.length) } });
  });
  assert.equal((await stream.read(block))[0], 45);
  assert.equal((await stream.read(2 * block))[0], 66);
  assert.equal(requests, 1);
});

test("refuses a response from the wrong byte offset", async () => {
  await assert.rejects(openStream(async () => new Response("bad", {
    status: 206, headers: { "Content-Range": "bytes 3-5/6" },
  })), /位置错误/);
});

test("retries a transient HTTP failure and a truncated block at the same offset", async () => {
  const calls=[], reports=[];
  const stream = await openStream(async ({headers})=>{
    calls.push(headers.Range);
    if(calls.length===1) return new Response(null,{status:503});
    return new Response(calls.length===2?"xy":"abcd",{
      status:206, headers:{"Content-Range":"bytes 0-3/4"}
    });
  }, undefined, state=>{ if(state.retry!==undefined) reports.push(state.retry); });
  assert.equal((await stream.read(0)).toString(),"abcd");
  assert.deepEqual(calls,["bytes=0-4194303","bytes=0-4194303","bytes=0-3"]);
  assert.deepEqual(reports,[1,2,0]);
});

test("cancels backoff immediately on a track change", async () => {
  const controller=new AbortController();
  let calls=0;
  await assert.rejects(openStream(async ()=>{
    calls++;
    throw new TypeError("fetch failed");
  }, controller.signal, m=>{ if(m.retry) controller.abort(); }),{name:"AbortError"});
  assert.equal(calls,1);
});

test("never retries authorization failures", async () => {
  let calls=0;
  await assert.rejects(openStream(async ()=>{
    calls++;
    return new Response(null,{status:403});
  }),/403/);
  assert.equal(calls,1);
});

test("buildStreamUrl appends native=alac,aiff,aif and validates origin/path", () => {
  const u = buildStreamUrl("/api/stream/42?cid=abc&start=12.5&extra=drop", "https://stream.5ifly.art");
  assert.equal(u.origin, "https://stream.5ifly.art");
  assert.equal(u.pathname, "/api/stream/42");
  assert.equal(u.searchParams.get("q"), "3");
  assert.equal(u.searchParams.get("proxy"), "1");
  assert.equal(u.searchParams.get("dsd"), "1");
  assert.equal(u.searchParams.get("native"), "alac,aiff,aif");
  assert.equal(u.searchParams.get("cid"), "abc");
  assert.equal(u.searchParams.get("start"), "12.5");
  assert.equal(u.searchParams.get("extra"), null);

  const nonDsd = buildStreamUrl("/api/stream/7", "http://127.0.0.1:8880", { dsd: false, maxSr: 176400, native: "" });
  assert.equal(nonDsd.searchParams.get("dsd"), null);
  assert.equal(nonDsd.searchParams.get("maxSr"), "176400");
  assert.equal(nonDsd.searchParams.get("native"), null);

  assert.equal(buildStreamUrl("https://evil.example/api/stream/1", "https://stream.5ifly.art"), null);
  assert.equal(buildStreamUrl("/api/other/1", "https://stream.5ifly.art"), null);
});

test("graceful sequential streaming fallback handles unbounded responses without Content-Length", async () => {
  const totalLen = block + page + 777;
  const payload = Buffer.alloc(totalLen);
  payload.write("fLaC", 0, "ascii");
  payload[block] = 0x5a;
  payload[block + page] = 0xa5;
  payload[totalLen - 1] = 0x3c;
  const reports = [];
  let requests = 0;

  const stream = await openStream(async () => {
    requests++;
    return new Response(new ReadableStream({
      start(c) {
        // Chunked response without Content-Length header
        c.enqueue(payload.subarray(0, block));
        c.enqueue(payload.subarray(block));
        c.close();
      }
    }), { status: 200 });
  }, undefined, m => reports.push(m));

  assert.equal(stream.sequential, true);
  assert.equal(stream.unbounded, true);
  assert.equal(stream.size, 0);
  assert.ok(reports.some(r => r.sequential === true));

  const p0 = await stream.read(0);
  assert.equal(p0.toString("ascii", 0, 4), "fLaC");
  assert.equal(p0.length, page);

  const pBlock = await stream.read(block);
  assert.equal(pBlock[0], 0x5a);
  assert.equal(pBlock.length, page);

  const pTail = await stream.read(block + page);
  assert.equal(pTail.length, 777);
  assert.equal(pTail[0], 0xa5);
  assert.equal(pTail[776], 0x3c);

  // Final size discovered upon EOF, and block 0 header remains readable
  assert.equal(stream.size, totalLen);
  assert.equal(stream.unbounded, false);
  assert.equal((await stream.read(0)).toString("ascii", 0, 4), "fLaC");
  assert.equal((await stream.read(totalLen)).length, 0);
  assert.equal(requests, 1);
  stream.close();
});
