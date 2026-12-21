const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");

const context = vm.createContext({composerGuide: require("../../classical/guide.json").composers});
for (const src of ["40-classical-guide", "42-classical-performers"])
  vm.runInContext(readFileSync(join(__dirname, "../src/" + src + ".js"), "utf8"), context);

const person = { key:"cello", name:"独奏" };
const partner = { key:"piano", name:"钢琴" };
const group = { key:"group", name:"乐团" };
const first = {workKey:"field::cat:h24#no1", composer:"John Field", composerKey:"field", title:"Nocturne",
  recordingKey:"A", firstTrackId:"-1001", albumKey:"box", credits:[person,partner,partner]};
const second = {...first, recordingKey:"B", firstTrackId:"-1002", credits:[person,group]};
const third = {...first, workKey:"bach::cat:bwv988", composer:"巴赫", composerKey:"bach"};
const profile = {...person, recordings:[first, first, second, third, {...second,recordingKey:"C", credits:[partner,group]}]};

test("credits and album counts come from the same performances, even in a box set",()=>{
  const data = context.performerCatalogue(profile,{},"");
  assert.equal(data.recordings.length,3);
  assert.equal(data.partners.length,2);
  assert.equal(data.partners[0].key,partner.key);
  assert.equal(data.partners[0].count,2);
  assert.equal(data.composers[0].count,2);
  assert.equal(data.albums.length,1);
  assert.equal(data.albums[0].count,3);
});

test("a collaborator, a composer and a search term select the exact recording",()=>{
  const state = {partnerKey:"group", repertoireKey:"field"};
  const data = context.performerCatalogue(profile,state,"夜曲");
  assert.equal(data.visible.length,1);
  assert.equal(data.visible[0].recordingKey,"B");
  assert.equal(data.visible[0].firstTrackId,"-1002");
  assert.equal(data.albums[0].count,1);
  assert.equal(context.performerCatalogue(profile,state,"巴赫").visible.length,0);
  assert.equal(context.performerCatalogue(profile,{partnerKey:"unknown"},"").visible.length,0);
});

test("solo performances remain accessible without suggesting a collaborator",()=>{
  const data = context.performerCatalogue({...person,recordings:[{...first,credits:[person]}]},{},"");
  assert.equal(data.visible.length,1);
  assert.equal(data.partners.length,0);
});
