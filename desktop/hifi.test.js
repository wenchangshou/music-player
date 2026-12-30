const { test } = require("node:test");
const assert = require("node:assert/strict");
const net = require("node:net");
const fs = require("node:fs");
const { EventEmitter } = require("node:events");
const { parseAlsaStream0, parseAlsaPcm, player } = require("./hifi");

test("parseAlsaStream0 auto-negotiates hardware format, rates, DSD and ignores Capture section", () => {
  const chordStream = `Chord Electronics Ltd Mojo 2 at usb-0000:00:14.0-2, high speed : USB Audio

Playback:
  Status: Stop
  Interface 1
    Altset 1
    Format: S32_LE
    Channels: 2
    Rates: 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000
  Interface 1
    Altset 2
    Format: SPECIAL DSD_U32_BE
    Channels: 2
    Rates: 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000

Capture:
  Status: Stop
  Interface 2
    Altset 1
    Format: S16_LE
    Rates: 16000
`;
  const parsed = parseAlsaStream0(chordStream);
  assert.equal(parsed.name, "Chord Electronics Ltd Mojo 2");
  assert.equal(parsed.maxRate, 768000);
  assert.equal(parsed.nativeDsd, true);
  assert.equal(parsed.dopCapable, true);
  assert.equal(parsed.dsd, true);
  assert.equal(parsed.audioFormat, null); // Native DSD present -> auto-negotiate

  const s16OnlyStream = `Budget USB DAC at usb-1 : USB Audio
Playback:
  Status: Stop
  Interface 1
    Altset 1
    Format: S16_LE
    Rates: 44100, 48000
`;
  const s16 = parseAlsaStream0(s16OnlyStream);
  assert.equal(s16.maxRate, 48000);
  assert.equal(s16.dsd, false);
  assert.equal(s16.audioFormat, "s16");

  const s24OnlyStream = `Classic 24-bit DAC at usb-2 : USB Audio
Playback:
  Status: Stop
  Interface 1
    Altset 1
    Format: S24_3LE
    Rates: 44100, 48000, 96000, 192000
`;
  const s24 = parseAlsaStream0(s24OnlyStream);
  assert.equal(s24.audioFormat, "s24");
  assert.equal(s24.dopCapable, true);
  assert.equal(s24.dsd, true);
});

test("parseAlsaPcm resolves non-zero playback DEV subdevice for a card", () => {
  const pcm = `00-00: ALC897 Analog : ALC897 Analog : playback 1 : capture 1
02-00: USB Audio Mic : USB Audio : capture 1
02-01: USB Audio DAC : USB Audio : playback 1
`;
  assert.deepEqual(parseAlsaPcm(pcm, 2), { devNum: 1, found: true, pcmSubdir: "pcm1p/sub0" });
  assert.deepEqual(parseAlsaPcm(pcm, 0), { devNum: 0, found: true, pcmSubdir: "pcm0p/sub0" });
});

test("persistent mpv daemon uses Fixed 0 dB volume=100, gapless append-play, and graceful quit", async () => {
  const spawned = [];
  const receivedCommands = [];
  let ipcClient = null;
  let ipcServer = null;

  const mockSpawn = (_bin, args) => {
    const sockArg = args.find((a) => a.startsWith("--input-ipc-server="));
    const sockPath = sockArg.slice("--input-ipc-server=".length);
    const child = Object.assign(new EventEmitter(), {
      pid: 4242,
      exitCode: null,
      stderr: { resume() {} },
      killedWith: null,
      kill(sig) {
        this.killedWith = sig;
        this.exitCode = 0;
        this.emit("close", 0);
      },
    });
    spawned.push({ args, child, sockPath });

    ipcServer = net.createServer((conn) => {
      ipcClient = conn;
      let buf = "";
      conn.on("data", (chunk) => {
        buf += chunk.toString("utf8");
        let idx;
        while ((idx = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, idx).trim();
          buf = buf.slice(idx + 1);
          if (!line) continue;
          const msg = JSON.parse(line);
          receivedCommands.push(msg.command);
          if (msg.command[0] === "loadfile" && msg.command[2] === "replace") {
            conn.write(JSON.stringify({ event: "file-loaded" }) + "\n");
          } else if (msg.command[0] === "quit") {
            child.exitCode = 0;
            ipcServer.close();
            conn.end();
            child.emit("close", 0);
          }
        }
      });
    });
    ipcServer.listen(sockPath);
    return child;
  };

  const p = player({ spawn: mockSpawn, fs });
  const eventsA = [], eventsB = [];
  const dev = { id: "DAC1", devNum: 1, alsaDevice: "alsa/hw:CARD=DAC1,DEV=1", audioFormat: "s24" };

  // Start track A with web's attenuated 0.93 volume -> fixedVolume default true MUST force exact 100!
  await p.start(dev, async () => new Response(Buffer.alloc(16)), (m) => eventsA.push(m), 0.93, 0, "track-A");
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(spawned.length, 1);
  assert.ok(spawned[0].args.includes("--idle=yes"));
  assert.ok(spawned[0].args.includes("--gapless-audio=yes"));
  assert.ok(spawned[0].args.includes("--audio-device=alsa/hw:CARD=DAC1,DEV=1"));
  assert.ok(spawned[0].args.includes("--audio-format=s24"));
  assert.ok(spawned[0].args.includes("--volume=100"));
  assert.ok(receivedCommands.some((c) => c[0] === "set_property" && c[1] === "volume" && c[2] === 100));
  assert.ok(eventsA.some((m) => m.fixedVolume === true && m.volumeMode === "fixed"));

  // Warm next track B -> sends `loadfile <url> append-play` without respawning mpv
  await p.warm("track-B", async () => new Response(Buffer.alloc(16)));
  await new Promise((r) => setTimeout(r, 20));
  assert.ok(receivedCommands.some((c) => c[0] === "loadfile" && c[2] === "append-play"));

  // Simulate EOF on track A -> emits ended+gapless, and adopting track-B does NOT respawn or issue replace!
  const replaceCountBefore = receivedCommands.filter((c) => c[0] === "loadfile" && c[2] === "replace").length;
  ipcClient.write(JSON.stringify({ event: "end-file", reason: "eof" }) + "\n");
  await new Promise((r) => setTimeout(r, 20));
  assert.ok(eventsA.some((m) => m.ended && m.gapless));

  await p.start(dev, async () => new Response(Buffer.alloc(16)), (m) => eventsB.push(m), 0.93, 0, "track-B");
  assert.equal(spawned.length, 1);
  assert.equal(receivedCommands.filter((c) => c[0] === "loadfile" && c[2] === "replace").length, replaceCountBefore);

  // Graceful shutdown sends JSON IPC `quit` — NO SIGKILL!
  p.shutdown();
  await new Promise((r) => setTimeout(r, 30));
  assert.ok(receivedCommands.some((c) => c[0] === "quit"));
  assert.equal(spawned[0].child.killedWith, null);
});
