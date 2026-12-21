package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;
import androidx.media3.common.util.UnstableApi;
import java.io.File;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run on a fresh disposable emulator. Uses no accounts, network probes or extra service binds. */
@UnstableApi
final class ServerSwitchSmoke {
    private final Instrumentation test;
    private final Context context;
    private final int pid = Process.myPid();
    private MainActivity ui;

    private ServerSwitchSmoke(Instrumentation test) {
        this.test = test;
        context = test.getTargetContext();
    }

    static String verify(Instrumentation test) throws Exception {
        return new ServerSwitchSmoke(test).run();
    }

    // Run after server-switch on the previous APK, with install -r and no clear in between.
    static String afterUpgrade(Instrumentation test) throws Exception {
        ServerSwitchSmoke smoke = new ServerSwitchSmoke(test);
        try {
            smoke.ui = (MainActivity) test.startActivitySync(new Intent(smoke.context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            smoke.awaitReady();
            smoke.verifySource("Stream", ServerProfiles.STREAM, "", true);
            smoke.switchTo(ServerProfiles.HOME);
            smoke.verifySource("Home", ServerProfiles.HOME, "_home", true);
            smoke.switchTo(ServerProfiles.STREAM);
            smoke.verifySource("Stream", ServerProfiles.STREAM, "", true);
            return "Verified both SQLite libraries, queues and histories after APK upgrade.";
        } finally {
            if (smoke.ui != null) test.runOnMainSync(smoke.ui::finish);
        }
    }

    private String run() throws Exception {
        SharedPreferences settings = context.getSharedPreferences("tidal", Context.MODE_PRIVATE);
        check(ServerProfiles.STREAM.equals(ServerProfiles.origin()), "Start on Stream");
        for (String suffix : new String[]{"", "_home"}) {
            for (String key : new String[]{"player_account", "relay_key", "session", "queue", "history"}) {
                check(!settings.contains(key + suffix), "Use a fresh emulator without accounts or playback data");
            }
            check(!new File(context.getFilesDir(), "playback_queue" + suffix + ".json").exists(),
                    "Use a fresh emulator without a persisted queue");
            check(!context.getDatabasePath("media_server" + suffix + ".sqlite3").exists(),
                    "Use a fresh emulator without a persisted SQLite library");
            for (String ext : new String[]{".json", ".bin", ".delta"}) {
                check(!new File(context.getFilesDir(), "media_server" + suffix + ext).exists(),
                        "Use a fresh emulator without a persisted server library");
            }
        }
        // Each server deliberately uses the same track IDs with different metadata.
        settings.edit().putBoolean(PureLocal.ASKED, true)
                .putString("history", history("Stream"))
                .putString("history_home", history("Home")).apply();
        try {
            ui = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            awaitReady();
            verifySource("Stream", ServerProfiles.STREAM, "", false);
            switchTo(ServerProfiles.HOME);
            verifySource("Home", ServerProfiles.HOME, "_home", false);
            switchTo(ServerProfiles.STREAM);
            verifySource("Stream", ServerProfiles.STREAM, "", true);
            // Instrumentation.finish() kills the app immediately. Drain pending apply()
            // writes before the upgrade harness installs the next version.
            check(ServerProfiles.prefs(context).edit().commit(), "Could not persist selected source");
            check(settings.edit().commit(), "Could not persist history");
            return "Verified in-process Stream / Home / Stream with fresh playback services, "
                    + "separate cached libraries, playback queues and listening histories (PID " + pid + ").";
        } finally {
            if (ui != null) test.runOnMainSync(ui::finish);
        }
    }

    private static JSONObject song(int id, String title) throws Exception {
        return new JSONObject().put("id", id).put("title", title)
                .put("local_uri", "content://com.tidalgui.player.updates/updates/smoke-" + id + ".wav");
    }

    private static String history(String label) throws Exception {
        return new JSONArray().put(song(-91, label + " history")).toString();
    }

    private void verifySource(String label, String url, String suffix, boolean restored) throws Exception {
        main(() -> {
            check(pid == Process.myPid(), "Process changed");
            check(url.equals(ServerProfiles.origin()), "Wrong active origin for " + label + ", active=" + ServerProfiles.label(ui)
                    + ", stored=" + ServerProfiles.list(ui).get(ServerProfiles.prefs(ui).getString("selected", ServerProfiles.STREAM)));
            check(url.equals(ServerProfiles.prefs(context).getString("selected", ServerProfiles.STREAM)),
                    "Wrong saved server for " + label);
            check(("media_server" + suffix).equals(ServerProfiles.key("media_server")),
                    "Wrong cache namespace for " + label);
            PlaybackService player = ui.playback;
            check(!MediaServerClient.isLoggedIn(ui) && ui.activeLibrary() == player.localLibrary,
                    "Signed-out player must use its local library");
            check(player.history.size() == 1 && (label + " history").equals(player.history.get(0).title),
                    "Wrong history for " + label);
            LocalLibrary server = player.mediaServerLibrary;
            if (!restored) {
                check(server.size() == 0 && player.queue.isEmpty(), "Previous source leaked into " + label);
                server.replaceMediaServerSnapshot(Collections.singletonList(
                        new TidalClient.Track(song(-92, label + " library"))), null, label);
                player.enqueue(new TidalClient.Track(song(-93, label + " queue")), false);
            }
            check(server.size() == 1 && label.equals(server.mobileRevision())
                            && (label + " library").equals(server.track(-92).title),
                    "Wrong server library for " + label);
            check(player.queue.size() == 1 && (label + " queue").equals(player.queue.get(0).title),
                    "Wrong playback queue for " + label);
            return null;
        });
    }

    private void switchTo(String origin) throws Exception {
        MainActivity previous = ui;
        PlaybackService old = main(() -> previous.playback);
        Instrumentation.ActivityMonitor monitor = test.addMonitor(MainActivity.class.getName(), null, false);
        try {
            main(() -> {
                new ServerPicker(previous).switchTo(origin);
                return null;
            });
            ui = (MainActivity) monitor.waitForActivityWithTimeout(12000);
            check(ui != null && ui != previous, "No replacement MainActivity for " + origin);
            awaitReady();
            check(main(() -> ui.playback != old && ui.playback.mediaServerLibrary != old.mediaServerLibrary),
                    "Reused previous playback service or library");
        } finally {
            test.removeMonitor(monitor);
        }
    }

    private void awaitReady() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (main(() -> ui.started && !ui.isFinishing() && !ui.isDestroyed()
                    && ui.playback != null && ui.playback == PlaybackService.activeInstance
                    && ui.playback.localLibrary.isReady() && ui.playback.mediaServerLibrary.isReady())) return;
            SystemClock.sleep(40);
        }
        throw new AssertionError("MainActivity did not connect to a ready player");
    }

    private <T> T main(Callable<T> op) throws Exception {
        FutureTask<T> task = new FutureTask<>(op);
        test.runOnMainSync(task);
        return task.get();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
