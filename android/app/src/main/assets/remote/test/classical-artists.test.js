const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require("node:vm");
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const profiles = require('../../classical/artists.json');
const {composers} = require('../../classical/guide.json');
const app = vm.createContext({classicalArtists:profiles, composerGuide:composers});
for (const script of ['38-classical-compare', '40-classical-guide', '41-classical-recordings', '43-classical-artists', '44-classical-coverage'])
  vm.runInContext(readFileSync(join(__dirname, '../src/' + script + '.js'), 'utf8'),app);

test('the local biographies ship with genuine image formats and linked attribution', () => {
  assert.equal(new Set(profiles.map(a=>a.id)).size, profiles.length);
  assert.ok(profiles.length >= 14 && composers.length >= 30);
  for (const p of [...profiles, ...composers.filter(c=>c.image)]) {
    const {image} = p;
    assert.ok(p.bio && p.years && p.origin && image.credit && image.license);
    for (const url of [p.source, image.url, image.licenseUrl])
      assert.match(url, /^https:\/\//);
    const path = (p.id ? "artist_" + p.id : p.key) + "." + (image.ext || "jpg");
    assert.match(path, /^[a-z_]{1,40}\.(jpg|png)$/);
    const bytes = readFileSync(join(__dirname,'../../classical/portraits',path));
    assert.equal(bytes.readUInt16BE(), path.endsWith('.png') ? 0x8950 : 0xffd8);
    assert.ok(image.position >= 0 && image.position <= 100);
  }
});

test('only explicit aliases identify people and never an entire joint credit', () => {
  for (const profile of profiles) {
    assert.equal(app.artistBioFor({key:profile.latin}),profile);
    assert.equal(app.artistBioFor({name:profile.name}),profile);
  }
  assert.equal(app.artistBioFor({key:'Andras Schiff'}).id, 'andras_schiff');
  assert.equal(app.artistBioFor({name:'小澤征爾'}).id, 'seiji_ozawa');
  assert.equal(app.artistBioFor({key:'Murray Perahia, Yo-Yo Ma, Sir Colin Davis'}),null);
  assert.equal(app.artistBioFor({key:'Yo-Yo Ma',name:'小泽征尔'}),null);
  const index=app.buildArtistIndex([{name:'A',aliases:['Shared']},{name:'B',aliases:['Shared']}]);
  assert.equal(app.artistBioFor({key:'shared'},index),null);
});

test('instrument and alternate name search keep the original directory key', () => {
  const row={name:'希夫 · András Schiff', key:'andrás schiff'};
  const expanded=app.addArtistMatches([], [row,{name:'unknown'}], app.artistSearchProfiles('钢琴 Schiff'));
  assert.equal(expanded.length,1);
  assert.equal(expanded[0],row);
  assert.equal(app.addArtistMatches([row], [row], app.artistSearchProfiles('Schiff')).length,1);
});

test('listening cues do not offer an incomplete cycle or a rehearsal', () => {
  const bio=profiles.find(p=>p.id==='herbert_von_karajan');
  const row={workKey:bio.pick.workKey,recordingKey:'take',movementCount:4,firstTrackId:'-22'};
  const partial={...row,movementCount:3}, rehearsal={...row,rehearsal:true};
  assert.equal(app.artistSelection(bio,[partial,rehearsal]),null);
  assert.equal(app.artistSelection(bio,[partial,row]),row);
  assert.equal(app.artistSelection(bio,[{...row,workKey:'other'}]),null);
});

test('an artist cue rechecks the credit, identity and explicit sequence before playback', () => {
  const pick={workKey:'beethoven::cat:op92',recordingKey:'take',movementCount:4,firstTrackId:-1};
  const tracks=['I. Allegro','II. Largo','III. Presto','IV. Finale'].map((title,i)=>({title,id:-1-i}));
  const version={recordingKey:'take',credits:[{key:'conductor'}],tracks};
  const detail={key:pick.workKey,performances:[version]};
  assert.ok(app.verifyArtistTake(pick,'conductor',detail,tracks));
  assert.equal(app.verifyArtistTake(pick,'other',detail,tracks),false);
  assert.equal(app.verifyArtistTake({...pick,firstTrackId:-21},'conductor',detail,tracks),false);
  tracks[3].title='III. Presto';
  assert.equal(app.verifyArtistTake(pick,'conductor',detail,tracks),false);
});
