const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const remoteDir = path.join(__dirname, "..");
const srcDir = path.join(remoteDir, "src");
const readSrc = name => fs.readFileSync(path.join(srcDir, name), "utf8");
const indexHtml = fs.readFileSync(path.join(remoteDir, "index.html"), "utf8");
const buildJs = fs.readFileSync(path.join(remoteDir, "build.js"), "utf8");

function makeMockElement(tag = "div", id = "") {
  const attrs = new Map();
  const listeners = new Map();
  const classes = new Set();
  const el = {
    tagName: tag.toUpperCase(),
    id,
    hidden: false,
    disabled: false,
    value: "",
    checked: false,
    textContent: "",
    innerHTML: "",
    title: "",
    href: "",
    src: "",
    type: "",
    tabIndex: -1,
    style: { cssText: "", setProperty() {} },
    dataset: {},
    children: [],
    parentElement: null,
    get className() { return [...classes].join(" "); },
    set className(val) {
      classes.clear();
      String(val || "").split(/\s+/).filter(Boolean).forEach(c => classes.add(c));
    },
    classList: {
      add(...cs) { cs.forEach(c => classes.add(c)); },
      remove(...cs) { cs.forEach(c => classes.delete(c)); },
      toggle(c, force) {
        const on = force === undefined ? !classes.has(c) : Boolean(force);
        if (on) classes.add(c); else classes.delete(c);
        return on;
      },
      contains(c) { return classes.has(c); }
    },
    setAttribute(k, v) { attrs.set(k, String(v)); if (k === "id") el.id = String(v); },
    getAttribute(k) { return k === "src" ? (el.src || null) : (attrs.get(k) ?? null); },
    removeAttribute(k) { attrs.delete(k); if (k === "src") el.src = ""; },
    addEventListener(ev, fn) {
      if (!listeners.has(ev)) listeners.set(ev, []);
      listeners.get(ev).push(fn);
    },
    removeEventListener(ev, fn) {
      const list = listeners.get(ev);
      if (list) listeners.set(ev, list.filter(f => f !== fn));
    },
    dispatch(ev, eventObj = {}) {
      const e = { target: el, preventDefault() {}, stopPropagation() {}, ...eventObj };
      for (const fn of [...(listeners.get(ev) || [])]) fn(e);
      if (ev === "click" && typeof el.onclick === "function") el.onclick(e);
      return e;
    },
    click() { return el.dispatch("click"); },
    append(...nodes) {
      for (const n of nodes) {
        if (n && typeof n === "object") {
          if (n._isFragment) {
            el.append(...n.children);
          } else {
            if (n.parentElement) {
              n.parentElement.children = n.parentElement.children.filter(c => c !== n);
            }
            n.parentElement = el;
            el.children.push(n);
          }
        }
      }
    },
    appendChild(n) { el.append(n); return n; },
    prepend(n) {
      if (n && typeof n === "object") {
        n.parentElement = el;
        el.children.unshift(n);
      }
    },
    replaceChildren(...nodes) { el.children = []; el.append(...nodes); },
    remove() {
      if (el.parentElement) {
        el.parentElement.children = el.parentElement.children.filter(c => c !== el);
        el.parentElement = null;
      }
    },
    hasChildNodes() { return el.children.length > 0; },
    querySelector(sel) {
      if (sel.startsWith("#")) {
        const want = sel.slice(1);
        const found = el.children.find(c => c.id === want);
        if (found) return found;
      }
      if (sel.startsWith(".")) {
        const cls = sel.slice(1);
        for (const c of el.children) {
          if (c.classList?.contains(cls) || c.className?.split(/\s+/).includes(cls)) return c;
          const deep = c.querySelector?.(sel);
          if (deep) return deep;
        }
      }
      for (const c of el.children) {
        if (c.tagName === sel.toUpperCase()) return c;
        const deep = c.querySelector?.(sel);
        if (deep) return deep;
      }
      return null;
    },
    querySelectorAll(sel) {
      const out = [];
      const visit = node => {
        for (const c of node.children || []) {
          if (sel.startsWith(".") && (c.classList?.contains(sel.slice(1)) || c.className?.split(/\s+/).includes(sel.slice(1)))) {
            out.push(c);
          } else if (c.tagName === sel.toUpperCase()) {
            out.push(c);
          }
          visit(c);
        }
      };
      visit(el);
      return out;
    },
    focus() {},
    closest() { return null; }
  };
  return el;
}

// 1. Deterministic build & static safety checks
test("build.js uses deterministic tie-breaker sort and watches artists.json", () => {
  assert.match(buildJs, /numA\s*-\s*numB\s*\|\|\s*a\.localeCompare\(b\)/);
  assert.match(buildJs, /fs\.watch\(artistsPath,\s*build\)/);
  const unsorted = ["06-view-services.js", "06-utils.js", "06-remote-art.js", "06-local-badges.js"];
  const sorted = [...unsorted].sort((a, b) => {
    const numA = parseInt(a.match(/^(\d+)/)[1], 10);
    const numB = parseInt(b.match(/^(\d+)/)[1], 10);
    return numA - numB || a.localeCompare(b);
  });
  assert.deepEqual(sorted, [
    "06-local-badges.js",
    "06-remote-art.js",
    "06-utils.js",
    "06-view-services.js"
  ]);
});

test("no native window.prompt(), confirm(), or dishonest 64-bit WebAudio DSP labels remain", () => {
  const files = fs.readdirSync(srcDir).filter(f => f.endsWith(".js"));
  for (const file of files) {
    const src = readSrc(file);
    assert.equal(/\bwindow\.prompt\s*\(/.test(src), false, `${file} still calls window.prompt()`);
    assert.equal(/(?<![.\w])confirm\s*\(/.test(src), false, `${file} still calls native confirm()`);
    assert.equal(/64-bit\s+WebAudio/i.test(src), false, `${file} still claims 64-bit WebAudio DSP`);
  }
  assert.equal(/64-bit\s+WebAudio/i.test(indexHtml), false, "index.html still claims 64-bit WebAudio DSP");
});

// 2. Honest Signal Path model (q=3, q=0, q=1, q=2, 32-bit Float DSP, Desktop Exclusive USB) & event separation
test("buildSignalPathModel accurately reflects stream quality tiers, 32-bit Float DSP, and Desktop Exclusive USB", () => {
  const elems = new Map();
  const getEl = id => {
    if (!elems.has(id)) {
      const e = makeMockElement("div", id);
      if (id === "signalPathModal") e.hidden = true;
      elems.set(id, e);
    }
    return elems.get(id);
  };
  let verifyCalls = 0;
  const apiCalls = [];
  const ctx = {
    $: getEl,
    escapeHtml: s => String(s ?? ""),
    document: {
      addEventListener() {},
      getElementById: getEl,
      createElement: t => makeMockElement(t)
    },
    sessionStorage: { getItem: () => null, setItem() {} },
    window: {
      verifyCurrentTrackLossless() { verifyCalls++; }
    },
    webPlayerMode: true,
    lastState: {
      playing: true,
      nowPlaying: { id: -10, title: "Mahler 5", audioFormat: "FLAC", lossless: true, bitDepth: 24, sampleRate: 96000 }
    },
    call: async (op, body) => { apiCalls.push([op, body]); return {}; },
    toast() {},
    autoDjEnabled: true
  };
  vm.runInNewContext(readSrc("09-queue.js"), ctx);

  // Clicking #qualityBadge ONLY opens #signalPathModal and never triggers verifyCurrentTrackLossless()
  assert.equal(getEl("signalPathModal").hidden, true);
  getEl("qualityBadge").click();
  assert.equal(getEl("signalPathModal").hidden, false);
  assert.equal(verifyCalls, 0);

  // Clicking dedicated #btnSignalPathVerify inside Signal Path invokes verifyCurrentTrackLossless()
  getEl("btnSignalPathVerify").click();
  assert.equal(verifyCalls, 1);

  // Queue reorder helper calls op:"move" with from/to
  ctx.moveQueueItem(2, 1);
  assert.deepEqual(structuredClone(apiCalls[0]), ["move", { from: 2, to: 1 }]);

  const losslessTrack = {
    id: -10,
    title: "Mahler 5",
    audioFormat: "FLAC",
    lossless: true,
    bitDepth: 24,
    sampleRate: 96000
  };

  // q=3 lossless passthrough
  const q3 = ctx.buildSignalPathModel({
    track: losslessTrack,
    state: { playing: true },
    isWebPlayer: true,
    streamQuality: "3",
    gapless: true
  });
  assert.equal(q3.grade, "lossless");
  assert.match(q3.gradeTitle, /无损直通/);

  // q=0 SoX 28-bit resampled FLAC — never claims lossless passthrough
  const q0 = ctx.buildSignalPathModel({
    track: losslessTrack,
    state: { playing: true },
    isWebPlayer: true,
    streamQuality: "0",
    gapless: true
  });
  assert.equal(q0.grade, "enhanced");
  assert.doesNotMatch(q0.gradeTitle, /无损直通/);
  assert.match(q0.nodes[1].detail, /SoX 28-bit.*48 kHz FLAC/);

  // 88.2kHz source on q=0 resamples to 44.1 kHz family
  const q0_44 = ctx.buildSignalPathModel({
    track: { ...losslessTrack, sampleRate: 88200 },
    state: { playing: true },
    isWebPlayer: true,
    streamQuality: "0"
  });
  assert.match(q0_44.nodes[1].detail, /44\.1 kHz FLAC/);

  // q=1 320k AAC & q=2 128k AAC — never claim lossless passthrough
  const q1 = ctx.buildSignalPathModel({ track: losslessTrack, isWebPlayer: true, streamQuality: "1" });
  assert.equal(q1.grade, "highquality");
  assert.match(q1.nodes[1].detail, /320 kbps AAC/);
  assert.doesNotMatch(q1.gradeTitle, /无损/);

  const q2 = ctx.buildSignalPathModel({ track: losslessTrack, isWebPlayer: true, streamQuality: "2" });
  assert.equal(q2.grade, "highquality");
  assert.match(q2.nodes[1].detail, /128 kbps AAC/);
  assert.doesNotMatch(q2.gradeTitle, /无损/);

  // WebAudio PEQ active -> honest 32-bit Float WebAudio DSP
  const peqModel = ctx.buildSignalPathModel({
    track: losslessTrack,
    isWebPlayer: true,
    streamQuality: "3",
    peq: { enabled: true, preampDb: -3.2, bands: Array.from({ length: 6 }, (_, i) => ({ type: "peaking", freq: 100 * (i + 1), gainDb: 2, q: 1.4 })) },
    peqPresetName: "AutoEQ"
  });
  assert.equal(peqModel.grade, "enhanced");
  assert.match(peqModel.gradeSub, /32-bit Float WebAudio DSP/);
  assert.doesNotMatch(peqModel.gradeSub, /64-bit/);
  assert.match(peqModel.nodes[2].title, /6 段参数均衡器/);

  // Desktop Exclusive USB/WASAPI/ALSA mode active -> shows hardware stage & WebAudio bypassed
  const usbModel = ctx.buildSignalPathModel({
    track: { ...losslessTrack, audioFormat: "DSF" },
    state: { playing: true },
    isWebPlayer: true,
    streamQuality: "3",
    peq: { enabled: true, preampDb: -2, bands: [{ type: "peaking", freq: 1000, gainDb: 2, q: 1 }] },
    rgMode: "album",
    rgInfo: { active: true, db: 4.5, mult: 1.6 },
    desktopUsb: {
      exclusive: true,
      deviceName: "Chord Mojo 2",
      backend: "CoreAudio",
      sampleRate: 176400,
      bitDepth: 24,
      dop: 64,
      hardwareVolume: true,
      volumeDb: -12.5
    }
  });
  assert.equal(usbModel.grade, "lossless");
  assert.match(usbModel.gradeSub, /WebAudio PEQ\/ReplayGain 已旁路/);
  assert.match(usbModel.nodes[2].detail, /绕过 WebAudio PEQ 与 ReplayGain/);
  assert.match(usbModel.nodes[3].title, /Chord Mojo 2.*CoreAudio/);
  assert.match(usbModel.nodes[3].detail, /DSD64 DoP/);
  assert.match(usbModel.nodes[3].detail, /176\.4 kHz/);
  assert.match(usbModel.nodes[3].detail, /-12\.5 dB/);
});

// 3. Keyboard shortcut separation & V modal guard
test("99-main.js drops duplicate '/' shortcut and 34-vinyl-screensaver guards 'V' when modals are open", () => {
  const mainSrc = readSrc("99-main.js");
  assert.equal(/e\.key\s*===\s*"\/"/.test(mainSrc), false, "99-main.js must not intercept '/'");

  const modals = {
    quickSearchModal: { hidden: true },
    peqModal: { hidden: true },
    signalPathModal: { hidden: true },
    bookletOverlay: null,
    fullscreenPlayer: { classList: { contains: () => false } }
  };
  let queryMatch = null;
  let openedVinyl = 0;
  let keyListener = null;
  const ctx = {
    $: id => modals[id] || null,
    document: {
      addEventListener() {},
      querySelector: () => queryMatch
    },
    window: {
      addEventListener(ev, fn) { if (ev === "keydown") keyListener = fn; }
    },
    localStorage: { getItem: () => null, setItem() {} },
    requestAnimationFrame() {},
    cancelAnimationFrame() {},
    vsOpen: false
  };
  const vinylSrc = readSrc("34-vinyl-screensaver.js");
  // Extract hasBlockingModalForVinyl directly to test every modal guard condition
  const guardFn = vm.runInNewContext(
    vinylSrc.slice(vinylSrc.indexOf("function hasBlockingModalForVinyl()"), vinylSrc.indexOf("window.addEventListener(\"keydown\"")) + "\nhasBlockingModalForVinyl",
    ctx
  );
  assert.equal(guardFn(), false);
  modals.quickSearchModal.hidden = false;
  assert.equal(guardFn(), true);
  modals.quickSearchModal.hidden = true;
  modals.peqModal.hidden = false;
  assert.equal(guardFn(), true);
  modals.peqModal.hidden = true;
  modals.signalPathModal.hidden = false;
  assert.equal(guardFn(), true);
  modals.signalPathModal.hidden = true;
  modals.bookletOverlay = { hidden: false };
  assert.equal(guardFn(), true);
  modals.bookletOverlay = null;
  modals.fullscreenPlayer = { classList: { contains: c => c === "active" } };
  assert.equal(guardFn(), true);
  modals.fullscreenPlayer = { classList: { contains: () => false } };
  queryMatch = {};
  assert.equal(guardFn(), true);
  void openedVinyl;
  void keyListener;
});

// 4. Unified Sleep Timer & MediaSession cleanup
test("32-roon-rituals.js delegates sleep timer to unified controller and removes conflicting MediaSession loop", () => {
  const ritualsSrc = readSrc("32-roon-rituals.js");
  assert.equal(/let\s+sleepMode\s*=/.test(ritualsSrc), false, "duplicate sleepMode must be removed from 32-roon-rituals.js");
  assert.equal(/syncEnhancedMediaSession/.test(ritualsSrc), false, "conflicting setPositionState loop must be removed from 32-roon-rituals.js");
  assert.equal(/setPositionState\s*\(/.test(ritualsSrc), false, "32-roon-rituals.js must not overwrite playbackRate via setPositionState");

  const stageSrc = readSrc("05-stage-player-modal.js");
  assert.match(stageSrc, /sleepTimerState\s*=\s*\{/);
  assert.match(stageSrc, /remMs\s*<=\s*10000/);
  assert.match(stageSrc, /mode\s*===\s*"album"/);
  assert.equal(/\$\("qualityBadge"\)\?\.click\(\)/.test(stageSrc), false, "verify buttons must not click #qualityBadge");
  assert.match(stageSrc, /verifyCurrentTrackLossless/);
});

// 5. WebAudio Mid-Track PEQ 302 Proxy Reload, Positive ReplayGain Cap, True PEQ Math, & MediaSession
test("26-web-player.js fixes mid-track PEQ 302 CORS reload, positive ReplayGain true-peak cap, and True PEQ math", () => {
  const webSrc = readSrc("26-web-player.js");
  assert.equal(/\$\("qualityBadge"\)\?\.addEventListener\("click"/.test(webSrc), false, "#qualityBadge must not run FFmpeg verification");
  assert.match(webSrc, /window\.verifyCurrentTrackLossless\s*=/);
  assert.match(webSrc, /safeHandler\("play", \(\) => runPlaybackControl\("resume"\)/);
  assert.match(webSrc, /safeHandler\("pause", \(\) => runPlaybackControl\("pause"\)/);

  // Unit-test computeReplayGainInfo & True PEQ cascaded peak math + mid-track proxy reload
  const elems = new Map();
  const audioA = makeMockElement("audio", "webLosslessAudio");
  audioA.src = "/api/stream/-42?q=3&cid=test";
  audioA.currentTime = 37.5;
  audioA.duration = 240;
  audioA.paused = false;
  audioA.volume = 0.93;
  audioA.readyState = 4;
  audioA.play = () => Promise.resolve();
  audioA.pause = () => { audioA.paused = true; };
  audioA.load = () => {};
  const audioB = makeMockElement("audio", "webLosslessAudioB");
  audioB.play = () => Promise.resolve();
  audioB.pause = () => {};
  audioB.load = () => {};
  elems.set("webLosslessAudio", audioA);
  elems.set("webLosslessAudioB", audioB);
  const peqSvg = makeMockElement("svg", "peqCurveSvg");
  const peqBadge = makeMockElement("span", "peqPeakBadge");
  elems.set("peqCurveSvg", peqSvg);
  elems.set("peqPeakBadge", peqBadge);

  const createdGains = [];
  const createdBiquads = [];
  class FakeAudioContext {
    constructor() {
      this.sampleRate = 48000;
      this.currentTime = 0;
      this.state = "running";
      this.destination = { connect() {} };
    }
    createGain() {
      const node = {
        gain: { value: 1, setTargetAtTime(v) { this.value = v; } },
        connect() {},
        disconnect() {}
      };
      createdGains.push(node);
      return node;
    }
    createBiquadFilter() {
      const node = {
        type: "peaking",
        frequency: { value: 1000, setTargetAtTime(v) { this.value = v; } },
        Q: { value: 1.41, setTargetAtTime(v) { this.value = v; } },
        gain: { value: 0, setTargetAtTime(v) { this.value = v; } },
        connect() {},
        disconnect() {}
      };
      createdBiquads.push(node);
      return node;
    }
    createAnalyser() { return { fftSize: 256, smoothingTimeConstant: 0.8, connect() {} }; }
    createChannelSplitter() { return { connect() {} }; }
    createMediaElementSource() { return { connect() {} }; }
    resume() { return Promise.resolve(); }
  }

  const ctx = {
    $: id => elems.get(id) || null,
    document: {
      documentElement: { classList: { toggle() {} } },
      body: { classList: { toggle() {} } },
      querySelectorAll: () => [],
      addEventListener() {},
      createElement: t => makeMockElement(t)
    },
    window: { AudioContext: FakeAudioContext },
    navigator: { platform: "Linux" },
    location: new URL("https://stream.test/"),
    URL,
    URLSearchParams,
    localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    setTimeout,
    clearTimeout,
    setInterval: () => 1,
    clearInterval() {},
    webPlayerMode: true,
    webClientId: "test",
    central: false,
    key: "tok",
    lastState: { playing: true, duration: 240000, volume: 100 },
    isStreamingServerMode: () => true,
    toast() {},
    call: async () => ({}),
    fetchJson: async () => ({})
  };
  vm.runInNewContext(webSrc, ctx);

  // Positive ReplayGain on a quiet classical track (+7.5 dB, peak 0.35 -> mult ~ 2.371, cap 0.96/0.35=2.742 -> 2.371)
  vm.runInNewContext(`
    webAudioDeckA = $("webLosslessAudio");
    webAudioDeckB = $("webLosslessAudioB");
    webAudioEl = webAudioDeckA;
    webAudioStandbyEl = webAudioDeckB;
    loadedWebTrackId = -42;
    replayGainMode = "track";
    loadedWebTrackObj = { id: -42, rgTrackGain: 7.5, rgTrackPeak: 0.35 };
  `, ctx);
  const rg = vm.runInNewContext(`computeReplayGainInfo(loadedWebTrackObj)`, ctx);
  assert.equal(rg.active, true);
  assert.equal(rg.needsWebAudioBoost, true);
  assert.ok(rg.mult > 2.3 && rg.mult < 2.45, `expected ~2.37x boost, got ${rg.mult}`);

  // When peak would clip (rgTrackGain +9 dB = 2.818x, peak = 0.6 -> cap at 0.96/0.6 = 1.60)
  const rgCapped = vm.runInNewContext(`computeReplayGainInfo({ rgTrackGain: 9.0, rgTrackPeak: 0.6 })`, ctx);
  assert.ok(Math.abs(rgCapped.mult - 1.6) < 0.01, `expected true-peak cap 1.60, got ${rgCapped.mult}`);

  // Routing positive ReplayGain attaches WebAudio GainNode AND reloads 302 stream with &proxy=1!
  vm.runInNewContext(`setWebAudioVolume(100, true)`, ctx);
  assert.match(audioA.src, /proxy=1/, "attaching WebAudio mid-track must reload with &proxy=1");
  assert.ok(createdGains.length >= 1 && createdGains[0].gain.value > 2.3, "ReplayGain routed via WebAudio GainNode");
  assert.ok(audioA.volume <= 0.94, "HTMLMediaElement volume stays within <= 1.0 headroom");

  // True PEQ cascaded peak & SVG rendering
  const peak = vm.runInNewContext(`computePeqPeakDb([
    { type: "lowshelf", freq: 31, gainDb: 5.0, q: 1.41 },
    { type: "peaking", freq: 62, gainDb: 5.0, q: 1.41 }
  ])`, ctx);
  assert.ok(peak > 5.5, `cascaded adjacent bands should exceed single band 5.0 dB, got ${peak}`);
  const recPre = vm.runInNewContext(`computeRecommendedPreampDb([
    { type: "lowshelf", freq: 31, gainDb: 5.0, q: 1.41 },
    { type: "peaking", freq: 62, gainDb: 5.0, q: 1.41 }
  ])`, ctx);
  assert.ok(recPre <= -5.7 && recPre >= -18, `expected negative safe preamp, got ${recPre}`);

  vm.runInNewContext(`
    peqProfile.enabled = true;
    peqProfile.preampDb = 0;
    peqProfile.bands = [{ type: "peaking", freq: 1000, gainDb: 6, q: 1.4 }];
    renderPeqCurveSvg();
  `, ctx);
  assert.match(peqSvg.innerHTML, /<polyline/);
  assert.match(peqSvg.innerHTML, /<circle/);
  assert.equal(peqBadge.classList.contains("is-clip"), true);
});

// 6. Multi-PDF Booklet Switcher
test("openBookletViewer renders multi-PDF switcher bar and switches iframe src cleanly", () => {
  const body = makeMockElement("body");
  const ctx = {
    $: id => body.children.find(c => c.id === id) || null,
    key: "secret-tok",
    document: {
      body,
      createElement: tag => makeMockElement(tag),
      addEventListener() {},
      removeEventListener() {}
    }
  };
  const src = readSrc("41-classical-recordings.js");
  const fnStart = src.indexOf("function openBookletViewer(");
  const fnEnd = src.indexOf("function openRecordingNoteModal(");
  const openBookletViewer = vm.runInNewContext(src.slice(fnStart, fnEnd) + "\nopenBookletViewer", ctx);

  openBookletViewer([
    { name: "Booklet.pdf", url: "/api/booklet/1" },
    { name: "Libretto.pdf", url: "/api/booklet/2" }
  ], 0);

  const overlay = body.children.find(c => c.id === "bookletOverlay");
  assert.ok(overlay, "#bookletOverlay should be mounted");
  const tabs = overlay.querySelectorAll(".bk-tab");
  assert.equal(tabs.length, 2);
  assert.equal(tabs[0].classList.contains("active"), true);
  const frame = overlay.querySelector(".bk-frame");
  assert.equal(frame.src, "/api/booklet/1?token=secret-tok");

  tabs[1].click();
  assert.equal(tabs[1].classList.contains("active"), true);
  assert.equal(tabs[0].classList.contains("active"), false);
  assert.equal(frame.src, "/api/booklet/2?token=secret-tok");
});

// 7. Classical Movement-Aligned Instant A/B Switch
test("findAlignedSwitchTarget switches A<->B at exact timestamp and clamps to shorter movement duration", () => {
  const compareSrc = readSrc("38-classical-compare.js");
  const { compareMovements, findAlignedSwitchTarget } = vm.runInNewContext(
    compareSrc + "\n({ compareMovements, findAlignedSwitchTarget })"
  );
  const rows = compareMovements(
    [{ id: -101, title: "Symphony No. 5: I. Allegro", duration: 420 }],
    [{ id: -201, title: "Symphony No. 5: 1. Allegro con brio", duration: 380 }]
  );
  // Playing A at 125s -> switches to B at 125s
  const toB = findAlignedSwitchTarget(rows, -101, 125000);
  assert.equal(toB.fromSide, "A");
  assert.equal(toB.toSide, "B");
  assert.equal(toB.track.id, -201);
  assert.equal(toB.seekMs, 125000);

  // Playing A at 405s (past B's 380s end) -> clamps safely before B's end
  const clamped = findAlignedSwitchTarget(rows, -101, 405000);
  assert.equal(clamped.seekMs, 378500);

  // Playing B at 90s -> switches back to A at 90s
  const toA = findAlignedSwitchTarget(rows, -201, 90000);
  assert.equal(toA.fromSide, "B");
  assert.equal(toA.toSide, "A");
  assert.equal(toA.track.id, -101);
  assert.equal(toA.seekMs, 90000);

  // Neither playing -> starts first pair on side A at 0ms
  const start = findAlignedSwitchTarget(rows, -999, 50000);
  assert.equal(start.toSide, "A");
  assert.equal(start.track.id, -101);
  assert.equal(start.seekMs, 0);
});

// 8. Standard Album discSubtitle display
test("renderAlbumTracks displays discSubtitle alongside 光盘 N dividers", () => {
  const libSrc = readSrc("10-library.js");
  const fnStart = libSrc.indexOf("function renderAlbumTracks(");
  const fnEnd = libSrc.indexOf("function renderAlbumGridCards(");
  const container = makeMockElement("ul");
  const ctx = {
    document: {
      createDocumentFragment: () => ({ _isFragment: true, children: [], appendChild(n) { this.children.push(n); } }),
      createElement: tag => {
        const el = makeMockElement(tag);
        // Support querySelector("span") when innerHTML sets a span
        const span = makeMockElement("span");
        const origQuery = el.querySelector;
        el.querySelector = sel => sel === "span" ? span : origQuery(sel);
        el._span = span;
        return el;
      }
    },
    createTrackRow: track => makeMockElement("li", `tr-${track.id}`),
    playTracks() {}
  };
  const renderAlbumTracks = vm.runInNewContext(libSrc.slice(fnStart, fnEnd) + "\nrenderAlbumTracks", ctx);
  renderAlbumTracks([
    { id: -1, discNumber: 1, discSubtitle: "Act I · Dawn", title: "Overture" },
    { id: -2, discNumber: 2, discSubtitle: "Act II · Finale", title: "Chorus" }
  ], container);
  const dividers = container.children.filter(c => c.className === "disc-divider");
  assert.equal(dividers.length, 2);
  assert.equal(dividers[0]._span.textContent, "光盘 1 · Act I · Dawn");
  assert.equal(dividers[1]._span.textContent, "光盘 2 · Act II · Finale");
});

// 9. Lyrics [offset:ms] & per-track timing nudge
test("parseLrc honors [offset:ms] header and per-track timing nudge shifts active lyric live", () => {
  const store = new Map();
  const ctx = {
    $: () => null,
    document: {
      body: { classList: { toggle() {}, contains: () => false } },
      querySelectorAll: () => []
    },
    localStorage: {
      getItem: k => store.get(k) ?? null,
      setItem: (k, v) => store.set(k, String(v))
    },
    currentLyrics: [],
    activeLyricIndex: -1,
    activeView: "library",
    isLyricsViewStage: false,
    isLyricsViewFs: false,
    lastState: { position: 10000 },
    toast() {}
  };
  // Inject stub listeners target for btnFsLyricsDownload
  const fakeBtn = makeMockElement("button");
  ctx.$ = id => id === "btnFsLyricsDownload" ? fakeBtn : null;
  vm.runInNewContext(readSrc("07-lyrics.js"), ctx);

  // [offset:+500] shifts lyrics earlier by 0.5s; [offset:-1000] delays by 1.0s
  const earlier = ctx.parseLrc("[offset:+500]\n[00:10.00]Line A\n[00:00.20]Intro");
  assert.equal(earlier[0].time, 0);
  assert.equal(earlier[1].time, 9.5);

  const later = ctx.parseLrc("[offset:-1000]\n[00:10.00]Line B");
  assert.equal(later[0].time, 11.0);

  // Per-track live timing nudge
  ctx.currentLyrics = [{ time: 10.0, text: "First" }, { time: 12.0, text: "Second" }];
  const track = { id: -77, title: "Test" };
  ctx.setLyricOffsetSecForTrack(track, -1.0);
  assert.equal(ctx.getCurrentLyricOffsetSec(), -1.0);
  assert.equal(ctx.getActiveLyricEntry(11.0).text, "Second");
  assert.match(store.get("lr_lyrics_offset_v1"), /-77/);
});

// 10. Desktop Bridge (#desktopUsbSlot, rich playback state, shortcut labels, 家庭 NAS, idle interval pause, CSS offsets)
test("35-desktop-bridge.js mounts #desktopUsbSlot, pushes rich state, uses Linux shortcut & pauses timer when idle", async () => {
  const body = makeMockElement("body");
  const pushed = [];
  let intervalCalls = 0;
  let clearedIntervals = 0;
  const elems = new Map();
  const registerTree = node => {
    if (node.id) elems.set(node.id, node);
    for (const c of node.children || []) registerTree(c);
  };

  // Pre-build a simplified DOM parser for bar.innerHTML so query/id lookup works
  const usbBtn = makeMockElement("button", "lrUsbOutput");
  usbBtn.style.cssText = "position:fixed;right:16px;bottom:104px;";
  body.appendChild(usbBtn);
  elems.set("lrUsbOutput", usbBtn);

  const qualityBadge = makeMockElement("span", "qualityBadge");
  qualityBadge.textContent = "FLAC 24-bit/96kHz";
  elems.set("qualityBadge", qualityBadge);

  let serverModalHtml = "";
  const ctx = {
    $: id => elems.get(id) || null,
    escapeHtml: s => String(s ?? ""),
    location: new URL("https://stream.5ifly.art/"),
    document: {
      documentElement: { classList: { add() {} } },
      body: {
        classList: { add() {} },
        prepend(el) {
          body.prepend(el);
          // Parse key IDs from bar.innerHTML into mock elements
          for (const m of el.innerHTML.matchAll(/id="([^"]+)"/g)) {
            const child = makeMockElement("div", m[1]);
            child.querySelector = () => makeMockElement("span");
            el.appendChild(child);
          }
          registerTree(el);
        },
        appendChild(el) {
          body.appendChild(el);
          if (el.id === "deskServerOverlay") serverModalHtml = el.innerHTML;
        }
      },
      createElement: tag => {
        const el = makeMockElement(tag);
        el.querySelector = () => makeMockElement("button");
        return el;
      }
    },
    window: {
      listeningRoomDesktop: {
        isDesktop: true,
        platform: "linux",
        getConfig: () => Promise.resolve({
          serverOrigin: "http://home.wcs.icu:8880",
          defaultOrigin: "https://stream.5ifly.art",
          homeOrigin: "http://home.wcs.icu:8880",
          localOrigin: "http://127.0.0.1:8880",
          platform: "linux",
          lyricsVisible: false,
          maximized: false
        }),
        windowControl() {},
        setServerOrigin() {},
        toggleLyricsWindow: async () => ({ visible: true }),
        pushPlaybackState: payload => pushed.push(payload),
        onDesktopCommand() {},
        onWindowState() {}
      },
      addEventListener() {}
    },
    setInterval: () => { intervalCalls++; return intervalCalls; },
    clearInterval: () => { clearedIntervals++; },
    setTimeout: fn => fn(),
    lastState: {
      playing: false,
      position: 45200,
      duration: 210000,
      audioSummary: "FLAC · 24-bit/96kHz",
      nowPlaying: { id: -5, title: "Nocturne", artist: "Chopin", album: "Complete", cover: "/api/artwork/-5", audioBadge: "24/96" }
    },
    getArtworkUrl: t => t?.cover || "",
    artworkHref: u => "https://stream.5ifly.art" + u
  };

  vm.runInNewContext(readSrc("35-desktop-bridge.js"), ctx);
  await new Promise(r => setTimeout(r, 10));

  // #desktopUsbSlot created and #lrUsbOutput adopted inside it with fixed inline positioning stripped
  const slot = elems.get("desktopUsbSlot");
  assert.ok(slot, "#desktopUsbSlot must be rendered inside desktop-titlebar");
  assert.equal(usbBtn.parentElement, slot);
  assert.equal(usbBtn.style.cssText, "");

  // Paused + lyricsVisible=false => 160ms interval is NOT started
  assert.equal(intervalCalls, 0, "160ms bridge interval should stay paused when playback is paused and lyrics window is closed");

  // Rich playback state pushed
  assert.ok(pushed.length >= 1);
  const last = pushed[pushed.length - 1];
  assert.equal(last.position, 45.2);
  assert.equal(last.duration, 210);
  assert.equal(last.coverUrl, "https://stream.5ifly.art/api/artwork/-5");
  assert.equal(last.qualityBadge, "FLAC 24-bit/96kHz");
  assert.equal(last.audioSummary, "FLAC · 24-bit/96kHz");

  // Switching to playing starts the 160ms timer, pausing again clears it
  ctx.lastState.playing = true;
  ctx.window.__notifyDesktopBridge();
  assert.equal(intervalCalls, 1);
  ctx.lastState.playing = false;
  ctx.window.__notifyDesktopBridge();
  assert.equal(clearedIntervals, 1);

  // Server switcher modal has Linux shortcut Ctrl + Shift + Alt + L and 家庭 NAS preset
  elems.get("dtbServerBtn").onclick();
  assert.match(serverModalHtml, /Ctrl \+ Shift \+ Alt \+ L/);
  assert.match(serverModalHtml, /家庭 NAS/);
  assert.match(serverModalHtml, /home\.wcs\.icu:8880/);

  // index.html offsets desktop overlays below desktop titlebar
  assert.match(indexHtml, /body\.is-desktop-app\s+#bookletOverlay/);
  assert.match(indexHtml, /body\.is-desktop-app\s+#quickSearchModal/);
  assert.match(indexHtml, /body\.is-desktop-app\s+\.output-overlay/);
  assert.match(indexHtml, /body\.is-desktop-app\s+#peqModal/);
});
