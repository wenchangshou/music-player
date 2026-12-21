package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Seed using the actual v0.7.89 APK, update in place, then check on v0.7.90. Emulator only. */
final class MirrorUpgradeSmoke {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static TidalClient.Track song(long id, String title) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", "演奏者"))
                .put("album", new JSONObject().put("title", "试音").put("cover", "art/" + title))
                .put("description", "说明 " + title)
                .put("webdav_url", "https://fixture.invalid/api/stream/" + id));
    }

    private static LocalLibrary open(Context context, String key) throws Exception {
        LocalLibrary lib = new LocalLibrary(context, key, false);
        CountDownLatch ready = new CountDownLatch(1);
        lib.whenReady(ready::countDown);
        check(ready.await(15,TimeUnit.SECONDS), "load timeout");
        return lib;
    }

    static String run(Context ctx, boolean seed) throws Exception {
        SharedPreferences prefs = ctx.getSharedPreferences("tidal",0);
        if (seed) check(prefs.getAll().isEmpty(), "Requires an empty emulator");
        for (String suffix : new String[]{"", "_home"}) {
            String name = suffix.isEmpty() ? "Stream" : "Home";
            String key = "media_server" + suffix;
            File db = ctx.getDatabasePath(key + ".sqlite3");
            File bin = new File(ctx.getFilesDir(), key + ".bin");
            File json = new File(ctx.getFilesDir(), key + ".json");
            File delta = new File(ctx.getFilesDir(), key + ".delta");
            Map<String,List<Long>> playlists = new LinkedHashMap<>();
            playlists.put("我喜欢的", Collections.singletonList(-1L));
            playlists.put("精选", Arrays.asList(-3L, -1L));
            playlists.put("空歌单", Collections.emptyList());
            if (seed) {
                check(!db.exists() && !bin.exists() && !json.exists(), "Unexpected existing mirror");
                prefs.edit().putString("player_account" + suffix, "fixture-" + name)
                        .putString("history" + suffix, "history-" + name).commit();
                LocalLibrary lib = open(ctx, key);
                List<TidalClient.Track> tracks = Arrays.asList(song(-1,name), song(-2,"old"), song(-3,"keep"));
                lib.replaceMediaServerSnapshot(tracks, playlists, "d1-original");
                lib.flushSave();
                check(bin.isFile() && json.isFile(), "Use previous APK to seed data");
                if (!suffix.isEmpty()) check(bin.setLastModified(json.lastModified()-3000), "select JSON");
                MobileDelta patch = new MobileDelta();
                patch.delta = patch.hasUpserts = patch.hasRemoved = patch.hasPositions = patch.listsUnchanged = true;
                patch.base = "d1-original";
                patch.removed.add(-2L);
                patch.positions.add(0);
                patch.total = 3;
                List<TidalClient.Track> after = Arrays.asList(song(-4,name+" 追加"), tracks.get(0), tracks.get(2));
                patch.idsHash = MobileDelta.idsHash(after);
                lib.replaceMediaServerSnapshot(after, null, "d1-updated", patch);
                lib.add("精选",after.get(0));
                lib.flushSave();
                check(delta.length()>4, "missing legacy delta");
                ctx.getSharedPreferences(key,0).edit().putString("synced_rev","d1-updated").commit();
            } else {
                check(bin.isFile() && json.isFile() && delta.isFile(), "missing migration inputs");
                long j = json.lastModified(), b = bin.lastModified(), d = delta.lastModified();
                LocalLibrary lib = open(ctx, key);
                lib.flushSave();
                check(db.length()>0 && !new File(ctx.getFilesDir(), key+".recovery").exists(), "not migrated");
                check(j==json.lastModified() && b==bin.lastModified() && d==delta.lastModified(), "legacy modified");
                check("d1-updated".equals(lib.mobileRevision()) && lib.size()==3, "unexpected revision");
                check((name+" 追加").equals(lib.search("",null).get(0).title) && lib.track(-1).title.equals(name),
                        "wrong delta order or origin");
                check(lib.track(-4).cover.equals("art/"+name+" 追加") &&
                        lib.track(-1).payload.getString("description").equals("说明 "+name), "lost metadata");
                check(lib.liked(-1) && lib.playlistSizes().get("空歌单")==0 &&
                        lib.snapshotPlaylists().get("精选").equals(Arrays.asList(-3L,-1L,-4L)), "lost playlists");
                check(("fixture-"+name).equals(prefs.getString("player_account"+suffix,"")) &&
                        ("history-"+name).equals(prefs.getString("history"+suffix,"")), "lost account data");
                check("d1-updated".equals(ctx.getSharedPreferences(key,0).getString("synced_rev","")), "lost revision");
                lib.remove(null,-3);
                lib.create("仅 "+name);
                lib.retireAfterSwitch();
                LocalLibrary again = open(ctx, key);
                check(again.size()==2 && again.liked(-1) && again.playlists().contains("仅 "+name)
                        && again.search("追加",null).size()==1, "reopen did not prefer SQLite");
                again.replaceMediaServerSnapshot(Collections.emptyList(), Collections.emptyMap(), "d1-empty");
                again.flushSave();
                check(open(ctx,key).size()==0, "empty SQLite resurrected old data");
            }
        }
        if (!seed) checkRecovery(ctx);
        return seed ? "Seeded original Stream and Home checkpoints with deltas." :
                "Verified binary + JSON migration with deltas, account settings, metadata, likes, playlists, order, reload, empty mirrors and recovery.";
    }

    private static void checkRecovery(Context ctx) throws Exception {
        // A temporary trigger models a failed database write with a good previous snapshot.
        String key = "recovery_smoke";
        File database = ctx.getDatabasePath(key + ".sqlite3");
        File emergency = new File(ctx.getFilesDir(), key + ".recovery");
        LocalLibrary lib = open(ctx, key);
        List<TidalClient.Track> old = Collections.singletonList(song(-1,"before"));
        lib.replaceMediaServerSnapshot(old, Collections.emptyMap(), "d1-before");
        lib.flushSave();
        try (android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.openDatabase(
                database.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("CREATE TRIGGER stop_write BEFORE INSERT ON tracks BEGIN SELECT RAISE(ABORT,'test rollback'); END");
        }
        TidalClient.Track newer = song(-1,"恢复的新歌");
        lib.replaceMediaServerSnapshot(Collections.singletonList(newer), Collections.emptyMap(), "d1-after");
        lib.create("新增歌单");
        lib.add("新增歌单", newer);
        lib.retireAfterSwitch();
        check(emergency.isFile(), "no recovery copy");
        try (android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.openDatabase(
                database.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("DROP TRIGGER stop_write");
        }
        LocalLibrary restored = open(ctx,key);
        restored.flushSave();
        check(!emergency.exists(), "recovery copy not consumed");
        LocalLibrary last = open(ctx,key);
        check("d1-after".equals(last.mobileRevision()) && last.search("新歌",null).size()==1
                && last.playlistSizes().get("新增歌单")==1, "missed latest edit during recovery");
    }
}
