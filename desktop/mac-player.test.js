const { test } = require("node:test");
const assert = require("node:assert/strict");
const { PassThrough } = require("node:stream");
const { EventEmitter, once } = require("node:events");
const { readFileSync } = require("node:fs");
const { createContext, runInContext } = require("node:vm");

test("paused seek ignores stale timestamps and resumes on the last confirmed position", async () => {
  const events = new EventEmitter(), updates = [], launches = [];
  const mocks = {
    electron: {app:{getPath:()=>"/unused"}},
    "./mac-cache": { cache:()=>({}) },
    "./mac-stream": { openStream:async ()=>({size:1234}) },
    "node:child_process": { spawn(_, args) {
      launches.push(args);
      const child = Object.assign(new EventEmitter(), {
        stdin:new PassThrough(), stdout:new PassThrough(),stdio:{3:new PassThrough()}
      });
      child.stdin.on("finish",()=>child.emit("close"));
      queueMicrotask(()=>events.emit("started",child));
      return child;
    }}
  };
  const context = createContext({module:{},require:id=>mocks[id]??require(id),__dirname,AbortController,queueMicrotask});
  runInContext(readFileSync(require.resolve("./mac-player"),"utf8"),context);
  const player=context.module.exports.player();
  const finished=player.start({id:"test"},()=>{},m=>updates.push(m),0,0);
  const [child]=await once(events,"started");
  const tick=m=>child.stdout.write(JSON.stringify(m)+"\n");
  let commands=""; child.stdin.on("data",chunk=>commands+=chunk);
  player.control("pause",true);
  player.control("seek",5);
  player.control("seek",3.5);
  await new Promise(resolve=>setImmediate(resolve)); assert.equal(commands,"pause\nseek 5 1\nseek 3.5 2\n");
  tick({time:1});
  tick({time:5,seeked:true,serial:1});
  tick({time:3.5,seeked:true,serial:2});
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(updates.filter(m=>m.time).map(m=>m.time),[3.5]);
  player.interrupt("睡眠暂停");
  await finished;
  player.recover();
  await once(events,"started");
  assert.deepEqual(Array.from(launches[1]),["test","1234","3.5","0","1"]);
  player.shutdown();
});
