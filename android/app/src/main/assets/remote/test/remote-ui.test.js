const { test } = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
function helpers(extra={}) {
  const ctx={ window:{addEventListener(){}}, location:new URL("https://home.test/remote"),
    URL, AbortController, setTimeout, clearTimeout, Blob, atob, ...extra };
  for(const name of ["06-local-badges","06-remote-art"])
    vm.runInNewContext(fs.readFileSync(__dirname+"/../src/"+name+".js","utf8"),ctx);
  return ctx;
}
test("local indicators distinguish name variants, wrong artists and different works",()=>{
  const {match}=helpers().createLocalBadges();
  const row={title:"Café 夜曲", artist:"Sophie"};
  assert.equal(match({...row,title:"ＣＡＦＥ・夜曲 (2021 Remastered)"},row),"本地已有");
  assert.equal(match({...row,artist:"Anne"},row),"");
  assert.equal(match({...row,title:"Café 夜曲 (Live)"},row),"");
  assert.equal(match({...row,albumCard:true,title:"Cafe 夜曲 [豪华版]"},row),"本地有收录");
  assert.equal(match({title:"Nocturnes",artist:"X"},{title:"Nocturnez",artist:"X"}),"疑似已有");
  assert.equal(match({title:"Symphony 8",artist:"X"},{title:"Symphony 9",artist:"X"}),"");
});
test("authenticated covers shared across remote polling and device cards, never across accounts",async()=>{
  const calls=[];
  const art=helpers({fetch:async(path,opt)=>{
    calls.push([path,opt.headers.Authorization,opt.redirect]);
    return new Response("jpeg",{headers:{"Content-Type":"image/jpeg"}});
  }}).createRemoteArt();
  const cover="/artwork/r/abcdefghijklmnopqrstuvwx.jpg";
  const track={id:-1,cover};
  await art.prepare("/api/state?device=a",{nowPlaying:track},"Bearer test");
  assert.match(track.coverUrl,/^blob:/);
  const row={nowPlaying:{cover}};
  await art.prepare("/api/devices",{devices:[row]},"Bearer test");
  assert.equal(row.nowPlaying.coverUrl,track.coverUrl);
  await art.prepare("/api/state?device=b",{nowPlaying:{cover:"https://other.test"+cover}},"Bearer test");
  assert.deepEqual(calls,[[cover,"Bearer test","error"]]);
  await art.prepare("/api/state?device=b",{nowPlaying:{cover}},"Bearer new");
  assert.equal(calls.length,2);
});
test("numeric local artwork asks the selected device instead of opening a different server track",async()=>{
  const calls=[];
  const art=helpers({fetch:async(path,opt)=>{
    calls.push([path,JSON.parse(opt.body)]);
    return Response.json({result:{jpeg:"/9j/2Q=="}});
  }}).createRemoteArt();
  const track={id:-7,cover:"/api/artwork/-7"};
  await art.prepare("/api/state?device=abc",{nowPlaying:track},"Bearer test");
  assert.match(track.coverUrl,/^blob:/);
  assert.deepEqual(calls,[["/api/control?device=abc",{op:"artwork",id:-7}]]);
});
