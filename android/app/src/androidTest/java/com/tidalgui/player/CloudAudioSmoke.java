package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.media3.common.util.UnstableApi;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Exercise the actual player on an empty emulator against a loopback audio server. */
@UnstableApi
final class CloudAudioSmoke {
    static String verify(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        if (!context.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Requires a fresh emulator");
        File wav = File.createTempFile("audio", ".wav", context.getCacheDir());
        PlaybackSmoke.writeSilentWav(wav);
        AtomicInteger proxy = new AtomicInteger(), redirects = new AtomicInteger(), direct = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            String origin = "http://127.0.0.1:" + socket.getLocalPort();
            ServerProfiles.activate(origin);
            Thread server = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        client.setSoTimeout(5000);
                        BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                        String line = in.readLine();
                        if (line == null) continue;
                        String header;
                        boolean device = false;
                        while ((header = in.readLine()) != null && !header.isEmpty()) {
                            if (header.startsWith("X-Client-ID:")) device = true;
                            if (header.equals("Range: bytes=0-1")) throw new AssertionError("unexpected probe");
                        }
                        OutputStream out = client.getOutputStream();
                        if (line.startsWith("GET /api/stream/2?")) {
                            redirects.incrementAndGet();
                            out.write("HTTP/1.1 302 Found\r\nLocation: /direct.wav\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            continue;
                        }
                        if (line.startsWith("GET /direct.wav ")) {
                            if (device) throw new AssertionError("device header on redirect");
                            direct.incrementAndGet();
                        } else if (line.startsWith("GET /api/stream/1?")) {
                            if (!device) throw new AssertionError("missing device header");
                            proxy.incrementAndGet();
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            continue;
                        }
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nConnection: close\r\nContent-Length: " + wav.length() + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        try (FileInputStream audio = new FileInputStream(wav)) {
                            byte[] chunk = new byte[8192];
                            for (int n; (n = audio.read(chunk)) != -1;) out.write(chunk, 0, n);
                        }
                    } catch (Throwable e) {
                        if (!socket.isClosed()) error.compareAndSet(null, e);
                    }
                }
            });
            server.start();
            MainActivity ui = (MainActivity)test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                await(test, () -> ui.playback != null, error);
                for (int i = 1; i <= 2; i++) {
                    TidalClient.Track track = new TidalClient.Track(new JSONObject().put("id", -i).put("title", "Audio " + i)
                            .put("webdav_url", origin + "/api/stream/" + i));
                    test.runOnMainSync(() -> {
                        ui.playback.autoDj = false;
                        ui.playback.replaceQueue(Collections.singletonList(track), 0, false);
                    });
                    await(test, () -> ui.playback.player.isPlaying() && ui.playback.player.getCurrentPosition() > 200
                            && Long.toString(track.id).equals(ui.playback.player.getCurrentMediaItem().mediaId), error);
                }
                if (proxy.get()!=1 || redirects.get()!=1 || direct.get()!=1)
                    throw new AssertionError("request counts "+proxy+"/"+redirects+"/"+direct);
                PlaybackService previous = ui.playback;
                test.runOnMainSync(() -> new ServerPicker(ui).switchTo(ServerProfiles.HOME));
                await(test, () -> ServerProfiles.HOME.equals(ServerProfiles.origin())
                        && PlaybackService.activeInstance != null && PlaybackService.activeInstance != previous, error);
                return "Media3 played audio from 1 proxy GET and 1 server redirect + 1 direct GET, switched during playback.";
            } finally {
                test.runOnMainSync(() -> {
                    if (ui.playback != null && ui.playback == PlaybackService.activeInstance) ui.playback.player.stop();
                    ui.finish();
                });
            }
        } finally { wav.delete(); }
    }

    private static void await(Instrumentation test, java.util.function.BooleanSupplier condition,
                              AtomicReference<Throwable> error) {
        boolean[] ok = {false};
        for (int n=0; n<200; n++) {
            test.runOnMainSync(() -> ok[0] = condition.getAsBoolean());
            if (error.get()!=null) throw new AssertionError(error.get());
            if (ok[0]) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError("audio timeout");
    }
}
