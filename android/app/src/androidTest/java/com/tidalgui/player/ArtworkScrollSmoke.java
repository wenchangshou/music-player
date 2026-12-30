package com.tidalgui.player;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.util.Base64;
import android.view.ViewTreeObserver;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.media3.common.util.UnstableApi;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Exercise actual attach, rebind and draw frames. No HTTP fixtures or media-library access. */
@UnstableApi
final class ArtworkScrollSmoke {
    private static final int COUNT = 64, ROW = 120, HEIGHT = ROW * 4;
    private final Instrumentation test;
    private final TidalClient.Track[] tracks = new TidalClient.Track[2 * COUNT];
    private final Bitmap[] warm = new Bitmap[COUNT];
    private final ImageView[] probes = new ImageView[COUNT];
    private final File[] files = new File[2 * COUNT];
    private ArtworkLoader loader;
    private Dialog dialog;
    private FrameLayout frame;

    static String verify(Instrumentation test) throws Exception {
        return new ArtworkScrollSmoke(test).run();
    }

    private ArtworkScrollSmoke(Instrumentation test) { this.test = test; }

    private String run() throws Exception {
        Context app = test.getTargetContext();
        MainActivity ui = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File root = new File(app.getCacheDir(), "artwork-scroll-" + UUID.randomUUID());
        // The loader resolves the cache through the process-wide StorageLocations instance.
        Context sandbox = new ContextWrapper(app) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getCacheDir() { return root; }
            @Override public File[] getExternalCacheDirs() { return new File[0]; }
        };
        try {
            File dir = StorageLocations.refresh(sandbox, StorageLocations.ART).target;
            check(root.equals(dir.getParentFile()) && dir.mkdirs(), "Cannot prepare fixture cache");
            seed(app, dir);
            main(() -> {
                loader = new ArtworkLoader(sandbox);
                dialog = new Dialog(ui);
                frame = new FrameLayout(ui);
                dialog.setContentView(frame, new ViewGroup.LayoutParams(320, HEIGHT));
                dialog.show();
                for (int i = 0; i < COUNT; i++) {
                    probes[i] = new ImageView(ui);
                    loader.load(probes[i], tracks[i], 160);
                    frame.addView(probes[i], 32, 32);
                }
                return null;
            });
            await("populate memory cache", () -> {
                for (int i = 0; i < COUNT; i++) {
                    warm[i] = bitmap(probes[i]);
                    if (warm[i] == null) return false;
                    check(colorMatches(warm[i], i), "Incorrect preloaded artwork " + i);
                }
                return true;
            });
            // A disk re-read cannot pass the identity check or hide a missing memory hit.
            for (int i = 0; i < COUNT; i++) check(files[i].delete(), "Cannot remove warm fixture " + i);
            String memory = exercise(ui, 0);
            String disk = exercise(ui, COUNT);
            String scrollRefresh = stationary(ui, false);
            String recyclerRefresh = stationary(ui, true);
            verifyDownloadRefresh(ui);
            return memory + "; " + disk + "; " + scrollRefresh + "; " + recyclerRefresh
                    + "; song list retained its cover on download status updates";
        } finally {
            test.runOnMainSync(() -> {
                if (loader != null) loader.close();
                if (dialog != null) dialog.dismiss();
                ui.finish();
            });
            StorageLocations.refresh(app, StorageLocations.ART);
            for (File file : files) if (file != null) file.delete();
            new File(root, StorageLocations.ART).delete();
            root.delete();
        }
    }

    private void verifyDownloadRefresh(MainActivity ui) throws Exception {
        RecyclerListKit.StageAdapter stage = new RecyclerListKit.StageAdapter(ui, null,
                new RecyclerListKit.TrackAdapter(ui, java.util.Collections.singletonList(tracks[COUNT]),
                        false, position -> {}), null);
        RecyclerView list = main(() -> {
            frame.removeAllViews();
            RecyclerView view = new RecyclerView(ui);
            view.setLayoutManager(new LinearLayoutManager(ui));
            view.setItemAnimator(null);
            view.getRecycledViewPool().setMaxRecycledViews(0, 0);
            view.setAdapter(stage);
            frame.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, HEIGHT);
            return view;
        });
        await("song list cover", () -> list.getChildCount() == 1 && bitmap(songCover(list)) != null);
        ImageView original = main(() -> songCover(list));
        Bitmap originalBitmap = main(() -> bitmap(original));
        // Force a real bind to miss memory. Updating a download badge must leave the
        // previously rendered row in place, even after the cache has been trimmed.
        main(() -> {
            ui.artwork.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
            stage.refreshTrackMarks();
            stage.refreshTrackMarks();
            return null;
        });
        await("download badge refresh", () -> {
            if (list.hasPendingAdapterUpdates()) return false;
            check(songCover(list) == original && bitmap(original) == originalBitmap,
                    "Download updates replaced the displayed song cover");
            return true;
        });
    }

    private static ImageView songCover(RecyclerView list) {
        return (ImageView) ((ViewGroup) list.getChildAt(0)).getChildAt(0);
    }

    private void seed(Context app, File dir) throws Exception {
        Bitmap square = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        try {
            for (int i = 0; i < tracks.length; i++) {
                String uri = "content://" + app.getPackageName() + ".updates/" + dir.getParentFile().getName() + "/" + i;
                tracks[i] = new TidalClient.Track(new JSONObject().put("id", -1L - i)
                        .put("title", "Fixture " + i).put("local_uri", uri));
                // Local songs without an album use URI, tier and scan revision as their disk key.
                String key = uri + "\n160\n0:0";
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
                files[i] = new File(dir, Base64.encodeToString(digest, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE) + ".art");
                square.eraseColor(color(i));
                try (FileOutputStream out = new FileOutputStream(files[i])) {
                    check(square.compress(Bitmap.CompressFormat.PNG, 100, out), "Cannot encode fixture");
                }
            }
        } finally {
            square.recycle();
        }
    }

    private String exercise(MainActivity ui, int offset) throws Exception {
        Pass pass = main(() -> new Pass(ui, offset));
        await("initial visible covers", pass::ready);
        main(() -> {
            pass.list.smoothScrollBy(0, 50 * ROW, new LinearInterpolator(), 1600);
            return null;
        });
        await("continuous scroll and final visible covers", () -> {
            check(pass.failure == null, pass.failure);
            return pass.moved && pass.list.getScrollState() == RecyclerView.SCROLL_STATE_IDLE && pass.ready();
        });
        return main(pass::report);
    }

    /** A repeated idle refresh may briefly show initials even when its final bitmap is correct. */
    private String stationary(MainActivity ui, boolean recycler) throws Exception {
        Stationary idle = main(() -> new Stationary(ui, recycler));
        await("initial stationary " + idle.label, idle::ready);
        main(() -> {
            frame.getViewTreeObserver().addOnPreDrawListener(idle);
            return null;
        });
        try {
            for (int round = 0; round < 9; round++) {
                int action = round % 3;
                main(() -> { idle.refresh(action); return null; });
                await(idle.label + " refresh", () -> {
                    check(idle.failure == null, idle.failure);
                    return idle.frames >= 3;
                });
            }
            return main(() -> idle.label + " 9 idle refreshes, " + idle.checkedFrames + " frames without placeholders");
        } finally {
            test.runOnMainSync(() -> frame.getViewTreeObserver().removeOnPreDrawListener(idle));
        }
    }

    private final class Stationary implements ViewTreeObserver.OnPreDrawListener {
        final String label;
        final RecyclerView recycler;
        final ViewGroup root, rows;
        int frames, checkedFrames;
        String action, failure;

        Stationary(MainActivity ui, boolean useRecycler) {
            label = useRecycler ? "RecyclerView" : "ScrollView";
            if (useRecycler) {
                recycler = new Pass(ui, 0).list;
                recycler.getRecycledViewPool().setMaxRecycledViews(0, 0);
                root = rows = recycler;
            } else {
                recycler = null;
                frame.removeAllViews();
                root = new ScrollView(ui);
                LinearLayout column = new LinearLayout(ui);
                column.setOrientation(LinearLayout.VERTICAL);
                rows = column;
                root.addView(rows);
                loader.setViewport(root);
                replaceRows();
                frame.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, HEIGHT);
            }
        }

        private void replaceRows() {
            rows.removeAllViews();
            for (int i = 0; i < HEIGHT / ROW; i++) {
                ImageView image = new ImageView(rows.getContext());
                loader.load(image, tracks[i], 160);
                rows.addView(image, ViewGroup.LayoutParams.MATCH_PARENT, ROW);
            }
        }

        boolean ready() {
            if (rows.getChildCount() < HEIGHT / ROW) return false;
            for (int i = 0; i < HEIGHT / ROW; i++) {
                if (bitmap((ImageView) rows.getChildAt(i)) != warm[i]) return false;
            }
            return true;
        }

        void refresh(int mode) {
            frames = 0;
            if (mode == 0) {
                action = "rebind";
                if (recycler != null) recycler.getAdapter().notifyDataSetChanged();
                else for (int i = 0; i < rows.getChildCount(); i++)
                    loader.load((ImageView) rows.getChildAt(i), tracks[i], 160);
            } else if (mode == 1) {
                action = "new views";
                if (recycler != null) recycler.setAdapter(recycler.getAdapter());
                else replaceRows();
            } else {
                action = "detach and reattach";
                frame.removeView(root);
                frame.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, HEIGHT);
            }
            root.requestLayout();
            root.invalidate();
        }

        @Override public boolean onPreDraw() {
            if (action == null || failure != null) return true;
            checkedFrames++;
            if (!ready()) failure = label + " lost a cached cover during " + action + " at frame " + frames;
            if (++frames < 3) root.postInvalidateOnAnimation();
            return true;
        }
    }

    private static final class Row extends RecyclerView.ViewHolder {
        int last = -1;
        Row(Context context) {
            super(new ImageView(context));
            itemView.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ROW));
        }
    }

    private final class Pass extends RecyclerView.OnScrollListener {
        final RecyclerView list;
        final int offset;
        final boolean[] entered = new boolean[COUNT], observed = new boolean[COUNT];
        final long[] firstTime = new long[COUNT];
        final int[] firstFrame = new int[COUNT];
        long previousScroll, continuousSince, delay;
        int frameNo, samples, hits, reused, frames;
        boolean moved, fast;
        String failure;

        Pass(Context context, int offset) {
            this.offset = offset;
            frame.removeAllViews();
            list = new RecyclerView(context);
            LinearLayoutManager layout = new LinearLayoutManager(context);
            layout.setItemPrefetchEnabled(false);
            list.setLayoutManager(layout);
            list.setItemViewCacheSize(0);
            list.setItemAnimator(null);
            list.setAdapter(new RecyclerView.Adapter<Row>() {
                @Override public int getItemCount() { return COUNT; }
                @Override public Row onCreateViewHolder(ViewGroup parent, int type) { return new Row(context); }
                @Override public void onBindViewHolder(Row row, int position) {
                    if (row.last >= 0 && row.last != position) reused++;
                    row.last = position;
                    loader.load((ImageView) row.itemView, tracks[offset + position], 160);
                }
            });
            loader.setViewport(list);
            list.addOnScrollListener(this);
            frame.addView(list, ViewGroup.LayoutParams.MATCH_PARENT, HEIGHT);
            list.getViewTreeObserver().addOnPreDrawListener(() -> { sample(); return true; });
        }

        @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
            if (dy == 0) return;
            moved = true;
            long now = SystemClock.uptimeMillis();
            if (now - previousScroll >= 110) continuousSince = 0;
            if (continuousSince == 0 && Math.abs(dy) > Math.max(24, rv.getHeight() / 24)) continuousSince = now;
            fast = continuousSince > 0 && now - continuousSince > 110;
            previousScroll = now;
        }

        private void sample() {
            if (failure != null || !list.isAttachedToWindow()) return;
            frameNo++;
            long now = SystemClock.uptimeMillis();
            boolean moving = fast && now - previousScroll < 110 && list.getScrollState() == RecyclerView.SCROLL_STATE_SETTLING;
            for (int i = 0; i < list.getChildCount(); i++) {
                ImageView row = (ImageView) list.getChildAt(i);
                if (row.getTop() >= list.getHeight() || row.getBottom() <= 0) continue;
                int p = list.getChildAdapterPosition(row);
                if (p == RecyclerView.NO_POSITION) continue;
                Bitmap cover = bitmap(row);
                if (cover != null && !colorMatches(cover, offset + p)) {
                    failure = "Recycled row shows another song's artwork at " + (offset + p);
                    return;
                }
                if (!entered[p]) {
                    entered[p] = true;
                    if (!moving) continue;
                    samples++;
                    firstTime[p] = now;
                    firstFrame[p] = frameNo;
                    if (offset == 0 && cover != warm[p]) {
                        failure = "No memory hit on first draw of row " + p + " during fast scroll";
                        return;
                    }
                }
                if (moving && firstTime[p] != 0 && !observed[p] && cover != null) {
                    observed[p] = true;
                    if (hits++ == 0) {
                        delay = now - firstTime[p];
                        frames = frameNo - firstFrame[p];
                    }
                }
            }
        }

        boolean ready() {
            if (list.getChildCount() < 3) return false;
            for (int i = 0; i < list.getChildCount(); i++) {
                ImageView row = (ImageView) list.getChildAt(i);
                int p = list.getChildAdapterPosition(row);
                if (p < 0 || !colorMatches(bitmap(row), offset + p)) return false;
            }
            return true;
        }

        String report() {
            String stats = (offset == 0 ? "memory" : "disk") + " " + hits + "/" + samples
                    + " while scrolling, first hit +" + delay + " ms (" + frames + " frames), rebinds " + reused;
            check(failure == null, failure);
            check(samples >= 6 && reused > 0, "Insufficient sustained fast scroll or holder reuse: " + stats);
            check(offset == 0 ? hits == samples : hits > 0, "Covers deferred until idle: " + stats);
            return stats;
        }
    }

    private static Bitmap bitmap(ImageView image) {
        return image.getDrawable() instanceof BitmapDrawable ? ((BitmapDrawable) image.getDrawable()).getBitmap() : null;
    }

    private static int color(int n) { return Color.rgb((n & 7) * 32, ((n >> 3) & 7) * 32, (n >> 6) * 180 + 32); }

    private static boolean colorMatches(Bitmap bitmap, int n) {
        if (bitmap == null) return false;
        int actual = bitmap.getPixel(0, 0), expected = color(n);
        // Thumbnail decoding may quantize to RGB_565.
        return Math.abs(Color.red(actual) - Color.red(expected)) < 9
                && Math.abs(Color.green(actual) - Color.green(expected)) < 9
                && Math.abs(Color.blue(actual) - Color.blue(expected)) < 9;
    }

    private <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        test.runOnMainSync(task);
        return task.get(5, TimeUnit.SECONDS);
    }

    private void await(String label, Callable<Boolean> condition) throws Exception {
        long until = SystemClock.elapsedRealtime() + 8_000;
        do {
            if (main(condition)) return;
            SystemClock.sleep(20);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("Timed out waiting for " + label);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
