// Linux USB playback. The renderer can request a track, never a file or mpv command.
const fs = require("node:fs");
const http = require("node:http");
const crypto = require("node:crypto");
const { spawn } = require("node:child_process");
const { Readable } = require("node:stream");
const readline = require("node:readline");

function devices() {
  if (process.platform !== "linux" || !fs.existsSync("/proc/asound")) return [];
  const result = [];
  for (const card of fs.readdirSync("/proc/asound", { withFileTypes: true, throwIfNoEntry: false }) || []) {
    if (!/^card\d+$/.test(card.name)) continue;
    try {
      const root = "/proc/asound/" + card.name;
      const id = fs.readFileSync(root + "/id", "utf8").trim();
      const info = fs.readFileSync(root + "/stream0", "utf8");
      if (/^[\w-]+$/.test(id) && info.includes("Playback:"))
        result.push({ id, name: info.split(" at ")[0].split("\n")[0], root });
    } catch {} // Non-USB or unplugged
  }
  return result;
}

// Keep the Electron session (including cookies) out of the child and its argv.
// Forward byte-range requests only for this track, for the lifetime of playback.
function relay(fetchTrack) {
  const route = "/" + crypto.randomUUID();
  return http
    .createServer(async (req, res) => {
      if (req.url !== route || !["HEAD", "GET"].includes(req.method)) return res.writeHead(404).end();
      const abort = new AbortController();
      res.on("close", () => abort.abort());
      try {
        const headers = req.headers.range ? { Range: req.headers.range } : {};
        const upstream = await fetchTrack({ method: req.method, headers, signal: abort.signal });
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
    })
    .on("listening", function () {
      this.trackURL = "http://127.0.0.1:" + this.address().port + route;
    });
}

function player() {
  let current;
  function stop() {
    const p = current;
    current = null;
    if (!p) return;
    clearInterval(p.timer);
    clearTimeout(p.wait);
    p.server.close();
    p.server.closeAllConnections();
    if (p.child && p.child.exitCode === null) p.child.kill("SIGKILL");
  }
  function control(op, value) {
    const p = current;
    if (!p) return;
    if (op === "stop") return stop();
    if (op === "pause") p.paused = !!value;
    if (op === "volume" && Number.isFinite(value)) p.volume = Math.min(100, Math.max(0, value * 100));
    if (op === "seek" && Number.isFinite(value)) p.seek = Math.max(0, value);
    if (!p.ready) return;
    if (op === "pause") p.send(["set_property", "pause", p.paused]);
    if (op === "volume") p.send(["set_property", "volume", p.volume]);
    if (p.seek != null) {
      p.send(["seek", p.seek, "absolute+exact"]);
      p.seek = null;
    }
  }
  function start(device, fetchTrack, notify, volume, position) {
    stop();
    const p = (current = {
      server: relay(fetchTrack),
      volume: 0,
      paused: false,
      seek: position > 0 ? position : null,
    });
    control("volume", volume);
    function fail(msg) {
      if (current !== p) return;
      stop();
      notify({ error: msg });
    }
    p.server.on("error", () => fail("本地音频流启动失败"));
    // PipeWire normally releases an idle ALSA device after a few seconds.
    // Never suspend other applications or change their audio routing.
    const deadline = Date.now() + 8000;
    p.server.listen(0, "127.0.0.1", function openDevice() {
      if (current !== p) return p.server.close();
      try {
        const status = fs.readFileSync(device.root + "/pcm0p/sub0/status", "utf8");
        if (status.includes("owner_pid")) {
          if (Date.now() > deadline) return fail("DAC 被占用，请关闭其他播放后重试");
          notify({ waiting: true });
          p.wait = setTimeout(openDevice, 350);
          return;
        }
      } catch {
        return fail("USB DAC 不可用");
      }
      const child = (p.child = spawn(
        "/usr/bin/mpv",
        [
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
          "--input-ipc-client=fd://3",
          "--ao=alsa",
          "--audio-device=alsa/hw:CARD=" + device.id + ",DEV=0",
          "--audio-format=s32",
          "--audio-channels=stereo",
          "--pause",
          "--volume=0",
          p.server.trackURL,
        ],
        { stdio: ["ignore", "ignore", "pipe", "pipe"] },
      ));
      child.stderr.resume();
      child.on("error", () => fail("请先安装 mpv"));
      child.on("close", (code) => {
        if (current !== p) return;
        if (code === 0 && p.ready) {
          stop();
          notify({ ended: true });
        } else fail("无法播放，请检查原盘流与 DAC");
      });
      const pipe = child.stdio[3];
      pipe.on("error", () => {});
      p.send = (command) => {
        if (pipe.writable) pipe.write(JSON.stringify({ command }) + "\n");
      };
      readline.createInterface({ input: pipe }).on("line", (line) => {
        if (current !== p) return;
        let m;
        try {
          m = JSON.parse(line);
        } catch {
          return;
        }
        if (m.event === "file-loaded") {
          p.ready = true;
          control("volume", p.volume / 100);
          control("pause", p.paused);
          for (const [i, key] of ["duration", "time-pos", "audio-params/samplerate"].entries())
            p.send(["observe_property", i, key]);
        }
        if (m.event === "property-change" && Number.isFinite(m.data)) {
          if (m.name === "duration") notify({ duration: m.data });
          if (m.id === 1) notify({ time: m.data });
          if (m.id === 2) p.source = m.data;
        }
      });
      p.timer = setInterval(() => {
        try {
          const base = device.root + "/pcm0p/sub0/";
          const owner = fs.readFileSync(base + "status", "utf8").match(/owner_pid\s*:\s*(\d+)/);
          if (Number(owner?.[1]) !== child.pid) return;
          const rate = Number(fs.readFileSync(base + "hw_params", "utf8").match(/rate: (\d+)/)?.[1]);
          if (rate && rate !== p.rate && p.source) {
            p.rate = rate;
            notify({ rate, source: p.source });
          }
        } catch {}
      }, 200);
    });
  }
  return { start, control, stop };
}
module.exports = { devices, player };
