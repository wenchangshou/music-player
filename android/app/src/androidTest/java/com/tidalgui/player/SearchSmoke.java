package com.tidalgui.player;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Real SQLite and Android ICU, no service, accounts, or production library paths. */
final class SearchSmoke {
    private static final int SIZE = 28_557;
    private static final boolean ICU = Build.VERSION.SDK_INT >= 29;

    static String verify(Context context) throws Exception {
        String stream = "search_fixture_" + System.nanoTime();
        String home = stream + "_home";
        try {
            seed(context, stream, home);
            verifyCancelledMaintenance(context, home);
            LocalLibrary a = open(context, stream);
            LocalLibrary b = open(context, home);
            check(a.popularPreview().isEmpty() && a.popularView().size() == SIZE - 1,
                    "invalid preview or count after load");
            String shortForm = ICU ? "zjl" : "周杰倫";
            long t0 = SystemClock.elapsedRealtime();
            check(a.searchPopular(shortForm).size() == 1, "missing initials");
            long t1 = SystemClock.elapsedRealtime();
            check(a.searchPopular(shortForm + " 青").size() == 1, "narrowed cross-field query");
            long t2 = SystemClock.elapsedRealtime();
            check(a.search(shortForm, null).size() == 2, "classical filter leaked");
            if (ICU) {
                check(a.searchPopular("ZHOUJIELUN").size() == 1, "full pinyin");
                check(a.searchPopular("周杰伦 qhc").size() == 1, "Chinese + initials");
                check(a.searchPopular("qing hua ci").size() == 1, "spaced syllables");
                check(a.searchPopularGroups(1, "qhc").size() == 1, "album alias");
                check(a.searchPopularGroups(3, "zjl").size() == 1, "artist initials");
                check(LocalLibrary.searchLabel("夜曲").contains("yq"), "playlist alias");
            }
            check(a.searchPopular("dvorak").size() == 1, "accent");
            check(a.searchPopular("newalias").isEmpty(), "unexpected old alias");
            check(b.searchPopular("newalias").size() == 1 && b.searchPopular(shortForm).isEmpty(),
                    "profile key contamination");
            check(b.playlistPreview("Home").members.get(0).id == -1L, "playlist preview");

            TidalClient.Track changed = song(-1L, "New", "Artist", "Album", "newalias", false);
            List<TidalClient.Track> next = a.search("", null);
            next.set(0, changed);
            MobileDelta patch = new MobileDelta();
            patch.delta = patch.hasUpserts = patch.hasRemoved = patch.hasPositions = patch.listsUnchanged = true;
            patch.base = "d1-base";
            patch.total = SIZE;
            patch.positions.add(0);
            patch.idsHash = MobileDelta.idsHash(next);
            a.replaceMediaServerSnapshot(patch.merge(a.mobileBase(patch.base), Collections.singletonList(changed)),
                    null, "d1-patched", patch);
            a.flushSave();
            check(a.searchPopular("newalias").size() == 1 && a.searchPopular(shortForm).isEmpty(),
                    "stale track result after patch");
            if (ICU) check(a.searchPopularGroups(3, "zjl").isEmpty(), "stale artist after patch");
            a.retireAfterSwitch();
            LocalLibrary reopened = open(context, stream);
            check(reopened.searchPopular("newalias").size() == 1
                    && reopened.searchPopular(shortForm).isEmpty(), "lost patch after reopen");
            reopened.retireAfterSwitch();

            long end = SystemClock.elapsedRealtime() + 10_000;
            try (SQLiteDatabase db = database(context, home)) {
                while (DatabaseUtils.longForQuery(db,
                        "SELECT COUNT(*) FROM sqlite_master WHERE name='track_search'", null) != 1) {
                    if (SystemClock.elapsedRealtime() > end) throw new AssertionError("legacy index not upgraded");
                    SystemClock.sleep(50);
                }
                try (Cursor c = db.rawQuery("EXPLAIN QUERY PLAN SELECT id FROM tracks INDEXED BY track_search "
                        + "WHERE classical=0 AND instr(search_text,?)>0 ORDER BY sort_key", new String[]{"test"})) {
                    check(c.moveToFirst() && c.getString(3).contains("COVERING INDEX"), "scan touched payload");
                }
            }
            if (ICU) check(Collections.singletonList(-2L).equals(new MobileSqlite(context, home)
                    .matchingIds(new String[]{"yq"}, true, "d1-base")), "legacy phonetic key not added");
            b.retireAfterSwitch();
            return "Verified " + SIZE + " SQLite tracks, covering search index, initials, pinyin, "
                    + "groups, profile isolation, cancelled upgrade, save, edit and reopen. Track query=" + (t1 - t0)
                    + "ms, refinement=" + (t2 - t1) + "ms.";
        } finally {
            for (String name : new String[]{stream, home}) {
                context.deleteDatabase(name + ".sqlite3");
                context.getSharedPreferences(name, 0).edit().clear().commit();
            }
        }
    }

    private static void verifyCancelledMaintenance(Context context, String home) {
        MobileSqlite instance = new MobileSqlite(context, home);
        java.util.Map<Long,TidalClient.Track> rows = new java.util.LinkedHashMap<>();
        java.util.Map<String,List<Long>> lists = new java.util.LinkedHashMap<>();
        String[] version = {""};
        check(instance.load(rows, lists, version) && instance.needsSearchIndex(), "old mirror unavailable");
        int[] checks = {0};
        instance.prepareSearchIndex(new ArrayList<>(rows.values()), version[0], () -> {
            if (++checks[0] == 3) instance.cancelLoad(); // cancel in flight, not at entry
            return false;
        });
        check(instance.needsSearchIndex() && checks[0] >= 3, "upgrade did not observe cancellation");
        lists.put("queued", Collections.singletonList(-2L));
        check(instance.savePlaylists(lists, version[0]), "switch cancelled real save");
        rows.clear();
        lists.clear();
        MobileSqlite next = new MobileSqlite(context, home);
        check(next.load(rows, lists, version) && next.needsSearchIndex()
                && Collections.singletonList(-2L).equals(lists.get("queued")), "cancelled switch lost edits");
    }

    private static void seed(Context context, String stream, String home) throws Exception {
        List<TidalClient.Track> rows = new ArrayList<>();
        rows.add(song(-1, "青花瓷", "周杰倫", "青花瓷", "", false));
        rows.add(song(-2, "Classical", "周杰倫", "Symphony", "zhoujielun zjl", true));
        rows.add(song(-3, "Dvořák", "Quartet", "Czech", "", false));
        for (int i = 4; i <= SIZE; i++)
            rows.add(song(-i, "Track " + i, "Artist " + (i / 60), "Album " + (i / 12), "", false));
        check(new MobileSqlite(context, stream).save(rows, Collections.emptyMap(), "d1-base", null), "seed Stream");
        rows.clear();
        rows.add(song(-1, "Home", "Artist", "Album", "newalias", false));
        rows.add(song(-2, "夜曲", "Home", "Other", "", false));
        check(new MobileSqlite(context, home).save(rows, Collections.singletonMap("Home",
                Collections.singletonList(-1L)), "d1-base", null), "seed Home");
        // Model a mirror saved without a covering index or locally derived aliases.
        try (SQLiteDatabase db = database(context, home)) {
            db.execSQL("DROP INDEX track_search");
            db.execSQL("UPDATE tracks SET search_text='夜曲' WHERE id=-2");
            db.execSQL("CREATE TRIGGER protect_payload BEFORE UPDATE OF payload ON tracks "
                    + "BEGIN SELECT RAISE(ABORT,'rewrote old metadata'); END");
        }
    }

    private static SQLiteDatabase database(Context context, String name) {
        return SQLiteDatabase.openDatabase(context.getDatabasePath(name + ".sqlite3").getPath(), null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
    }

    private static TidalClient.Track song(long id, String title, String artist, String album,
                                         String pinyin, boolean classical) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", artist)).put("album", new JSONObject().put("title", album))
                .put("pinyin", pinyin).put("classical", classical));
    }

    private static LocalLibrary open(Context context, String name) throws Exception {
        LocalLibrary library = new LocalLibrary(context, name, false);
        CountDownLatch ready = new CountDownLatch(1);
        library.whenReady(ready::countDown);
        check(ready.await(30, TimeUnit.SECONDS), "library timeout");
        return library;
    }

    private static void check(boolean success, String message) {
        if (!success) throw new AssertionError(message);
    }
}
