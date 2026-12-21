package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Run with -e scenario listening-flow on a disposable emulator or an isolated Android user. */
@UnstableApi
final class ListeningFlowSmoke {
    private static final String ALBUM = "MONO · Session 21 · Hymn to the Immortal Wind";
    private static final String FIRST = "Listening fixture 1";
    private static final String LYRIC = "A second line of the local fixture";
    private static final int ALBUMS = 180;
    private static final int TARGET = 21;

    private final Instrumentation test;
    private final Context context;
    private MainActivity ui;

    private ListeningFlowSmoke(Instrumentation test) {
        this.test = test;
        context = test.getTargetContext();
    }

    static void verify(Instrumentation test) throws Exception {
        new ListeningFlowSmoke(test).run();
    }

    private void run() throws Exception {
        SharedPreferences player = PureLocal.prefs(context);
        SharedPreferences activity = context.getSharedPreferences(MainActivity.class.getSimpleName(), Context.MODE_PRIVATE);
        SharedPreferences library = context.getSharedPreferences("local_music", Context.MODE_PRIVATE);
        SharedPreferences downloads = context.getSharedPreferences("music_downloads", Context.MODE_PRIVATE);
        LocalLibrary local = new LocalLibrary(context);
        if (local.size() != 0 || local.hasFolders() || !local.playlists().isEmpty()
                || !player.getString("queue", "[]").equals("[]") || !player.getString("history", "[]").equals("[]")
                || player.contains("session") || player.contains("player_account")
                || !downloads.getString("jobs", "[]").equals("[]")) {
            throw new AssertionError("Use an isolated Android profile with an empty library, queue and downloads.");
        }

        Map<String, ?> oldPlayer = player.getAll();
        Map<String, ?> oldActivity = activity.getAll();
        Map<String, ?> oldLibrary = library.getAll();
        File cache = new File(context.getCacheDir(), "updates");
        if (!cache.isDirectory() && !cache.mkdirs()) throw new IOException("Cannot create private fixture directory");
        File audio = File.createTempFile("listening-flow-", ".wav", cache);
        File lyrics = null;
        Set<Long> ids = new HashSet<>();
        try {
            lyrics = File.createTempFile("listening-flow-", ".lrc", cache);
            PlaybackSmoke.writeSilentWav(audio);
            try (FileOutputStream out = new FileOutputStream(lyrics)) {
                out.write(("[00:00.00]First line of the local fixture\n[00:12.00]" + LYRIC
                        + "\n[00:25.00]Last line of the local fixture").getBytes(StandardCharsets.UTF_8));
            }
            String authority = context.getPackageName() + ".updates";
            Uri source = FileProvider.getUriForFile(context, authority, audio);
            Uri lyric = FileProvider.getUriForFile(context, authority, lyrics);
            List<TidalClient.Track> tracks = new ArrayList<>();
            for (int album = 0; album < ALBUMS; album++) {
                String title = album == TARGET ? ALBUM : String.format(Locale.ROOT,
                        album < 30 ? "MONO · Session %02d" : "MONO · 唱片 %02d", album);
                int count = album == TARGET ? 3 : 1;
                for (int n = 1; n <= count; n++) {
                    long id = -1000L - album * 10L - n;
                    ids.add(id);
                    tracks.add(new TidalClient.Track(new JSONObject().put("id", id)
                            .put("title", album == TARGET ? "Listening fixture " + n : "Session " + album)
                            .put("artist", new JSONObject().put("name", "MONO"))
                            .put("album", new JSONObject().put("title", title)).put("track_number", n)
                            .put("local_uri", source.toString()).put("local_root", source.toString())
                            .put("lrc_uri", lyric.toString()).put("file_name", audio.getName()).put("duration", 40)));
                }
            }
            local.importTracks(tracks);
            PureLocal.set(context, true);
            player.edit().putBoolean("auto_dj", false).putBoolean("shuffle", false).apply();
            ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            exercise();
        } finally {
            try {
                if (ui != null) main(() -> {
                    if (ui.playback != null) {
                        for (long id : ids) ui.playback.localLibrary.remove(null, id);
                        ui.playback.filesDeleted(ids);
                    }
                    ui.finish();
                    return null;
                });
                test.waitForIdleSync();
            } finally {
                PureLocal.set(context, Boolean.TRUE.equals(oldPlayer.get(PureLocal.KEY)));
                restore(player, oldPlayer, PureLocal.KEY, "auto_dj", "shuffle", "queue", "history", "queueIndex", "position");
                restore(activity, oldActivity, MainActivity.RECENT_SEARCHES);
                restore(library, oldLibrary, "tracks", "playlists", "folders");
                if (lyrics != null && !lyrics.delete()) throw new IOException("Could not remove the test lyrics");
                if (!audio.delete()) throw new IOException("Could not remove the test audio");
            }
        }
    }

    private void exercise() throws Exception {
        await("playback service", () -> ui.playback != null && ui.hasWindowFocus());
        click("音乐库");
        await("first batch of sorted songs", () -> ui.page == Page.LOCAL && find(ui.content, FIRST) != null
                && find(ui.content, "Session 9") == null);
        await("later songs after scrolling", () -> {
            if (find(ui.content, "Session 9") != null) return true;
            // Visit consecutive viewports. A jump to the end skips intermediate
            // results, which are intentionally no longer attached off-screen.
            ui.listScroll.scrollBy(0, Math.max(1, ui.listScroll.getHeight() * 2 / 3));
            return false;
        });
        int offsetBeforeTabs = main(() -> {
            reveal(clickableParent(find(ui.content, "Session 9")));
            return ui.listScroll.getScrollY();
        });
        checkLibraryTabs(offsetBeforeTabs);
        click("搜索");
        await("search field", () -> ui.page == Page.SEARCH && ui.root.findFocus() instanceof EditText);
        main(() -> {
            EditText field = (EditText) ui.root.findFocus();
            field.setText("MONO");
            field.onEditorAction(EditorInfo.IME_ACTION_SEARCH);
            return null;
        });
        await("visible WAV badge on the local song result", () ->
                readableLabel(clickableParent(find(ui.content, FIRST)), "WAV"));
        click("专辑 " + ALBUMS);
        await("album results", () -> {
            if (ui.filter != 1 || !ui.keyboardHidden || ui.listScroll.getHeight() == 0) return false;
            View title = find(ui.content, ALBUM);
            if (title != null) return title.getWidth() > 0;
            // Visit consecutive viewports. A jump to the end skips intermediate
            // results, which are intentionally no longer attached off-screen.
            ui.listScroll.scrollBy(0, Math.max(1, ui.listScroll.getHeight() * 2 / 3));
            return false;
        });
        // Reveal a result below the initial viewport, then record its actual scroll position.
        int position = main(() -> {
            View row = clickableParent(find(ui.content, ALBUM));
            reveal(row);
            int offset = ui.listScroll.getScrollY();
            if (!activate(row)) throw new AssertionError("Album result is not actionable");
            return offset;
        });
        if (position <= 0) throw new AssertionError("Album fixture did not exercise search scrolling");
        await("album details", () -> ui.page == Page.LOCAL && ui.localGroup != null && ui.localGroup.label.equals(ALBUM));
        await("visible WAV badge on the album header", () ->
                readableLabel(parentOf(find(ui.content, ALBUM)), "WAV"));
        click("播放全部");
        await("local audio output", () -> ui.playback.player.isPlaying() && ui.playback.player.getCurrentPosition() > 0
                && ui.playback.current() != null && FIRST.equals(ui.playback.current().title) && ui.playback.queue.size() == 3);
        // Pause via the mini-player so lyric seeking and queue edits have an exact position to verify.
        click("暂停");
        await("pause", () -> !ui.playback.player.getPlayWhenReady());
        await("expand mini-player", () -> activate(find(ui.mini, FIRST)));
        await("full player", () -> ui.page == Page.PLAYER);
        await("visible WAV badge on the active player", () -> readableLabel(ui.playerSpecTag, "WAV"));
        checkCoverTouches();
        click("信息");
        await("source format in player information", () -> readableLabel(parentOf(find(ui.root, "格式")), "WAV"));
        // The real WAV is 16-bit mono at 8000 Hz. No catalogue resolution is supplied to the fixture.
        await("input sample rate in player information", () -> readableLabel(parentOf(find(ui.root, "采样率")), "8 kHz"));
        await("input bit depth in player information", () -> readableLabel(parentOf(find(ui.root, "位深")), "16 bit"));
        click("歌词");
        await("local LRC", () -> ui.lyricsMode && find(ui.lyricsPane, LYRIC) != null);
        click(LYRIC);
        await("seek from timed lyric", () -> ui.playback.player.getCurrentPosition() == 12_000L);
        click("收起播放器");
        await("expand mini-player from the album", () -> ui.page == Page.LOCAL && activate(find(ui.mini, FIRST)));
        await("restored lyrics", () -> ui.page == Page.PLAYER && ui.lyricsMode && find(ui.lyricsPane, LYRIC) != null);
        click("封面");
        click("播放队列，3 首歌曲");
        await("shared queue", () -> ui.page == Page.QUEUE);
        click("调整队列 Listening fixture 3");
        clickSheetItem("移到上一位");
        await("reordered upcoming tracks", () -> ui.playback.queue.size() == 3
                && ui.playback.queue.get(1).title.equals("Listening fixture 3")
                && ui.playback.queue.get(2).title.equals("Listening fixture 2"));
        checkPausedTrack();
        backTo(Page.PLAYER);
        await("restored player cover", () -> ui.nowPlaying.stagePage() == NowPlayingScreen.PAGE_COVER);
        backTo(Page.LOCAL);
        await("same album", () -> ui.localGroup != null && ALBUM.equals(ui.localGroup.label));
        backTo(Page.SEARCH);
        await("same result tab, query and scroll position", () -> ui.searchSource == SearchSource.LOCAL && ui.filter == 1
                && ui.term.equals("MONO") && ui.input.equals("MONO")
                && Math.abs(ui.listScroll.getScrollY() - position) <= ui.dp(2)
                && find(ui.content, ALBUM) != null);
        checkPausedTrack();
    }

    private void checkLibraryTabs(int offsetBeforeTabs) throws Exception {
        View tabs = main(() -> ui.localScreens.localTabs);
        View mini = main(() -> ui.mini);
        click("专辑");
        await("album grid for the local library", () -> ui.localTab == 1 && find(ui.content, "专辑显示方式") != null);
        main(() -> {
            if (!activate(find(tabs, "艺人")) || !activate(find(tabs, "文件夹"))) {
                throw new AssertionError("Library category is not actionable");
            }
            return null;
        });
        await("folder selected after quick successive tab changes", () -> ui.localTab == LibraryScreens.FOLDER_TAB
                && find(ui.content, "单独导入的文件") != null);
        main(() -> {
            if (ui.localScreens.localTabs != tabs || ui.mini != mini || find(ui.content, "MONO") != null) {
                throw new AssertionError("Changing tabs rebuilt the library navigation or drew stale artist results");
            }
            return null;
        });
        click("单独导入的文件");
        await("songs in the selected folder", () -> LibraryInsights.OTHER.equals(ui.localFolder)
                && find(ui.content, "Session 0") != null);
        backTo(Page.LOCAL);
        await("returned to the folder root", () -> ui.localFolder == null && find(ui.content, "单独导入的文件") != null);
        click("艺人");
        await("local artist group", () -> ui.localTab == 3 && find(ui.content, "MONO") != null);
        click("歌曲");
        await("same library position after switching tabs", () -> ui.localTab == 0
                && find(ui.content, "Session 9") != null && ui.listScroll.getScrollY() == offsetBeforeTabs);
        main(() -> { ui.listScroll.scrollTo(0, 0); return null; });
        await("back to sorted library songs", () -> ui.localTab == 0 && find(ui.content, FIRST) != null);
    }

    private void checkCoverTouches() throws Exception {
        int[] point = main(() -> {
            View stage = parentOf(parentOf(ui.cover));
            int[] cover = new int[2];
            int[] bounds = new int[2];
            ui.cover.getLocationInWindow(cover);
            stage.getLocationInWindow(bounds);
            int x = cover[0] + ui.cover.getWidth() / 2;
            int y = cover[1] + ui.cover.getHeight() / 2;
            int outsideX = (bounds[0] + cover[0]) / 2;
            if (outsideX >= cover[0]) throw new AssertionError("Missing stage margin next to the cover");
            return new int[] {x, y, outsideX};
        });
        main(() -> {
            ui.goBack();
            // Put the old screen's navigation control directly under the new screen's artwork.
            View open = new View(ui);
            open.setOnClickListener(v -> ui.open(Page.PLAYER));
            ui.listStage.addView(open, new android.widget.FrameLayout.LayoutParams(-1, -1));
            return null;
        });
        await("navigation control laid out", () -> ui.page == Page.LOCAL && ui.listStage.getWidth() > 0);
        test.waitForIdleSync();
        long openedAt = main(() -> {
            long time = SystemClock.uptimeMillis();
            tap(point[0], point[1], time);
            return time;
        });
        await("new player frame", () -> ui.page == Page.PLAYER && ui.cover.getWidth() > 0
                && ui.cover.getDrawingTime() > openedAt);
        main(() -> {
            tap(point[0], point[1], openedAt + 1);
            return null;
        });
        assertCoverClosed("a repeat tap queued on the previous screen");
        main(() -> {
            tap(point[2], point[1], SystemClock.uptimeMillis());
            return null;
        });
        assertCoverClosed("a tap on the stage margin");
        main(() -> {
            tap(point[0], point[1], SystemClock.uptimeMillis());
            return null;
        });
        await("cover opened by a tap on the artwork", () -> !ui.hasWindowFocus());
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        await("cover closed using Back", () -> ui.hasWindowFocus() && ui.page == Page.PLAYER);
    }

    private void assertCoverClosed(String touch) throws Exception {
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 100);
        if (!main(ui::hasWindowFocus)) throw new AssertionError("Cover opened after " + touch);
    }

    private void tap(int x, int y, long time) {
        MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(time, time, MotionEvent.ACTION_UP, x, y, 0);
        try {
            ui.dispatchTouchEvent(down);
            ui.dispatchTouchEvent(up);
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private void checkPausedTrack() throws Exception {
        await("unchanged paused song and position", () -> ui.playback.current() != null
                && FIRST.equals(ui.playback.current().title) && !ui.playback.player.getPlayWhenReady()
                && ui.playback.player.getCurrentPosition() == 12_000L);
    }

    private void backTo(Page page) throws Exception {
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        await("back to " + page, () -> ui.page == page);
    }

    private void click(String label) throws Exception {
        await("control " + label, () -> {
            View target = find(ui.root, label);
            if (target == null || target.getWidth() == 0) return false;
            return activate(target);
        });
    }

    private static View find(View view, String label) {
        if (view == null || !view.isShown()) return null;
        if (label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup children = (ViewGroup) view;
            for (int i = 0; i < children.getChildCount(); i++) {
                View match = find(children.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void reveal(View target) {
        target.requestRectangleOnScreen(new Rect(0, 0, target.getWidth(), target.getHeight()), true);
    }

    private static View parentOf(View view) {
        return view != null && view.getParent() instanceof View ? (View) view.getParent() : null;
    }

    private static boolean readableLabel(View area, String expected) {
        View label = find(area, expected);
        if (!(label instanceof TextView) || label.getWidth() == 0) return false;
        reveal(label);
        AccessibilityNodeInfo node = label.createAccessibilityNodeInfo();
        try {
            return label.getGlobalVisibleRect(new Rect()) && node.isVisibleToUser()
                    && expected.contentEquals(node.getText() == null ? "" : node.getText());
        } finally {
            node.recycle();
        }
    }

    private static View clickableParent(View target) {
        while (target != null && !target.isClickable()) {
            target = target.getParent() instanceof View ? (View) target.getParent() : null;
        }
        return target;
    }

    private static boolean activate(View view) {
        View target = clickableParent(view);
        if (target == null || !target.isEnabled()) return false;
        reveal(target);
        return target.getGlobalVisibleRect(new Rect()) && target.performClick();
    }

    private void clickSheetItem(String label) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 8000;
        do {
            AccessibilityNodeInfo root = test.getUiAutomation().getRootInActiveWindow();
            if (root != null) {
                for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
                    if (label.contentEquals(node.getContentDescription() == null ? "" : node.getContentDescription())
                            && node.isVisibleToUser() && node.isClickable()
                            && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
                }
            }
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Missing queue sheet action: " + label);
    }

    private void await(String stage, Callable<Boolean> condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 12000;
        do {
            if (main(condition)) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Timed out waiting for " + stage);
    }

    private <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        test.runOnMainSync(task);
        return task.get();
    }

    private static void restore(SharedPreferences prefs, Map<String, ?> before, String... keys) {
        SharedPreferences.Editor edit = prefs.edit();
        for (String key : keys) {
            Object value = before.get(key);
            if (value instanceof Boolean) edit.putBoolean(key, (Boolean) value);
            else if (value instanceof Integer) edit.putInt(key, (Integer) value);
            else if (value instanceof Long) edit.putLong(key, (Long) value);
            else if (value instanceof String) edit.putString(key, (String) value);
            else edit.remove(key);
        }
        edit.commit();
    }
}
