package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Android 10+ controller with an existing server login. Never select a download destination. */
@UnstableApi
final class DownloadSelectionSmoke {
    private static final String ARTIST = "合成艺人 209";
    private static final String PICK = "多选下载 · " + ARTIST + "（共 3 张）";
    private static final String SAVE = "选择下载位置 · " + ARTIST + " · 2 张专辑";

    static String verify(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        check(Build.VERSION.SDK_INT >= 29, "Window inspection requires Android 10+");
        check(!PureLocal.on(app) && MediaServerClient.isLoggedIn(app) && MediaServerClient.canDownload(app),
                "Use a controller already signed in with download permission");
        TidalClient.Collection artist = new TidalClient.Collection(new JSONObject()
                .put("id", "fixture-artist").put("name", ARTIST), TidalClient.Collection.Kind.ARTIST);
        List<TidalClient.Collection> albums = new ArrayList<>();
        for (int n = 1; n <= 3; n++) {
            albums.add(new TidalClient.Collection(new JSONObject().put("id", "fixture-album-" + n)
                    .put("title", "合成专辑 " + n), TidalClient.Collection.Kind.ALBUM));
        }
        MainActivity ui = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            test.waitForIdleSync();
            Set<String> before = jobs(ui);
            main(test, () -> {
                ui.downloadScreens.downloadArtistAlbums(artist, albums);
                return null;
            });
            await(test, "album picker", () -> {
                View picker = window(PICK);
                ListView list = findList(picker);
                return list != null && list.getChildCount() >= 2 && list.getCount() == 3;
            });
            main(test, () -> {
                View picker = window(PICK);
                ListView list = findList(picker);
                checkSelection(picker, list, 0);
                toggle(list, 0);
                toggle(list, 1);
                checkSelection(picker, list, 2);
                click(picker, "全选");
                checkSelection(picker, list, 3);
                click(picker, "清空");
                checkSelection(picker, list, 0);
                toggle(list, 0);
                toggle(list, 1);
                checkSelection(picker, list, 2);
                check(list.isItemChecked(0) && list.isItemChecked(1) && !list.isItemChecked(2),
                        "Selection did not retain only the first two albums");
                click(picker, "继续 · 2 张");
                return null;
            });
            await(test, "two-album destination sheet", () -> window(SAVE) != null);
            main(test, () -> {
                View sheet = window(SAVE);
                check(text(sheet, "本机 · 保存到这台手机") != null, "Phone option missing");
                check(text(sheet, "云端 · " + ServerProfiles.label(ui)) != null, "Server option missing");
                click(sheet, "取消");
                return null;
            });
            await(test, "cancelled sheet", () -> window(PICK) == null && window(SAVE) == null);
            test.waitForIdleSync();
            check(jobs(ui).equals(before), "Cancelling changed local download jobs");
            return "Verified 2/3 albums, select all, clear, phone and cloud destinations, cancellation and unchanged jobs.";
        } finally {
            test.runOnMainSync(ui::finish);
            test.waitForIdleSync();
        }
    }

    private static Set<String> jobs(MainActivity ui) {
        Set<String> ids = new HashSet<>();
        for (DownloadTasks.Job job : ui.downloadTasks.snapshot()) ids.add(job.id);
        return ids;
    }

    private static void checkSelection(View picker, ListView list, int count) {
        TextView go = text(picker, "继续 · " + count + " 张");
        check(list.getCheckedItemCount() == count && go != null && go.isEnabled() == (count > 0),
                "Unexpected checked count or Continue state for " + count);
    }

    private static void toggle(ListView list, int index) {
        View row = list.getChildAt(index - list.getFirstVisiblePosition());
        check(row != null && list.performItemClick(row, index, list.getItemIdAtPosition(index)),
                "Cannot check album " + index);
    }

    private static void click(View root, String label) {
        TextView button = text(root, label);
        check(button instanceof Button && button.isEnabled() && button.performClick(), "Missing button " + label);
    }

    private static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (text(root, title) != null) return root;
        }
        return null;
    }

    private static TextView text(View root, String label) {
        ArrayList<View> hits = new ArrayList<>();
        root.findViewsWithText(hits, label, View.FIND_VIEWS_WITH_TEXT);
        for (View hit : hits) {
            if (hit instanceof TextView && hit.isShown() && label.contentEquals(((TextView) hit).getText())) {
                return (TextView) hit;
            }
        }
        return null;
    }

    private static ListView findList(View view) {
        if (view instanceof ListView) return (ListView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView list = findList(group.getChildAt(i));
                if (list != null) return list;
            }
        }
        return null;
    }

    private static <T> T main(Instrumentation test, Callable<T> work) throws Exception {
        FutureTask<T> result = new FutureTask<>(work);
        test.runOnMainSync(result);
        return result.get(5, TimeUnit.SECONDS);
    }

    private static void await(Instrumentation test, String label, Callable<Boolean> done) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (main(test, done)) return;
            SystemClock.sleep(40);
        }
        throw new AssertionError("Timed out waiting for " + label);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
