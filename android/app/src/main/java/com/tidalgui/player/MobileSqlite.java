package com.tidalgui.player;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.os.CancellationSignal;

import org.json.JSONArray;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/** One private database per server. All methods that touch SQLite run on workers. */
final class MobileSqlite {
    private static final int VERSION = 1;
    private static final int PAGE = 512;
    private static final long GAP = 1L << 30;
    // Keep normalized substring search in display order, without fetching any
    // metadata BLOB pages. "id" is the SQLite rowid, included in every index.
    private static final String SEARCH_INDEX =
            "CREATE INDEX IF NOT EXISTS track_search ON tracks(sort_key,classical,search_text)";
    private final CancellationSignal reads = new CancellationSignal();
    final File file;
    private volatile boolean needsSearchIndex;
    boolean needsSearchIndex() { return needsSearchIndex; }
    // A display-only sample. The public mirror is still committed all at once,
    // after validating every row, dictionary, playlist and ordered ID hash.
    private volatile List<TidalClient.Track> preview = java.util.Collections.emptyList();

    List<TidalClient.Track> preview() { return preview; }
    void discardPreview() { preview = java.util.Collections.emptyList(); }

    MobileSqlite(Context context, String storePrefix) {
        file = context.getDatabasePath(storePrefix + ".sqlite3");
    }

    void cancelLoad() { reads.cancel(); discardPreview(); }

    private SQLiteDatabase open(int mode) {
        SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getPath(), null,
                mode | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        if ((mode & SQLiteDatabase.OPEN_READONLY) == 0) {
            try {
                db.enableWriteAheadLogging();
            } catch (RuntimeException ignored) {
                // Keep rollback journal if WAL cannot be enabled on this filesystem.
            }
        }
        return db;
    }

    private static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE tracks(id INTEGER PRIMARY KEY, sort_key INTEGER NOT NULL," +
                " classical INTEGER NOT NULL, search_text TEXT NOT NULL, payload BLOB NOT NULL, crc INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX track_order ON tracks(sort_key)");
        db.execSQL(SEARCH_INDEX);
        db.execSQL("CREATE TABLE playlists(slot INTEGER PRIMARY KEY, name TEXT UNIQUE NOT NULL, ids BLOB NOT NULL)");
        db.execSQL("CREATE TABLE library(singleton INTEGER PRIMARY KEY CHECK(singleton=1)," +
                " revision TEXT NOT NULL, total INTEGER NOT NULL, ids_hash TEXT NOT NULL," +
                " dictionary TEXT NOT NULL, crc INTEGER NOT NULL)");
        db.setVersion(VERSION);
    }

    private static final class Header {
        final String revision, idsHash, dictionary;
        final int total;
        final long crc;

        Header(Cursor c) {
            revision = c.getString(0);
            total = c.getInt(1);
            idsHash = c.getString(2);
            dictionary = c.getString(3);
            crc = c.getLong(4);
        }

        String[] keys() throws Exception {
            JSONArray array = new JSONArray(dictionary);
            MobileDelta.check(array.length() <= 65536);
            String[] keys = new String[array.length()];
            for (int i = 0; i < keys.length; i++) keys[i] = array.getString(i);
            return keys;
        }
    }

    private static Header header(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT revision,total,ids_hash,dictionary,crc FROM library WHERE singleton=1", null)) {
            return c.moveToFirst() ? new Header(c) : null;
        }
    }

    // Include the dictionary in the checksum. A corrupt key number could otherwise
    // silently change the meaning of intact track payloads.
    private static CRC32 checksum(String revision, String dictionary) {
        CRC32 crc = new CRC32();
        crc.update(revision.getBytes(StandardCharsets.UTF_8));
        crc.update(dictionary.getBytes(StandardCharsets.UTF_8));
        return crc;
    }

    boolean load(Map<Long, TidalClient.Track> tracks, Map<String, List<Long>> lists, String[] revision) {
        if (reads.isCanceled() || !file.isFile()) return false;
        Map<Long, TidalClient.Track> loaded = new LinkedHashMap<>();
        Map<String, List<Long>> playlists = new LinkedHashMap<>();
        Header h;
        try (SQLiteDatabase db = open(SQLiteDatabase.OPEN_READWRITE)) {
            if (db.getVersion() != VERSION) return false;
            // Pin one snapshot across all keyset pages, including during a rapid switch back.
            db.beginTransactionNonExclusive();
            try {
                h = header(db);
                needsSearchIndex = !indexed(db);
                if (h == null || DatabaseUtils.queryNumEntries(db, "tracks") != h.total) return false;
                String[] keys = h.keys();
                CRC32 crc = new CRC32();
                long after = 0;
                while (loaded.size() < h.total) {
                    String sql = "SELECT sort_key,id,payload,crc FROM tracks WHERE sort_key>? ORDER BY sort_key LIMIT " + PAGE;
                    try (Cursor c = db.rawQuery(sql, new String[]{Long.toString(after)}, reads)) {
                        MobileDelta.check(c.getCount() > 0);
                        while (c.moveToNext()) {
                            reads.throwIfCanceled();
                            long rank = c.getLong(0);
                            byte[] bytes = c.getBlob(2);
                            crc.reset();
                            crc.update(bytes);
                            MobileDelta.check(rank > after && crc.getValue() == c.getLong(3));
                            after = rank;
                            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
                            TidalClient.Track track = new TidalClient.Track(LocalLibrary.readJsonObj(in, keys));
                            MobileDelta.check(track.id == c.getLong(1) && in.read() == -1);
                            loaded.put(track.id, track);
                        }
                    }
                    if (loaded.size() == PAGE && h.total > PAGE && !reads.isCanceled()) {
                        List<TidalClient.Track> sample = new ArrayList<>(128);
                        for (TidalClient.Track track : loaded.values()) {
                            if (!LocalLibrary.mobileClassical(track)) sample.add(track);
                            if (sample.size() == 128) break;
                        }
                        preview = java.util.Collections.unmodifiableList(sample);
                    }
                }
                MobileDelta.check(loaded.size() == h.total &&
                        h.idsHash.equals(MobileDelta.idsHash(new ArrayList<>(loaded.values()))));
                CRC32 meta = checksum(h.revision, h.dictionary);
                try (Cursor c = db.rawQuery("SELECT name,ids FROM playlists ORDER BY slot", null, reads)) {
                    while (c.moveToNext()) {
                        String name = c.getString(0);
                        byte[] bytes = c.getBlob(1);
                        MobileDelta.check(bytes.length % 8 == 0);
                        meta.update(name.getBytes(StandardCharsets.UTF_8));
                        meta.update(bytes);
                        ByteBuffer ids = ByteBuffer.wrap(bytes);
                        List<Long> members = new ArrayList<>(bytes.length / 8);
                        while (ids.hasRemaining()) members.add(ids.getLong());
                        playlists.put(name, members);
                    }
                }
                MobileDelta.check(meta.getValue() == h.crc);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception invalid) {
            return false;
        } finally {
            discardPreview();
        }
        if (reads.isCanceled()) return false;
        tracks.putAll(loaded);
        lists.putAll(playlists);
        revision[0] = h.revision;
        return true;
    }

    private static boolean indexed(SQLiteDatabase db) {
        return DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM sqlite_master " +
                "WHERE type='index' AND name='track_search'", null) == 1;
    }

    /**
     * Add the covering index to an existing 0.7.90/91 mirror, after publishing the
     * library. Only fill missing phonetic keys; never re-encode the user's tracks.
     * If this optional maintenance fails, keep the old mirror and use live search.
     */
    void prepareSearchIndex(List<TidalClient.Track> tracks, String revision,
                            java.util.function.BooleanSupplier superseded) {
        if (reads.isCanceled() || superseded.getAsBoolean() || !file.isFile()) return;
        try (SQLiteDatabase db = open(SQLiteDatabase.OPEN_READWRITE)) {
            if (db.getVersion() != VERSION || indexed(db)) return;
            Header h = header(db);
            if (h == null || !h.revision.equals(revision) || h.total != tracks.size()) return;
            if (android.os.Build.VERSION.SDK_INT >= 29 && !fillAliases(db, tracks, superseded)) return;
            if (reads.isCanceled() || superseded.getAsBoolean()) return;
            db.beginTransactionNonExclusive();
            try {
                h = header(db);
                if (h == null || !h.revision.equals(revision) || h.total != tracks.size()) return;
                if (reads.isCanceled() || superseded.getAsBoolean()) return;
                db.execSQL(SEARCH_INDEX);
                if (reads.isCanceled() || superseded.getAsBoolean()) return;
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            needsSearchIndex = false;
        } catch (RuntimeException unavailable) {
            // This mirror can still be read, and retried on a later open.
        }
    }

    // Do ICU conversion outside any write transaction. If switching servers
    // interrupts maintenance, only the current short batch must roll back.
    private boolean fillAliases(SQLiteDatabase db, List<TidalClient.Track> tracks,
                                java.util.function.BooleanSupplier superseded) {
        final int batch = 128;
        long[] ids = new long[batch];
        String[] old = new String[batch], expanded = new String[batch];
        try (SQLiteStatement row = db.compileStatement("SELECT search_text FROM tracks WHERE id=?");
             SQLiteStatement fill = db.compileStatement("UPDATE tracks SET search_text=? WHERE id=? AND search_text=?")) {
            int pos = 0;
            while (pos < tracks.size()) {
                int count = 0;
                while (pos < tracks.size() && count < batch) {
                    if (reads.isCanceled() || superseded.getAsBoolean()) return false;
                    TidalClient.Track track = tracks.get(pos++);
                    if (!LocalLibrary.needsPinyin(track)) continue;
                    ids[count] = track.id;
                    row.bindLong(1, track.id);
                    old[count] = row.simpleQueryForString();
                    expanded[count] = SearchPinyin.expand(old[count]);
                    if (!expanded[count].equals(old[count])) count++;
                }
                if (count == 0) continue;
                if (reads.isCanceled() || superseded.getAsBoolean()) return false;
                db.beginTransactionNonExclusive();
                try {
                    for (int i = 0; i < count; i++) {
                        if (reads.isCanceled() || superseded.getAsBoolean()) return false;
                        fill.bindString(1, expanded[i]);
                        fill.bindLong(2, ids[i]);
                        fill.bindString(3, old[i]);
                        if (fill.executeUpdateDelete() != 1) return false;
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
            return true;
        }
    }

    /** Null asks the caller to use the in-memory index, e.g. while a save is pending. */
    List<Long> matchingIds(String[] normalizedTokens, boolean popularOnly, String revision) {
        return matchingIds(normalizedTokens, popularOnly, revision, null);
    }

    List<Long> matchingIds(String[] normalizedTokens, boolean popularOnly, String revision, List<Long> candidates) {
        if (reads.isCanceled() || !file.isFile()) return null;
        try (SQLiteDatabase db = open(SQLiteDatabase.OPEN_READONLY)) {
            if (db.getVersion() != VERSION) return null;
            boolean ready = indexed(db);
            if (!ready && android.os.Build.VERSION.SDK_INT >= 29) {
                // A Chinese search can use the old index even during a pinyin upgrade.
                for (String token : normalizedTokens) if (!SearchPinyin.hasHan(token)) return null;
            }
            // A refined query can seek directly to the previous small candidate
            // set. A full scan uses only the narrow covering index, in library order.
            StringBuilder sql = new StringBuilder(ready && candidates == null
                    ? "SELECT id FROM tracks INDEXED BY track_search WHERE 1" : "SELECT id FROM tracks WHERE 1");
            String[] args = normalizedTokens;
            if (candidates != null) {
                if (candidates.isEmpty()) return new ArrayList<>();
                sql.append(" AND id IN (");
                args = new String[candidates.size() + normalizedTokens.length];
                for (int i = 0; i < candidates.size(); i++) {
                    sql.append(i == 0 ? "?" : ",?");
                    args[i] = Long.toString(candidates.get(i));
                }
                sql.append(')');
                System.arraycopy(normalizedTokens, 0, args, candidates.size(), normalizedTokens.length);
            }
            if (popularOnly) sql.append(" AND classical=0");
            for (String ignored : normalizedTokens) sql.append(" AND instr(search_text,?)>0");
            sql.append(" ORDER BY sort_key");
            List<Long> results = new ArrayList<>();
            try (SQLiteStatement current = db.compileStatement("SELECT revision FROM library WHERE singleton=1")) {
                if (!revision.equals(current.simpleQueryForString())) return null;
                try (Cursor c = db.rawQuery(sql.toString(), args, reads)) {
                    while (c.moveToNext()) {
                        if (Thread.currentThread().isInterrupted()) return null;
                        results.add(c.getLong(0));
                    }
                }
                return revision.equals(current.simpleQueryForString()) ? results : null;
            }
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    boolean savePlaylists(Map<String, List<Long>> lists, String revision) {
        if (!file.isFile()) return false;
        return save(null, lists, revision, null);
    }

    /** A background import is expendable. A real save must survive switching away. */
    boolean migrate(List<TidalClient.Track> tracks, Map<String, List<Long>> lists, String revision) {
        if (reads.isCanceled()) return false;
        return write(tracks, lists, revision, null, reads);
    }

    boolean save(List<TidalClient.Track> tracks, Map<String, List<Long>> lists, String revision, MobileDelta patch) {
        return write(tracks, lists, revision, patch, null);
    }

    private boolean write(List<TidalClient.Track> tracks, Map<String, List<Long>> lists,
                          String revision, MobileDelta patch, CancellationSignal migration) {
        try (SQLiteDatabase db = open(SQLiteDatabase.CREATE_IF_NECESSARY)) {
            db.beginTransaction();
            try {
                if (db.getVersion() == 0) create(db);
                if (db.getVersion() != VERSION) return false;
                Header previous = header(db);
                // Check the old generation inside the transaction so a newer instance
                // that committed since the initial read always wins the race.
                if (migration != null && (migration.isCanceled() || previous != null)) return false;
                if (tracks == null) {
                    if (previous == null || !revision.equals(previous.revision)) return false;
                    writeLists(db, lists, revision, previous.total, previous.idsHash, previous.dictionary);
                } else {
                    // Coalesced edits or a missed checkpoint cannot be applied to a stale base.
                    if (patch != null && (previous == null || !patch.base.equals(previous.revision))) patch = null;
                    String dictionary = writeTracks(db, tracks, previous, patch, migration);
                    if (patch != null && DatabaseUtils.queryNumEntries(db, "tracks") != tracks.size()) return false;
                    writeLists(db, lists, revision, tracks.size(), MobileDelta.idsHash(tracks), dictionary);
                }
                if (migration != null && migration.isCanceled()) return false;
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return true;
        } catch (Exception failed) {
            return false;
        }
    }

    private static void writeLists(SQLiteDatabase db, Map<String, List<Long>> lists,
                                   String revision, int total, String hash, String dictionary) {
        CRC32 crc = checksum(revision, dictionary);
        // Dense slots preserve display order. Ignore intact rows even when a
        // track delta or one favorite has changed the library header.
        db.execSQL("DELETE FROM playlists WHERE slot>=?", new Object[]{lists.size()});
        try (SQLiteStatement insert = db.compileStatement("INSERT OR REPLACE INTO playlists(slot,name,ids) " +
                "SELECT ?1,?2,?3 WHERE NOT EXISTS " +
                "(SELECT 1 FROM playlists WHERE slot=?1 AND name=?2 AND ids=?3)")) {
            int slot = 0;
            for (Map.Entry<String, List<Long>> list : lists.entrySet()) {
                String name = list.getKey();
                ByteBuffer bytes = ByteBuffer.allocate(list.getValue().size() * 8);
                for (long id : list.getValue()) bytes.putLong(id);
                crc.update(name.getBytes(StandardCharsets.UTF_8));
                crc.update(bytes.array());
                insert.bindLong(1, slot++);
                insert.bindString(2, name);
                insert.bindBlob(3, bytes.array());
                insert.execute();
            }
        }
        db.execSQL("INSERT OR REPLACE INTO library(singleton,revision,total,ids_hash,dictionary,crc) VALUES (1,?,?,?,?,?)",
                new Object[]{revision, total, hash, dictionary, crc.getValue()});
    }

    private static String writeTracks(SQLiteDatabase db, List<TidalClient.Track> tracks,
                                      Header previous, MobileDelta patch, CancellationSignal migration) throws Exception {
        Map<String, Integer> keyIndex = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>();
        long[] ranks = null;
        if (patch == null) {
            db.execSQL("DELETE FROM tracks");
        } else {
            for (String key : previous.keys()) {
                keyIndex.put(key, keys.size());
                keys.add(key);
            }
            try (SQLiteStatement remove = db.compileStatement("DELETE FROM tracks WHERE id=?")) {
                for (Long id : patch.removed) {
                    remove.bindLong(1, id);
                    MobileDelta.check(remove.executeUpdateDelete() == 1);
                }
            }
            ranks = allocateRanks(db, tracks, patch);
        }
        String verb = patch == null ? "INSERT" : "INSERT OR REPLACE";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(768);
        DataOutputStream out = new DataOutputStream(bytes);
        CRC32 crc = new CRC32();
        try (SQLiteStatement insert = db.compileStatement(verb +
                " INTO tracks(id,sort_key,classical,search_text,payload,crc) VALUES (?,?,?,?,?,?)")) {
            int count = patch == null ? tracks.size() : patch.positions.size();
            for (int i = 0; i < count; i++) {
                if (migration != null) migration.throwIfCanceled();
                int pos = patch == null ? i : patch.positions.get(i);
                TidalClient.Track track = tracks.get(pos);
                LocalLibrary.collectKeys(track.payload, keyIndex, keys);
                MobileDelta.check(keys.size() <= 65536);
                bytes.reset();
                LocalLibrary.writeJsonObj(out, track.payload, keyIndex);
                byte[] payload = bytes.toByteArray();
                crc.reset();
                crc.update(payload);
                boolean classical = LocalLibrary.mobileClassical(track);
                insert.bindLong(1, track.id);
                insert.bindLong(2, ranks == null ? rank(pos) : ranks[i]);
                insert.bindLong(3, classical ? 1 : 0);
                insert.bindString(4, LocalLibrary.mobileSearchKey(track, classical));
                insert.bindBlob(5, payload);
                insert.bindLong(6, crc.getValue());
                insert.execute();
            }
        }
        return new JSONArray(keys).toString();
    }

    private static long rank(int pos) { return Long.MAX_VALUE / 4 + GAP * pos; }

    /** Leave space for future inserts. A new album at the front need not update every row. */
    private static long[] allocateRanks(SQLiteDatabase db, List<TidalClient.Track> tracks, MobileDelta patch)
            throws IOException {
        List<Integer> positions = patch.positions;
        long[] ranks = new long[positions.size()];
        if (patch.order == null) {
            try (SQLiteStatement lookup = db.compileStatement("SELECT sort_key FROM tracks WHERE id=?")) {
                int i = 0;
                while (i < positions.size()) {
                    int run = 1, start = positions.get(i);
                    while (i + run < positions.size() && positions.get(i + run) == start + run) run++;
                    long left = 0, right = Long.MAX_VALUE;
                    if (start > 0) {
                        lookup.bindLong(1, tracks.get(start - 1).id);
                        left = lookup.simpleQueryForLong();
                    }
                    if (start + run < tracks.size()) {
                        lookup.bindLong(1, tracks.get(start + run).id);
                        right = lookup.simpleQueryForLong();
                    }
                    long step = Math.min(GAP, (right - left) / (run + 1L));
                    if (step <= 0) break;
                    long first = start > 0 ? left + step : right - run * step;
                    for (int j = 0; j < run; j++) ranks[i++] = first + j * step;
                }
                if (i == positions.size()) return ranks;
            }
        }
        // Explicit reordering or an exhausted gap. Rebalance keys, never re-encode old metadata.
        try (SQLiteStatement move = db.compileStatement("UPDATE tracks SET sort_key=? WHERE id=? AND sort_key<>?")) {
            for (int i = 0; i < tracks.size(); i++) {
                move.bindLong(1, rank(i));
                move.bindLong(2, tracks.get(i).id);
                move.bindLong(3, rank(i));
                move.executeUpdateDelete();
            }
        }
        return null;
    }
}
