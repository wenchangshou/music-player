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
    warming?.stream?.close?.();
    warming = null;
  }

  async function warm(identity, fetchTrack) {
    if (!current || current.identity === identity || warming?.identity === identity) return;
    if (current.queued?.identity === identity) return;
    cancelWarm();
    const session = current;
    const job = warming = { identity, abort: new AbortController() };
    try {
      const tracked = store.track(identity, fetchTrack);
      // If a live persistent lr-usb daemon is running, open the next stream and arm gapless queue_next!
      if (session.child && session.child.exitCode === null && session.child.stdin.writable) {
        const nextStream = await openStream(tracked, job.abort.signal);
        if (warming !== job || current !== session) {
          nextStream.close?.();
          return;
        }
        job.stream = nextStream;
        const tid = ++session.nextTrackId;
        const entry = {
          trackId: tid,
          identity,
          fetchTrack,
          stream: nextStream,
          unbounded: !!nextStream.unbounded,
        };
        session.streams.set(tid, entry);
        session.queued = entry;
        session.child.stdin.write(
          `queue_next ${tid} ${entry.unbounded ? 0 : nextStream.size} ${entry.unbounded ? 1 : 0}\n`,
        );
        session.notify({ warmed: true, gaplessQueued: true });
        return;
      }
      const res = await tracked({ signal: job.abort.signal, method: "GET", headers: { Range: "bytes=0-4194303" } });
      await res.body?.cancel();
      if (warming === job && res.ok) current?.notify({ warmed: true });
    } catch {
      if (warming === job) warming = null;
    }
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
    start(p.device, p.fetchTrack, p.notify, p.volume, p.position, p.identity, p.paused, p.muted, {
      fixedVolume: p.fixedVolume,
    });
  }

  function shutdown() {
    cancelWarm();
    stop();
  }

  function stop() {
    const p = current;
    current = held = null;
    if (!p) return;
    p.abort.abort();
    for (const entry of p.streams?.values() || []) entry.stream?.close?.();
    p.streams?.clear();
    p.child?.stdin.end("stop\n");
    p.child?.stdio[3].destroy();
  }

  function control(op, value) {
    const p = current || held;
    if (!p) return;
    if (op === "stop") return stop();
    let command;
    if (op === "pause") command = (p.paused = !!value) ? "pause" : "resume";
    if (op === "fixedVolume") {
      p.fixedVolume = !!value;
      command = "fixed_volume " + (p.fixedVolume ? "1" : "0");
    }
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

  function writePageToSocket(socket, entry, page, signal) {
    if (signal.aborted || !socket.writable) return;
    if (entry.unbounded) {
      const hdr = Buffer.allocUnsafe(4);
      hdr.writeUInt32LE(page.length, 0);
      socket.write(hdr);
      if (page.length > 0) socket.write(page);
      if (page.length < 256 * 1024) entry.unbounded = false;
    } else {
      socket.write(page);
    }
  }

  async function start(
    device,
    fetchTrack,
    notify,
    volume,
    position,
    identity,
    paused = false,
    muted = !(volume > 0),
    options = {},
  ) {
    const fixedVolume = Boolean(options?.fixedVolume);
    const normVol = Number.isFinite(volume) ? Math.max(0, Math.min(1, volume)) : 0;
    const normPos = Number.isFinite(position) ? Math.max(0, position) : 0;

    // Case 1: Gapless adoption! The persistent daemon already seamlessly crossed into this exact track.
    if (
      current &&
      current.seamless &&
      current.seamless.identity === identity &&
      current.device.id === device.id &&
      Boolean(current.fixedVolume) === fixedVolume &&
      current.child &&
      current.child.exitCode === null
    ) {
      const p = current;
      const adopted = p.seamless;
      p.seamless = null;
      p.identity = identity;
      p.fetchTrack = fetchTrack;
      p.notify = notify;
      p.paused = paused;
      p.position = normPos;
      p.pendingSeek = 0;
      // Prune previous track streams
      for (const [id, st] of p.streams.entries()) {
        if (id !== adopted.trackId) {
          st.stream?.close?.();
          p.streams.delete(id);
        }
      }
      if (adopted.meta) notify({ ...adopted.meta, gapless: true });
      if (p.lastTime != null) notify({ time: p.lastTime });
      if (normPos > 0) control("seek", normPos);
      if (paused) control("pause", true);
      return p.donePromise;
    }

    // Case 2: Persistent daemon track switch (keeps CoreAudio Hog Mode alive, zero DAC release/reacquire pop!)
    if (
      current &&
      current.child &&
      current.child.exitCode === null &&
      current.child.stdin.writable &&
      current.device.id === device.id &&
      Boolean(current.fixedVolume) === fixedVolume
    ) {
      cancelWarm();
      const p = current;
      const switchAbort = new AbortController();
      p.switchAbort?.abort();
      p.switchAbort = switchAbort;
      p.notify = notify;
      p.identity = identity;
      p.fetchTrack = fetchTrack;
      p.paused = paused;
      p.muted = muted;
      p.volume = normVol;
      p.position = normPos;
      p.pendingSeek = 0;
      p.queued = null;
      p.seamless = null;
      try {
        notify({ downloading: true });
        const report = (m) => { if (current === p && p.switchAbort === switchAbort) notify(m); };
        const stream = await openStream(identity ? store.track(identity, fetchTrack, report) : fetchTrack, switchAbort.signal, report);
        if (switchAbort.signal.aborted || current !== p) {
          stream.close?.();
          return p.donePromise;
        }
        const tid = ++p.nextTrackId;
        const entry = { trackId: tid, identity, fetchTrack, stream, unbounded: !!stream.unbounded };
        // Close older streams that are no longer needed
        for (const [id, st] of p.streams.entries()) {
          if (id !== p.activeTrackId) {
            st.stream?.close?.();
            p.streams.delete(id);
          }
        }
        p.streams.set(tid, entry);
        p.activeTrackId = tid;
        p.child.stdin.write(
          `switch ${tid} ${entry.unbounded ? 0 : stream.size} ${normPos} ${+paused} ${entry.unbounded ? 1 : 0}\n`,
        );
        return p.donePromise;
      } catch (err) {
        if (current === p && !switchAbort.signal.aborted) {
          stop();
          notify({ error: err.code ? "原盘读取或 USB 播放器启动失败" : err.message });
        }
        return;
      }
    }

    // Case 3: Fresh daemon spawn
    stop();
    cancelWarm();
    const p = current = {
      serial: 0,
      nextTrackId: 0,
      activeTrackId: 0,
      streams: new Map(),
      queued: null,
      seamless: null,
      lastTime: 0,
      abort: new AbortController(),
      device,
      fetchTrack,
      notify,
      identity,
      paused,
      muted,
      fixedVolume,
      volume: normVol,
      position: normPos,
    };
    const { signal } = p.abort;

    p.donePromise = (async () => {
      try {
        p.notify({ downloading: true });
        const report = (m) => { if (current === p) p.notify(m); };
        const stream = await openStream(identity ? store.track(identity, fetchTrack, report) : fetchTrack, signal, report);
        if (signal.aborted) {
          stream.close?.();
          return;
        }
        const initialEntry = { trackId: 0, identity, fetchTrack, stream, unbounded: !!stream.unbounded };
        p.streams.set(0, initialEntry);
        p.notify({ waiting: true });
        const args = [
          device.id,
          String(initialEntry.unbounded ? 0 : stream.size),
          String(p.position),
          String(p.muted ? 0 : p.volume),
          String(+p.paused),
        ];
        if (fixedVolume) args.push("--fixed-volume");
        if (initialEntry.unbounded) args.push("--unbounded");

        const child = p.child = spawn(binary, args, { stdio: ["pipe", "pipe", "ignore", "pipe"] });
        child.stdin.on("error", () => {});
        if (p.manual && !p.muted) child.stdin.write("volume " + p.volume + "\n");
        const socket = child.stdio[3];
        socket.on("error", () => {});
        let final;

        readline.createInterface({ input: socket }).on("line", async (line) => {
          try {
            let tid = 0, offset = 0;
            const trimmed = line.trim();
            if (trimmed.startsWith("t")) {
              const parts = trimmed.slice(1).split(/\s+/);
              tid = Number(parts[0]);
              offset = Number(parts[1]);
            } else {
              offset = Number(trimmed);
            }
            const entry = p.streams.get(tid);
            if (!entry) throw Error("未知音轨分段请求");
            const page = await entry.stream.read(offset);
            writePageToSocket(socket, entry, page, signal);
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
            if (m.gaplessSwitched && p.queued && m.trackId === p.queued.trackId) {
              // Seamless ring-buffer handoff completed! Signal end of previous track so UI advances,
              // then adopt seamlessly on the renderer's immediate play() call.
              const prevNotify = p.notify;
              p.seamless = { trackId: p.queued.trackId, identity: p.queued.identity, meta: m };
              p.activeTrackId = p.queued.trackId;
              p.queued = null;
              p.lastTime = 0;
              prevNotify({ ended: true, gapless: true });
              return;
            }
            if (m.error || m.ended) final ||= m;
            else {
              if (Number.isFinite(m.time)) {
                if (p.pendingSeek && m.serial !== p.pendingSeek) return;
                p.pendingSeek = 0;
                p.position = m.time;
                p.lastTime = m.time;
              }
              p.notify(m);
            }
          });
        });

        if (current === p) {
          if (final?.error && !devices().some((d) => d.id === device.id)) {
            interrupt("DAC 已断开");
            return;
          }
          current = null;
          p.notify(final || { error: "USB 播放器意外退出" });
        }
      } catch (err) {
        if (current === p) {
          stop();
          p.notify({ error: err.code ? "原盘读取或 USB 播放器启动失败" : err.message });
        }
      } finally {
        p.abort.abort();
        for (const entry of p.streams.values()) entry.stream?.close?.();
        p.streams.clear();
      }
    })();

    return p.donePromise;
  }

  return { start, stop, control, warm, shutdown, interrupt, recover, clearCache: store.clear };
}

module.exports = { devices, player, binary };
