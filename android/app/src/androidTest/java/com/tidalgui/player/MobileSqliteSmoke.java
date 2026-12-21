package com.tidalgui.player;

import android.content.Context;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;

/** Round trips through the actual Android SQLite implementation using disposable profiles. */
final class MobileSqliteSmoke {
    private static final int SIZE = 28557;
    private static final long NEW_ID = -4294968321L;

    static String verify(Context context) throws Exception {
        String stream = "sqlite_smoke_" + UUID.randomUUID();
        String home = stream + "_home";
        try {
            MobileSqlite a = new MobileSqlite(context, stream);
            MobileSqlite b = new MobileSqlite(context, home);
            String[] revision = {"unchanged"};
            check(!a.load(new LinkedHashMap<>(), new LinkedHashMap<>(), revision)
                    && "unchanged".equals(revision[0]), "missing cache treated as an empty library");

            List<TidalClient.Track> tracks = new ArrayList<>(SIZE);
            for (int i = 1; i <= SIZE; i++) tracks.add(track(-i, "Stream " + i));
            Map<String, List<Long>> playlists = new LinkedHashMap<>();
            playlists.put("我喜欢的", Arrays.asList(-3L, -1L));
            playlists.put("Bach's 精选", Arrays.asList(-(long)SIZE, -2L));
            playlists.put("空歌单", Collections.emptyList());
            long start = SystemClock.elapsedRealtime();
            check(a.save(tracks, playlists, "d1-base", null), "initial Stream save");
            long saved = SystemClock.elapsedRealtime();
            LinkedHashMap<Long, TidalClient.Track> previous = reopen(context, stream, tracks, playlists, "d1-base");
            long loaded = SystemClock.elapsedRealtime();

            // The two origins intentionally share both IDs and the catalog revision.
            List<TidalClient.Track> other = Arrays.asList(track(-1, "Home 1"), track(-2, "Home 2"), track(-3, "Home 3"));
            Map<String, List<Long>> own = new LinkedHashMap<>();
            own.put("我喜欢的", Collections.singletonList(-2L));
            MobileSqlite cancelled = new MobileSqlite(context, home);
            List<TidalClient.Track> interrupted = new java.util.AbstractList<TidalClient.Track>() {
                @Override public int size() { return other.size(); }
                @Override public TidalClient.Track get(int index) {
                    if (index == 1) cancelled.cancelLoad();
                    return other.get(index);
                }
            };
            check(!cancelled.migrate(interrupted, own, "d1-old"), "cancelled migration committed");
            check(!b.load(new LinkedHashMap<>(), new LinkedHashMap<>(), revision),
                    "partial migration published");
            check(cancelled.save(other, own, "d1-base", null), "save lost on switch");
            check(!b.migrate(Collections.emptyList(), Collections.emptyMap(), "d1-old"),
                    "legacy import replaced committed data");
            check(context.getDatabasePath(stream + ".sqlite3").isFile()
                    && context.getDatabasePath(home + ".sqlite3").isFile(), "missing per-profile database");

            TidalClient.Track edited = track(-3, "弦乐 · 改名");
            TidalClient.Track inserted = track(NEW_ID, "新曲");
            List<TidalClient.Track> expected = new ArrayList<>(tracks);
            expected.remove(1); // delete -2
            expected.remove(1); // move and edit -3
            expected.add(0, edited);
            expected.add(4, inserted);
            MobileDelta patch = patch("d1-base", expected);
            patch.listsUnchanged = false;
            patch.hasPlaylists = true;
            patch.removed.add(-2L);
            patch.positions.addAll(Arrays.asList(0, 4));
            List<TidalClient.Track> merged = patch.merge(previous, Arrays.asList(edited, inserted));
            playlists.put("Bach's 精选", Arrays.asList(NEW_ID, -(long)SIZE));
            // Count metadata writes independently of the final content. A full rewrite
            // could otherwise pass the same round-trip assertions as a two-row patch.
            try (SQLiteDatabase db = open(context, stream)) {
                db.execSQL("CREATE TABLE writes(id INTEGER)");
                db.execSQL("CREATE TRIGGER keep_likes BEFORE INSERT ON playlists WHEN NEW.name='我喜欢的' "
                        + "BEGIN SELECT RAISE(ABORT,'unnecessary favorites rewrite'); END");
                db.execSQL("CREATE TRIGGER count_writes AFTER INSERT ON tracks "
                        + "BEGIN INSERT INTO writes VALUES(NEW.id); END");
            }
            long beforeDelta = SystemClock.elapsedRealtime();
            check(a.save(merged, playlists, "d1-updated", patch), "Stream delta save");
            long deltaMs = SystemClock.elapsedRealtime() - beforeDelta;
            try (SQLiteDatabase db = open(context, stream)) {
                check(DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM writes", null) == 2,
                        "two-track patch rewrote other tracks");
            }
            reopen(context, stream, expected, playlists, "d1-updated");
            String[] terms = {"演奏家", "作品集"};
            check(Arrays.asList(-3L, NEW_ID).equals(a.matchingIds(terms, false, "d1-updated")),
                    "delta did not update ordered search results");
            check(Collections.emptyList().equals(a.matchingIds(terms, true, "d1-updated")),
                    "classical tracks leaked into standard search");
            check(a.matchingIds(terms, false, "d1-base") == null, "stale search results accepted");

            previous = reopen(context, home, other, own, "d1-base");
            Collections.rotate(other, 1);
            MobileDelta reorder = patch("d1-base", other);
            reorder.order = Arrays.asList(-3L, -1L, -2L);
            check(b.save(reorder.merge(previous, Collections.emptyList()), own, "d1-sorted", reorder),
                    "order-only patch");
            own.put("我喜欢的", Arrays.asList(-1L, -2L));
            own.put("专属", Arrays.asList(-3L, -1L));
            own.put("其他", Collections.singletonList(-3L));
            check(b.savePlaylists(own, "d1-sorted"), "playlist-only update");
            check(!b.savePlaylists(Collections.emptyMap(), "d1-base"), "stale playlist update accepted");
            reopen(context, home, other, own, "d1-sorted");
            own.remove("专属");
            own.put("我喜欢的", own.remove("我喜欢的"));
            check(b.savePlaylists(own, "d1-sorted"), "playlist removal");
            reopen(context, home, other, own, "d1-sorted");
            check(Arrays.asList(-3L, -1L, -2L).equals(b.matchingIds(new String[]{"home"}, false, "d1-sorted")),
                    "Home search order mismatch");

            // A duplicate primary key must leave the last good tracks, lists and revision intact.
            check(!b.save(Arrays.asList(inserted, inserted), Collections.emptyMap(), "d1-failed", null),
                    "duplicate track accepted");
            reopen(context, home, other, own, "d1-sorted");
            check(b.save(Collections.emptyList(), Collections.emptyMap(), "d1-empty", null), "save empty catalog");
            reopen(context, home, Collections.emptyList(), Collections.emptyMap(), "d1-empty");
            check(b.save(other, own, "d1-restore", null), "restore catalog");
            try (SQLiteDatabase db = open(context, home)) {
                db.execSQL("UPDATE tracks SET crc=crc+1");
            }
            Map<Long, TidalClient.Track> damaged = new LinkedHashMap<>();
            Map<String, List<Long>> damagedLists = new LinkedHashMap<>();
            check(!new MobileSqlite(context, home).load(damaged, damagedLists, revision)
                    && damaged.isEmpty() && damagedLists.isEmpty() && "unchanged".equals(revision[0]),
                    "corrupt Home catalog was published");
            reopen(context, stream, expected, playlists, "d1-updated");
            return "SQLite profiles, search, playlists, ordering, rollback, empty cache, corruption and reopen OK. "
                    + SIZE + " tracks, write=" + (saved - start) + "ms, load and compare=" + (loaded - saved)
                    + "ms, delta write=" + deltaMs + "ms (2 inserts including replacement)";
        } finally {
            context.deleteDatabase(stream + ".sqlite3");
            context.deleteDatabase(home + ".sqlite3");
        }
    }

    private static SQLiteDatabase open(Context context, String prefix) {
        return SQLiteDatabase.openDatabase(context.getDatabasePath(prefix + ".sqlite3").getPath(),
                null, SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
    }

    private static TidalClient.Track track(long id, String title) throws Exception {
        JSONObject json = new JSONObject().put("id", id).put("title", title)
                .put("webdav_url", "https://fixture.invalid/api/stream/" + id);
        if (id == -3 || id == NEW_ID) {
            json.put("artist", new JSONObject().put("name", "演奏家"))
                    .put("album", new JSONObject().put("title", "作品集").put("cover", "/cover?v=" + title))
                    .put("description", "第一行\n第二行").put("classical", true);
        }
        return new TidalClient.Track(json);
    }

    private static MobileDelta patch(String base, List<TidalClient.Track> expected) {
        MobileDelta patch = new MobileDelta();
        patch.delta = patch.hasUpserts = patch.hasRemoved = patch.hasPositions = patch.listsUnchanged = true;
        patch.base = base;
        patch.total = expected.size();
        patch.idsHash = MobileDelta.idsHash(expected);
        return patch;
    }

    private static LinkedHashMap<Long, TidalClient.Track> reopen(Context context, String name,
            List<TidalClient.Track> expected, Map<String, List<Long>> playlists, String expectedRevision) {
        LinkedHashMap<Long, TidalClient.Track> actual = new LinkedHashMap<>();
        Map<String, List<Long>> lists = new LinkedHashMap<>();
        String[] revision = {""};
        check(new MobileSqlite(context, name).load(actual, lists, revision), "reopen " + expectedRevision);
        check(expectedRevision.equals(revision[0]) && actual.size() == expected.size(), "revision or size mismatch");
        check(playlists.equals(lists) && new ArrayList<>(playlists.keySet()).equals(new ArrayList<>(lists.keySet())),
                "playlist order or contents mismatch");
        int at = 0;
        for (Map.Entry<Long, TidalClient.Track> row : actual.entrySet()) {
            TidalClient.Track old = expected.get(at++), now = row.getValue();
            check(row.getKey() == old.id && old.id == now.id && old.title.equals(now.title)
                    && old.webdavUrl.equals(now.webdavUrl) && old.artist.equals(now.artist)
                    && old.album.equals(now.album) && old.cover.equals(now.cover), "track order or metadata mismatch");
            if (old.id == -3 || old.id == NEW_ID) {
                check(now.payload.optBoolean("classical") && "第一行\n第二行".equals(now.payload.optString("description")),
                        "extra metadata lost");
            }
        }
        return actual;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
