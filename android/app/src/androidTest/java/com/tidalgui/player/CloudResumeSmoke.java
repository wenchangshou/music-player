package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.media3.common.util.UnstableApi;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Real Media3 playback on an empty emulator. All samples are synthesized on loopback. */
@UnstableApi
final class CloudResumeSmoke {
    private static final int RATE = 48_000, BPS = RATE * 4;
    private static final long LENGTH = 44 + 13_500L * BPS;
    private static final long CUT = 44 + 5L * BPS;
    private static final long SEEK_MS = 12_000_000L;
    private final CountDownLatch playing = new CountDownLatch(1);
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    private final AtomicLong resumed = new AtomicLong(-1), sought = new AtomicLong(-1);
    private volatile boolean cut, closed;

    static String verify(Instrumentation test) throws Exception {
        return new CloudResumeSmoke().run(test);
    }

    private String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        if (!context.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Requires a fresh emulator");
        try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            String origin = "http://127.0.0.1:" + socket.getLocalPort();
            ServerProfiles.activate(origin);
            Thread server = new Thread(() -> serve(socket), "resume-fixture");
            server.start();
            MainActivity ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                await(test, () -> ui.playback != null, "binding");
                PlaybackService service = ui.playback;
                TidalClient.Track track = new TidalClient.Track(new JSONObject()
                        .put("id", -91).put("title", "Long stereo recording")
                        .put("webdav_url", origin + "/api/stream/91"));
                test.runOnMainSync(() -> {
                    service.autoDj = false;
                    service.replaceQueue(Collections.singletonList(track), 0, false);
                });
                await(test, () -> service.player.isPlaying() && service.player.getCurrentPosition() > 150,
                        "initial playback");
                playing.countDown();
                // No play/seek calls between the forced TCP reset and crossing the break.
                await(test, () -> resumed.get() > 0 && service.player.isPlaying()
                        && service.player.getCurrentPosition() > 5_250
                        && service.player.isCurrentMediaItemSeekable(), "automatic resume");
                test.runOnMainSync(() -> service.player.seekTo(SEEK_MS));
                await(test, () -> sought.get() > Integer.MAX_VALUE && service.player.isPlaying()
                        && service.player.getCurrentPosition() >= SEEK_MS + 200
                        && service.current() == track, "seek past 2 GiB");
                return "Verified Media3 resumed after TCP reset at byte " + resumed.get()
                        + " and played after a large seek at byte " + sought.get() + ".";
            } finally {
                closed = true;
                playing.countDown();
                test.runOnMainSync(() -> {
                    if (ui.playback != null) ui.playback.player.stop();
                    ui.finish();
                });
            }
        }
    }

    private void await(Instrumentation test, BooleanSupplier ok, String phase) {
        long limit = SystemClock.elapsedRealtime() + 14_000;
        boolean[] done = {false};
        do {
            test.runOnMainSync(() -> done[0] = ok.getAsBoolean());
            if (error.get() != null) throw new AssertionError(error.get());
            if (done[0]) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < limit);
        throw new AssertionError(phase + " timed out, cut=" + cut + ", resumed=" + resumed + ", seek=" + sought);
    }

    private void serve(ServerSocket socket) {
        while (!socket.isClosed() && !closed) {
            try {
                Socket client = socket.accept();
                // The pre-seek response can still be blocked writing into a full socket.
                new Thread(() -> {
                    try (Socket peer = client) {
                        respond(peer);
                    } catch (SocketException cancelled) {
                        // Media3 cancels the old reader on seek and stop.
                    } catch (Throwable failure) {
                        if (!closed) error.compareAndSet(null, failure);
                    }
                }, "resume-response").start();
            } catch (IOException failure) {
                if (!closed && !socket.isClosed()) error.compareAndSet(null, failure);
                return;
            }
        }
    }

    private void respond(Socket peer) throws Exception {
        peer.setSoTimeout(5_000);
        BufferedReader in = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.US_ASCII));
        String request = in.readLine();
        if (request == null) return;
        long start = 0, end = LENGTH;
        boolean range = false;
        String header;
        while ((header = in.readLine()) != null && !header.isEmpty()) {
            if (header.regionMatches(true, 0, "Range: bytes=", 0, 13)) {
                String spec = header.substring(13);
                int split = spec.indexOf('-');
                start = Long.parseLong(spec.substring(0, split));
                if (split + 1 < spec.length()) end = Math.min(end, Long.parseLong(spec.substring(split + 1)) + 1);
                range = true;
            }
        }
        OutputStream out = peer.getOutputStream();
        if (!request.startsWith("GET /api/stream/91?")) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            return;
        }
        if (start >= end) throw new AssertionError("Invalid audio range " + start + "-" + end);
        if (cut && start > 0 && start <= CUT) resumed.compareAndSet(-1, start);
        if (Math.abs(start - (44 + SEEK_MS * BPS / 1_000)) < 2L * BPS) sought.compareAndSet(-1, start);
        String response = range ? "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes " + start + "-"
                + (end - 1) + "/" + LENGTH : "HTTP/1.1 200 OK";
        out.write((response + "\r\nContent-Length: " + (end - start)
                + "\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        boolean interrupt = !cut && start < CUT && end > CUT;
        long stop = interrupt ? CUT : end;
        if (start < 44) {
            int n = (int) (Math.min(stop, 44) - start);
            out.write(wavHeader(), (int) start, n);
            start += n;
        }
        byte[] silence = new byte[32 * 1024];
        while (!closed && start < stop) {
            int n = (int) Math.min(stop - start, silence.length);
            out.write(silence, 0, n);
            start += n;
            if (!interrupt) Thread.sleep(3);
        }
        if (interrupt) {
            out.flush();
            if (!playing.await(15, TimeUnit.SECONDS)) throw new AssertionError("No playback before reset");
            cut = true;
            peer.setSoLinger(true, 0); // RST inside a response with a known, larger Content-Length.
        }
    }

    private static byte[] wavHeader() {
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt((int) (LENGTH - 8)).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(RATE).putInt(BPS).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt((int) (LENGTH - 44)).array();
    }
}
