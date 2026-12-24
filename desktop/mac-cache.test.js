const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { cache } = require('./mac-cache');
const { openStream } = require('./mac-stream');

test('warm start uses cached blocks only after validating the same file and session', async t => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(),'lr-range-'));
  t.after(()=>fs.rm(dir,{recursive:true,force:true}));
  const data=Buffer.alloc(130000,7);
  const requests=[];
  const server=async ({headers})=>{
    const [,a,b]=/bytes=(\d+)-(\d+)/.exec(headers.Range);
    const end=Math.min(+b,data.length-1);
    requests.push(end);
    return new Response(data.subarray(+a,end+1),{status:206,headers:{
      'Content-Range': 'bytes '+a+'-'+end+'/'+data.length
    }});
  };
  const store=cache(dir);
  const init=()=>openStream(store.track('server/1',server));
  const warm=await init();
  assert.deepEqual(await warm.read(0),data);
  assert.deepEqual(requests,[65535,129999]);
  const replay=await init();
  assert.deepEqual(await replay.read(0),data);
  assert.deepEqual(requests,[65535,129999,65535]);
  await assert.rejects(openStream(store.track('server/1',async()=>new Response('',{status:401}))),/401/);
  data.fill(13);
  assert.deepEqual(await (await init()).read(0),data);
  await store.clear();
  assert.deepEqual(await fs.readdir(dir),[]);
});

test('slow fetch grows prefetch and fast reads shrink it', async()=>{
  const block=4*1024*1024;
  const levels=[];
  let time=0;
  const previous=global.performance;
  global.performance={now:()=>time};
  try {
    const stream=await openStream(async ({headers})=>{
      const [,a,b]=/bytes=(\d+)-(\d+)/.exec(headers.Range);
      time+=+a===block?900:10;
      return new Response(Buffer.alloc(block,+a/block),{status:206,headers:{
        'Content-Range':'bytes '+a+'-'+b+'/'+(4*block)
      }});
    },undefined,m=>levels.push(m.bufferMiB));
    await new Promise(setImmediate);
    time+=200;
    assert.equal((await stream.read(block))[0],1);
    await new Promise(setImmediate);
    time+=1000;
    assert.equal((await stream.read(2*block))[0],2);
    assert.deepEqual(levels,[4,8,4]);
  } finally {global.performance=previous;}
});
