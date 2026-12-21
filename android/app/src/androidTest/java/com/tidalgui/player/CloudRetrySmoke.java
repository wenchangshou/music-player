package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Exercise PlaybackService's retry timer and transport controls using real Media3 loads. */
@UnstableApi
final class CloudRetrySmoke {
    private static final long START_MS = 7_000;
    private static final long PAST_RETRY_MS = PlaybackBufferPolicy.retryMs(0, 500, false, 1_000) + 600;
    private final AtomicIntegerArray requests = new AtomicIntegerArray(4);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Instrumentation test;

    private CloudRetrySmoke(Instrumentation test) { this.test = test; }

    static String verify(Instrumentation test, boolean offline) throws Exception {
        Context context = test.getTargetContext();
        if (!context.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Requires a fresh emulator");
        if (offline == CloudOfflineCache.isOnline(context))
            throw new AssertionError("Unexpected emulator connectivity");
        return new CloudRetrySmoke(test).run(context, offline);
    }

    private String run(Context context, boolean offline) throws Exception {
        File wav = File.createTempFile("retry", ".wav", context.getCacheDir());
        try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            PlaybackSmoke.writeSilentWav(wav);
            byte[] audio = new byte[(int) wav.length()];
            try (DataInputStream in = new DataInputStream(new FileInputStream(wav))) { in.readFully(audio); }
            String origin = "http://127.0.0.1:" + socket.getLocalPort();
            ServerProfiles.activate(origin);
            List<TidalClient.Track> queue = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                queue.add(new TidalClient.Track(new JSONObject().put("id", -i).put("title", "Retry " + i)
                        .put("webdav_url", origin + "/api/stream/" + i)));
            }
            new Thread(() -> serve(socket, audio), "retry-smoke").start();
            MainActivity ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                await("service connection", () -> ui.playback != null);
                PlaybackService playback = ui.playback;
                test.runOnMainSync(() -> {
                    playback.autoDj = false;
                    playback.replaceQueue(queue, 0, false, START_MS);
                });
                await("first retry", () -> retryPending(playback, 1));
                if (offline) {
                    SystemClock.sleep(PAST_RETRY_MS);
                    if (requests.get(1) != 1) throw new AssertionError("Retry while offline");
                    // The emulator harness restores networking on this marker. Require
                    // the callback to resume well before the 15-second fallback timer.
                    android.util.Log.i("CloudRetrySmoke", "WAITING_FOR_NETWORK");
                    await("automatic recovery", () -> playing(playback, 1)
                            && playback.player.getCurrentPosition() >= START_MS + 100);
                    return "Verified no requests while offline and automatic resume after restoring connectivity.";
                }
                test.runOnMainSync(playback::toggle);
                SystemClock.sleep(PAST_RETRY_MS);
                await("paused at original position", () -> !playback.intendedPlay
                        && !playback.player.getPlayWhenReady() && !playback.player.isPlaying()
                        && playback.playbackPosition() == START_MS);
                if (requests.get(1) != 1) throw new AssertionError("Retried while paused");

                test.runOnMainSync(playback::toggle);
                await("resume at seven seconds", () -> playing(playback, 1)
                        && playback.player.getCurrentPosition() >= START_MS + 100);
                test.runOnMainSync(playback::next);
                await("second retry", () -> retryPending(playback, 2));
                test.runOnMainSync(playback::next);
                await("third song", () -> playing(playback, 3));
                SystemClock.sleep(PAST_RETRY_MS);
                await("continued third song", () -> playing(playback, 3) && playback.player.getCurrentPosition() > 500);
                if (requests.get(2) != 1) throw new AssertionError("Retried a skipped song");
                return "Verified pause through retry, manual resume at seven seconds and skip during recovery.";
            } finally {
                test.runOnMainSync(() -> {
                    if (ui.playback != null && ui.playback == PlaybackService.activeInstance) ui.playback.player.stop();
                    ui.finish();
                });
            }
        } finally { wav.delete(); }
    }

    private boolean retryPending(PlaybackService playback, int song) {
        return requests.get(song) == 1 && playback.index == song - 1 && playback.loading
                && playback.intendedPlay && !playback.netStatus.isEmpty();
    }

    private static boolean playing(PlaybackService playback, int song) {
        MediaItem item = playback.player.getCurrentMediaItem();
        return playback.index == song - 1 && item != null && Integer.toString(-song).equals(item.mediaId)
                && playback.player.isPlaying() && playback.netStatus.isEmpty();
    }

    private void await(String step, BooleanSupplier condition) {
        boolean[] ok = {false};
        long end = SystemClock.elapsedRealtime() + 6_000;
        do {
            test.runOnMainSync(() -> ok[0] = condition.getAsBoolean());
            if (failure.get() != null) throw new AssertionError(failure.get());
            if (ok[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("Timeout waiting for " + step + ", requests " + requests);
    }

    private void serve(ServerSocket server, byte[] audio) {
        while (!server.isClosed()) {
            try (Socket client = server.accept()) {
                client.setSoTimeout(5000);
                BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                String line = in.readLine();
                if (line == null) continue;
                int song = 0;
                for (int i = 1; i <= 3; i++) if (line.startsWith("GET /api/stream/" + i + "?")) song = i;
                int offset = 0;
                String header;
                while ((header = in.readLine()) != null && !header.isEmpty()) {
                    if (header.startsWith("Range: bytes="))
                        offset = Integer.parseInt(header.substring("Range: bytes=".length(), header.indexOf('-')));
                }
                OutputStream out = client.getOutputStream();
                int attempt = requests.incrementAndGet(song);
                if (song == 0 || (song <= 2 && attempt == 1)) {
                    String status = song == 0 ? "404 Not Found" : "500 Internal Server Error\r\nRetry-After: 1";
                    out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    continue;
                }
                String status = offset == 0 ? "200 OK" : "206 Partial Content\r\nContent-Range: bytes "
                        + offset + "-" + (audio.length - 1) + "/" + audio.length;
                out.write(("HTTP/1.1 " + status + "\r\nContent-Type: audio/wav\r\nConnection: close\r\nContent-Length: "
                        + (audio.length - offset) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                try {
                    out.write(audio, offset, audio.length - offset);
                } catch (SocketException cancelled) {
                    // Media3 can close the first WAV request to reposition or skip the song.
                }
            } catch (Throwable problem) {
                if (!server.isClosed()) failure.compareAndSet(null, problem);
            }
        }
    }
}
