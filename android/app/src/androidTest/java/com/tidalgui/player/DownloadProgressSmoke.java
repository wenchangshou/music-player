package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;

/** -e scenario download-progress on an isolated emulator. All server replies are in-memory fixtures. */
@UnstableApi
final class DownloadProgressSmoke {
    private static final int TOTAL = 18_500_000;
    private static final int RATE = 2_000_000;

    static String verify(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        SharedPreferences prefs = PureLocal.prefs(app);
        boolean hadSetting = prefs.contains(PureLocal.KEY);
        boolean local = PureLocal.on(app);
        check(new java.io.File(app.getFilesDir(), "music_downloads.json").length() <= 2
                && app.getSharedPreferences("music_downloads", Context.MODE_PRIVATE)
                .getString("jobs", "[]").equals("[]"), "Use an emulator without downloads");
        for (String suffix : new String[]{"", "_home"}) {
            check(!prefs.contains("session" + suffix) && !prefs.contains("player_account" + suffix)
                    && !prefs.contains("relay_key" + suffix), "Use a signed-out emulator");
        }
        PureLocal.set(app, true);
        try {
            MainActivity ui = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                for (String origin : new String[]{ServerProfiles.STREAM, ServerProfiles.HOME}) {
                    FutureTask<Void> task = new FutureTask<>(() -> {
                        check(origin.equals(ServerProfiles.origin()), "Wrong profile");
                        Page before = ui.page;
                        boolean remote = ui.visibleRemoteDownloads;
                        JSONObject previous = ui.remoteDownloadList;
                        try {
                            ui.page = Page.DOWNLOADS;
                            ui.visibleRemoteDownloads = true;
                            exercise(ui, ServerProfiles.label(ui));
                        } finally {
                            ui.remoteDownloadList = previous;
                            ui.visibleRemoteDownloads = remote;
                            ui.page = before;
                        }
                        return null;
                    });
                    // Bind the same origin used by server workers, without changing the saved selection.
                    test.runOnMainSync(new ServerProfiles.Profile(origin).wrap(task));
                    task.get();
                }
                verifyServerPage(test, ui);
            } finally {
                test.runOnMainSync(ui::finish);
                test.waitForIdleSync();
            }
        } finally {
            PureLocal.set(app, local);
            if (!hadSetting) prefs.edit().remove(PureLocal.KEY).apply();
        }
        return "Verified Stream and Home download phase transitions, progress bars, network/write rates, legacy replies and completion.";
    }

    // Exercise the real dialog, scoped worker and HTTP list request against an isolated server.
    private static void verifyServerPage(Instrumentation test, MainActivity ui) throws Exception {
        String previous = ServerProfiles.origin();
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(8000);
            String url = "http://127.0.0.1:" + server.getLocalPort();
            String key = "relay_key" + ServerProfiles.suffix(url);
            SharedPreferences state = PureLocal.prefs(ui);
            check(!state.contains(key), "Loopback profile must have no saved account");
            ServerProfiles.activate(url);
            try {
                ServerProfiles.prefs(ui).edit().putString("name:" + url, "Fixture").apply();
                state.edit().putString(key, "local-fixture").apply();
                PureLocal.set(ui, false);
                test.runOnMainSync(() -> new QueuePanel(ui).show(true));
                java.lang.reflect.Field field = QueuePanel.class.getDeclaredField("dialog");
                field.setAccessible(true);
                android.app.Dialog dialog = (android.app.Dialog) field.get(ui.queuePanel);
                for (String stage : new String[]{"uploading", "database", "indexing", "complete"}) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5000);
                        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                        check(in.readLine().startsWith("POST /api/control "), "Wrong download endpoint");
                        int length = 0;
                        for (String line; !(line = in.readLine()).isEmpty();) {
                            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                                length = Integer.parseInt(line.substring(15).trim());
                        }
                        check(length > 0 && length < 512, "Expected only the list query");
                        char[] body = new char[length];
                        for (int offset=0; offset < length;) {
                            int n = in.read(body, offset, length - offset);
                            check(n > 0, "Incomplete download query");
                            offset += n;
                        }
                        JSONObject query = new JSONObject(new String(body));
                        check(query.getString("op").equals("downloads") && query.getString("action").equals("list"),
                                "Expected a read-only download list");
                        JSONObject item = track("Album fixture", stage, TOTAL / 2, TOTAL);
                        if (stage.equals("complete")) item.put("state", "complete");
                        String response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n"
                                + reply(item).put("transferring", 1);
                        socket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
                        socket.getOutputStream().flush();
                    }
                    String expected = stage.equals("uploading") ? "写入音频 · 50%" : stage.equals("database") ? "写入曲库"
                            : stage.equals("indexing") ? "更新索引" : "已完成";
                    String text = "";
                    for (int n=0; n<40; n++) {
                        android.os.SystemClock.sleep(75);
                        FutureTask<String> readPage = new FutureTask<>(() -> read(dialog.getWindow().getDecorView()));
                        test.runOnMainSync(readPage);
                        text = readPage.get();
                        if (text.contains("Album fixture") && text.contains(expected + "\n")) break;
                    }
                    check(text.contains("Fixture 入库") && text.contains("Album fixture") && text.contains(expected + "\n"),
                            "Expected " + expected + " in server panel: " + text);
                }
            } finally {
                test.runOnMainSync(() -> { if (ui.queuePanel != null) ui.queuePanel.dismiss(); });
                PureLocal.set(ui, true);
                state.edit().remove(key).commit();
                ServerProfiles.prefs(ui).edit().remove("name:" + url).commit();
                ServerProfiles.activate(previous);
            }
        }
    }

    private static JSONObject track(String title, String stage, long bytes, long total) throws Exception {
        return new JSONObject().put("id", "same-id").put("track", 42).put("title", title)
                .put("source", "TIDAL").put("state", "transferring").put("stage", stage)
                .put("bytes", bytes).put("total", total).put("speedBps", RATE);
    }

    private static JSONObject reply(JSONObject... tracks) throws Exception {
        JSONArray jobs = new JSONArray();
        for (JSONObject row : tracks) jobs.put(row);
        return new JSONObject().put("jobs", jobs).put("total", jobs.length()).put("perTrack", true);
    }

    private static void exercise(MainActivity ui, String label) throws Exception {
        DownloadScreens screen = new DownloadScreens(ui);
        screen.downloadRows = ui.column();
        Panel panel = new Panel(ui);
        String title = label + " fixture";
        JSONObject row = track(title, "resolving", 0, 0);
        show(screen, panel, row, "获取下载地址", -1);
        check(read(panel.root).contains(label + " · 进行中 1 首"), read(panel.root));
        row.put("stage", "downloading").put("bytes", TOTAL / 4).put("total", TOTAL);
        show(screen, panel, row, "下载中", 25);
        row.put("bytes", TOTAL);
        show(screen, panel, row, "下载收尾中", -1);
        row.put("stage", "remuxing");
        show(screen, panel, row, "封装无损", -1);
        row.put("stage", "tagging");
        show(screen, panel, row, "写入标签", -1);
        row.put("stage", "uploading").put("bytes", TOTAL / 2);
        show(screen, panel, row, "写入音频", 50);
        // Old servers can leave an upload at 100% indefinitely while building their index.
        row.put("bytes", TOTAL);
        show(screen, panel, row, "正在保存文件", -1);
        row.put("stage", "sidecars").put("total", 0);
        show(screen, panel, row, "处理封面和歌词", -1);
        row.put("stage", "database");
        show(screen, panel, row, "写入曲库", -1);
        row.put("stage", "indexing");
        show(screen, panel, row, "更新索引", -1);
        row.put("state", "complete").put("total", TOTAL);
        screen.remoteDownloadsArrived(reply(row));
        String completed = read(screen.downloadRows);
        check(completed.contains(title) && completed.contains("已完成") && !completed.contains("更新索引")
                && !completed.contains("/s") && bar(screen.downloadRows) == null, completed);

        View complete = panel.row(reply(row));
        String direct = read(complete);
        check(direct.contains(title) && direct.contains("已完成") && !direct.contains("更新索引")
                && !direct.contains("/s") && bar(complete) == null, direct);

        check(read(panel.root).contains(label + " · 进行中 0 首 · 已完成 1 首"), read(panel.root));

        JSONObject net = track(title, null, TOTAL / 2, TOTAL);
        show(screen, panel, net, "下载中", 50);
        JSONObject write = track("Write", "uploading", 100, TOTAL).put("id", "second").put("speedBps", 3 * RATE);
        JSONObject mixed = reply(net, write).put("speedBps", 9 * RATE);
        // Check the overview itself, not the individual rows, for duplicate accounting.
        screen.remoteDownloadsArrived(mixed);
        rates(screen, panel, mixed, RATE, 3 * RATE);
        mixed.put("downloadBps", 4 * RATE).put("writeBps", 5 * RATE);
        screen.remoteDownloadsArrived(mixed);
        rates(screen, panel, mixed, 4 * RATE, 5 * RATE);
    }

    private static void rates(DownloadScreens screen, Panel panel, JSONObject reply, long network, long writing) {
        String totals = screen.overviewText(RemoteTidal.parse(reply));
        String down = Formatter.formatShortFileSize(screen.ui, network) + "/s";
        String write = Formatter.formatShortFileSize(screen.ui, writing) + "/s";
        check(totals.contains("下载 ") && totals.contains(down) && totals.contains("写入 " + write)
                && !totals.contains("约还需") && read(screen.downloadRows).contains(totals), totals);
        panel.queue.showJobs(reply);
        String header = read(panel.root);
        check(header.contains("下载 " + down) && header.contains("写入 " + write), header);
    }

    private static void show(DownloadScreens screen, Panel panel, JSONObject row, String status, int percent) throws Exception {
        screen.remoteDownloadsArrived(reply(row));
        verifyRow(screen.downloadRows, row.getString("title"), status, percent);
        verifyRow(panel.row(reply(row)), row.getString("title"), status, percent);
        if (percent < 0) check(!read(panel.root).contains("/s"), read(panel.root));
    }

    private static void verifyRow(View rendered, String title, String status, int percent) {
        String text = read(rendered);
        ProgressBar progress = bar(rendered);
        check(text.contains(title) && text.contains(status) && progress != null, status + ": " + text);
        if (percent < 0) {
            check(progress.isIndeterminate() && !text.contains("%") && !text.contains("/s")
                    && !text.contains(" / "), "Stale transfer data: " + text);
        } else {
            check(!progress.isIndeterminate() && progress.getProgress() == percent && text.contains(percent + "%")
                    && text.contains("/s"), "Incorrect transfer: " + text);
        }
    }

    /** Bind real rows even though the detached ListView never gets a layout pass or starts polling. */
    private static final class Panel {
        final ServerDownloadPanel queue;
        final View root;
        final ListView list;
        View recycled;

        Panel(MainActivity ui) {
            queue = new ServerDownloadPanel(ui);
            root = queue.view();
            list = findList(root);
            check(list != null, "No server download list");
        }

        View row(JSONObject reply) {
            queue.showJobs(reply);
            check(list.getAdapter().getCount() == 1, "Expected one server job");
            recycled = list.getAdapter().getView(0, recycled, list);
            return recycled;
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
    }

    private static String read(View view) {
        if (view.getVisibility() != View.VISIBLE) return "";
        if (view instanceof TextView) return ((TextView) view).getText().toString() + "\n";
        StringBuilder all = new StringBuilder();
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) all.append(read(group.getChildAt(i)));
        }
        return all.toString();
    }

    private static ProgressBar bar(View view) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof ProgressBar) return (ProgressBar) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ProgressBar progress = bar(group.getChildAt(i));
                if (progress != null) return progress;
            }
        }
        return null;
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
