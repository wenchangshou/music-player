package com.tidalgui.player;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.media3.common.util.UnstableApi;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Exercises real layout, disk, HTTP and bitmap delivery with a 3-row viewport. */
@UnstableApi
final class ArtworkSmoke {
    private final ImageView[] rows = new ImageView[20];
    private final AtomicIntegerArray requests = new AtomicIntegerArray(rows.length);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private ArtworkLoader loader;
    private ScrollView scroll;
    private Dialog dialog;
    private String origin;

    static String verify(Instrumentation test) throws Exception {
        return new ArtworkSmoke().run(test);
    }

    private String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        if (!context.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Use a fresh emulator");
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            origin = "http://127.0.0.1:" + server.getLocalPort();
            ServerProfiles.activate(origin);
            new Thread(() -> serve(server), "test-art").start();
            MainActivity ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                test.runOnMainSync(() -> show(ui));
                await(test, () -> bitmap(0) != null && bitmap(1) != null && bitmap(2) != null
                        && bitmap(3) != null, "first 3 images and next row");
                test.runOnMainSync(() -> {
                    if (bitmap(0) != bitmap(1) || bitmap(0).getWidth() != 320 || bitmap(2).getWidth() != 160)
                        throw new AssertionError("Duplicate or incorrect size tiers");
                    loader.setActive(false);
                    loader.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
                    scroll.scrollTo(0, 12 * 120);
                });
                SystemClock.sleep(350);
                if (requests.get(0) != 1 || requests.get(4) != 0 || requests.get(12) != 0)
                    throw new AssertionError("Loaded duplicates or covered rows " + requests);
                test.runOnMainSync(() -> loader.setActive(true));
                await(test, () -> bitmap(12) != null, "visible after resume");
                test.runOnMainSync(() -> {
                    loader.load(rows[12], url(17), 160, "recycled");
                    loader.load(rows[12], url(18), 160, "replacement");
                });
                await(test, () -> bitmap(12) != null && requests.get(18) == 1, "rebound row");
                test.runOnMainSync(() -> scroll.scrollTo(0, 0));
                await(test, () -> bitmap(0) != null && bitmap(1) != null && bitmap(12) == null, "restore from disk");
                if (requests.get(0) != 1 || requests.get(7) != 0 || requests.get(17) != 0)
                    throw new AssertionError("Fetched a cached, skipped or stale row " + requests);
                return "Verified cover tiers, visible + adjacent prefetch, pause/resume, row reuse, disk and trim.";
            } finally {
                test.runOnMainSync(() -> {
                    if (loader != null) loader.close();
                    if (dialog != null) dialog.dismiss();
                    ui.finish();
                });
            }
        }
    }

    private String url(int i) { return origin + "/artwork/m/" + i; }

    private void show(MainActivity ui) {
        loader = new ArtworkLoader(ui);
        dialog = new Dialog(ui);
        scroll = new ScrollView(ui);
        FrameLayout frame = new FrameLayout(ui);
        frame.addView(scroll, new FrameLayout.LayoutParams(280, 360));
        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        dialog.setContentView(frame, new ViewGroup.LayoutParams(280, 360));
        dialog.show();
        loader.setViewport(scroll);
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new ImageView(ui);
            loader.load(rows[i], url(i == 1 ? 0 : i), i == 0 ? 240 : i == 1 ? 320 : 160, "row " + i);
            body.addView(rows[i], new LinearLayout.LayoutParams(120, 120));
        }
    }

    private Bitmap bitmap(int row) {
        return rows[row].getDrawable() instanceof BitmapDrawable
                ? ((BitmapDrawable) rows[row].getDrawable()).getBitmap() : null;
    }

    private void await(Instrumentation test, BooleanSupplier condition, String description) {
        long until = SystemClock.elapsedRealtime() + 6_000;
        boolean[] done = {false};
        do {
            test.runOnMainSync(() -> done[0] = condition.getAsBoolean());
            if (failure.get() != null) throw new AssertionError(failure.get());
            if (done[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError(description + " " + requests);
    }

    private void serve(ServerSocket server) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Bitmap bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.GREEN);
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes);
        bitmap.recycle();
        while (!server.isClosed()) {
            try (Socket client = server.accept()) {
                client.setSoTimeout(4000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(),
                        StandardCharsets.US_ASCII));
                String first = reader.readLine();
                if (first == null) continue;
                String path = first.split(" ")[1];
                int id = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1, path.indexOf('?')));
                if (!path.endsWith("?w=" + (id == 0 ? 320 : 160))) throw new AssertionError(path);
                requests.incrementAndGet(id);
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                OutputStream out = client.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nConnection: close\r\nContent-Length: "
                        + bytes.size() + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                bytes.writeTo(out);
            } catch (Throwable e) {
                if (!server.isClosed()) failure.compareAndSet(null, e);
            }
        }
    }
}
