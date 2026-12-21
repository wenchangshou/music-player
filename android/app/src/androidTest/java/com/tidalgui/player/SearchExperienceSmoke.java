package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Isolated Android 10+ emulator. Exercise search navigation and the real filter dialog on both cached mirrors. */
@UnstableApi
final class SearchExperienceSmoke {
    private static final String STREAM = "http://127.0.0.1:1", HOME = "http://127.0.0.1:2";
    private final Instrumentation test;
    private MainActivity ui;

    private SearchExperienceSmoke(Instrumentation test) { this.test = test; }

    static String verify(Instrumentation test, boolean smart) throws Exception {
        return new SearchExperienceSmoke(test).run(smart);
    }

    private static void seed(Context app, boolean home) throws Exception {
        String origin = home ? HOME : STREAM;
        String name = home ? "Home" : "Stream";
        ServerProfiles.activate(origin);
        ServerProfiles.prefs(app).edit().putString("name:" + origin, name).apply();
        app.getSharedPreferences("tidal", 0).edit().putString(ServerProfiles.key("relay_key"), "fixture").apply();
        MediaServerClient.setActive(app, true);
        List<TidalClient.Track> tracks = new ArrayList<>();
        // The two criteria separately match a second recording. Only their intersection has two movements.
        for (int n : new int[]{2, 1, 3, 4}) {
            int id = (home ? 100 : 0) + n;
            String composer = n == 4 ? "Bach" : home ? "Mozart" : "Beethoven";
            String work = n == 4 ? "Cello Suite, BWV 1007" : home ? "Piano Concerto No. 20, K. 466" : "Symphony No. 5, Op. 67";
            String label = n == 3 ? "Alternate" : home ? "Decca" : "DG";
            tracks.add(new TidalClient.Track(new JSONObject().put("id", -id).put("classical", true)
                    .put("composer", composer).put("label", label).put("trackNumber", n)
                    .put("title", work + (n == 2 ? ": II. Andante" : ": I. Allegro"))
                    .put("album", new JSONObject().put("title", name + " Edition " + Math.max(n, 2)))
                    .put("artist", new JSONObject().put("name", "Fixture Soloist"))
                    .put("webdav_url", origin + "/api/stream/" + id)));
        }
        for (int n = 5; n <= 7; n++) {
            int id = (home ? 100 : 0) + n;
            tracks.add(new TidalClient.Track(new JSONObject().put("id", -id).put("classical", false)
                    .put("title", n == 5 ? "夜曲 Live" : n == 6 ? "夜曲" : "序曲")
                    .put("artist", new JSONObject().put("name", "周杰伦"))
                    .put("album", new JSONObject().put("title", name + " Hits"))
                    .put("year", n == 6 ? 2005 : 2013).put("codec", "FLAC")
                    .put("bit_depth", 24).put("sample_rate", 96000)
                    .put("webdav_url", origin + "/api/stream/" + id)));
        }
        MobileSqlite db = new MobileSqlite(app, ServerProfiles.key("media_server"));
        if (!db.save(tracks, Collections.emptyMap(), "classical-" + name, null)) {
            throw new AssertionError("Cannot seed " + name);
        }
    }

    private String run(boolean smart) throws Exception {
        Context app = test.getTargetContext();
        if (!app.getSharedPreferences("tidal", 0).getAll().isEmpty()) throw new AssertionError("Requires a fresh emulator");
        seed(app, true);
        seed(app, false);
        ServerProfiles.prefs(app).edit().putString("selected", STREAM).apply();
        app.getSharedPreferences("tidal", 0).edit().putBoolean(PureLocal.ASKED, true).apply();
        ui = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            exercise(false, smart);
            Instrumentation.ActivityMonitor monitor = test.addMonitor(MainActivity.class.getName(), null, false);
            try {
                test.runOnMainSync(() -> new ServerPicker(ui).switchTo(HOME));
                MainActivity replacement = (MainActivity) monitor.waitForActivityWithTimeout(12_000);
                if (replacement == null || replacement == ui) throw new AssertionError("Source did not switch");
                ui = replacement;
            } finally {
                test.removeMonitor(monitor);
            }
            exercise(true, smart);
            if (smart) return "Verified Stream/Home ranked results, quick conditions, pinyin, album scope, classical handoff and back.";
            click("清除筛选");
            await("cleared collection", () -> find("多维筛选") != null && find("清除筛选") == null
                    && ui.content.findViewWithTag("recording:-101") == null);
            click("多维筛选");
            expectCount(3);
            click("取消");
            return "Verified Stream and Home SQLite classical filters, counts, option search, draft cancellation, "
                    + "detail/back, ordered recording queues, source isolation and reset.";
        } finally {
            test.runOnMainSync(ui::finish);
        }
    }

    private void exercise(boolean home, boolean smart) throws Exception {
        int first = home ? -101 : -1;
        String composer = home ? "莫扎特" : "贝多芬";
        String label = home ? "Decca" : "DG";
        await("cached library", () -> (home ? HOME : STREAM).equals(ServerProfiles.origin())
                && ui.playback != null && ui.activeLibrary() != null && ui.activeLibrary().size() == 7);
        if (smart) {
            checkSearch(home);
            return;
        }
        test.runOnMainSync(() -> ui.switchRootTab(Page.CLASSICAL));
        click("多维筛选");
        expectCount(3);
        await("source composers", () -> find("选择" + composer) != null && find("选择巴赫") != null);
        if (main(() -> find(home ? "选择贝多芬" : "选择莫扎特") != null)) throw new AssertionError("Wrong mirror options");
        click("选择巴赫");
        expectCount(1);
        click("选择" + composer);
        expectCount(3);
        click("清空本项");
        main(() -> {
            ((EditText) find("搜索筛选选项")).setText(composer.substring(0, 1));
            return null;
        });
        await("option search", () -> find("选择" + composer) != null && find("选择巴赫") == null);
        click("选择" + composer);
        expectCount(2);
        click("筛选厂牌");
        click("选择" + label);
        expectCount(1);
        click("应用筛选");
        String tag = "recording:" + first;
        await("matching recording", () -> ui.content.findViewWithTag(tag) != null);
        main(() -> {
            if (ui.content.findViewWithTag("recording:" + (first - 2)) != null
                    || ui.content.findViewWithTag("recording:" + (first - 3)) != null
                    || home && ui.content.findViewWithTag("recording:-1") != null) {
                throw new AssertionError("Unrelated recording shown");
            }
            if (!ui.content.findViewWithTag(tag).performClick()) throw new AssertionError("Recording is not clickable");
            return null;
        });
        await("recording detail", () -> ui.classicalScreens.insideDetail());
        test.runOnMainSync(ui::goBack);
        await("restored filtered results", () -> !ui.classicalScreens.insideDetail() && ui.content.findViewWithTag(tag) != null);
        click("多维筛选");
        expectCount(1);
        await("selected composer", () -> {
            View item = find("选择" + composer);
            return item instanceof CheckBox && ((CheckBox) item).isChecked();
        });
        click("全部清空");
        expectCount(3);
        click("取消");
        await("discarded edits", () -> find("应用筛选") == null && ui.content.findViewWithTag(tag) != null);
        // The origins are intentionally unreachable. Inspect the installed queue before network callbacks.
        main(() -> {
            if (!find("顺序播放筛选录音").performClick()) throw new AssertionError("No play action");
            List<TidalClient.Track> queue = ui.playback.queue;
            if (queue.size() != 2 || queue.get(0).id != first || queue.get(1).id != first - 1) {
                throw new AssertionError("Expected the two selected movements in score order");
            }
            return null;
        });
    }

    private void checkSearch(boolean home) throws Exception {
        long id = home ? -106L : -6L;
        test.runOnMainSync(() -> ui.switchRootTab(Page.SEARCH));
        await("local search", () -> ui.root.findViewWithTag("local-search") != null && find("添加条件") != null);
        click("添加条件");
        click("艺人    例如 艺人:周杰伦");
        await("inserted field", () -> ui.input.equals("艺人:"));
        EditText editor = main(() -> ui.root.findViewWithTag("local-search"));
        test.runOnMainSync(() -> editor.setText("夜曲"));
        await("exact before prefix", () -> {
            View exact = ui.content.findViewWithTag(id);
            View live = ui.content.findViewWithTag(id + 1);
            return live != null && exact != null && live.getTop() > exact.getTop() && !ui.localScreens.waitingForContent();
        });
        String album = (home ? "Home" : "Stream") + " Hits";
        String query = "艺人:zjl 年份:2000-2009 专辑:\"" + album + "\" 音质:Hi-Res";
        test.runOnMainSync(() -> {
            editor.setText("歌名:序曲");
            editor.setText(query);
        });
        await("filtered song", () -> query.equals(ui.term) && !ui.localScreens.waitingForContent()
                && ui.content.findViewWithTag(id) != null && ui.content.findViewWithTag(id + 1) == null
                && ui.content.findViewWithTag(id - 1) == null && editor.isAttachedToWindow());
        click("专辑 1");
        await("open filtered album", () -> {
            View label = textView(ui.content, album);
            while (label != null && !label.isClickable()) label = label.getParent() instanceof View ? (View) label.getParent() : null;
            return label != null && label.performClick();
        });
        await("album scope", () -> ui.page == Page.LOCAL && !ui.localScreens.waitingForContent()
                && ui.content.findViewWithTag(id) != null && ui.content.findViewWithTag(id + 1) == null
                && ui.content.findViewWithTag(id - 1) == null);
        test.runOnMainSync(ui::goBack);
        await("search restored", () -> ui.page == Page.SEARCH && ui.term.equals(query) && ui.filter == 1
                && textView(ui.content, album) != null);
        String code = home ? "K. 466" : "Op. 67";
        test.runOnMainSync(() -> ((EditText) ui.root.findViewWithTag("local-search")).setText(code));
        await("classical shortcut", () -> code.equals(ui.term) && find("在古典音乐馆搜索") != null);
        click("在古典音乐馆搜索");
        await("matched work", () -> ui.page == Page.CLASSICAL && ui.content.findViewWithTag("recording:" + (id + 5)) != null
                && ui.content.findViewWithTag("recording:" + (id + 2)) == null);
        test.runOnMainSync(ui::goBack);
        await("back to query", () -> ui.page == Page.SEARCH && code.equals(ui.input) && code.equals(ui.term));
    }

    private View textView(View view, String name) {
        if (view instanceof TextView && name.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                View result = textView(parent.getChildAt(i), name);
                if (result != null) return result;
            }
        }
        return null;
    }

    private void expectCount(int count) throws Exception {
        await(count + " recordings", () -> {
            View button = find("应用筛选");
            return button instanceof TextView && button.isEnabled()
                    && ((TextView) button).getText().toString().contains("· " + count + " 个录音");
        });
    }

    private void click(String description) throws Exception {
        await(description, () -> {
            View target = find(description);
            return target != null && target.isEnabled() && target.performClick();
        });
    }

    // Dialog windows are separate from the activity's decor. Resolve again after every rebind.
    private View find(String description) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View hit = find(roots.get(i), description);
            if (hit != null) return hit;
        }
        return null;
    }

    private static View find(View root, String description) {
        if (!root.isShown()) return null;
        if (description.equals(root.getContentDescription())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View hit = find(group.getChildAt(i), description);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private <T> T main(Callable<T> task) throws Exception {
        FutureTask<T> result = new FutureTask<>(task);
        test.runOnMainSync(result);
        return result.get(4, TimeUnit.SECONDS);
    }

    private void await(String label, BooleanSupplier condition) throws Exception {
        long timeout = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < timeout) {
            if (main(condition::getAsBoolean)) return;
            SystemClock.sleep(25);
        }
        throw new AssertionError("Timed out at " + label + main(() -> " on " + ui.page + " " + ServerProfiles.origin()));
    }
}
