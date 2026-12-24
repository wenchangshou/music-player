const { openStream } = require("./mac-stream");
const path = require("node:path");
const { spawn, execFileSync } = require("node:child_process");
const readline = require("node:readline");
const { app } = require("electron");

const binary = app.isPackaged
  ? path.join(process.resourcesPath, "lr-usb")
  : path.join(__dirname, "dist", "lr-usb");

function devices() {
  try {
    return JSON.parse(execFileSync(binary, [], { encoding: "utf8", timeout: 4000 })).devices;
  } catch {
    return [];
  }
}

function player() {
  let current, held, warming;
  const store = require("./mac-cache").cache(path.join(app.getPath("userData"), "AudioCache-v1"));
  function cancelWarm() {
    warming?.abort.abort();
    warming = null;
  }
  async function warm(identity, fetchTrack) {
    if (!current || current.identity === identity || warming?.identity === identity) return;
    cancelWarm();
    const job = warming = { identity, abort: new AbortController() };
    try {
      const read = store.track(identity, fetchTrack);
      const res = await read({ signal: job.abort.signal, method: "GET", headers: { Range: "bytes=0-4194303" } });
      await res.body?.cancel();
      if (warming === job && res.ok) current?.notify({ warmed: true });
    } catch { if (warming === job) warming=null; }
  }
  function interrupt(reason) {
    cancelWarm();
    if (!current) return;
    const session = current;
    stop();
    held = session;
    held.notify({ interrupted: reason });
  }
  function recover() {
    const p = held;
    if (!p) return;
    held = null;
    start(p.device, p.fetchTrack, p.notify, p.volume, p.position, p.identity, p.paused, p.muted);
  }
  function shutdown() { cancelWarm(); stop(); }
  function stop() {
    const p = current;
    current = held = null;
    if (!p) return;
    p.abort.abort();
    p.child?.stdin.end("stop\n");
    p.child?.stdio[3].destroy();
  }
  function control(op, value) {
    const p = current || held;
    if (!p) return;
    if (op === "stop") return stop();
    let command;
    if (op === "pause") command = (p.paused = !!value) ? "pause" : "resume";
    if (op === "volume" && Number.isFinite(value)) {
      const next = Math.max(0, Math.min(1, value));
      p.manual = true;
      p.muted = next === 0;
      p.volume = next;
      command = "volume " + next;
    }
    if (op === "deckMute" && Number.isFinite(value)) {
      // Ignore the delayed mute echo after crossing zero. A restore must
      // never overwrite a newer slider request or interrupt its ramp.
      if ((value <= 0) === !!p.muted) return;
      p.muted = value <= 0;
      if (!p.muted && !p.volume) p.volume = Math.min(1, value);
      command = p.muted ? "mute" : "restore " + p.volume;
    }
    if (op === "seek" && Number.isFinite(value)) {
      p.position = Math.max(0, value);
      if (p.child?.stdin.writable) {
        p.pendingSeek = ++p.serial;
        command = "seek " + p.position + " " + p.serial;
      }
    }
    if (command && p === current && p.child?.stdin.writable) p.child.stdin.write(command + "\n");
  }
  async function start(device, fetchTrack, notify, volume, position, identity, paused=false, muted=!(volume>0)) {
    stop();
    cancelWarm();
    const p = current = { serial: 0, abort: new AbortController(), device, fetchTrack, notify, identity, paused, muted, volume: Number.isFinite(volume) ? Math.max(0, Math.min(1, volume)) : 0,
      position: Number.isFinite(position) ? Math.max(0, position) : 0 };
    const { signal } = p.abort;
    try {
      notify({ downloading: true });
      const report = m => { if (current === p) notify(m); };
      const stream = await openStream(identity ? store.track(identity,fetchTrack,report) : fetchTrack, signal, report);
      if (signal.aborted) return;
      notify({ waiting: true });
      const child = p.child = spawn(binary, [device.id, String(stream.size), String(p.position), String(p.muted ? 0 : p.volume), String(+p.paused)],
        { stdio: ["pipe", "pipe", "ignore", "pipe"] });
      child.stdin.on("error", () => {});
      if (p.manual && !p.muted) child.stdin.write("volume " + p.volume + "\n");
      const socket = child.stdio[3];
      socket.on("error", () => {});
      let final;
      readline.createInterface({ input: socket }).on("line", async (offset) => {
        try {
          const page = await stream.read(Number(offset));
          if (!signal.aborted && socket.writable) socket.write(page);
        } catch (e) {
          final = { error: e.message };
          socket.destroy();
        }
      });
      await new Promise((resolve, reject) => {
        child.on("error", reject);
        child.on("close", resolve);
        readline.createInterface({ input: child.stdout }).on("line", (line) => {
          if (p !== current) return;
          let m;
          try { m = JSON.parse(line); } catch { return; }
          if (m.error || m.ended) final ||= m;
          else {
            if (Number.isFinite(m.time)) {
              if (p.pendingSeek && m.serial !== p.pendingSeek) return;
              p.pendingSeek = 0;
              p.position=m.time;
            }
            notify(m);
          }
        });
      });
      if (current === p) {
        if (final?.error && !devices().some(d=>d.id===device.id)) {
          interrupt("DAC 已断开");
          return;
        }
        current = null;
        notify(final || { error: "USB 播放器意外退出" });
      }
    } catch (err) {
      if (current === p) {
        stop();
        notify({ error: err.code ? "原盘读取或 USB 播放器启动失败" : err.message });
      }
    } finally {
      p.abort.abort();
    }
  }
  return { start, stop, control, warm, shutdown, interrupt, recover, clearCache: store.clear };
}
module.exports = { devices, player, binary };
