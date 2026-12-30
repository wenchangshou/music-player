package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.media3.common.util.UnstableApi;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Exercise the real queue, Media3 and profile switch against two disposable loopback origins. */
@UnstableApi
final class CloudPrefetchSmoke {
    // Observe prefix prefetch before the final 25 seconds, when the gapless player
    // is allowed to open the next stream itself. Keep the real gapless setting on.
    private static final int TRACK_SECONDS = 40;
    private static final String HEAD = "bytes=0-262143", TAIL = "bytes=262144-";
    private static final String[] EXPECTED = {
            "A /api/stream/1 full",
            "A /api/stream/2 " + HEAD, "A /direct.wav " + HEAD,
            "A /direct.wav " + TAIL, "A /api/stream/1 " + TAIL,
            "B /api/stream/2 full"
    };
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private volatile long firstGet, prefixSent;
    private MainActivity ui;

    static String verify(Instrumentation test) throws Exception {
        return new CloudPrefetchSmoke().run(test);
    }

    private String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        if (!context.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Requires a fresh emulator");
        InetAddress local = InetAddress.getByName("127.0.0.1");
        try (ServerSocket a = new ServerSocket(0, 8, local); ServerSocket b = new ServerSocket(0, 8, local)) {
            String first = start(a, "A", TRACK_SECONDS), second = start(b, "B", 16);
            ServerProfiles.prefs(context).edit().putString("name:" + first, "A")
                    .putString("name:" + second, "B").putString("selected", first).apply();
            ServerProfiles.activate(first);
            ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                await(test, () -> ui.playback != null, "initial binding");
                playbackOnly(context, "A");
                PlaybackService player = ui.playback;
                TidalClient.Track one = track(first, 1), two = track(first, 2);
                test.runOnMainSync(() -> {
                    player.autoDj = false;
                    player.replaceQueue(Arrays.asList(one, two), 0, false);
                });
                await(test, () -> playing(player, -1, TRACK_SECONDS)
                                && player.player.getBufferedPosition() >= TRACK_SECONDS * 1000L - 100,
                        "buffering the proxy track");
                // Let the worker consume the last TCP packet and publish the prefix before advancing.
                await(test, () -> prefixSent > 0 && SystemClock.elapsedRealtime() - prefixSent >= 350
                        && playing(player, -1, TRACK_SECONDS), "automatic 302 prefetch during track 1");
                test.runOnMainSync(player::next);
                await(test, () -> playing(player, -2, TRACK_SECONDS), "playing the prefetched track");
                test.runOnMainSync(() -> player.playAt(0, 0, true));
                await(test, () -> playing(player, -1, TRACK_SECONDS), "replaying the proxy track");
                if (MediaServerClient.canDownload(context) || CloudOfflineCache.cachedAudioFile(context, two) != null)
                    throw new AssertionError("Playback-only account acquired a download");

                Instrumentation.ActivityMonitor monitor = test.addMonitor(MainActivity.class.getName(), null, false);
                try {
                    test.runOnMainSync(() -> new ServerPicker(ui).switchTo(second));
                    MainActivity next = (MainActivity) monitor.waitForActivityWithTimeout(8000);
                    if (next == null || next == ui) throw new AssertionError("No replacement activity");
                    ui = next;
                } finally {
                    test.removeMonitor(monitor);
                }
                await(test, () -> second.equals(ServerProfiles.origin()) && ui.playback != null
                        && ui.playback != player, "binding the second server");
                playbackOnly(context, "B");
                TidalClient.Track sameId = track(second, 2);
                test.runOnMainSync(() -> {
                    ui.playback.autoDj = false;
                    ui.playback.replaceQueue(Collections.singletonList(sameId), 0, false);
                });
                await(test, () -> playing(ui.playback, -2, 16), "fresh audio from server B");
                if (requests.get() != EXPECTED.length) throw new AssertionError("Audio GETs: " + requests);
                return "Verified playback-only Media3 prefetch, 256 KiB reuse after 302 and proxy replay, "
                        + "and independent same-ID playback after server switch.";
            } finally {
                test.runOnMainSync(() -> {
                    if (ui.playback != null && ui.playback == PlaybackService.activeInstance) ui.playback.player.stop();
                    ui.finish();
                });
            }
        }
    }

    private static void playbackOnly(Context context, String name) throws Exception {
        context.getSharedPreferences("tidal", 0).edit()
                .putString(ServerProfiles.key("relay_key"), "fixture-" + name).apply();
        MediaServerClient.onCloudAccountConnected(context, new JSONObject().put("username", name)
                .put("key", "fixture-" + name).put("permissions", new JSONObject()
                        .put("allowCloudLibrary", true).put("allowDownload", false)));
        MediaServerClient.setActive(context, true);
        if (!MediaServerClient.isActive(context) || MediaServerClient.canDownload(context))
            throw new AssertionError("Expected playback-only access");
    }

    private static TidalClient.Track track(String origin, int id) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", -id).put("title", "Test " + id)
                .put("webdav_url", origin + "/api/stream/" + id));
    }

    private static boolean playing(PlaybackService service, int id, int seconds) {
        return service.player.isPlaying() && service.player.getCurrentPosition() > 200
                && service.player.getDuration() == seconds * 1000L
                && Integer.toString(id).equals(service.player.getCurrentMediaItem().mediaId);
    }

    private void await(Instrumentation test, BooleanSupplier ready, String stage) {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        boolean[] ok = {false};
        do {
            test.runOnMainSync(() -> ok[0] = ready.getAsBoolean());
            if (failure.get() != null) throw new AssertionError(failure.get());
            if (ok[0]) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Timeout " + stage + ", audio GETs: " + requests);
    }

    private String start(ServerSocket server, String name, int seconds) {
        int bytes = seconds * 32_000;
        byte[] audio = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66)
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000)
                .putShort((short) 2).putShort((short) 16).putInt(0x61746164).putInt(bytes).array();
        new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(3000);
                    respond(client, name, audio);
                } catch (Throwable problem) {
                    if (!server.isClosed()) failure.compareAndSet(null, problem);
                }
            }
        }, "prefix-fixture-" + name).start();
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    private void respond(Socket client, String name, byte[] audio) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
        String request = reader.readLine();
        if (request == null) return;
        String path = request.split(" ")[1].split("\\?", 2)[0];
        String range = "full", auth = null;
        boolean device = false;
        for (String h; (h = reader.readLine()) != null && !h.isEmpty();) {
            int colon = h.indexOf(':');
            if (colon < 1) continue;
            String key = h.substring(0, colon), value = h.substring(colon + 1).trim();
            if ("Range".equalsIgnoreCase(key)) range = value;
            if ("Authorization".equalsIgnoreCase(key)) auth = value;
            if ("X-Client-ID".equalsIgnoreCase(key)) device = true;
        }
        OutputStream out = client.getOutputStream();
        if (auth != null && !auth.equals("Bearer fixture-" + name))
            throw new AssertionError("Credentials from the wrong profile");
        if (!path.startsWith("/api/stream/") && !path.equals("/direct.wav")) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return;
        }
        if (path.equals("/direct.wav") ? device || auth != null : !device || auth == null)
            throw new AssertionError("Unexpected playback headers on " + path);
        String actual = name + " " + path + " " + range;
        int n = requests.getAndIncrement();
        if (n >= EXPECTED.length || !EXPECTED[n].equals(actual) || !request.startsWith("GET ")
                || request.contains("download=1") || request.contains("raw=1"))
            throw new AssertionError("Unexpected audio request #" + (n + 1) + " " + actual);
        if (n == 0) firstGet = SystemClock.elapsedRealtime();
        if (name.equals("A") && path.equals("/api/stream/2")) {
            // The playback timer starts after the first request, never before it.
            if (SystemClock.elapsedRealtime() - firstGet < 2_950)
                throw new AssertionError("Prefetch competed with the initial playback buffer");
            out.write(("HTTP/1.1 302 Found\r\nLocation: /direct.wav\r\nContent-Length: 0\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return;
        }
        int start = TAIL.equals(range) ? 262144 : 0;
        int end = HEAD.equals(range) ? 262144 : audio.length;
        String status = "full".equals(range) ? "200 OK" : "206 Partial Content\r\nContent-Range: bytes "
                + start + "-" + (end - 1) + "/" + audio.length;
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\n"
                + "ETag: \"" + name + "-wav\"\r\nContent-Length: " + (end - start)
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(audio, start, end - start);
        if (HEAD.equals(range)) prefixSent = SystemClock.elapsedRealtime();
    }
}
