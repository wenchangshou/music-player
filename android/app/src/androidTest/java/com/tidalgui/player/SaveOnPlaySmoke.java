package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Promote synthetic temporary WAVs using the actual serial download worker on a clean emulator. */
final class SaveOnPlaySmoke {
    static String verify(Context app) throws Exception {
        SharedPreferences account = app.getSharedPreferences("tidal", 0);
        check(account.getAll().isEmpty(), "Requires a fresh emulator");
        String original = ServerProfiles.origin();
        ServerProfiles.activate("http://127.0.0.1:1");
        SharedPreferences prefs = app.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), 0);
        SharedPreferences media = app.getSharedPreferences(ServerProfiles.key("media_server"), 0);
        check(prefs.getAll().isEmpty() && media.getAll().isEmpty(), "Requires a new test profile");
        List<File> fixtures = new ArrayList<>();
        try {
            int bytes = 8192;
            byte[] silence = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66)
                    .putInt(16).putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000)
                    .putShort((short) 2).putShort((short) 16).putInt(0x61746164).putInt(bytes).array();
            List<TidalClient.Track> tracks = new ArrayList<>();
            StringBuilder temporary = new StringBuilder();
            for (int i = 1; i <= 20; i++) {
                TidalClient.Track t = new TidalClient.Track(new JSONObject().put("id", -i).put("title", "Silent " + i)
                        .put("webdav_url", ServerProfiles.origin() + "/api/stream/-" + i)
                        .put("codec", "wav").put("classical", i % 2 == 0));
                File dir = StorageLocations.get(app, CloudMusicKind.of(t).storage).target;
                check(dir.isDirectory() || dir.mkdirs(), "Could not create fixture directory");
                File audio = new File(dir, "t_" + i + ".wav");
                check(audio.createNewFile(), "Fixture file exists");
                fixtures.add(audio);
                try (FileOutputStream out = new FileOutputStream(audio)) { out.write(silence); }
                tracks.add(t);
                if (temporary.length() > 0) temporary.append(',');
                temporary.append(t.id);
            }
            prefs.edit().putString("auto_prefetched", temporary.toString()).apply();
            CloudOfflineCache.setMaxBytes(app, 1);
            check(CloudOfflineCache.index(app).temporary.size() == 20, "Fixture indexing");
            login(app, "A", true);
            check(!CloudOfflineCache.enqueuePlaying(app, tracks.get(0), true), "Enabled by default");
            CloudOfflineCache.setSaveOnPlay(app, true, false);
            login(app, "B", true);
            check(!CloudOfflineCache.enqueuePlaying(app, tracks.get(0), true), "Settings crossed accounts");
            login(app, "A", false);
            check(!CloudOfflineCache.enqueuePlaying(app, tracks.get(0), true), "Missing download permission");
            login(app, "A", true);
            check(!CloudOfflineCache.enqueuePlaying(app, tracks.get(1), true), "Wrong category");
            for (int i = 0; i < 20; i += 2)
                check(CloudOfflineCache.enqueuePlaying(app, tracks.get(i), true), "Standard not offered");
            awaitWorker();
            check(CloudOfflineCache.index(app).saved.size() == 10, "Wrong standard count");
            CloudOfflineCache.setSaveOnPlay(app, false, true);
            for (int i = 1; i < 18; i += 2)
                check(CloudOfflineCache.enqueuePlaying(app, tracks.get(i), true), "Classical not offered");
            awaitWorker();
            check(CloudOfflineCache.index(app).saved.size() == 19, "Wrong combined count");
            long rev = CloudOfflineCache.state().QUEUE.revision;
            CloudOfflineCache.enqueuePlaying(app, tracks.get(1), true);
            check(rev == CloudOfflineCache.state().QUEUE.revision, "Duplicate job");
            CloudOfflineCache.setSaveOnPlay(app, false, false);
            CloudOfflineCache.clearTemporary(app);
            long until = SystemClock.elapsedRealtime() + 5000;
            while (CloudOfflineCache.index(app).temporary.size() > 0 && SystemClock.elapsedRealtime() < until)
                SystemClock.sleep(20);
            CloudOfflineCache.changed();
            OfflineIndex after = CloudOfflineCache.index(app);
            check(after.temporary.isEmpty() && after.saved.size() == 19 && !fixtures.get(19).exists(),
                    "Temporary cleanup removed a permanent copy or retained the unplayed song");
            check(after.savedBytes == 19L * silence.length, "Unexpected size after rescan");
            return "19 saved (10 standard + 9 classical), manual quota 1 byte, 1 unplayed prefetch cleared. "
                    + "Verified opt-in, permissions, account isolation, category changes, deduplication and rescan.";
        } finally {
            for (File file : fixtures) file.delete();
            account.edit().remove(ServerProfiles.key("relay_key")).remove(ServerProfiles.key("player_account")).apply();
            prefs.edit().clear().apply();
            media.edit().clear().apply();
            ServerProfiles.activate(original);
        }
    }

    private static void login(Context app, String user, boolean download) throws Exception {
        app.getSharedPreferences("tidal", 0).edit().putString(ServerProfiles.key("player_account"), user)
                .putString(ServerProfiles.key("relay_key"), "fixture-" + user).apply();
        MediaServerClient.onCloudAccountConnected(app, new JSONObject().put("username", user)
                .put("key", "fixture-" + user).put("permissions", new JSONObject()
                        .put("allowCloudLibrary", true).put("allowDownload", download)));
    }

    private static void awaitWorker() {
        long until = SystemClock.elapsedRealtime() + 5000;
        while (CloudOfflineCache.isBusy() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20);
        check(!CloudOfflineCache.isBusy(), "Save queue did not drain");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
