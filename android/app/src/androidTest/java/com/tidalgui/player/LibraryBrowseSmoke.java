package com.tidalgui.player;

import android.app.Instrumentation;
import android.app.Application;
import android.app.Activity;
import android.os.Bundle;
import android.widget.HorizontalScrollView;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.AbstractList;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Exercise the actual UI with independent cached origins and no reachable network service. */
@UnstableApi
final class LibraryBrowseSmoke {
    private static final int SIZE = 28_557;
    private static final String A = "http://127.0.0.1:1", B = "http://127.0.0.1:2";
    private final Instrumentation test;
    private MainActivity ui;
    private final long[] painted = new long[2];
    // startActivitySync can return several frames after the cache first appeared.
    private final Application.ActivityLifecycleCallbacks probe = new Application.ActivityLifecycleCallbacks() {
        @Override public void onActivityCreated(Activity activity, Bundle saved) {
            if (!(activity instanceof MainActivity)) return;
            MainActivity page = (MainActivity) activity;
            int index = B.equals(ServerProfiles.origin()) ? 1 : 0;
            page.getWindow().getDecorView().getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    if (page.content != null && (page.content.findViewWithTag("home-albums") != null
                            || page.content.findViewWithTag("home-album-preview") != null)) {
                        painted[index] = SystemClock.elapsedRealtime();
                        page.getWindow().getDecorView().getViewTreeObserver().removeOnPreDrawListener(this);
                    }
                    return true;
                }
            });
        }
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityResumed(Activity a) {}
        @Override public void onActivityPaused(Activity a) {}
        @Override public void onActivityStopped(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        @Override public void onActivityDestroyed(Activity a) {}
    };

    private LibraryBrowseSmoke(Instrumentation test) { this.test = test; }

    static String verify(Instrumentation test) throws Exception {
        return new LibraryBrowseSmoke(test).run();
    }

    private static void seed(Context context, String origin, String label, int count) throws Exception {
        ServerProfiles.activate(origin);
        ServerProfiles.prefs(context).edit().putString("name:" + origin, label).apply();
        context.getSharedPreferences("tidal", 0).edit().putString(ServerProfiles.key("relay_key"), "fixture").apply();
        MediaServerClient.setActive(context, true);
        MobileSqlite db = new MobileSqlite(context, ServerProfiles.key("media_server"));
        boolean ok = db.save(new AbstractList<TidalClient.Track>() {
            @Override public int size() { return count; }
            @Override public TidalClient.Track get(int i) {
                int group = i / 5;
                try {
                    return new TidalClient.Track(new JSONObject().put("id", -1L - i)
                            .put("title", label + " Song" + i).put("classical", false)
                            .put("artist", new JSONObject().put("name", "Singer " + (group % 500)))
                            .put("album", new JSONObject().put("title", (char)('A' + group % 26) + " Record " + group))
                            .put("cloud_folder", "cloud:root/Disc" + group)
                            .put("pinyin", "fixture").put("webdav_url", origin + "/api/stream/" + i));
                } catch (Exception e) { throw new AssertionError(e); }
            }
        }, Collections.emptyMap(), "browse-" + label, null);
        if (!ok) throw new AssertionError("Fixture not saved");
    }

    private String run() throws Exception {
        Context app = test.getTargetContext();
        if (!app.getSharedPreferences("tidal", 0).getAll().isEmpty())
            throw new AssertionError("Requires a fresh emulator");
        seed(app, B, "Beta", SIZE);
        seed(app, A, "Alpha", SIZE);
        ServerProfiles.prefs(app).edit().putString("selected", A).apply();
        app.getSharedPreferences("tidal", 0).edit().putBoolean(PureLocal.ASKED, true).apply();
        Application application = (Application) app.getApplicationContext();
        application.registerActivityLifecycleCallbacks(probe);
        long start = SystemClock.elapsedRealtime();
        ui = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            await("home cache", () -> painted[0] > 0);
            long preview = painted[0] - start;
            await("home ready", this::fullShelf);
            long ready = SystemClock.elapsedRealtime() - start;
            HorizontalScrollView shelf = main(() -> ui.content.findViewWithTag("home-albums"));
            await("shelf layout", () -> shelf.getWidth() > 0);
            test.runOnMainSync(() -> shelf.scrollTo(ui.dp(1500), 0));
            await("late horizontal cards", () -> shelf.getScrollX() > 0
                    && ((ViewGroup)((ViewGroup)shelf.getChildAt(0)).getChildAt(10)).getChildCount() > 0);
            int x = main(shelf::getScrollX);
            test.runOnMainSync(ui::render);
            await("shelf restore", () -> fullShelf() && ui.content.findViewWithTag("home-albums").getScrollX() == x);
            test.runOnMainSync(() -> {
                ui.localSort = 4;
                ui.localScreens.filterCachedChoice = false;
                ui.localTab = 0;
                ui.switchRootTab(Page.LOCAL);
            });
            await("song rows", this::hasWindow);
            test.runOnMainSync(() -> rows().jumpTo(27_900));
            await("late song visible", () -> ui.content.findViewWithTag(-27_901L) != null);
            int views = main(() -> rows().getChildCount());
            if (views > 32) throw new AssertionError("Retained " + views + " rows");
            int songOffset = main(() -> ui.listScroll.getScrollY());
            test.runOnMainSync(() -> {
                ui.localScreens.filterArtist = "Singer";
                ui.switchLocalLibraryTab(1);
            });
            await("albums", this::hasWindow);
            test.runOnMainSync(() -> ui.localScreens.scrollToSection(5200));
            await("deep album", () -> hasWindow() && rows().firstRow() > 1600);
            int albumOffset = main(() -> ui.listScroll.getScrollY());
            long open = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> {
                View cell = rows().getChildAt(4);
                if (cell instanceof ViewGroup && !cell.isClickable()) cell = ((ViewGroup)cell).getChildAt(0);
                if (!cell.performClick()) throw new AssertionError("album not clickable");
            });
            await("detail", () -> ui.localGroup != null && !ui.localScreens.waitingForContent());
            long album = SystemClock.elapsedRealtime() - open;
            test.runOnMainSync(() -> {
                ui.localScreens.filterArtist = "";
                ui.goBack();
            });
            await("album restore", () -> hasWindow() && ui.localTab == 1 && ui.localScreens.filterArtist.equals("Singer")
                    && ui.listScroll.getScrollY() == albumOffset && rows().firstRow() > 1600);
            test.runOnMainSync(() -> {
                ui.localScreens.filterArtist = "";
                ui.switchLocalLibraryTab(0);
            });
            await("songs restore", () -> hasWindow() && ui.listScroll.getScrollY() == songOffset
                    && ui.content.findViewWithTag(-27_901L) != null);
            test.runOnMainSync(() -> {
                ui.localFolder = "cloud:root";
                ui.switchLocalLibraryTab(LibraryScreens.FOLDER_TAB);
            });
            await("folders", this::hasWindow);
            test.runOnMainSync(() -> rows().jumpTo(4000));
            await("late folder", () -> rows().firstRow() > 3900);
            int folderOffset = main(() -> ui.listScroll.getScrollY());
            test.runOnMainSync(() -> rows().getChildAt(4).performClick());
            await("child folder", () -> ui.localFolder.contains("/") && !ui.localScreens.waitingForContent());
            test.runOnMainSync(ui::goBack);
            await("folder restore", () -> hasWindow() && ui.listScroll.getScrollY() == folderOffset);
            test.runOnMainSync(() -> ui.switchRootTab(Page.SEARCH));
            await("search field", () -> editor(ui.root) != null);
            EditText field = main(() -> editor(ui.root));
            test.runOnMainSync(() -> {
                field.setText("Singer");
                field.setText("Song103");
                field.setText("Song28556");
            });
            await("debounce", () -> ui.term.equals("Song28556"));
            long typed = SystemClock.elapsedRealtime();
            await("song hit", () -> ui.content.findViewWithTag(-(long) SIZE) != null);
            long hit = SystemClock.elapsedRealtime() - typed;
            await("last input wins", () -> ui.term.equals("Song28556") && !ui.localScreens.waitingForContent()
                    && ui.content.findViewWithTag(-(long) SIZE) != null && field.isAttachedToWindow());
            if (main(() -> ui.content.findViewWithTag(-104L) != null)) throw new AssertionError("stale query");
            String scoped = "艺人:\"Singer 211\" 歌名:Song28556";
            test.runOnMainSync(() -> {
                field.setText("歌名:Song");
                field.setText(scoped);
            });
            await("field debounce", () -> ui.term.equals(scoped));
            long filterStart = SystemClock.elapsedRealtime();
            await("scoped large library", () -> !ui.localScreens.waitingForContent()
                    && ui.content.findViewWithTag(-(long) SIZE) != null && field.isAttachedToWindow());
            long filtered = SystemClock.elapsedRealtime() - filterStart;
            Instrumentation.ActivityMonitor monitor = test.addMonitor(MainActivity.class.getName(), null, false);
            long switching = SystemClock.elapsedRealtime();
            try {
                test.runOnMainSync(() -> new ServerPicker(ui).switchTo(B));
                MainActivity replacement = (MainActivity) monitor.waitForActivityWithTimeout(12_000);
                if (replacement == null || replacement == ui) throw new AssertionError("no new profile");
                ui = replacement;
            } finally {
                test.removeMonitor(monitor);
            }
            await("second cache", () -> painted[1] > 0);
            long switched = painted[1] - switching;
            await("second library", () -> fullShelf() && B.equals(ServerProfiles.origin())
                    && ui.activeLibrary().popularView().get(0).title.startsWith("Beta"));
            return "Verified 2 x 28557 tracks, home cache=" + preview + "ms, home ready=" + ready
                    + "ms, switch cache=" + switched + "ms, album=" + album + "ms, post-debounce hit=" + hit + "ms, scoped search=" + filtered + "ms, attached rows=" + views
                    + ", song/album/folder restore, filters, search typing and switch.";
        } finally {
            application.unregisterActivityLifecycleCallbacks(probe);
            test.runOnMainSync(ui::finish);
        }
    }

    private boolean fullShelf() { return ui.content != null && ui.content.findViewWithTag("home-albums") != null; }
    private boolean hasWindow() { return rows() != null && rows().getChildCount() > 0; }

    private LibraryRows rows() {
        for (int i = 0; i < ui.content.getChildCount(); i++) {
            View child = ui.content.getChildAt(i);
            if (child instanceof LibraryRows) return (LibraryRows) child;
        }
        return null;
    }

    private static EditText editor(View view) {
        if (view instanceof EditText) return (EditText) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText field = editor(group.getChildAt(i));
                if (field != null) return field;
            }
        }
        return null;
    }

    private <T> T main(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<>(task);
        test.runOnMainSync(future);
        return future.get(4, TimeUnit.SECONDS);
    }

    private void await(String label, BooleanSupplier condition) throws Exception {
        long until = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < until) {
            if (main(condition::getAsBoolean)) return;
            SystemClock.sleep(20);
        }
        throw new AssertionError("Timeout " + label + main(() -> " page=" + ui.page + " tab=" + ui.localTab
                + " y=" + ui.listScroll.getScrollY() + " rows=" + (rows() == null ? -1 : rows().getChildCount())
                + " library=" + (ui.activeLibrary() == null ? -1 : ui.activeLibrary().size())));
    }
}
