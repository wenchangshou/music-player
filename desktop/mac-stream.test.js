const { test } = require("node:test");
const assert = require("node:assert/strict");
const { openStream } = require("./mac-stream");
const block = 4 * 1024 * 1024;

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
