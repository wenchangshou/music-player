// Linux ALSA Exclusive playback engine.
// Runs a persistent gapless `mpv --idle=yes --gapless-audio=yes --input-ipc-server=...`
// daemon per DAC with JSON IPC, Fixed 0 dB bit-perfect volume (default true, avoiding
// web 0.93^3 attenuation), auto-negotiated hardware format & subdevice from /proc/asound,
// and clean graceful `quit` shutdown (zero SIGKILL pop!).
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const net = require("node:net");
const http = require("node:http");
const crypto = require("node:crypto");
const { spawn } = require("node:child_process");
const { Readable } = require("node:stream");
const readline = require("node:readline");

function parseAlsaPcm(pcmText, cardNum) {
  let devNum = 0;
  let found = false;
  for (const line of String(pcmText || "").split(/\r?\n/)) {
    const m = /^\s*0*(\d+)-0*(\d+)\s*:.*playback/i.exec(line);
    if (m && Number(m[1]) === Number(cardNum)) {
      devNum = Number(m[2]);
      found = true;
      break;
    }
  }
  return { devNum, found, pcmSubdir: `pcm${devNum}p/sub0` };
}

function parseAlsaStream0(streamText) {
  const text = String(streamText || "");
  const name = text.split(" at ")[0].split("\n")[0].trim();
  const pbIdx = text.indexOf("Playback:");
  if (pbIdx < 0) return null;
  let pbSection = text.slice(pbIdx);
  const capIdx = pbSection.indexOf("\nCapture:");
  if (capIdx >= 0) pbSection = pbSection.slice(0, capIdx);

  const formatsSet = new Set();
  const ratesSet = new Set();
  let maxRate = 0;

  for (const line of pbSection.split(/\r?\n/)) {
    const fm = /^\s*Format:\s*(.+)$/i.exec(line);
    if (fm) {
      for (const tok of fm[1].trim().split(/[\s,]+/)) {
        if (tok) formatsSet.add(tok.toUpperCase());
      }
    }
    const rm = /^\s*Rates:\s*(.+)$/i.exec(line);
    if (rm) {
      const rangeM = /(\d+)\s*-\s*(\d+)\s*\(continuous\)/i.exec(rm[1]);
      if (rangeM) {
        const lo = Number(rangeM[1]), hi = Number(rangeM[2]);
        if (Number.isFinite(lo)) ratesSet.add(lo);
        if (Number.isFinite(hi)) {
          ratesSet.add(hi);
          maxRate = Math.max(maxRate, hi);
        }
      } else {
        for (const numStr of rm[1].match(/\d+/g) || []) {
          const r = Number(numStr);
          if (r >= 8000 && r <= 1536000) {
            ratesSet.add(r);
            maxRate = Math.max(maxRate, r);
          }
        }
      }
    }
  }

  const formats = Array.from(formatsSet);
  const rates = Array.from(ratesSet).sort((a, b) => a - b);
  const nativeDsd = formats.some((f) => /^(DSD_U|SPECIAL)/.test(f));
  const has24Or32 = formats.some((f) => /^(S32|S24|U32|U24)/.test(f));
  const dopCapable = has24Or32 && maxRate >= 176400;
  const dsd = nativeDsd || dopCapable;

  // Determine optimal mpv --audio-format:
  // If multiple PCM formats exist, return null so ALSA hw negotiates the exact native bit depth!
  // Only pin when the DAC exposes a single PCM format (prevents hardcoding s32 on 16/24-bit DACs).
  const pcmBitFormats = new Set();
  for (const f of formats) {
    if (/^S32/.test(f)) pcmBitFormats.add("s32");
    else if (/^S24/.test(f)) pcmBitFormats.add("s24");
    else if (/^S16/.test(f)) pcmBitFormats.add("s16");
  }
  let audioFormat = null;
  if (pcmBitFormats.size === 1 && !nativeDsd) {
    audioFormat = Array.from(pcmBitFormats)[0];
  }

  return {
    name,
    formats,
    rates,
    maxRate: maxRate || 192000,
    nativeDsd,
    dopCapable,
    dsd,
    audioFormat,
  };
}

function devices() {
  if (process.platform !== "linux" || !fs.existsSync("/proc/asound")) return [];
  let pcmText = "";
  try {
    pcmText = fs.readFileSync("/proc/asound/pcm", "utf8");
  } catch {}

  const result = [];
  for (const card of fs.readdirSync("/proc/asound", { withFileTypes: true, throwIfNoEntry: false }) || []) {
    const cm = /^card(\d+)$/.exec(card.name);
    if (!cm) continue;
    const cardNum = Number(cm[1]);
    try {
      const root = "/proc/asound/" + card.name;
      const id = fs.readFileSync(root + "/id", "utf8").trim();
      const info = fs.readFileSync(root + "/stream0", "utf8");
      if (!/^[\w-]+$/.test(id)) continue;
      const parsed = parseAlsaStream0(info);
      if (!parsed) continue;
      const { devNum, pcmSubdir } = parseAlsaPcm(pcmText, cardNum);
      result.push({
        id,
        cardNum,
        devNum,
        pcmSubdir,
        alsaDevice: `alsa/hw:CARD=${id},DEV=${devNum}`,
        name: parsed.name || id,
        root,
        formats: parsed.formats,
        rates: parsed.rates,
        maxRate: parsed.maxRate,
        nativeDsd: parsed.nativeDsd,
        dopCapable: parsed.dopCapable,
        dsd: parsed.dsd,
        audioFormat: parsed.audioFormat,
      });
    } catch {} // Non-USB or unplugged
  }
  return result;
}

// Persistent localhost HTTP relay serving multiple track tokens (current + gapless next)
// so Electron session cookies never touch mpv argv or environment.
function createRelayHub() {
  const routes = new Map();
  let listeningPromise = null;
  let port = 0;

  const server = http.createServer(async (req, res) => {
    const entry = routes.get(req.url);
    if (!entry || !["HEAD", "GET"].includes(req.method)) return res.writeHead(404).end();
    const abort = new AbortController();
    res.on("close", () => abort.abort());
    try {
      const headers = req.headers.range ? { Range: req.headers.range } : {};
      const upstream = await entry.fetchTrack({ method: req.method, headers, signal: abort.signal });
      for (const h of ["content-length", "content-range", "accept-ranges", "content-type"])
        if (upstream.headers.has(h)) res.setHeader(h, upstream.headers.get(h));
      res.writeHead(upstream.status);
      if (!upstream.body) return res.end();
      Readable.fromWeb(upstream.body)
        .on("error", () => res.destroy())
        .pipe(res);
    } catch {
      if (!res.headersSent) res.writeHead(502);
      res.end();
    }
  });

  function ensureListening() {
    if (!listeningPromise) {
      listeningPromise = new Promise((resolve, reject) => {
        server.once("error", reject);
        server.listen(0, "127.0.0.1", () => {
          port = server.address().port;
          resolve(port);
        });
      });
    }
    return listeningPromise;
  }

  async function register(fetchTrack) {
    await ensureListening();
    const route = "/" + crypto.randomUUID();
    routes.set(route, { fetchTrack });
    return { route, url: `http://127.0.0.1:${port}${route}` };
  }

  function unregister(route) {
    if (route) routes.delete(route);
  }

  function close() {
    routes.clear();
    listeningPromise = null;
    try { server.closeAllConnections(); } catch {}
    try { server.close(); } catch {}
  }

  return { register, unregister, close };
}

function connectSocketWithRetry(socketPath, timeoutMs = 4000, isCancelled = () => false) {
  return new Promise((resolve, reject) => {
    const deadline = Date.now() + timeoutMs;
    function attempt() {
      if (isCancelled()) return reject(new Error("cancelled"));
      const sock = net.createConnection(socketPath);
      const onConnect = () => {
        sock.off("error", onError);
        resolve(sock);
      };
      const onError = () => {
        sock.destroy();
        if (isCancelled()) return reject(new Error("cancelled"));
        if (Date.now() > deadline) return reject(new Error("无法连接 mpv IPC 通道"));
        setTimeout(attempt, 40);
      };
      sock.once("connect", onConnect);
      sock.once("error", onError);
    }
    attempt();
  });
}

function player(deps = {}) {
  const spawnFn = deps.spawn || spawn;
  const fsMod = deps.fs || fs;
  const mpvBin = deps.mpvBin || "/usr/bin/mpv";

  let daemon = null; // Persistent mpv process for a given device + format config
  let relay = null;
  let active = null; // Current track session
  let queued = null; // Pre-queued next track for gapless append-play
  let seamless = null; // Track already playing seamlessly after EOF transition

  function cleanupSocketFile(p) {
    if (!p) return;
    try { fsMod.unlinkSync(p); } catch {}
  }

  function sendCommand(d, command) {
    if (!d || !d.ipc || !d.ipc.writable) return false;
    try {
      d.ipc.write(JSON.stringify({ command }) + "\n");
      return true;
    } catch {
      return false;
    }
  }

  function effectiveVolume(vol, fixedVolume) {
    // Fixed 0 dB bit-perfect mode ALWAYS sends exact 100 (unity gain, 0.0 dB),
    // completely bypassing web's 0.93 ReplayGain scaling and mpv's cubic attenuation!
    if (fixedVolume) return 100;
    return Math.min(100, Math.max(0, Number.isFinite(vol) ? vol * 100 : 100));
  }

  function emitVolumeState(notify, muted, vol, fixedVolume) {
    const pct = fixedVolume ? 100 : Math.round(effectiveVolume(vol, false));
    notify?.({
      muted: !!muted,
      fixedVolume: !!fixedVolume,
      volumeMode: fixedVolume ? "fixed" : "software",
      db: fixedVolume ? 0 : null,
      position: muted ? 0 : pct,
    });
  }

  function stopDaemonGracefully(target = daemon) {
    if (!target) return;
    if (target === daemon) daemon = null;
    clearInterval(target.pollTimer);
    clearTimeout(target.waitTimer);
    target.closed = true;
    const child = target.child;
    const sockPath = target.socketPath;
    // Send graceful JSON IPC `quit` so mpv drains and releases ALSA cleanly (ZERO SIGKILL pop!)
    if (target.ipc) {
      sendCommand(target, ["quit"]);
      try { target.ipc.end(); } catch {}
    }
    if (child && child.exitCode === null) {
      const termTimer = setTimeout(() => {
        if (child.exitCode === null) {
          try { child.kill("SIGTERM"); } catch {}
        }
      }, 650);
      const killTimer = setTimeout(() => {
        if (child.exitCode === null) {
          try { child.kill("SIGKILL"); } catch {}
        }
      }, 1800);
      child.once("close", () => {
        clearTimeout(termTimer);
        clearTimeout(killTimer);
        cleanupSocketFile(sockPath);
      });
    } else {
      cleanupSocketFile(sockPath);
    }
  }

  function clearQueued() {
    if (queued) {
      relay?.unregister(queued.route);
      queued = null;
    }
  }

  function stop() {
    clearQueued();
    seamless = null;
    const prev = active;
    active = null;
    if (prev) {
      clearTimeout(prev.waitTimer);
      relay?.unregister(prev.route);
    }
    if (daemon && daemon.ready) {
      // Stop playback cleanly while keeping persistent mpv daemon idle (no close/reopen pop)
      sendCommand(daemon, ["stop"]);
      sendCommand(daemon, ["playlist-clear"]);
    }
  }

  function shutdown() {
    clearQueued();
    seamless = null;
    active = null;
    stopDaemonGracefully(daemon);
    if (relay) {
      relay.close();
      relay = null;
    }
  }

  function control(op, value) {
    if (op === "stop") return stop();
    const p = active;
    if (!p || !daemon) return;
    if (op === "pause") {
      p.paused = !!value;
      if (daemon.ready) sendCommand(daemon, ["set_property", "pause", p.paused]);
    } else if (op === "fixedVolume") {
      p.fixedVolume = !!value;
      daemon.fixedVolume = p.fixedVolume;
      const v = effectiveVolume(p.volume, p.fixedVolume);
      if (daemon.ready) sendCommand(daemon, ["set_property", "volume", v]);
      emitVolumeState(p.notify, p.muted, p.volume, p.fixedVolume);
    } else if (op === "volume" && Number.isFinite(value)) {
      p.volume = Math.max(0, Math.min(1, value));
      p.muted = p.volume === 0;
      if (daemon.ready) {
        if (p.fixedVolume) {
          // Keep exact 100 unity gain; only apply mute when explicitly silenced
          sendCommand(daemon, ["set_property", "volume", 100]);
          sendCommand(daemon, ["set_property", "mute", p.muted]);
        } else {
          sendCommand(daemon, ["set_property", "mute", p.muted]);
          sendCommand(daemon, ["set_property", "volume", effectiveVolume(p.volume, false)]);
        }
      }
      emitVolumeState(p.notify, p.muted, p.volume, p.fixedVolume);
    } else if (op === "deckMute" && Number.isFinite(value)) {
      p.muted = value <= 0;
      if (daemon.ready) sendCommand(daemon, ["set_property", "mute", p.muted]);
      emitVolumeState(p.notify, p.muted, p.volume, p.fixedVolume);
    } else if (op === "seek" && Number.isFinite(value)) {
      p.seek = Math.max(0, value);
      if (daemon.ready && p.fileLoaded) {
        sendCommand(daemon, ["seek", p.seek, "absolute+exact"]);
        p.seek = null;
      }
    }
  }

  async function warm(identity, fetchTrack) {
    if (!active || !daemon || !daemon.ready || !relay) return;
    if (!identity || active.identity === identity || queued?.identity === identity) return;
    clearQueued();
    try {
      const reg = await relay.register(fetchTrack);
      if (!active || !daemon || daemon.closed) {
        relay.unregister(reg.route);
        return;
      }
      queued = { identity, fetchTrack, route: reg.route, url: reg.url };
      sendCommand(daemon, ["playlist-clear"]);
      sendCommand(daemon, ["loadfile", reg.url, "append-play"]);
      active.notify({ warmed: true, gaplessQueued: true });
    } catch {}
  }

  async function ensureDaemon(device, fixedVolume, notify) {
    const devKey = `${device.id}:${device.devNum ?? 0}:${device.audioFormat || "auto"}`;
    if (daemon && !daemon.closed && daemon.devKey === devKey && daemon.child?.exitCode === null) {
      daemon.fixedVolume = fixedVolume;
      if (daemon.readyPromise) await daemon.readyPromise;
      return daemon;
    }

    stopDaemonGracefully(daemon);
    const pcmSubdir = device.pcmSubdir || `pcm${device.devNum ?? 0}p/sub0`;
    const statusPath = device.root ? `${device.root}/${pcmSubdir}/status` : null;
    const hwParamsPath = device.root ? `${device.root}/${pcmSubdir}/hw_params` : null;

    // Wait up to 8s for PipeWire/other apps to release the idle ALSA device
    const deadline = Date.now() + 8000;
    while (statusPath && fsMod.existsSync(statusPath)) {
      try {
        const st = fsMod.readFileSync(statusPath, "utf8");
        if (!st.includes("owner_pid")) break;
        if (Date.now() > deadline) throw new Error("DAC 被占用，请关闭其他播放后重试");
        notify?.({ waiting: true });
        await new Promise((r) => setTimeout(r, 350));
      } catch (e) {
        if (e.message.includes("DAC 被占用")) throw e;
        throw new Error("USB DAC 不可用");
      }
    }

    const socketPath = path.join(os.tmpdir(), `lr-mpv-${process.pid}-${crypto.randomUUID().slice(0, 8)}.sock`);
    cleanupSocketFile(socketPath);

    const alsaDev = device.alsaDevice || `alsa/hw:CARD=${device.id},DEV=${device.devNum ?? 0}`;
    const args = [
      "--no-config",
      "--no-video",
      "--no-terminal",
      "--no-ytdl",
      "--load-scripts=no",
      "--audio-file-auto=no",
      "--sub-auto=no",
      "--demuxer=lavf",
      "--load-unsafe-playlists=no",
      "--demuxer-lavf-o=protocol_whitelist=[http,tcp]",
      "--idle=yes",
      "--gapless-audio=yes",
      "--prefetch-playlist=yes",
      "--volume-max=100",
      "--input-ipc-server=" + socketPath,
      "--ao=alsa",
      "--audio-device=" + alsaDev,
      "--audio-channels=stereo",
      "--volume=" + (fixedVolume ? "100" : "0"),
    ];
    if (device.audioFormat && device.audioFormat !== "auto") {
      args.push("--audio-format=" + device.audioFormat);
    }

    const d = daemon = {
      devKey,
      device,
      fixedVolume,
      socketPath,
      ready: false,
      closed: false,
      lastHwRate: 0,
      lastHwFormat: "",
      lastSourceRate: 0,
      lastBitDepth: 0,
      lastCodec: "",
      child: null,
      ipc: null,
      pollTimer: null,
      readyPromise: null,
    };

    const child = d.child = spawnFn(mpvBin, args, { stdio: ["ignore", "ignore", "pipe"] });
    child.stderr?.resume();

    d.readyPromise = (async () => {
      let spawnErr = null;
      child.once("error", (err) => { spawnErr = err; });
      child.once("close", (code) => {
        clearInterval(d.pollTimer);
        cleanupSocketFile(socketPath);
        const wasCurrent = daemon === d;
        if (wasCurrent) daemon = null;
        if (!d.closed && active) {
          const cur = active;
          active = null;
          cur.notify({ error: spawnErr ? "请先安装 mpv" : `ALSA 播放进程意外退出 (${code ?? "signal"})` });
        }
      });

      const sock = await connectSocketWithRetry(socketPath, 4000, () => d.closed || !!spawnErr || child.exitCode !== null);
      if (spawnErr) throw new Error("请先安装 mpv");
      if (d.closed) {
        sock.destroy();
        throw new Error("cancelled");
      }
      d.ipc = sock;
      sock.on("error", () => {});

      readline.createInterface({ input: sock }).on("line", (line) => {
        if (daemon !== d || d.closed) return;
        let m;
        try { m = JSON.parse(line); } catch { return; }

        if (m.event === "file-loaded") {
          const cur = active;
          if (!cur) return;
          cur.fileLoaded = true;
          sendCommand(d, ["set_property", "volume", effectiveVolume(cur.volume, cur.fixedVolume)]);
          sendCommand(d, ["set_property", "mute", !!cur.muted]);
          sendCommand(d, ["set_property", "pause", !!cur.paused]);
          if (cur.seek != null) {
            sendCommand(d, ["seek", cur.seek, "absolute+exact"]);
            cur.seek = null;
          }
          emitVolumeState(cur.notify, cur.muted, cur.volume, cur.fixedVolume);
        } else if (m.event === "end-file") {
          const cur = active;
          if (!cur) return;
          if (m.reason === "eof") {
            if (queued) {
              // Gapless handoff! mpv is seamlessly advancing to queued track.
              const prevRoute = cur.route;
              const nextTrack = queued;
              queued = null;
              relay?.unregister(prevRoute);
              seamless = {
                identity: nextTrack.identity,
                route: nextTrack.route,
                url: nextTrack.url,
                meta: {
                  rate: d.lastHwRate || d.lastSourceRate,
                  source: d.lastSourceRate,
                  bits: d.lastBitDepth,
                  codec: d.lastCodec,
                  fixedVolume: d.fixedVolume,
                  volumeMode: d.fixedVolume ? "fixed" : "software",
                  owner: d.child?.pid || 1,
                },
              };
              active = null;
              cur.notify({ ended: true, gapless: true });
            } else {
              relay?.unregister(cur.route);
              active = null;
              cur.notify({ ended: true });
            }
          } else if (m.reason === "error") {
            relay?.unregister(cur.route);
            active = null;
            cur.notify({ error: "无法播放，请检查原盘流与 ALSA DAC" });
          }
        } else if (m.event === "property-change") {
          const cur = active;
          if (!cur) return;
          if (m.name === "duration" && Number.isFinite(m.data)) {
            cur.duration = m.data;
            cur.notify({ duration: m.data });
          } else if (m.name === "time-pos" && Number.isFinite(m.data)) {
            cur.notify({ time: m.data });
          } else if (m.name === "audio-params/samplerate" && Number.isFinite(m.data)) {
            d.lastSourceRate = m.data;
            if (d.lastHwRate) {
              cur.notify({
                rate: d.lastHwRate,
                source: d.lastSourceRate,
                hardwareBits: d.lastBitDepth || undefined,
                bits: d.lastBitDepth || undefined,
                codec: d.lastCodec || undefined,
                fixedVolume: d.fixedVolume,
                volumeMode: d.fixedVolume ? "fixed" : "software",
                owner: d.child?.pid || 1,
              });
            }
          } else if (m.name === "audio-params/format" && typeof m.data === "string") {
            const bm = /(16|24|32)/.exec(m.data);
            if (bm) d.lastBitDepth = Number(bm[1]);
          } else if (m.name === "audio-codec-name" && typeof m.data === "string") {
            d.lastCodec = m.data.toUpperCase();
          }
        }
      });

      const props = ["duration", "time-pos", "audio-params/samplerate", "audio-params/format", "audio-codec-name"];
      props.forEach((key, idx) => sendCommand(d, ["observe_property", idx + 1, key]));
      d.ready = true;

      // Poll /proc/asound hw_params to verify exact hardware rate & bit-depth owned by this mpv pid
      if (statusPath && hwParamsPath) {
        d.pollTimer = setInterval(() => {
          if (daemon !== d || d.closed || !active) return;
          try {
            const owner = fsMod.readFileSync(statusPath, "utf8").match(/owner_pid\s*:\s*(\d+)/);
            if (Number(owner?.[1]) !== child.pid) return;
            const hwText = fsMod.readFileSync(hwParamsPath, "utf8");
            const rate = Number(hwText.match(/rate:\s*(\d+)/)?.[1]);
            const fmt = hwText.match(/format:\s*(\S+)/)?.[1] || "";
            if (rate && (rate !== d.lastHwRate || fmt !== d.lastHwFormat) && d.lastSourceRate) {
              d.lastHwRate = rate;
              d.lastHwFormat = fmt;
              const hwBits = Number(/(16|24|32)/.exec(fmt)?.[1] || d.lastBitDepth || 0);
              active.notify({
                rate,
                source: d.lastSourceRate,
                hardwareBits: hwBits || undefined,
                bits: d.lastBitDepth || hwBits || undefined,
                codec: d.lastCodec || undefined,
                hwFormat: fmt || undefined,
                fixedVolume: d.fixedVolume,
                volumeMode: d.fixedVolume ? "fixed" : "software",
                owner: child.pid,
              });
            }
          } catch {}
        }, 250);
      }
    })();

    await d.readyPromise;
    return d;
  }

  async function start(
    device,
    fetchTrack,
    notify,
    volume,
    position,
    identity,
    paused = false,
    muted = false,
    options = {},
  ) {
    // Default fixedVolume = true for Linux ALSA Exclusive (bit-perfect 0 dB unity gain!)
    const fixedVolume = options?.fixedVolume !== undefined ? Boolean(options.fixedVolume) : true;
    const normVol = Number.isFinite(volume) ? Math.max(0, Math.min(1, volume)) : 1;
    const normPos = Number.isFinite(position) && position > 0 ? position : null;

    // Gapless adoption: mpv already seamlessly started playing this exact queued track!
    if (
      seamless &&
      identity &&
      seamless.identity === identity &&
      daemon &&
      !daemon.closed &&
      daemon.ready &&
      daemon.device.id === device.id
    ) {
      const adopted = seamless;
      seamless = null;
      const p = active = {
        identity,
        route: adopted.route,
        url: adopted.url,
        notify,
        volume: normVol,
        paused: !!paused,
        muted: !!muted,
        fixedVolume,
        seek: normPos,
        fileLoaded: true,
      };
      if (adopted.meta?.rate) notify({ ...adopted.meta, gapless: true });
      emitVolumeState(notify, p.muted, p.volume, p.fixedVolume);
      if (normPos != null) control("seek", normPos);
      if (paused) control("pause", true);
      return;
    }

    clearQueued();
    seamless = null;
    if (active) {
      relay?.unregister(active.route);
      active = null;
    }

    if (!relay) relay = createRelayHub();
    const p = active = {
      identity,
      route: null,
      url: null,
      notify,
      volume: normVol,
      paused: !!paused,
      muted: !!muted,
      fixedVolume,
      seek: normPos,
      fileLoaded: false,
    };

    try {
      const reg = await relay.register(fetchTrack);
      if (active !== p) {
        relay.unregister(reg.route);
        return;
      }
      p.route = reg.route;
      p.url = reg.url;

      const d = await ensureDaemon(device, fixedVolume, notify);
      if (active !== p || d.closed) return;

      d.lastHwRate = 0;
      d.lastHwFormat = "";
      sendCommand(d, ["set_property", "volume", effectiveVolume(p.volume, p.fixedVolume)]);
      sendCommand(d, ["set_property", "mute", !!p.muted]);
      sendCommand(d, ["set_property", "pause", !!p.paused]);
      sendCommand(d, ["loadfile", p.url, "replace"]);
    } catch (err) {
      if (active === p) {
        relay?.unregister(p.route);
        active = null;
        if (err.message !== "cancelled") {
          notify({ error: err.message || "无法启动 ALSA 独占播放" });
        }
      }
    }
  }

  return { start, control, stop, warm, shutdown };
}

module.exports = { devices, player, parseAlsaStream0, parseAlsaPcm };
