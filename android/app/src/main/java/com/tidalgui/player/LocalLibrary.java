package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.content.ContentResolver;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.HashSet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class LocalLibrary {
    private final SharedPreferences storage;
    private final Context context;
    private final java.io.File storeFile;
    private final java.io.File binFile, deltaFile;
    // Only the server mirrors use SQLite. The SAF library also owns roots and grants.
    private final MobileSqlite mobileDb;
    // One listener's search preferences never belong to the on-disk catalogue
    // or to the shared pinyin/substring candidate cache.
    private volatile CloudVersionSearch versionSearch;
    private final java.io.File recoveryFile;
    private volatile long storedTrackRevision = -1;
    private String storedMobileRevision = "";
    private MobileDelta pendingDelta;
    private long pendingDeltaBase = -1;
    private long legacyRevision = -1;
    private final Object persistLock = new Object();
    private volatile long persistedRevision = -1;
    // Playlist changes advance the public revision but do not invalidate track indexes.
    private volatile long trackRevision;
    final Object fileOperations = new Object();
    private final List<Uri> roots = new ArrayList<>();
    private final java.util.Set<Uri> classicalRoots = new java.util.LinkedHashSet<>();
    private volatile java.util.Set<String> classicalRootStrings = java.util.Collections.emptySet();
    private Map<Long, TidalClient.Track> tracks = new LinkedHashMap<>();
    private final Map<String, List<Long>> playlists = new LinkedHashMap<>();
    private final Object saveLock = new Object();
    // A hot server switch creates a new library. Bound worker count across
    // instances and discard cancelled operations immediately.
    private static final java.util.concurrent.ScheduledThreadPoolExecutor saver =
            new java.util.concurrent.ScheduledThreadPoolExecutor(2, task -> {
                Thread thread = new Thread(task, "local-library-save");
                thread.setPriority(Thread.MIN_PRIORITY);
                thread.setDaemon(true);
                return thread;
            });
    static { saver.setRemoveOnCancelPolicy(true); }
    private java.util.concurrent.ScheduledFuture<?> pendingSave, pendingPrewarm;
    private volatile boolean retired;
    private volatile long revision;
    private volatile boolean hasAnyFolders;
    private volatile boolean initialLoadDone;
    private String mobileRevision = "";

    synchronized String mobileRevision() { return mobileRevision; }

    CloudVersionSearch versionSearch() { return versionSearch; }

    synchronized void setVersionSearch(CloudVersionSearch snapshot) {
        if (mobileDb != null && !retired) versionSearch = snapshot;
    }

    synchronized LinkedHashMap<Long,TidalClient.Track> mobileBase(String expected) throws IOException {
        MobileDelta.check(!expected.isEmpty() && expected.equals(mobileRevision));
        return new LinkedHashMap<>(tracks);
    }

    private final List<Runnable> readyCallbacks = new ArrayList<>();

    LocalLibrary(Context context) {
        this(context, "local_music", true);
    }

    LocalLibrary(Context context, String storePrefix) {
        this(context, storePrefix, true);
    }

    LocalLibrary(Context context, String storePrefix, boolean blockUntilLoaded) {
        this.context = context.getApplicationContext();
        storage = this.context.getSharedPreferences(storePrefix, Context.MODE_PRIVATE);
        storeFile = new java.io.File(this.context.getFilesDir(), storePrefix + ".json");
        binFile = new java.io.File(this.context.getFilesDir(), storePrefix + ".bin");
        deltaFile = new java.io.File(this.context.getFilesDir(), storePrefix + ".delta");
        mobileDb = blockUntilLoaded ? null : new MobileSqlite(this.context, storePrefix);
        recoveryFile = new java.io.File(this.context.getFilesDir(), storePrefix + ".recovery");
        revision = storage.getLong("revision", storeFile.exists() ? storeFile.lastModified() : 1L);
        hasAnyFolders = storage.getBoolean("has_folders", storeFile.exists() || binFile.exists());
        if (blockUntilLoaded) {
            java.util.concurrent.CountDownLatch lockAcquired = new java.util.concurrent.CountDownLatch(1);
            new Thread(() -> {
                synchronized (LocalLibrary.this) {
                    lockAcquired.countDown();
                    loadInitialLocked();
                }
                cachedPopularList();
                notifyReady();
                scheduleSearchPrewarm(2000);
            }, "local-library-load").start();
            try {
                lockAcquired.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        } else {
            new Thread(() -> {
                loadInitialUnlocked();
                if (retired) return;
                cachedPopularList();
                notifyReady();
                scheduleSearchMaintenance();
            }, "media-server-cache-load").start();
        }
    }

    // Low-priority work never holds persistLock. A pending save changes revision
    // before taking the writer, so an upgrade can yield and resume after commit.
    private void scheduleSearchMaintenance() {
        if (retired || !mobileDb.needsSearchIndex() || storedTrackRevision < 0) return;
        long expected = revision;
        synchronized (saveLock) {
            if (retired) return;
            if (pendingPrewarm != null) pendingPrewarm.cancel(false);
            pendingPrewarm = saver.schedule(() -> {
                List<TidalClient.Track> snapshot;
                String version;
                synchronized (this) {
                    if (retired || revision != expected || persistedRevision != expected
                            || storedTrackRevision != trackRevision) return;
                    snapshot = new ArrayList<>(tracks.values());
                    version = mobileRevision;
                }
                mobileDb.prepareSearchIndex(snapshot, version, () -> retired || revision != expected);
            }, 100, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    boolean isReady() {
        return initialLoadDone;
    }

    private void rebuildClassicalRootStringsLocked() {
        if (classicalRoots.isEmpty()) {
            classicalRootStrings = java.util.Collections.emptySet();
            return;
        }
        java.util.Set<String> snap = new java.util.LinkedHashSet<>(classicalRoots.size());
        for (Uri u : classicalRoots) snap.add(u.toString());
        classicalRootStrings = java.util.Collections.unmodifiableSet(snap);
    }

    private void loadInitialUnlocked() {
        Map<Long, TidalClient.Track> loadedTracks = new LinkedHashMap<>();
        Map<String, List<Long>> loadedPlaylists = new LinkedHashMap<>();
        String[] loadedRevision = {""};
        // A recovery snapshot exists only when a SQLite transaction could not be
        // committed. Never prefer an older, still readable DB to those newer edits.
        if (recoveryFile.exists() && loadBinaryFile(recoveryFile, loadedTracks, loadedPlaylists, null, null, loadedRevision)) {
            publishMirror(loadedTracks, loadedPlaylists, loadedRevision[0], false);
            return;
        }
        if (retired) return;
        loadedTracks.clear();
        loadedPlaylists.clear();
        if (mobileDb.load(loadedTracks, loadedPlaylists, loadedRevision)) {
            publishMirror(loadedTracks, loadedPlaylists, loadedRevision[0], true);
            return; // An empty committed library is authoritative too.
        }
        if (retired) return;
        loadedRevision[0] = "";
        boolean loadedFromBin = false;
        if (binFile.exists() && (!storeFile.exists() || binFile.lastModified() >= storeFile.lastModified())) {
            loadedFromBin = loadBinaryCache(loadedTracks, loadedPlaylists, null, null, loadedRevision);
        }
        if (retired) return;
        if (!loadedFromBin) {
            loadedTracks.clear();
            loadedPlaylists.clear();
            try {
                if (!storeFile.exists()) return;
                JSONObject root = new JSONObject(readUtf8(storeFile));
                JSONArray saved = root.getJSONArray("tracks");
                JSONObject lists = root.optJSONObject("playlists");
                JSONArray descArray = root.optJSONArray("descriptions");
                String[] sharedDescriptions = null;
                if (descArray != null) {
                    sharedDescriptions = new String[descArray.length()];
                    for (int i = 0; i < sharedDescriptions.length; i++) {
                        sharedDescriptions[i] = descArray.optString(i, "");
                    }
                }
                if (saved != null) {
                    for (int i = 0; i < saved.length(); i++) {
                        if (retired) return;
                        JSONObject obj = saved.getJSONObject(i);
                        if (obj.has("desc_ref")) {
                            int ref = obj.optInt("desc_ref", -1);
                            obj.remove("desc_ref");
                            if (sharedDescriptions != null && ref >= 0 && ref < sharedDescriptions.length
                                    && !sharedDescriptions[ref].isEmpty()) {
                                obj.put("description", sharedDescriptions[ref]);
                            }
                        }
                        TidalClient.Track track = new TidalClient.Track(obj);
                        if (track.isLocal() || track.isWebdav()) loadedTracks.put(track.id, track);
                    }
                }
                if (lists != null) {
                    java.util.Iterator<String> names = lists.keys();
                    while (names.hasNext()) {
                        String name = names.next();
                        JSONArray ids = lists.getJSONArray(name);
                        List<Long> items = new ArrayList<>();
                        for (int i = 0; i < ids.length(); i++) {
                            long id = ids.getLong(i);
                            if (loadedTracks.containsKey(id)) items.add(id);
                        }
                        loadedPlaylists.put(name, items);
                    }
                }
                loadedRevision[0] = root.optString("mobileRevision","");
            } catch (Exception malformed) {
                // Never declare a partially decoded legacy catalogue migrated.
                return;
            }
        }
        if (retired) return;
        // A newer checkpoint, including one created by an older app build,
        // supersedes any leftover patch even if the catalog revision matches.
        long checkpointTime = (loadedFromBin ? binFile : storeFile).lastModified();
        MobileCache restored = deltaFile.lastModified() >= checkpointTime
                ? MobileCache.restore(deltaFile, loadedRevision[0], loadedTracks, loadedPlaylists)
                : MobileCache.checkpoint(loadedRevision[0]);
        synchronized (this) {
            legacyRevision = revision;
            publishMirror(loadedTracks, loadedPlaylists,
                    restored == null ? loadedRevision[0] : restored.revision, false);
        }
    }

    private synchronized void publishMirror(Map<Long,TidalClient.Track> loaded,
            Map<String,List<Long>> lists, String savedRevision, boolean fromDatabase) {
        if (retired || !tracks.isEmpty() || initialLoadDone) return;
        tracks = loaded;
        playlists.putAll(lists);
        mobileRevision = savedRevision;
        trackRevision++;
        if (fromDatabase) {
            persistedRevision = revision;
            storedTrackRevision = trackRevision;
            storedMobileRevision = savedRevision;
        } else {
            // Hand the original in-memory snapshot to the UI immediately. An incoming
            // refresh or a like can coalesce with this first transaction. Keep every
            // legacy file intact until and after successful import.
            synchronized (saveLock) {
                pendingSave = saver.schedule(this::persistSnapshot, 0, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    // Registering UI callbacks must never wait for the library file being decoded.
    void whenReady(Runnable callback) {
        synchronized (readyCallbacks) {
            if (retired) return;
            if (!initialLoadDone) {
                readyCallbacks.add(callback);
                return;
            }
        }
        callback.run();
    }

    private void notifyReady() {
        List<Runnable> callbacks;
        synchronized (readyCallbacks) {
            initialLoadDone = true;
            callbacks = new ArrayList<>(readyCallbacks);
            readyCallbacks.clear();
        }
        for (Runnable callback : callbacks) callback.run();
    }

    boolean hasFoldersFast() {
        return initialLoadDone ? hasFolders() : hasAnyFolders;
    }

    private void loadInitialLocked() {
        if (binFile.exists() && (!storeFile.exists() || binFile.lastModified() >= storeFile.lastModified())) {
            List<Uri> binRoots = new ArrayList<>();
            java.util.Set<Uri> binClassical = new java.util.LinkedHashSet<>();
            Map<Long, TidalClient.Track> binTracks = new LinkedHashMap<>();
            Map<String, List<Long>> binPlaylists = new LinkedHashMap<>();
            if (loadBinaryCache(binTracks, binPlaylists, binRoots, binClassical, null)) {
                roots.addAll(binRoots);
                classicalRoots.addAll(binClassical);
                rebuildClassicalRootStringsLocked();
                hasAnyFolders = !roots.isEmpty();
                tracks.putAll(binTracks);
                playlists.putAll(binPlaylists);
                return;
            }
        }
        boolean fromLegacy = false;
        boolean needsDescriptionCompaction = false;
        try {
            JSONArray folders;
            JSONArray saved;
            JSONObject lists;
            String[] sharedDescriptions = null;
            JSONArray classicalFolders = null;
            if (storeFile.exists()) {
                JSONObject root = new JSONObject(readUtf8(storeFile));
                folders = root.optJSONArray("folders");
                classicalFolders = root.optJSONArray("classical_folders");
                saved = root.optJSONArray("tracks");
                lists = root.optJSONObject("playlists");
                JSONArray descArray = root.optJSONArray("descriptions");
                if (descArray != null) {
                    sharedDescriptions = new String[descArray.length()];
                    for (int i = 0; i < sharedDescriptions.length; i++) {
                        sharedDescriptions[i] = descArray.optString(i, "");
                    }
                }
                if (folders == null) folders = new JSONArray();
                if (saved == null) saved = new JSONArray();
                if (lists == null) lists = new JSONObject();
            } else {
                fromLegacy = storage.contains("tracks") || storage.contains("folders") || storage.contains("playlists");
                folders = new JSONArray(storage.getString("folders", "[]"));
                saved = new JSONArray(storage.getString("tracks", "[]"));
                lists = new JSONObject(storage.getString("playlists", "{}"));
            }
            for (int i = 0; i < folders.length(); i++) roots.add(Uri.parse(folders.getString(i)));
            if (classicalFolders != null) {
                for (int i = 0; i < classicalFolders.length(); i++) {
                    Uri u = Uri.parse(classicalFolders.getString(i));
                    if (roots.contains(u)) {
                        classicalRoots.add(u);
                    }
                }
            } else {
                // Auto-migrate existing Classical folders into the standalone Classical source on first upgrade.
                for (Uri u : roots) {
                    if (ClassicalMeta.isClassicalPath(u.toString())) {
                        classicalRoots.add(u);
                    }
                }
                if (!classicalRoots.isEmpty()) fromLegacy = true;
            }
            rebuildClassicalRootStringsLocked();
            hasAnyFolders = !roots.isEmpty();
            Map<String, String> inlineDedup = new HashMap<>();
            for (int i = 0; i < saved.length(); i++) {
                JSONObject obj = saved.getJSONObject(i);
                if (obj.has("desc_ref")) {
                    int ref = obj.optInt("desc_ref", -1);
                    obj.remove("desc_ref");
                    if (sharedDescriptions != null && ref >= 0 && ref < sharedDescriptions.length
                            && !sharedDescriptions[ref].isEmpty()) {
                        obj.put("description", sharedDescriptions[ref]);
                    }
                } else if (obj.has("description")) {
                    String desc = obj.optString("description");
                    if (!desc.isEmpty()) {
                        String canonical = inlineDedup.get(desc);
                        if (canonical == null) inlineDedup.put(desc, desc);
                        else obj.put("description", canonical);
                        needsDescriptionCompaction = true;
                    }
                }
                TidalClient.Track track = new TidalClient.Track(obj);
                if (track.isLocal() || track.isWebdav()) tracks.put(track.id, track);
            }
            java.util.Iterator<String> names = lists.keys();
            while (names.hasNext()) {
                String name = names.next();
                JSONArray ids = lists.getJSONArray(name);
                List<Long> items = new ArrayList<>();
                for (int i = 0; i < ids.length(); i++) {
                    long id = ids.getLong(i);
                    if (tracks.containsKey(id)) items.add(id);
                }
                playlists.put(name, items);
            }
        } catch (Exception ignored) {
            // Keep records read successfully before an incompatible entry.
        }
        if (fromLegacy) scheduleSave(0);
        else if (needsDescriptionCompaction || !binFile.exists()) scheduleSave(1500);
    }

    static final class LocalGroup {
        final String key;
        final String label;
        final String detail;
        final int category;
        final List<TidalClient.Track> members = new ArrayList<>();
        // Groups are rebuilt on a track revision, so these keys cannot cross an edit.
        private volatile String searchKey;

        // Only groups opened through a field-qualified search carry a scope.
        final String searchScope;
        final LocalGroup searchArtist;

        LocalGroup(String key, String label, String detail, int category) {
            this(key, label, detail, category, "", null);
        }

        LocalGroup(String key, String label, String detail, int category, String searchScope, LocalGroup searchArtist) {
            this.searchScope = searchScope;
            this.searchArtist = searchArtist;
            this.key = key;
            this.label = label;
            this.detail = detail;
            this.category = category;
        }
    }

    static LocalGroup groupFor(TidalClient.Track track, int category) {
        if (category == 3 || category == 4) return groupsFor(track, category).get(0);
        String albumArtist = track.payload.optString("album_artist");
        String label;
        String detail = "";
        switch (category) {
            case 1:
                String rawAlbum = track.album == null ? "" : track.album.trim();
                if (!rawAlbum.isEmpty()) {
                    detail = !albumArtist.isEmpty() ? albumArtist : (track.artist == null ? "" : track.artist);
                    return new LocalGroup((rawAlbum + "\u0000").toLowerCase(Locale.ROOT), rawAlbum, detail, category);
                }
                label = "未知专辑";
                detail = !albumArtist.isEmpty() ? albumArtist : (track.artist == null ? "" : track.artist);
                break;
            case 5: label = unknown(track.payload.optString("genre"), "未知流派"); break;
            default: label = unknown(track.payload.optString("year"), "未知年份"); break;
        }
        return new LocalGroup((label + "\u0000" + detail).toLowerCase(Locale.ROOT), label, detail, category);
    }

    static String trackGenre(TidalClient.Track track) {
        if (track == null || track.payload == null) return "";
        return track.payload.optString("genre", "").trim();
    }

    static String trackCountry(TidalClient.Track track) {
        if (track == null || track.payload == null) return "";
        String explicit = track.payload.optString("country", "").trim();
        if (!explicit.isEmpty()) return explicit;
        String genre = trackGenre(track).toLowerCase(Locale.ROOT);
        if (genre.contains("华语") || genre.contains("国语") || genre.contains("粤语") || genre.contains("民乐")) return "华语/中国";
        if (genre.contains("日本") || genre.contains("日系") || genre.contains("j-pop") || genre.contains("anime")) return "日本";
        if (genre.contains("韩国") || genre.contains("k-pop")) return "韩国";
        String hay = (track.payload.optString("album_artist", "") + " " + track.artist + " " + track.album + " " + track.title);
        boolean hasHan = false, hasLatin = false;
        for (int i = 0; i < hay.length(); i++) {
            char ch = hay.charAt(i);
            if ((ch >= '\u3040' && ch <= '\u30ff')) return "日本";
            if ((ch >= '\uac00' && ch <= '\ud7af')) return "韩国";
            if ((ch >= '\u4e00' && ch <= '\u9fff')) hasHan = true;
            else if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) hasLatin = true;
        }
        if (hasHan) return "华语/中国";
        if (hasLatin) return "欧美/国际";
        return "";
    }

    private static final java.util.regex.Pattern YEAR_PATTERN = java.util.regex.Pattern.compile("(19|20)\\d{2}");

    static String trackDecade(TidalClient.Track track) {
        if (track == null || track.payload == null) return "";
        String yr = track.payload.optString("year", "").trim();
        java.util.regex.Matcher m = YEAR_PATTERN.matcher(yr);
        if (!m.find()) return "";
        int y = Integer.parseInt(m.group());
        return y < 1970 ? "1960s及以前" : ((y / 10) * 10) + "s";
    }

    static String dominantField(List<TidalClient.Track> members, String field) {
        if (members == null || members.isEmpty()) return "";
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, String> labels = new HashMap<>();
        for (TidalClient.Track t : members) {
            String v = "genre".equals(field) ? trackGenre(t)
                    : "country".equals(field) ? trackCountry(t)
                    : t.payload.optString(field, "").trim();
            if (v.isEmpty()) continue;
            String k = v.toLowerCase(Locale.ROOT);
            counts.put(k, counts.getOrDefault(k, 0) + 1);
            if (!labels.containsKey(k)) labels.put(k, v);
        }
        String bestK = "";
        int bestN = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestN) {
                bestN = e.getValue();
                bestK = e.getKey();
            }
        }
        return bestK.isEmpty() ? "" : labels.get(bestK);
    }

    /**
     * Every group a track belongs to. Artists (3) and album artists (4) give one group per credited
     * name, so "Kathryn Stott~Yo-Yo Ma" is listed under both, next to Yo-Yo Ma's solo albums.
     */
    static List<LocalGroup> groupsFor(TidalClient.Track track, int category) {
        if (category != 3 && category != 4) return java.util.Collections.singletonList(groupFor(track, category));
        String credit = category == 3 ? track.artist : track.payload.optString("album_artist");
        List<String> names = splitArtists(credit);
        if (names.isEmpty()) names = java.util.Collections.singletonList(category == 3 ? "未知艺人" : "未知专辑艺人");
        List<LocalGroup> groups = new ArrayList<>();
        for (String name : names) groups.add(new LocalGroup(nameKey(name) + "\u0000", name, "", category));
        return groups;
    }

    /** Whether a track belongs to the group with this key (any of its credited artists). */
    static boolean inGroup(TidalClient.Track track, String key, int category) {
        for (LocalGroup group : groupsFor(track, category)) if (group.key.equals(key)) return true;
        return false;
    }

    /** Separators that always mean several artists; "&" and a bare "/" (AC/DC) are left alone. */
    private static final java.util.regex.Pattern ARTIST_SEPARATOR = java.util.regex.Pattern.compile(
            "\\s*(?:~|;|；|、|\\s/\\s|\\s+(?:feat\\.?|ft\\.|featuring)\\s+)\\s*", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern CJK = java.util.regex.Pattern.compile("[\\u4e00-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]");

    /**
     * Individual names in an artist credit: "A~B", "A; B", "A / B", "A feat. B", and "A, B" when the
     * names are Chinese, Japanese or Korean (Western band names such as "Earth, Wind & Fire" keep their comma).
     */
    static List<String> splitArtists(String credit) {
        List<String> names = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (credit == null || credit.trim().isEmpty()) return names;
        for (String part : ARTIST_SEPARATOR.split(credit.trim())) {
            String[] pieces = CJK.matcher(part).find() ? part.split("\\s*[,，]\\s*") : new String[] {part};
            for (String piece : pieces) {
                String name = piece.trim().replaceAll("\\s+", " ");
                if (!name.isEmpty() && seen.add(nameKey(name))) names.add(name);
            }
        }
        return names;
    }

    /** Matching key for a name: full-width folded, spaces collapsed, case ignored (fast ASCII path). */
    static String nameKey(String name) {
        if (name == null || name.isEmpty()) return "";
        boolean nonAscii = false;
        boolean multiSpace = false;
        boolean prevSpace = true;
        int len = name.length();
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c >= 128) { nonAscii = true; break; }
            boolean sp = c <= ' ';
            if (sp && prevSpace) multiSpace = true;
            prevSpace = sp;
        }
        if (!nonAscii && !multiSpace) {
            return name.trim().toLowerCase(Locale.ROOT);
        }
        String base = nonAscii ? java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC) : name;
        return base.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String unknown(String value, String fallback) {
        return value.isEmpty() ? fallback : value;
    }

    private static final class SearchEntry {
        final TidalClient.Track track;
        final boolean classical;
        final String key;

        SearchEntry(TidalClient.Track track, boolean classical, String key) {
            this.track = track;
            this.classical = classical;
            this.key = key;
        }
    }

    private volatile long searchSnapshotRev = -1;
    private volatile SearchEntry[] searchSnapshot;
    private volatile boolean searchPrewarming;
    private long derivedCacheRevision = -1;
    private final Map<Integer, GroupIndex> cachedGroupsByCategory = new HashMap<>();
    private final Map<String, List<TidalClient.Track>> cachedRemoteSorted = new HashMap<>();

    private static final class GroupIndex {
        final List<LocalGroup> sorted;
        final Map<String, LocalGroup> byKey;

        GroupIndex(List<LocalGroup> sorted, Map<String, LocalGroup> byKey) {
            this.sorted = sorted;
            this.byKey = byKey;
        }
    }

    private List<TidalClient.Track> cachedPopularTracks;

    private void ensureDerivedCachesFreshLocked() {
        long currentRev = trackRevision;
        if (derivedCacheRevision != currentRev) {
            cachedGroupsByCategory.clear();
            cachedRemoteSorted.clear();
            cachedPopularTracks = null;
            derivedCacheRevision = currentRev;
        }
    }

    List<LocalGroup> cachedGroups(int category) {
        return groupIndex(category, false).sorted;
    }

    List<LocalGroup> cachedPopularGroups(int category) {
        return groupIndex(category, true).sorted;
    }

    List<LocalGroup> searchPopularGroups(int category, String query) {
        if (retired || Thread.currentThread().isInterrupted()) return new ArrayList<>();
        return matchingGroups(cachedPopularGroups(category), query);
    }

    static List<LocalGroup> matchingGroups(List<LocalGroup> groups, String query) {
        String norm = normalizeSearchText(query == null ? "" : query.trim());
        if (norm.isEmpty()) return new ArrayList<>(groups);
        String[] tokens = norm.split("\\s+");
        List<LocalGroup> matches = new ArrayList<>();
        for (LocalGroup group : groups) {
            if (Thread.currentThread().isInterrupted()) break;
            String key = group.searchKey;
            if (key == null) {
                StringBuilder text = new StringBuilder(group.label);
                appendField(text, group.detail);
                String supplied = "";
                if (!group.members.isEmpty()) {
                    TidalClient.Track first = group.members.get(0);
                    if (group.category == 1) appendField(text, first.rawOrigAlbum());
                    if (group.category == 1 || group.category == 3) appendField(text, first.rawOrigArtist());
                    supplied = first.payload.optString("pinyin");
                    appendField(text, supplied);
                }
                key = supplied.isEmpty() ? searchLabel(text.toString()) : normalizeSearchText(text.toString());
                group.searchKey = key;
            }
            if (matchesAllTokens(key, tokens)) matches.add(group);
        }
        return matches;
    }

    static String searchLabel(String text) {
        return SearchPinyin.expand(normalizeSearchText(text));
    }

    private GroupIndex groupIndex(int category, boolean excludeClassical) {
        int cacheKey = excludeClassical ? category + 100 : category;
        long snapshotRevision;
        List<TidalClient.Track> snapshot;
        synchronized (this) {
            ensureDerivedCachesFreshLocked();
            GroupIndex existing = cachedGroupsByCategory.get(cacheKey);
            if (existing != null) return existing;
            snapshotRevision = derivedCacheRevision;
            if (excludeClassical && cachedPopularTracks != null) {
                snapshot = cachedPopularTracks;
                excludeClassical = false;
            } else {
                snapshot = new ArrayList<>(tracks.values());
            }
        }
        Map<String, LocalGroup> grouped = new LinkedHashMap<>();
        // Adjacent album tracks usually repeat the same artist credit. Reuse the
        // resolved groups, avoiding the split/regex/normalization work per song.
        String lastCredit = null;
        List<LocalGroup> lastGroups = new ArrayList<>();
        for (TidalClient.Track track : snapshot) {
            if (retired || Thread.currentThread().isInterrupted()) {
                return new GroupIndex(java.util.Collections.emptyList(), java.util.Collections.emptyMap());
            }
            if (excludeClassical && isClassicalTrack(track)) continue;
            String credit = category == 3 ? track.artist : category == 4 ? track.payload.optString("album_artist")
                    : category == 1 && !track.album.trim().isEmpty() ? track.album : null;
            if (credit == null || !credit.equals(lastCredit)) {
                lastCredit = credit;
                lastGroups.clear();
                for (LocalGroup candidate : groupsFor(track, category)) {
                    LocalGroup group = grouped.get(candidate.key);
                    if (group == null) {
                        group = candidate;
                        grouped.put(group.key, group);
                    }
                    lastGroups.add(group);
                }
            }
            for (LocalGroup group : lastGroups) group.members.add(track);
        }
        List<LocalGroup> sorted = new ArrayList<>(grouped.values());
        java.text.Collator collator = java.text.Collator.getInstance();
        Map<LocalGroup, java.text.CollationKey> labelKeys = new java.util.IdentityHashMap<>(sorted.size());
        Map<LocalGroup, java.text.CollationKey> detailKeys = new java.util.IdentityHashMap<>(sorted.size());
        for (LocalGroup group : sorted) {
            labelKeys.put(group, collator.getCollationKey(group.label));
            detailKeys.put(group, collator.getCollationKey(group.detail));
        }
        java.util.Collections.sort(sorted, (a, b) -> {
            if (category == 6) {
                int yearOrder = Integer.compare(parseGroupYear(b.label), parseGroupYear(a.label));
                if (yearOrder != 0) return yearOrder;
            }
            int labelOrder = labelKeys.get(a).compareTo(labelKeys.get(b));
            return labelOrder != 0 ? labelOrder : detailKeys.get(a).compareTo(detailKeys.get(b));
        });
        GroupIndex index = new GroupIndex(sorted, grouped);
        synchronized (this) {
            // A scan or download can revise the library while the snapshot is being grouped.
            if (trackRevision != snapshotRevision) return index;
            GroupIndex existing = cachedGroupsByCategory.get(cacheKey);
            if (existing != null) return existing;
            cachedGroupsByCategory.put(cacheKey, index);
            return index;
        }
    }

    List<TidalClient.Track> cachedGroupMembers(int category, String groupKey) {
        return lookupMembers(groupIndex(category, false).byKey, groupKey);
    }

    List<TidalClient.Track> cachedPopularGroupMembers(int category, String groupKey) {
        List<TidalClient.Track> pop = lookupMembers(groupIndex(category, true).byKey, groupKey);
        return !pop.isEmpty() ? pop : cachedGroupMembers(category, groupKey);
    }

    private static List<TidalClient.Track> lookupMembers(Map<String, LocalGroup> lookup, String groupKey) {
        LocalGroup found = lookup.get(groupKey);
        if (found == null && groupKey != null) found = lookup.get(groupKey.toLowerCase(Locale.ROOT));
        return found == null ? new ArrayList<>() : new ArrayList<>(found.members);
    }

    synchronized List<TidalClient.Track> cachedRemoteSortedTracks(String sort) {
        return cachedRemoteSortedTracks(sort, false);
    }

    synchronized List<TidalClient.Track> cachedRemotePopularSortedTracks(String sort) {
        return cachedRemoteSortedTracks(sort, true);
    }

    private synchronized List<TidalClient.Track> cachedRemoteSortedTracks(String sort, boolean excludeClassical) {
        ensureDerivedCachesFreshLocked();
        String norm = sort == null || sort.isEmpty() ? "added" : sort;
        String key = excludeClassical ? "pop:" + norm : norm;
        List<TidalClient.Track> existing = cachedRemoteSorted.get(key);
        if (existing != null) return existing;
        List<TidalClient.Track> list = excludeClassical ? new ArrayList<>(cachedPopularList()) : new ArrayList<>(tracks.values());
        if (!"added".equals(norm)) {
            java.text.Collator collator = java.text.Collator.getInstance();
            Map<TidalClient.Track, java.text.CollationKey> primary = new java.util.IdentityHashMap<>(list.size());
            Map<TidalClient.Track, java.text.CollationKey> secondary = new java.util.IdentityHashMap<>(list.size());
            for (TidalClient.Track t : list) {
                String mainField = "artist".equals(norm) ? t.artist : "album".equals(norm) ? t.album : t.title;
                primary.put(t, collator.getCollationKey(mainField == null ? "" : mainField));
                secondary.put(t, collator.getCollationKey(t.title == null ? "" : t.title));
            }
            java.util.Collections.sort(list, (left, right) -> {
                int cmp = primary.get(left).compareTo(primary.get(right));
                return cmp != 0 ? cmp : secondary.get(left).compareTo(secondary.get(right));
            });
        }
        cachedRemoteSorted.put(key, list);
        return list;
    }

    private static int parseGroupYear(String label) {
        try {
            return Integer.parseInt(label.trim());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Fast search normalization: pure ASCII skips ICU/Normalizer completely; Han only runs T->S; Latin accents & full-width chars fold via NFKD without regex. */
    static String normalizeSearchText(String text) {
        if (text == null || text.isEmpty()) return "";
        boolean hasNonAscii = false;
        boolean hasHan = false;
        boolean hasFoldable = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c >= 128) {
                hasNonAscii = true;
                if (c >= 0x3400 && c <= 0x9FFF) hasHan = true;
                else if ((c >= 0x00C0 && c <= 0x024F) || (c >= 0x1E00 && c <= 0x1EFF) || (c >= 0xFF00 && c <= 0xFFEF)) {
                    hasFoldable = true;
                }
            }
        }
        if (!hasNonAscii) return text.toLowerCase(Locale.ROOT);
        String s = hasHan ? LyricsFill.simplified(text) : text;
        if (!hasFoldable) return s.toLowerCase(Locale.ROOT);
        String nfkd = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKD);
        StringBuilder sb = new StringBuilder(nfkd.length());
        for (int i = 0; i < nfkd.length(); i++) {
            char c = nfkd.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    // Avoid transliterating generated labels such as 欧美/国际 for every Latin title.
    static boolean needsPinyin(TidalClient.Track track) {
        return android.os.Build.VERSION.SDK_INT >= 29 && track.payload.optString("pinyin").isEmpty()
                && (SearchPinyin.hasHan(track.title) || SearchPinyin.hasHan(track.artist)
                || SearchPinyin.hasHan(track.album) || SearchPinyin.hasHan(track.payload.optString("album_artist"))
                || SearchPinyin.hasHan(track.rawOrigTitle()) || SearchPinyin.hasHan(track.rawOrigArtist())
                || SearchPinyin.hasHan(track.rawOrigAlbum()) || SearchPinyin.hasHan(track.payload.optString("composer")));
    }

    static String mobileSearchKey(TidalClient.Track track, boolean classical) {
        StringBuilder sb = new StringBuilder(160);
        appendField(sb, track.title);
        appendField(sb, track.artist);
        appendField(sb, track.album);
        appendField(sb, track.payload.optString("album_artist"));
        if (classical) {
            appendField(sb, track.payload.optString("composer"));
            appendField(sb, ClassicalMeta.parse(track).composer);
            appendField(sb, track.payload.optString("work"));
            appendField(sb, track.payload.optString("part"));
            appendField(sb, track.payload.optString("conductor"));
            appendField(sb, track.payload.optString("ensemble"));
        } else {
            appendField(sb, track.payload.optString("composer"));
        }
        appendField(sb, trackGenre(track));
        appendField(sb, trackCountry(track));
        appendField(sb, track.payload.optString("year"));
        appendField(sb, trackDecade(track));
        appendField(sb, track.payload.optString("orig_title"));
        appendField(sb, track.payload.optString("orig_artist"));
        appendField(sb, track.payload.optString("orig_album"));
        appendField(sb, track.payload.optString("orig_names"));
        String supplied = track.payload.optString("pinyin");
        appendField(sb, supplied);
        return needsPinyin(track) ? searchLabel(sb.toString()) : normalizeSearchText(sb.toString());
    }

    private static void appendField(StringBuilder sb, String value) {
        if (value != null && !value.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(value);
        }
    }

    private SearchEntry[] getOrBuildSearchSnapshot() {
        long curRev = trackRevision;
        SearchEntry[] snap = searchSnapshot;
        if (snap != null && searchSnapshotRev == curRev) return snap;
        List<TidalClient.Track> all;
        SearchEntry[] previous;
        synchronized (this) {
            curRev = trackRevision;
            if (searchSnapshot != null && searchSnapshotRev == curRev) return searchSnapshot;
            all = new ArrayList<>(tracks.values());
            previous = mobileDb != null ? searchSnapshot : null;
        }
        // Validated deltas preserve the actual Track objects for unchanged songs.
        // Reuse their costly normalized search text across inserts and reordering.
        java.util.IdentityHashMap<TidalClient.Track, SearchEntry> reusable = null;
        if (previous != null) {
            reusable = new java.util.IdentityHashMap<>(previous.length);
            for (SearchEntry entry : previous) reusable.put(entry.track, entry);
        }
        SearchEntry[] built = new SearchEntry[all.size()];
        for (int i = 0; i < all.size(); i++) {
            if (retired || Thread.currentThread().isInterrupted()) return new SearchEntry[0];
            TidalClient.Track t = all.get(i);
            SearchEntry cached = reusable == null ? null : reusable.get(t);
            if (cached != null) {
                built[i] = cached;
            } else {
                boolean cls = isClassicalTrack(t);
                built[i] = new SearchEntry(t, cls, mobileSearchKey(t, cls));
            }
        }
        synchronized (this) {
            if (trackRevision == curRev) {
                lastIndex = lastMatches = null;
                searchSnapshot = built;
                searchSnapshotRev = curRev;
            }
        }
        return built;
    }

    void scheduleSearchPrewarm(long delayMs) {
        if (mobileDb != null) return;
        synchronized (saveLock) {
            if (retired) return;
            if (pendingPrewarm != null) pendingPrewarm.cancel(false);
            pendingPrewarm = saver.schedule(this::prewarmSearchIndexAsync, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    void prewarmSearchIndexAsync() {
        if (retired || searchPrewarming || mobileDb != null) return;
        long curRev = trackRevision;
        if (searchSnapshot != null && searchSnapshotRev == curRev) return;
        searchPrewarming = true;
        Thread t = new Thread(() -> {
            try {
                getOrBuildSearchSnapshot();
            } finally {
                searchPrewarming = false;
            }
        }, "library-search-prewarm");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    List<TidalClient.Track> search(String filter, String playlist) {
        String query = normalizeSearchText(filter == null ? "" : filter.trim());
        if (playlist != null) {
            List<TidalClient.Track> plTracks = new ArrayList<>();
            synchronized (this) {
                List<Long> ids = playlists.get(playlist);
                if (ids != null) {
                    for (Long id : ids) {
                        TidalClient.Track track = tracks.get(id);
                        if (track != null) plTracks.add(track);
                    }
                }
            }
            if (query.isEmpty()) return plTracks;
            String[] tokens = query.split("\\s+");
            List<TidalClient.Track> out = new ArrayList<>();
            for (TidalClient.Track track : plTracks) {
                String key = mobileSearchKey(track, isClassicalTrack(track));
                if (matchesAllTokens(key, tokens)) out.add(track);
            }
            return out;
        }
        if (query.isEmpty()) {
            synchronized (this) {
                return new ArrayList<>(tracks.values());
            }
        }
        return matchingTracks(query, false);
    }

    // A longer normalized prefix can only narrow the previous set, even across word breaks.
    private SearchEntry[] lastIndex, lastMatches;
    private String lastQuery = "";

    private static final class LastSearch {
        final long version;
        final boolean popular;
        final String term;
        final List<Long> ids;
        LastSearch(long version, boolean popular, String term, List<Long> ids) {
            this.version = version;
            this.popular = popular;
            this.term = term;
            this.ids = ids;
        }
    }
    private volatile LastSearch lastSqlSearch;

    private List<TidalClient.Track> matchingTracks(String query, boolean popularOnly) {
        // Library search runs on a worker. If the mirror has uncommitted edits or
        // changes mid-query, the live objects are the source of truth.
        if (mobileDb != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            long expected = trackRevision;
            if (expected == storedTrackRevision && !retired) {
                LastSearch last = lastSqlSearch;
                List<Long> narrowed = last != null && last.version == expected && last.popular == popularOnly
                        && query.startsWith(last.term) ? last.ids : null;
                List<Long> ids = narrowed != null && query.equals(last.term) ? narrowed
                        : mobileDb.matchingIds(query.split("\\s+"), popularOnly, mobileRevision(), narrowed);
                if (ids != null) {
                    synchronized (this) {
                        if (trackRevision == expected && !retired) {
                            List<TidalClient.Track> results = new ArrayList<>(ids.size());
                            for (long id : ids) {
                                TidalClient.Track track = tracks.get(id);
                                if (track != null) results.add(track);
                            }
                            if (results.size() == ids.size()) {
                                lastSqlSearch = ids.size() <= 128 && query.length() <= 256
                                        ? new LastSearch(expected, popularOnly, query, ids) : null;
                                return results;
                            }
                        }
                    }
                }
            }
        }
        if (retired || Thread.currentThread().isInterrupted()) return new ArrayList<>();
        SearchEntry[] index = getOrBuildSearchSnapshot();
        SearchEntry[] candidates = index;
        String previous = "";
        synchronized (this) {
            if (index == lastIndex && query.startsWith(lastQuery)) {
                candidates = lastMatches;
                previous = lastQuery;
            }
        }
        if (!query.equals(previous)) {
            String[] tokens = query.split("\\s+");
            List<SearchEntry> matches = new ArrayList<>();
            for (SearchEntry entry : candidates)
                if (matchesAllTokens(entry.key, tokens)) matches.add(entry);
            candidates = matches.toArray(new SearchEntry[0]);
            synchronized (this) {
                if (index == searchSnapshot) {
                    lastIndex = index;
                    lastMatches = candidates;
                    lastQuery = query;
                }
            }
        }
        List<TidalClient.Track> out = new ArrayList<>(candidates.length);
        for (SearchEntry entry : candidates)
            if (!popularOnly || !entry.classical) out.add(entry.track);
        return out;
    }

    private static boolean matchesAllTokens(String key, String[] tokens) {
        for (String tok : tokens) {
            if (!tok.isEmpty() && !key.contains(tok)) return false;
        }
        return true;
    }

    List<TidalClient.Track> searchPopular(String filter) {
        if (filter == null || filter.trim().isEmpty()) {
            return new ArrayList<>(cachedPopularList());
        }
        String query = normalizeSearchText(filter.trim());
        if (query.isEmpty()) return new ArrayList<>(cachedPopularList());
        return matchingTracks(query, true);
    }

    int popularSize() {
        return cachedPopularList().size();
    }

    int classicalSize() {
        return Math.max(0, size() - popularSize());
    }

    static boolean mobileClassical(TidalClient.Track track) {
        return track.payload.has("classical")
                ? track.payload.optBoolean("classical", false) || track.payload.optInt("classical", 0) == 1
                : ClassicalMeta.isClassical(track);
    }

    boolean isClassicalTrack(TidalClient.Track track) {
        if (track == null) return false;
        if (mobileDb != null || track.payload.has("classical")) return mobileClassical(track);
        java.util.Set<String> cRoots = classicalRootStrings;
        if (!cRoots.isEmpty() && track.localRoot != null && !track.localRoot.isEmpty()) {
            return cRoots.contains(track.localRoot);
        }
        return ClassicalMeta.isClassical(track);
    }

    void replaceMediaServerSnapshot(List<TidalClient.Track> items, Map<String, List<Long>> remoteLists, String syncedRevision) {
        replaceMediaServerSnapshot(items, remoteLists, syncedRevision, null);
    }

    void replaceMediaServerSnapshot(List<TidalClient.Track> items, Map<String, List<Long>> remoteLists,
                                    String syncedRevision, MobileDelta patch) {
        boolean tracksChanged = patch == null || !patch.positions.isEmpty()
                || !patch.removed.isEmpty() || patch.order != null;
        Map<Long, TidalClient.Track> replacement = null;
        List<TidalClient.Track> popular = null;
        if (tracksChanged) {
            // Build privately so UI lookups do not wait behind a full map rebuild.
            replacement = new LinkedHashMap<>(items.size() * 4 / 3 + 1);
            popular = new ArrayList<>(items.size());
            for (TidalClient.Track t : items) {
                if (t == null) continue;
                replacement.put(t.id, t);
                if (!isClassicalTrack(t)) popular.add(t);
            }
        }
        synchronized (this) {
            if (retired) return;
            pendingDelta = patch;
            pendingDeltaBase = trackRevision;
            if (tracksChanged) tracks = replacement;
            if (remoteLists == null) {
                // Keep local edits intact; only deletions can invalidate membership.
                if (patch == null || !patch.removed.isEmpty()) {
                    for (List<Long> ids : playlists.values()) ids.removeIf(id -> !tracks.containsKey(id));
                }
            } else {
                // Preserve personal favorites alongside server playlists.
                List<Long> keptLikes = playlists.get("我喜欢的");
                playlists.clear();
                if (keptLikes != null && !keptLikes.isEmpty()) {
                    List<Long> validLikes = new ArrayList<>();
                    for (Long id : keptLikes) if (tracks.containsKey(id)) validLikes.add(id);
                    if (!validLikes.isEmpty()) playlists.put("我喜欢的", validLikes);
                }
                for (Map.Entry<String, List<Long>> entry : remoteLists.entrySet()) {
                    List<Long> valid = new ArrayList<>();
                    for (Long id : entry.getValue()) if (tracks.containsKey(id)) valid.add(id);
                    playlists.put(entry.getKey(), valid);
                }
            }
            mobileRevision = syncedRevision;
            initialLoadDone = true;
            scheduleSave(800, tracksChanged);
            if (tracksChanged) {
                ensureDerivedCachesFreshLocked();
                cachedPopularTracks = popular;
            }
        }
        if (tracksChanged) scheduleSearchPrewarm(1500);
    }

    synchronized List<TidalClient.Track> classicalTracks() {
        List<TidalClient.Track> out = new ArrayList<>();
        for (TidalClient.Track t : tracks.values()) {
            if (isClassicalTrack(t)) out.add(t);
        }
        return out;
    }

    List<TidalClient.Track> popularPreview() {
        return mobileDb == null || retired || initialLoadDone
                ? java.util.Collections.emptyList() : mobileDb.preview();
    }

    /** The underlying list is replaced wholesale when the track revision changes. */
    List<TidalClient.Track> popularView() {
        return java.util.Collections.unmodifiableList(cachedPopularList());
    }

    synchronized LocalGroup playlistPreview(String name) {
        List<Long> ids = playlists.get(name);
        int count = 0;
        TidalClient.Track first = null;
        if (ids != null) {
            for (Long id : ids) {
                TidalClient.Track track = tracks.get(id);
                if (track == null) continue;
                if (first == null) first = track;
                count++;
            }
        }
        LocalGroup group = new LocalGroup(name, name, count + " 首", 2);
        if (first != null) group.members.add(first);
        return group;
    }

    private List<TidalClient.Track> cachedPopularList() {
        long snapshotRevision;
        List<TidalClient.Track> snapshot;
        synchronized (this) {
            ensureDerivedCachesFreshLocked();
            if (cachedPopularTracks != null) return cachedPopularTracks;
            snapshotRevision = derivedCacheRevision;
            snapshot = new ArrayList<>(tracks.values());
        }
        List<TidalClient.Track> filtered = new ArrayList<>(snapshot.size());
        for (TidalClient.Track t : snapshot) {
            if (!isClassicalTrack(t)) filtered.add(t);
        }
        synchronized (this) {
            if (trackRevision == snapshotRevision && cachedPopularTracks == null) {
                cachedPopularTracks = filtered;
            }
            return cachedPopularTracks != null ? cachedPopularTracks : filtered;
        }
    }

    synchronized String importPlaylist(String preferred, List<Long> ids) {
        String base = preferred.trim();
        if (base.isEmpty()) base = "导入歌单";
        if (base.length() > 56) base = base.substring(0, 56);
        String name = base;
        for (int index = 2; playlists.containsKey(name); index++) name = base + " (" + index + ")";
        List<Long> present = new ArrayList<>();
        for (Long id : ids) if (tracks.containsKey(id)) present.add(id);
        playlists.put(name, present);
        scheduleSave(0, false);
        return name;
    }

    synchronized List<String> playlists() { return new ArrayList<>(playlists.keySet()); }

    synchronized Map<String, Integer> playlistSizes() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map.Entry<String, List<Long>> playlist : playlists.entrySet()) {
            int count = 0;
            for (Long id : playlist.getValue()) if (tracks.containsKey(id)) count++;
            counts.put(playlist.getKey(), count);
        }
        return counts;
    }

    synchronized int size() { return tracks.size(); }

    synchronized boolean create(String name) {
        if (name.isEmpty() || name.length() > 64 || playlists.containsKey(name)) return false;
        playlists.put(name, new ArrayList<>());
        scheduleSave(0, false);
        return true;
    }

    synchronized void add(String playlist, TidalClient.Track track) {
        List<Long> items = playlists.get(playlist);
        if (items != null && tracks.containsKey(track.id) && !items.contains(track.id)) {
            items.add(track.id);
            scheduleSave(0, false);
        }
    }

    synchronized boolean liked(long id) {
        List<Long> favorites = playlists.get("我喜欢的");
        return favorites != null && favorites.contains(id);
    }

    synchronized void removeCloudLikes(java.util.Set<Long> ids) {
        List<Long> likes = playlists.get(CloudPlaylists.LIKES);
        if (likes != null && likes.removeAll(ids)) scheduleSave(0, false);
    }

    synchronized void setCloudLike(long id, boolean liked) {
        if (!tracks.containsKey(id) || liked == liked(id)) return;
        if (liked) {
            playlists.computeIfAbsent(CloudPlaylists.LIKES, ignored -> new ArrayList<>()).add(0, id);
            scheduleSave(0, false);
        } else remove(CloudPlaylists.LIKES, id);
    }

    synchronized void toggleLike(TidalClient.Track track) {
        if (!playlists.containsKey("我喜欢的")) playlists.put("我喜欢的", new ArrayList<>());
        boolean nowLiked;
        if (liked(track.id)) {
            remove("我喜欢的", track.id);
            nowLiked = false;
        } else {
            add("我喜欢的", track);
            nowLiked = true;
        }
        if (CloudPersonal.cloudTrack(track)) {
            MediaServerClient.pushFavoriteToggleAsync(context, track.id, nowLiked);
        }
    }

    synchronized Map<String, List<Long>> snapshotPlaylists() {
        Map<String, List<Long>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<Long>> e : playlists.entrySet()) {
            copy.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy;
    }

    synchronized void mergeSyncedProfile(List<Long> remoteFavorites, Map<String, List<Long>> remotePlaylists) {
        boolean changed = false;
        if (remoteFavorites != null) {
            List<Long> validLikes = uniquePresent(remoteFavorites);
            List<Long> previous = playlists.get("我喜欢的");
            if (previous == null ? !validLikes.isEmpty() : !previous.equals(validLikes)) {
                playlists.put("我喜欢的", validLikes);
                changed = true;
            }
        }
        if (remotePlaylists != null) {
            changed |= playlists.keySet().removeIf(name -> !"我喜欢的".equals(name) && !remotePlaylists.containsKey(name));
            for (Map.Entry<String, List<Long>> e : remotePlaylists.entrySet()) {
                String pname = e.getKey();
                if (pname == null || pname.trim().isEmpty() || "我喜欢的".equals(pname)) continue;
                List<Long> valid = uniquePresent(e.getValue());
                if (!valid.equals(playlists.get(pname))) {
                    playlists.put(pname, valid);
                    changed = true;
                }
            }
        }
        if (changed) scheduleSave(0, false);
    }

    private List<Long> uniquePresent(List<Long> ids) {
        java.util.LinkedHashSet<Long> result = new java.util.LinkedHashSet<>();
        for (Long id : ids) if (id != null && tracks.containsKey(id)) result.add(id);
        return new ArrayList<>(result);
    }

    synchronized void remove(String playlist, long id) {
        if (playlist != null) {
            List<Long> items = playlists.get(playlist);
            if (items != null && items.removeAll(java.util.Collections.singleton(id))) scheduleSave(0, false);
        } else {
            tracks.remove(id);
            for (List<Long> items : playlists.values()) items.removeAll(java.util.Collections.singleton(id));
            save();
        }
    }

    synchronized void deletePlaylist(String playlist) {
        if (playlists.remove(playlist) != null) scheduleSave(0, false);
    }

    synchronized int importTracks(List<TidalClient.Track> imported) {
        int before = size();
        for (TidalClient.Track track : imported) {
            TidalClient.Track existing = tracks.get(track.id);
            if (existing == null || existing.localRoot.isEmpty() || !track.localRoot.isEmpty()) tracks.put(track.id, track);
        }
        save();
        return size() - before;
    }

    synchronized List<Uri> folders() { return new ArrayList<>(roots); }

    synchronized List<Uri> standardFolders() {
        List<Uri> out = new ArrayList<>();
        for (Uri u : roots) {
            if (!classicalRoots.contains(u)) out.add(u);
        }
        return out;
    }

    synchronized List<Uri> classicalFolders() {
        return new ArrayList<>(classicalRoots);
    }

    synchronized boolean hasFolders() { return !roots.isEmpty(); }

    synchronized boolean hasStandardFolders() { return !standardFolders().isEmpty(); }

    synchronized boolean hasClassicalFolders() { return !classicalRoots.isEmpty(); }

    synchronized void addFolder(Uri tree) {
        addFolder(tree, false);
    }

    synchronized void addFolder(Uri tree, boolean classical) {
        boolean changed = false;
        if (!roots.contains(tree)) {
            roots.add(tree);
            hasAnyFolders = true;
            changed = true;
        }
        if (classical) {
            if (classicalRoots.add(tree)) {
                rebuildClassicalRootStringsLocked();
                changed = true;
            }
        } else {
            if (classicalRoots.remove(tree)) {
                rebuildClassicalRootStringsLocked();
                changed = true;
            }
        }
        if (changed) save();
    }

    synchronized void forgetFolder(Uri tree) {
        if (!roots.remove(tree)) return;
        classicalRoots.remove(tree);
        rebuildClassicalRootStringsLocked();
        hasAnyFolders = !roots.isEmpty();
        List<Long> removed = new ArrayList<>();
        for (TidalClient.Track track : tracks.values()) {
            if (tree.toString().equals(track.localRoot)) removed.add(track.id);
        }
        for (Long id : removed) {
            tracks.remove(id);
            for (List<Long> items : playlists.values()) items.remove(id);
        }
        save();
    }

    static final class ScanResult {
        int total;
        int changed;
        int reused;
        int removed;
    }

    private static final class Entry {
        final String id;
        final String name;
        final long size;
        final long modified;

        Entry(Cursor cursor) {
            id = cursor.getString(0);
            name = cursor.getString(1);
            size = cursor.isNull(3) ? -1 : cursor.getLong(3);
            modified = cursor.isNull(4) ? -1 : cursor.getLong(4);
        }
    }

    interface ScanProgress {
        void onProgress(String message);
    }

    ScanResult scan(Uri tree) throws Exception {
        return scan(tree, null);
    }

    ScanResult scan(Uri tree, ScanProgress progress) throws Exception {
        synchronized (fileOperations) {
            return scanDirectory(tree, progress);
        }
    }

    private static final class PendingScanItem {
        final int index;
        final Entry entry;
        final Uri uri;
        final String lrc;
        final TidalClient.Track old;
        final boolean sameFile;
        final boolean reusable;

        PendingScanItem(int index, Entry entry, Uri uri, String lrc, TidalClient.Track old, boolean sameFile, boolean reusable) {
            this.index = index;
            this.entry = entry;
            this.uri = uri;
            this.lrc = lrc;
            this.old = old;
            this.sameFile = sameFile;
            this.reusable = reusable;
        }
    }

    private ScanResult scanDirectory(Uri tree, ScanProgress progress) throws Exception {
        Map<Long, TidalClient.Track> previous = new LinkedHashMap<>();
        synchronized (this) {
            if (!roots.contains(tree)) throw new IOException("目录未授权");
            for (TidalClient.Track track : tracks.values()) {
                if (tree.toString().equals(track.localRoot)) previous.put(track.id, track);
            }
        }
        ScanResult result = new ScanResult();
        ContentResolver resolver = context.getContentResolver();
        ArrayDeque<String> pending = new ArrayDeque<>();
        HashSet<String> visited = new HashSet<>();
        HashSet<Long> seen = new HashSet<>();
        List<PendingScanItem> toInspect = new ArrayList<>();
        int discovered = 0;
        long lastReport = 0L;
        if (progress != null) progress.onProgress("正在遍历目录…");
        pending.add(DocumentsContract.getTreeDocumentId(tree));
        while (!pending.isEmpty()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            String next = pending.remove();
            if (!visited.add(next)) continue;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, next);
            List<Entry> audio = new ArrayList<>();
            Map<String, String> lyrics = new LinkedHashMap<>();
            try (Cursor cursor = resolver.query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                    null, null, null)) {
                if (cursor == null) throw new IOException("无法读取已授权目录");
                while (cursor.moveToNext()) {
                    Entry entry = new Entry(cursor);
                    String mime = cursor.getString(2);
                    if (entry.id == null) continue;
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) pending.add(entry.id);
                    else if (entry.name != null && entry.name.toLowerCase(Locale.ROOT).endsWith(".lrc")
                            && !entry.name.toLowerCase(Locale.ROOT).endsWith(".guide.lrc")) {
                        lyrics.put(baseName(entry.name).toLowerCase(Locale.ROOT), entry.id);
                    } else if ((mime != null && mime.startsWith("audio/")) || audioName(entry.name)) audio.add(entry);
                }
            }
            for (Entry entry : audio) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                discovered++;
                long id = localId(tree.getAuthority() + ":" + entry.id);
                seen.add(id);
                TidalClient.Track old = previous.get(id);
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, entry.id);
                String lyricId = entry.name == null ? null : lyrics.get(baseName(entry.name).toLowerCase(Locale.ROOT));
                String lrc = lyricId == null ? "" : DocumentsContract.buildDocumentUriUsingTree(tree, lyricId).toString();
                boolean sameFile = old != null && entry.modified > 0 && entry.size >= 0
                        && entry.size == old.payload.optLong("scan_size", -1)
                        && entry.modified == old.payload.optLong("scan_modified", -1)
                        && uri.equals(old.localUri) && java.util.Objects.equals(entry.name, old.payload.optString("file_name"));
                boolean reusable = sameFile && old.payload.has("mime");
                if (reusable && lrc.equals(old.payload.optString("lrc_uri"))) {
                    result.reused++;
                    result.total++;
                    continue;
                }
                toInspect.add(new PendingScanItem(toInspect.size(), entry, uri, lrc, old, sameFile, reusable));
            }
            if (progress != null) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastReport >= 250L) {
                    lastReport = now;
                    progress.onProgress("正在遍历目录… 已发现 " + discovered + " 首");
                }
            }
        }

        List<TidalClient.Track> found = new ArrayList<>();
        int inspectCount = toInspect.size();
        if (inspectCount > 0) {
            final int totalFiles = discovered;
            final int baseDone = result.reused;
            if (progress != null) {
                progress.onProgress("正在扫描音乐… 已处理 " + baseDone + " / " + totalFiles + " 首");
            }
            TidalClient.Track[] slotTracks = new TidalClient.Track[inspectCount];
            boolean[] slotReusable = new boolean[inspectCount];
            boolean[] slotKeptOld = new boolean[inspectCount];
            java.util.concurrent.atomic.AtomicInteger doneCounter = new java.util.concurrent.atomic.AtomicInteger(baseDone);
            java.util.concurrent.atomic.AtomicLong lastProgressTime = new java.util.concurrent.atomic.AtomicLong(
                    android.os.SystemClock.uptimeMillis());
            java.util.concurrent.atomic.AtomicInteger nextIndex = new java.util.concurrent.atomic.AtomicInteger(0);

            int threads = inspectCount <= 8 ? 1 : Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "local-scan-tag");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
            List<java.util.concurrent.Future<?>> workers = new ArrayList<>(threads);
            try {
                for (int w = 0; w < threads; w++) {
                    workers.add(pool.submit(() -> {
                        while (!Thread.currentThread().isInterrupted()) {
                            int i = nextIndex.getAndIncrement();
                            if (i >= inspectCount) break;
                            PendingScanItem item = toInspect.get(i);
                            try {
                                JSONObject data = new JSONObject((item.reusable ? item.old
                                        : inspect(context, item.uri, tree, item.entry.name)).payload.toString());
                                if (item.sameFile && !item.reusable && item.old.payload.has("lossless")) {
                                    // Upgrade a previous scan's technical fields, keeping edits and lyric matching state.
                                    JSONObject upgraded = new JSONObject(item.old.payload.toString());
                                    for (String key : new String[]{"codec", "mime", "sampleRate", "bitDepth", "bitrate", "lossless"}) {
                                        if (data.has(key)) upgraded.put(key, data.get(key));
                                    }
                                    data = upgraded;
                                } else if (!item.reusable && item.old != null) {
                                    String oldGenre = item.old.payload.optString("genre");
                                    if (!oldGenre.isEmpty() && data.optString("genre").isEmpty()) {
                                        data.put("genre", oldGenre);
                                    }
                                }
                                slotTracks[i] = new TidalClient.Track(data.put("scan_size", item.entry.size)
                                        .put("scan_modified", item.entry.modified).put("lrc_uri", item.lrc));
                                slotReusable[i] = item.reusable;
                            } catch (Exception unreadable) {
                                if (item.old != null) slotKeptOld[i] = true;
                            }
                            int finished = doneCounter.incrementAndGet();
                            if (progress != null) {
                                long now = android.os.SystemClock.uptimeMillis();
                                long prev = lastProgressTime.get();
                                if ((finished == totalFiles || now - prev >= 250L) && lastProgressTime.compareAndSet(prev, now)) {
                                    progress.onProgress("正在扫描音乐… 已处理 " + finished + " / " + totalFiles + " 首");
                                }
                            }
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : workers) {
                    try {
                        f.get();
                    } catch (java.util.concurrent.ExecutionException ignored) {}
                }
            } finally {
                pool.shutdownNow();
            }
            for (int i = 0; i < inspectCount; i++) {
                if (slotTracks[i] != null) {
                    found.add(slotTracks[i]);
                    if (slotReusable[i]) result.reused++; else result.changed++;
                    result.total++;
                } else if (slotKeptOld[i]) {
                    result.total++;
                }
            }
        }
        synchronized (this) {
            if (!roots.contains(tree)) throw new IOException("目录授权已移除");
            for (Map.Entry<Long, TidalClient.Track> entry : previous.entrySet()) {
                long id = entry.getKey();
                if (!seen.contains(id) && tracks.get(id) == entry.getValue()) {
                    tracks.remove(id);
                    for (List<Long> items : playlists.values()) items.removeAll(java.util.Collections.singleton(id));
                    result.removed++;
                }
            }
            for (TidalClient.Track track : found) {
                TidalClient.Track current = tracks.get(track.id);
                if (current == null || current == previous.get(track.id) || current.localRoot.isEmpty()) {
                    tracks.put(track.id, track);
                }
            }
            save();
        }
        return result;
    }

    /** Whether a document id lies inside an authorized tree ("primary:" is a whole volume, otherwise a folder path). */
    static boolean covers(String treeDocumentId, String documentId) {
        if (treeDocumentId == null || documentId == null || treeDocumentId.isEmpty()) return false;
        if (documentId.equals(treeDocumentId)) return true;
        String prefix = treeDocumentId.endsWith(":") || treeDocumentId.endsWith("/") ? treeDocumentId : treeDocumentId + "/";
        return documentId.startsWith(prefix);
    }

    /** "primary:Download/艺人/专辑/01. 歌.flac" for a file saved through MediaStore (Android 10+), else null. */
    private String externalStorageId(Uri media) {
        if (android.os.Build.VERSION.SDK_INT < 29 || !"media".equals(media.getAuthority())) return null;
        try (Cursor cursor = context.getContentResolver().query(media, new String[]{
                android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                android.provider.MediaStore.MediaColumns.VOLUME_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            String path = cursor.getString(0);
            String name = cursor.getString(1);
            String volume = cursor.getString(2);
            if (path == null || name == null) return null;
            String root = volume == null || android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)
                    ? "primary" : volume.toUpperCase(Locale.ROOT);
            return root + ":" + (path.endsWith("/") ? path : path + "/") + name;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * Adds one saved file (e.g. a finished download) to the library when it lies inside an authorized
     * music folder, without rescanning the folder. Ids match {@link #scan}, so a later full scan reuses
     * the entry. Returns false when no authorized folder contains the file.
     */
    boolean ingest(Uri document) throws Exception {
        if (document == null) return false;
        String authority;
        String documentId;
        if (DocumentsContract.isDocumentUri(context, document)) {
            authority = document.getAuthority();
            documentId = DocumentsContract.getDocumentId(document);
        } else {
            authority = "com.android.externalstorage.documents";
            documentId = externalStorageId(document);
        }
        if (documentId == null) return false;
        Uri tree = null;
        for (Uri root : folders()) {
            if (authority != null && authority.equals(root.getAuthority())
                    && covers(DocumentsContract.getTreeDocumentId(root), documentId)) {
                tree = root;
                break;
            }
        }
        if (tree == null) return false;
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId);
        long size = -1;
        long modified = -1;
        String name;
        synchronized (fileOperations) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) return false;
                name = cursor.getString(0);
                if (!cursor.isNull(1)) size = cursor.getLong(1);
                if (!cursor.isNull(2)) modified = cursor.getLong(2);
            }
            if (!audioName(name)) return false;
            // Synced lyrics saved next to the song ("歌.lrc"), for path-style ids such as external storage.
            String lrc = "";
            int slash = documentId.lastIndexOf('/');
            if (slash > 0) {
                String lyricId = documentId.substring(0, slash + 1) + baseName(name) + ".lrc";
                Uri lyric = DocumentsContract.buildDocumentUriUsingTree(tree, lyricId);
                try (Cursor cursor = context.getContentResolver().query(lyric,
                        new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) lrc = lyric.toString();
                } catch (RuntimeException absent) {
                    // No lyrics file.
                }
            }
            TidalClient.Track inspected = inspect(context, uri, tree);
            TidalClient.Track track = new TidalClient.Track(new JSONObject(inspected.payload.toString())
                    .put("scan_size", size).put("scan_modified", modified).put("lrc_uri", lrc));
            synchronized (this) {
                if (!roots.contains(tree)) return false;
                tracks.put(track.id, track);
                saveDeferred();
            }
        }
        return true;
    }

    synchronized TidalClient.Track latest(TidalClient.Track track) {
        TidalClient.Track current = tracks.get(track.id);
        return current == null ? track : current;
    }

    private static String baseName(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? filename : filename.substring(0, dot);
    }

    synchronized List<TidalClient.Track> managedTracks() {
        List<TidalClient.Track> result = new ArrayList<>();
        for (TidalClient.Track track : tracks.values()) {
            if (isManaged(track)) result.add(track);
        }
        return result;
    }

    synchronized TidalClient.Track trackOrNull(long id) {
        return tracks.get(id);
    }

    synchronized TidalClient.Track track(long id) throws IOException {
        TidalClient.Track track = tracks.get(id);
        if (track == null) throw new IOException("找不到本地歌曲");
        return track;
    }

    synchronized TidalClient.Track managed(long id) throws IOException {
        TidalClient.Track track = tracks.get(id);
        if (!isManaged(track)) throw new IOException("此文件不在已授权的音乐目录");
        return track;
    }

    private synchronized boolean isManaged(TidalClient.Track track) {
        return track != null && track.isLocal() && !track.localRoot.isEmpty() && roots.contains(Uri.parse(track.localRoot));
    }

    static final class Document {
        final Uri uri;
        final String name;
        final boolean directory;

        Document(Uri uri, String name, boolean directory) {
            this.uri = uri;
            this.name = name;
            this.directory = directory;
        }
    }

    private Uri authorizedRoot(String id) throws IOException {
        List<Uri> folders = folders();
        if (id.isEmpty() && !folders.isEmpty()) return folders.get(0);
        for (Uri root : folders) if (id.equals(root.toString())) return root;
        throw new IOException("请选择手机上已授权的音乐目录");
    }

    private List<Document> children(Uri root, Uri parent) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(root, DocumentsContract.getDocumentId(parent));
        String[] fields = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
        List<Document> result = new ArrayList<>();
        try (Cursor cursor = context.getContentResolver().query(children, fields, null, null, null)) {
            if (cursor == null) throw new IOException("无法读取目标目录");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String name = cursor.getString(1);
                if (id == null || name == null) continue;
                result.add(new Document(DocumentsContract.buildDocumentUriUsingTree(root, id), name,
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))));
            }
        }
        return result;
    }

    private Document find(Uri root, Uri parent, String name) throws IOException {
        for (Document document : children(root, parent)) if (name.equals(document.name)) return document;
        return null;
    }

    private static boolean validDirectoryName(String name) {
        return !name.trim().isEmpty() && !name.equals(".") && !name.equals("..") && name.length() <= 180
                && !name.contains("/") && !name.contains("\\") && !containsControl(name);
    }

    private Uri directory(Uri root, String path, boolean create) throws IOException {
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(root, DocumentsContract.getTreeDocumentId(root));
        if (path.isEmpty()) return parent;
        String[] parts = path.split("/", -1);
        if (parts.length > 24 || path.length() > 1600) throw new IOException("文件夹路径过长");
        for (String part : parts) {
            if (!validDirectoryName(part)) throw new IOException("无效的文件夹路径");
        }
        for (String part : parts) {
            Document found = find(root, parent, part);
            if (found != null && !found.directory) throw new IOException("同名文件占用了目录位置");
            if (found == null && !create) return null;
            parent = found != null ? found.uri : DocumentsContract.createDocument(
                    context.getContentResolver(), parent, DocumentsContract.Document.MIME_TYPE_DIR, part);
            if (parent == null) throw new IOException("无法创建目录");
        }
        return parent;
    }

    JSONObject fileDirectory(String rootId, String path) throws Exception {
        Uri root = authorizedRoot(rootId);
        Uri parent = directory(root, path, false);
        if (parent == null) return new JSONObject().put("missing", true);
        JSONArray directories = new JSONArray();
        JSONArray files = new JSONArray();
        List<Document> entries = children(root, parent);
        java.util.Set<String> sidecars = new java.util.HashSet<>();
        for (Document child : entries) {
            if (!child.directory) sidecars.add(child.name.toLowerCase(Locale.ROOT));
        }
        for (Document child : entries) {
            if (child.directory) {
                if (validDirectoryName(child.name)) {
                    directories.put(new JSONObject().put("name", child.name)
                            .put("id", DocumentsContract.getDocumentId(child.uri)));
                }
            } else {
                TidalClient.Track track = indexed(child.uri);
                if (track != null && isManaged(track)) {
                    files.put(new JSONObject().put("id", track.id).put("name", child.name)
                            .put("notes", sidecars.contains("album.notes.txt") || AiNotes.hasSaved(context, AiNotes.notesKey(track)))
                            .put("guide", sidecars.contains(baseName(child.name).toLowerCase(Locale.ROOT) + ".guide.lrc")
                                    || AiNotes.hasSaved(context, ListeningGuide.key(track))));
                }
                else if (attachmentType(child.name) != null) files.put(new JSONObject().put("name", child.name)
                        .put("attachment", true));
            }
        }
        return new JSONObject().put("directories", directories).put("files", files);
    }

    JSONObject fileDirectoryRequest(JSONObject input) throws Exception {
        String kind = input.optString("preview");
        String rootId = input.getString("root");
        String path = input.getString("path");
        if (kind.isEmpty()) return fileDirectory(rootId, path);
        final int limit = 256 * 1024;
        ContentResolver resolver = context.getContentResolver();
        if ("attachment".equals(kind)) {
            String name = input.getString("name");
            Uri uri = attachment(rootId, path, name);
            String type = attachmentType(name);
            boolean image = type.startsWith("image/");
            try (InputStream stream = resolver.openInputStream(uri)) {
                if (stream == null) throw new IOException("无法读取附件");
                byte[] data = readPreview(stream, image ? 20 * 1024 * 1024 : limit);
                if (image) return previewImage(ArtworkLoader.previewJpeg(data, 1000, limit));
                return previewText(new String(data, java.nio.charset.StandardCharsets.UTF_8), limit);
            }
        }
        Uri root = authorizedRoot(rootId);
        Uri parent = directory(root, path, false);
        if (parent == null) throw new IOException("目录已移除");
        TidalClient.Track track = managed(input.getLong("id"));
        boolean inDirectory = false;
        for (Document child : children(root, parent)) {
            if (!child.directory && child.uri.equals(track.localUri)) {
                inDirectory = true;
                break;
            }
        }
        if (!inDirectory) throw new IOException("此歌曲不在当前目录");
        switch (kind) {
            case "notes": {
                String saved = albumNotes(track);
                return previewText(saved == null || saved.isEmpty() ? AiNotes.cachedNotes(context, track) : saved, limit);
            }
            case "guide": return previewText(listeningGuide(track), limit);
            case "cover": return previewImage(ArtworkLoader.localJpeg(context, track.localUri, 1000, limit));
            case "lyrics":
                JSONObject lyrics = LocalMusicFiles.lyrics(resolver, track);
                return previewText(lyrics == null ? null : lyrics.optString("subtitles"), limit);
            default: throw new IOException("不支持的预览类型");
        }
    }

    String albumNotes(TidalClient.Track track) throws IOException {
        return readTrackSidecar(track, "album.notes.txt");
    }

    String listeningGuide(TidalClient.Track track) {
        String filename = track.payload.optString("file_name");
        if (!filename.isEmpty()) {
            try {
                String guide = readTrackSidecar(track, baseName(filename) + ".guide.lrc");
                if (guide != null && !guide.isEmpty()) return guide;
            } catch (IOException | RuntimeException unavailable) {
                // Fall back to the app's saved guide if the external file cannot be read.
            }
        }
        return ListeningGuide.cached(context, track);
    }

    private String readTrackSidecar(TidalClient.Track track, String filename) throws IOException {
        if (!isManaged(track)) return null;
        Uri root = authorizedRoot(track.localRoot);
        if (!"com.android.externalstorage.documents".equals(root.getAuthority())) return null;
        String document = DocumentsContract.getDocumentId(track.localUri);
        int slash = document.lastIndexOf('/');
        String parentId = slash > document.indexOf(':') ? document.substring(0, slash)
                : document.substring(0, document.indexOf(':') + 1);
        String rootId = DocumentsContract.getTreeDocumentId(root);
        if (!parentId.equals(rootId) && !parentId.startsWith(rootId.endsWith(":") ? rootId : rootId + "/")) return null;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(root, parentId);
        Document file = find(root, parent, filename);
        if (file == null || file.directory) return null;
        try (InputStream stream = context.getContentResolver().openInputStream(file.uri)) {
            return stream == null ? null : new String(readPreview(stream, 256 * 1024),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
        }
    }

    private static byte[] readPreview(InputStream stream, int limit) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = stream.read(buffer)) != -1; ) {
            if (n > limit - out.size()) throw new IOException("文件过大，无法预览");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static JSONObject previewText(String text, int limit) throws Exception {
        if (text == null || text.trim().isEmpty()) throw new IOException("没有可预览的内容");
        if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > limit) throw new IOException("文本过大，无法预览");
        return new JSONObject().put("text", text);
    }

    private static JSONObject previewImage(byte[] image) throws Exception {
        if (image == null) throw new IOException("没有可预览的封面");
        return new JSONObject().put("image", android.util.Base64.encodeToString(image, android.util.Base64.NO_WRAP));
    }

    Uri attachment(String rootId, String path, String name) throws IOException {
        if (!validUploadName(name) || attachmentType(name) == null) throw new IOException("附件名称无效");
        Uri root = authorizedRoot(rootId);
        Uri parent = directory(root, path, false);
        Document found = parent == null ? null : uploadTarget(root, parent, name);
        if (found == null) throw new IOException("附件已移除");
        return found.uri;
    }

    private synchronized TidalClient.Track indexed(Uri uri) throws Exception {
        return tracks.get(documentTrackId(uri));
    }

    private static long documentTrackId(Uri uri) throws Exception {
        return localId(uri.getAuthority() + ":" + DocumentsContract.getDocumentId(uri));
    }

    boolean uploadConflict(String rootId, String path, String name) throws IOException {
        if (!validUploadName(name)) throw new IOException("仅支持音频、封面图片和 LRC 歌词");
        Uri root = authorizedRoot(rootId);
        Uri parent = directory(root, path, false);
        return parent != null && uploadTarget(root, parent, name) != null;
    }

    private Document uploadTarget(Uri root, Uri parent, String name) throws IOException {
        Document target = find(root, parent, name);
        if (target != null && target.directory) throw new IOException("同名文件夹占用了文件位置");
        return target;
    }

    static final class UploadResult {
        final String status;
        final TidalClient.Track track;
        final Long previousId;

        UploadResult(String status, TidalClient.Track track, Long previousId) {
            this.status = status;
            this.track = track;
            this.previousId = previousId;
        }
    }

    UploadResult upload(String rootId, String path, String name, String policy, InputStream source, long length)
            throws Exception {
        String attachment = attachmentType(name);
        long limit = attachment == null ? 200L * 1024 * 1024
                : "application/x-lrc".equals(attachment) ? 2L * 1024 * 1024 : 20L * 1024 * 1024;
        if (!validUploadName(name) || length <= 0 || length > limit) {
            throw new IOException("文件类型不支持、文件为空或超过大小限制");
        }
        if (!"prompt".equals(policy) && !"skip".equals(policy) && !"replace".equals(policy)) {
            throw new IOException("无效的同名文件处理方式");
        }
        Uri root = authorizedRoot(rootId);
        Uri parent = directory(root, path, true);
        Document existing = uploadTarget(root, parent, name);
        if (existing != null && !"replace".equals(policy)) {
            transferUpload(source, null, length);
            return new UploadResult("skip".equals(policy) ? "skipped" : "conflict", null, null);
        }
        ContentResolver resolver = context.getContentResolver();
        String mime = attachment != null ? attachment : java.net.URLConnection.guessContentTypeFromName(name);
        String temporaryName = "tidal-upload-" + java.util.UUID.randomUUID() + name.substring(name.lastIndexOf('.'));
        Uri staged = DocumentsContract.createDocument(resolver, parent,
                mime == null ? "application/octet-stream" : mime, temporaryName);
        if (staged == null) throw new IOException("该目录不可写");
        Uri backup = null;
        Uri uploaded = null;
        boolean committed = false;
        try {
            try (OutputStream out = resolver.openOutputStream(staged, "w")) {
                if (out == null) throw new IOException("无法写入音频文件");
                transferUpload(source, out, length);
            }
            TidalClient.Track verified = attachment == null ? inspect(context, staged, root) : null;
            if (attachment != null) verifyAttachment(resolver, staged, attachment);
            synchronized (this) {
                if (!roots.contains(root)) throw new IOException("目录授权已移除");
                Document current = uploadTarget(root, parent, name);
                if (existing == null ? current != null : current == null || !existing.uri.equals(current.uri)) {
                    return new UploadResult("conflict", null, null);
                }
                if (current != null) {
                    backup = DocumentsContract.renameDocument(resolver, current.uri,
                            "tidal-backup-" + java.util.UUID.randomUUID() + ".bak");
                    if (backup == null) throw new IOException("原文件无法移动，已保留");
                }
                uploaded = DocumentsContract.renameDocument(resolver, staged, name);
                if (uploaded == null || !name.equals(displayName(resolver, uploaded))) {
                    throw new IOException("无法按原名称保存音频");
                }
                if (verified == null) {
                    committed = true;
                    return new UploadResult(current == null ? "uploaded" : "replaced", null, null);
                }
                long id = documentTrackId(uploaded);
                Long previousId = current == null ? null : documentTrackId(current.uri);
                TidalClient.Track previous = previousId == null ? null : tracks.get(previousId);
                JSONObject data = new JSONObject(verified.payload.toString())
                        .put("id", id).put("local_uri", uploaded.toString()).put("file_name", name);
                if (temporaryName.equals(verified.title)) data.put("title", name);
                if (previous != null) data.put("lrc_uri", previous.payload.optString("lrc_uri"));
                TidalClient.Track track = new TidalClient.Track(data);
                if (previousId != null && previousId != id) {
                    tracks.remove(previousId);
                    for (List<Long> items : playlists.values()) {
                        for (int i = 0; i < items.size(); i++) if (items.get(i).equals(previousId)) items.set(i, id);
                    }
                }
                tracks.put(id, track);
                save();
                committed = true;
                return new UploadResult(current == null ? "uploaded" : "replaced", track, previousId);
            }
        } finally {
            if (committed) {
                deleteTemporary(resolver, backup);
            } else {
                deleteTemporary(resolver, uploaded == null ? staged : uploaded);
                if (backup != null) {
                    try {
                        Uri restored = DocumentsContract.renameDocument(resolver, backup, name);
                        if (restored == null || !name.equals(displayName(resolver, restored))) {
                            throw new IOException("原文件保存在备份文件中");
                        }
                    } catch (Exception error) {
                        throw new IOException("替换失败。原文件仍保留在目标目录的 tidal-backup 文件中", error);
                    }
                }
            }
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri) throws IOException {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    private static void deleteTemporary(ContentResolver resolver, Uri uri) {
        if (uri == null) return;
        try { DocumentsContract.deleteDocument(resolver, uri); } catch (Exception ignored) {}
    }

    private static void transferUpload(InputStream source, OutputStream output, long remaining) throws Exception {
        byte[] buffer = new byte[65536];
        while (remaining > 0) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int read = source.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (read < 0) throw new IOException("文件上传不完整");
            if (output != null) output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    HashSet<Long> deleteDirectory(String rootId, String path, String expectedId) throws Exception {
        if (path.isEmpty()) throw new IOException("不能删除已授权的根目录");
        Uri root = authorizedRoot(rootId);
        Uri target = directory(root, path, false);
        if (target == null || !expectedId.equals(DocumentsContract.getDocumentId(target))) {
            throw new IOException("文件夹已变更，请刷新后重试");
        }
        HashSet<String> visited = new HashSet<>();
        HashSet<Long> removed = new HashSet<>();
        ArrayDeque<Uri> pending = new ArrayDeque<>();
        pending.add(target);
        while (!pending.isEmpty()) {
            Uri next = pending.remove();
            String id = DocumentsContract.getDocumentId(next);
            if (!visited.add(id)) continue;
            for (Document child : children(root, next)) {
                if (child.directory) pending.add(child.uri);
                else removed.add(documentTrackId(child.uri));
            }
        }
        synchronized (this) {
            if (!roots.contains(root)) throw new IOException("目录授权已移除");
            for (Uri granted : roots) {
                if (java.util.Objects.equals(root.getAuthority(), granted.getAuthority())
                        && visited.contains(DocumentsContract.getTreeDocumentId(granted))) {
                    throw new IOException("该文件夹包含已授权的扫描根目录");
                }
            }
            if (!DocumentsContract.deleteDocument(context.getContentResolver(), target)) {
                throw new IOException("无法删除此文件夹");
            }
            tracks.keySet().removeAll(removed);
            for (List<Long> items : playlists.values()) items.removeAll(removed);
            save();
        }
        return removed;
    }

    void deleteFile(long id) throws Exception {
        TidalClient.Track track = managed(id);
        ContentResolver resolver = context.getContentResolver();
        try {
            if (!DocumentsContract.deleteDocument(resolver, track.localUri)) throw new IOException("此文件无法删除");
        } catch (SecurityException denied) {
            throw new IOException("没有这个文件夹的写入权限，请在「管理已授权目录」里移除后重新授权");
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException refused) {
            // Some storage providers answer a refused delete with one of these instead of false.
            if (documentExists(resolver, track.localUri)) throw new IOException("存储不允许删除此文件");
        }
        // Some providers report success but keep the file: check, so a rescan does not bring the song back.
        if (documentExists(resolver, track.localUri)) throw new IOException("系统报告已删除，但文件仍在");
        remove(null, id);
    }

    /** Whether this document can still be found; unknown counts as gone. */
    private static boolean documentExists(ContentResolver resolver, Uri document) {
        try (Cursor cursor = resolver.query(document, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                null, null, null)) {
            return cursor != null && cursor.moveToFirst();
        } catch (Exception gone) {
            return false;
        }
    }

    /** Whether deleteFile can remove this song's file: it is in one of the scanned music folders. */
    synchronized boolean deletable(TidalClient.Track track) {
        return isManaged(tracks.get(track.id));
    }

    synchronized TidalClient.Track renameFile(long id, String name) throws Exception {
        if (!validFileName(name)) throw new IOException("请输入有效的音频文件名（含扩展名）");
        TidalClient.Track track = managed(id);
        Uri root = Uri.parse(track.localRoot);
        Uri updated = DocumentsContract.renameDocument(context.getContentResolver(), track.localUri, name);
        if (updated == null) throw new IOException("此文件无法改名");
        TidalClient.Track replacement;
        try {
            replacement = inspect(context, updated, root);
        } catch (Exception unavailable) {
            String identity = updated.getAuthority() + ":" + DocumentsContract.getDocumentId(updated);
            JSONObject payload = new JSONObject(track.payload.toString()).put("id", localId(identity))
                    .put("local_uri", updated.toString()).put("file_name", name);
            replacement = new TidalClient.Track(payload);
        }
        tracks.remove(track.id);
        tracks.put(replacement.id, replacement);
        for (List<Long> items : playlists.values()) {
            for (int i = 0; i < items.size(); i++) if (items.get(i) == track.id) items.set(i, replacement.id);
        }
        save();
        return replacement;
    }

    private static String attachmentType(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0) return null;
        switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "lrc": return "application/x-lrc";
            default: return null;
        }
    }

    private static boolean validUploadName(String name) {
        return !name.startsWith(".") && validDirectoryName(name)
                && (audioName(name) || attachmentType(name) != null);
    }

    private static void verifyAttachment(ContentResolver resolver, Uri uri, String type) throws Exception {
        if ("application/x-lrc".equals(type)) {
            if (LocalMusicFiles.read(resolver, uri).trim().isEmpty()) throw new IOException("歌词文件为空");
            return;
        }
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) throw new IOException("无法读取封面图片");
            android.graphics.BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || !type.equals(bounds.outMimeType)) {
            throw new IOException("图片内容与文件格式不符");
        }
    }

    private static boolean validFileName(String name) {
        return audioName(name) && name.length() <= 180 && !name.contains("/") && !name.contains("\\")
                && !name.startsWith(".") && !containsControl(name);
    }

    private static long localId(String identity) throws Exception {
        long bits = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                .digest(identity.getBytes(StandardCharsets.UTF_8))).getLong();
        return -1 - (bits & ((1L << 52) - 1));
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) return true;
        }
        return false;
    }

    private static boolean audioName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).matches("(?s).+\\.(aac|aif|aiff|alac|ape|dff|dsf|flac|m4a|mp3|oga|ogg|opus|wav|wma|wv)");
    }

    /** Songs of the library with no .lrc next to them, in library order. */
    synchronized List<TidalClient.Track> withoutLyrics() {
        List<TidalClient.Track> result = new ArrayList<>();
        for (TidalClient.Track track : tracks.values()) {
            if (track.payload.optString("lrc_uri").isEmpty()) result.add(track);
        }
        return result;
    }

    /** Records the .lrc saved for a song, or that no lyrics could be found for it ({@code lrc} null). */
    synchronized void lyricsFound(long id, String lrc) throws Exception {
        TidalClient.Track track = tracks.get(id);
        if (track == null) return;
        if (lrc == null) track.payload.put("lyrics_missing", true);
        else track.payload.put("lrc_uri", lrc).remove("lyrics_missing");
        save();
    }

    synchronized void remoteLyricsFound(long id, String lrcUrl) {
        TidalClient.Track track = tracks.get(id);
        if (track == null || lrcUrl == null || lrcUrl.isEmpty()) return;
        try {
            track.payload.put("lrc_url", lrcUrl).remove("lyrics_missing");
            save();
        } catch (Exception ignored) {}
    }

    /** Batch updates genre metadata for tracks matching albums or specific track IDs. */
    synchronized int updateGenres(JSONObject albumGenres, JSONObject trackGenres) {
        int updated = 0;
        try {
            if (albumGenres != null) {
                java.util.Iterator<String> keys = albumGenres.keys();
                while (keys.hasNext()) {
                    String albumName = keys.next();
                    String genre = albumGenres.optString(albumName, "").trim();
                    if (genre.isEmpty()) continue;
                    for (TidalClient.Track track : tracks.values()) {
                        if (track.album != null && track.album.equalsIgnoreCase(albumName)) {
                            track.payload.put("genre", genre);
                            updated++;
                        }
                    }
                }
            }
            if (trackGenres != null) {
                java.util.Iterator<String> keys = trackGenres.keys();
                while (keys.hasNext()) {
                    String idStr = keys.next();
                    try {
                        long id = Long.parseLong(idStr);
                        String genre = trackGenres.optString(idStr, "").trim();
                        if (genre.isEmpty()) continue;
                        TidalClient.Track track = tracks.get(id);
                        if (track != null) {
                            track.payload.put("genre", genre);
                            updated++;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
        } catch (org.json.JSONException ignored) {}
        if (updated > 0) save();
        return updated;
    }

    private void save() {
        scheduleSave(0);
    }

    /** Coalesces rapid single-track ingests so batch downloads do not rewrite the full index per song. */
    private void saveDeferred() {
        scheduleSave(2000);
    }

    /** Only for a committed server switch. Late callbacks must not overwrite a
     * newer instance of the same origin after switching away and back. */
    void retireAfterSwitch() {
        if (mobileDb != null) mobileDb.cancelLoad();
        synchronized (this) {
            retired = true;
            versionSearch = null;
            synchronized (saveLock) {
                if (pendingPrewarm != null) pendingPrewarm.cancel(false);
            }
        }
        synchronized (readyCallbacks) { readyCallbacks.clear(); }
        flushSave();
    }

    void flushSave() {
        boolean needed;
        synchronized (saveLock) {
            needed = pendingSave != null && (retired || !pendingSave.isDone());
            if (pendingSave != null) {
                pendingSave.cancel(false);
                pendingSave = null;
            }
        }
        if (needed) {
            synchronized (persistLock) { persistSnapshotLocked(); }
        }
    }

    long revision() {
        return revision;
    }

    private static void copyTag(JSONObject obj, String key, String value) throws org.json.JSONException {
        if (value != null && !value.trim().isEmpty()) obj.put(key, value.trim());
    }

    /**
     * Compact metadata-only snapshot for cloud SQLite mirroring (gzipped by CentralRelay).
     * Snapshots references under the lock and builds JSON outside the lock so UI never stalls.
     */
    JSONObject exportMirrorPayload() throws org.json.JSONException {
        long rev;
        List<TidalClient.Track> trackList;
        Map<String, List<Long>> playlistCopy;
        synchronized (this) {
            rev = revision;
            trackList = new ArrayList<>(tracks.values());
            playlistCopy = new LinkedHashMap<>();
            for (Map.Entry<String, List<Long>> entry : playlists.entrySet()) {
                playlistCopy.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        JSONArray items = new JSONArray();
        for (TidalClient.Track t : trackList) {
            JSONObject obj = new JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("artist", t.artist)
                    .put("album", t.album)
                    .put("duration", t.payload.optLong("duration"))
                    .put("lossless", DownloadTasks.lossless(t));
            String albumArtist = t.payload.optString("album_artist");
            if (!albumArtist.isEmpty()) obj.put("albumArtist", albumArtist);
            String genre = t.payload.optString("genre");
            if (!genre.isEmpty()) obj.put("genre", genre);
            String year = t.payload.optString("year");
            if (!year.isEmpty()) obj.put("year", year);
            String lyrics = t.payload.optString("lyrics_state");
            if (lyrics.isEmpty()) lyrics = "none";
            if (!"none".equals(lyrics)) obj.put("lyrics", lyrics);
            int trackNum = t.payload.optInt("track_number");
            if (trackNum > 0) obj.put("trackNumber", trackNum);
            int discNum = t.payload.optInt("disc_number");
            if (discNum > 0) obj.put("discNumber", discNum);
            AudioSpec spec = AudioSpec.catalogue(t);
            if (!spec.format.isEmpty()) obj.put("audioFormat", spec.format);
            if (!spec.badge.isEmpty()) obj.put("audioBadge", spec.badge);
            String summary = spec.summary();
            if (!summary.isEmpty()) obj.put("audioSummary", summary);
            if (spec.bitDepth > 0) obj.put("bitDepth", spec.bitDepth);
            if (spec.sampleRate > 0) obj.put("sampleRate", spec.sampleRate);
            if (spec.bitrate > 0) obj.put("bitrate", spec.bitrate);
            obj.put("classical", isClassicalTrack(t));
            copyTag(obj, "composer", t.payload.optString("composer"));
            copyTag(obj, "work", t.payload.optString("work"));
            copyTag(obj, "part", t.payload.optString("part"));
            copyTag(obj, "conductor", t.payload.optString("conductor"));
            copyTag(obj, "ensemble", t.payload.optString("ensemble"));
            copyTag(obj, "discSubtitle", t.payload.optString("disc_subtitle"));
            items.put(obj);
        }
        JSONObject lists = new JSONObject();
        for (Map.Entry<String, List<Long>> entry : playlistCopy.entrySet()) {
            JSONArray ids = new JSONArray();
            for (Long id : entry.getValue()) ids.put(id);
            lists.put(entry.getKey(), ids);
        }
        return new JSONObject()
                .put("revision", "v3:" + rev)
                .put("tracks", items)
                .put("playlists", lists);
    }

    private synchronized void scheduleSave(long delayMs) {
        pendingDelta = null;
        searchSnapshot = null;
        scheduleSave(delayMs, true);
    }

    private synchronized void scheduleSave(long delayMs, boolean tracksChanged) {
        if (retired) return;
        if (tracksChanged) trackRevision++;
        long nextRev;
        synchronized (saveLock) {
            nextRev = ++revision;
            if (pendingSave != null) pendingSave.cancel(false);
            pendingSave = saver.schedule(this::persistSnapshot, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        storage.edit().putLong("revision", nextRev).apply();
    }

    private void persistSnapshot() {
        // A synchronous flush and the background saver must not race on .tmp files.
        synchronized (persistLock) {
            if (!retired) persistSnapshotLocked();
        }
    }

    private void persistMirror() {
        final long saving, trackVersion;
        final String serverVersion;
        final MobileDelta delta;
        final Map<String, List<Long>> lists;
        final boolean listsOnly;
        List<TidalClient.Track> snapshot = null;
        synchronized (this) {
            saving = revision;
            if (persistedRevision == saving) return;
            trackVersion = trackRevision;
            serverVersion = mobileRevision;
            lists = snapshotPlaylists();
            // Two coalesced patches cannot be applied as just the last one. A
            // local track deletion can also change the rows without changing the
            // server version. Require both generations to match.
            listsOnly = storedTrackRevision == trackVersion && storedMobileRevision.equals(serverVersion);
            delta = pendingDelta != null && pendingDeltaBase == storedTrackRevision
                    && storedMobileRevision.equals(pendingDelta.base) ? pendingDelta : null;
            if (!listsOnly) snapshot = new ArrayList<>(tracks.values());
        }
        boolean committed;
        if (saving == legacyRevision) {
            // The legacy files already hold this exact revision. A cancelled
            // migration needs neither a fallback write nor a UI-thread retry.
            if (retired || !mobileDb.migrate(snapshot, lists, serverVersion)) return;
            committed = true;
        } else {
            committed = listsOnly ? mobileDb.savePlaylists(lists, serverVersion)
                    : mobileDb.save(snapshot, lists, serverVersion, delta);
        }
        if (!committed && (listsOnly || delta != null)) {
            synchronized (this) {
                if (saving != revision) return;
                if (snapshot == null) snapshot = new ArrayList<>(tracks.values());
            }
            committed = mobileDb.save(snapshot, lists, serverVersion, null);
        }
        if (committed) {
            if (recoveryFile.exists()) recoveryFile.delete();
            storedMobileRevision = serverVersion;
            storedTrackRevision = trackVersion;
            persistedRevision = saving;
            scheduleSearchMaintenance();
            synchronized (this) {
                if (pendingDelta == delta || revision == saving) pendingDelta = null;
            }
        } else {
            // Keep the last good SQLite transaction and original migration inputs.
            // A separate atomic binary file can carry edits until SQLite works again.
            storedTrackRevision = -1;
            if (writeBinaryFile(recoveryFile, snapshot, java.util.Collections.emptyList(),
                    java.util.Collections.emptyList(), lists, serverVersion)) persistedRevision = saving;
        }
    }

    private void persistSnapshotLocked() {
        if (mobileDb != null) {
            persistMirror();
            return;
        }
        long saving;
        String savedRevision;
        List<TidalClient.Track> trackSnapshot;
        List<Uri> rootSnapshot;
        List<Uri> classicalRootSnapshot;
        Map<String, List<Long>> playlistSnapshot;
        synchronized (this) {
            saving = revision;
            if (persistedRevision == saving) return;
            playlistSnapshot = snapshotPlaylists();
            savedRevision = mobileRevision;
            trackSnapshot = new ArrayList<>(tracks.values());
            rootSnapshot = new ArrayList<>(roots);
            classicalRootSnapshot = new ArrayList<>(classicalRoots);
        }
        JSONArray folders = new JSONArray();
        for (Uri root : rootSnapshot) folders.put(root.toString());
        JSONArray classicalFolders = new JSONArray();
        for (Uri root : classicalRootSnapshot) classicalFolders.put(root.toString());
        JSONArray descriptions = new JSONArray();
        Map<String, Integer> descRefs = new HashMap<>();
        for (TidalClient.Track track : trackSnapshot) {
            String desc = track.payload.optString("description");
            if (!desc.isEmpty() && !descRefs.containsKey(desc)) {
                descRefs.put(desc, descriptions.length());
                descriptions.put(desc);
            }
        }
        java.io.File tmp = new java.io.File(storeFile.getParentFile(), storeFile.getName() + ".tmp");
        try (java.io.BufferedWriter writer = new java.io.BufferedWriter(
                new java.io.OutputStreamWriter(new java.io.FileOutputStream(tmp), java.nio.charset.StandardCharsets.UTF_8), 32768)) {
            writer.write("{\"mobileRevision\":");
            writer.write(JSONObject.quote(savedRevision));
            writer.write(",\"folders\":");
            writer.write(folders.toString());
            writer.write(",\"classical_folders\":");
            writer.write(classicalFolders.toString());
            writer.write(",\"playlists\":");
            writer.write(new JSONObject(playlistSnapshot).toString());
            writer.write(",\"descriptions\":");
            writer.write(descriptions.toString());
            writer.write(",\"tracks\":[");
            for (int i = 0; i < trackSnapshot.size(); i++) {
                if (i > 0) writer.write(',');
                JSONObject payload = trackSnapshot.get(i).payload;
                String desc = payload.optString("description");
                Integer ref = desc.isEmpty() ? null : descRefs.get(desc);
                if (ref == null) {
                    writer.write(payload.toString());
                } else {
                    JSONObject compact = new JSONObject();
                    java.util.Iterator<String> keys = payload.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        if (!"description".equals(key)) compact.putOpt(key, payload.opt(key));
                    }
                    compact.put("desc_ref", ref);
                    writer.write(compact.toString());
                }
            }
            writer.write("]}");
        } catch (Exception failed) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(storeFile)) {
            storeFile.delete();
            if (!tmp.renameTo(storeFile)) {
                tmp.delete();
                return;
            }
        }
        deltaFile.delete();
        writeBinaryFile(binFile, trackSnapshot, rootSnapshot, classicalRootSnapshot, playlistSnapshot, savedRevision);
        SharedPreferences.Editor editor = storage.edit().putBoolean("has_folders", !rootSnapshot.isEmpty());
        if (storage.contains("tracks") || storage.contains("folders") || storage.contains("playlists")) {
            editor.remove("tracks").remove("folders").remove("playlists");
        }
        editor.apply();
        persistedRevision = saving;
    }

    private static final int BIN_MAGIC = 0x4C524231; // "LRB1"
    private static final int BIN_VERSION = 1;
    private static final byte TAG_NULL = 0;
    private static final byte TAG_BOOL = 1;
    private static final byte TAG_INT = 2;
    private static final byte TAG_LONG = 3;
    private static final byte TAG_DOUBLE = 4;
    private static final byte TAG_STRING = 5;
    private static final byte TAG_ARRAY = 6;
    private static final byte TAG_OBJECT = 7;

    private boolean writeBinaryFile(java.io.File destination, List<TidalClient.Track> trackSnapshot, List<Uri> rootSnapshot,
                                  List<Uri> classicalRootSnapshot, Map<String, List<Long>> playlistSnapshot, String savedRevision) {
        java.io.File tmp = new java.io.File(destination.getParentFile(), destination.getName() + ".tmp");
        try {
            // Collect shared JSON key pool across all tracks so keys are stored once (~25 keys vs 250k strings).
            Map<String, Integer> keyIndex = new LinkedHashMap<>();
            List<String> keyList = new ArrayList<>();
            for (TidalClient.Track t : trackSnapshot) collectKeys(t.payload, keyIndex, keyList);

            try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp), 65536))) {
                out.writeInt(BIN_MAGIC);
                out.writeInt(BIN_VERSION);
                out.writeInt(keyList.size());
                for (String k : keyList) writeStr(out, k);

                out.writeInt(rootSnapshot.size());
                for (Uri u : rootSnapshot) writeStr(out, u.toString());
                out.writeInt(classicalRootSnapshot.size());
                for (Uri u : classicalRootSnapshot) writeStr(out, u.toString());

                out.writeInt(playlistSnapshot.size());
                for (Map.Entry<String, List<Long>> e : playlistSnapshot.entrySet()) {
                    writeStr(out, e.getKey());
                    List<Long> ids = e.getValue();
                    out.writeInt(ids.size());
                    for (Long id : ids) out.writeLong(id);
                }

                out.writeInt(trackSnapshot.size());
                for (TidalClient.Track t : trackSnapshot) {
                    writeJsonObj(out, t.payload, keyIndex);
                }
                // Append to keep existing binary caches readable in both directions.
                if (!savedRevision.isEmpty()) {
                    out.writeByte(1);
                    writeStr(out,savedRevision);
                }
            }
            return tmp.renameTo(destination);
        } catch (Exception failed) {
            return false;
        } finally {
            tmp.delete();
        }
    }

    private boolean loadBinaryCache(Map<Long, TidalClient.Track> outTracks, Map<String, List<Long>> outPlaylists,
                                    List<Uri> outRoots, java.util.Set<Uri> outClassicalRoots, String[] loadedRevision) {
        return loadBinaryFile(binFile, outTracks, outPlaylists, outRoots, outClassicalRoots, loadedRevision);
    }

    private boolean loadBinaryFile(java.io.File source, Map<Long, TidalClient.Track> outTracks,
            Map<String, List<Long>> outPlaylists, List<Uri> outRoots,
            java.util.Set<Uri> outClassicalRoots, String[] loadedRevision) {
        try (java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.BufferedInputStream(new java.io.FileInputStream(source), 65536))) {
            if (in.readInt() != BIN_MAGIC || in.readInt() != BIN_VERSION) return false;
            int keyCount = in.readInt();
            if (keyCount < 0 || keyCount > 10000) return false;
            String[] keys = new String[keyCount];
            for (int i = 0; i < keyCount; i++) keys[i] = readStr(in);

            int rCount = in.readInt();
            for (int i = 0; i < rCount; i++) {
                String u = readStr(in);
                if (outRoots != null) outRoots.add(Uri.parse(u));
            }
            int crCount = in.readInt();
            for (int i = 0; i < crCount; i++) {
                String u = readStr(in);
                if (outClassicalRoots != null) outClassicalRoots.add(Uri.parse(u));
            }

            int plCount = in.readInt();
            if (plCount < 0 || plCount > source.length() / 8) return false;
            List<String> plNames = new ArrayList<>(plCount);
            List<long[]> plIds = new ArrayList<>(plCount);
            for (int i = 0; i < plCount; i++) {
                plNames.add(readStr(in));
                int len = in.readInt();
                if (len < 0 || len > source.length() / 8) return false;
                long[] ids = new long[len];
                for (int j = 0; j < len; j++) ids[j] = in.readLong();
                plIds.add(ids);
            }

            int tCount = in.readInt();
            if (tCount < 0 || tCount > source.length() / 2) return false;
            for (int i = 0; i < tCount; i++) {
                if (retired) return false;
                JSONObject obj = readJsonObj(in, keys);
                TidalClient.Track track = new TidalClient.Track(obj);
                if (track.isLocal() || track.isWebdav()) outTracks.put(track.id, track);
            }

            for (int i = 0; i < plCount; i++) {
                long[] ids = plIds.get(i);
                List<Long> valid = new ArrayList<>(ids.length);
                for (long id : ids) if (outTracks.containsKey(id)) valid.add(id);
                outPlaylists.put(plNames.get(i), valid);
            }
            if (loadedRevision != null && in.read() == 1) loadedRevision[0] = readStr(in);
            return true;
        } catch (Exception broken) {
            if (mobileDb == null) source.delete();
            return false;
        }
    }

    static void collectKeys(JSONObject obj, Map<String, Integer> map, List<String> list) {
        java.util.Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!map.containsKey(k)) {
                map.put(k, list.size());
                list.add(k);
            }
            Object v = obj.opt(k);
            if (v instanceof JSONObject) collectKeys((JSONObject) v, map, list);
            else if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) {
                    Object elem = arr.opt(i);
                    if (elem instanceof JSONObject) collectKeys((JSONObject) elem, map, list);
                }
            }
        }
    }

    static void writeJsonObj(java.io.DataOutputStream out, JSONObject obj, Map<String, Integer> keys) throws IOException {
        out.writeShort(obj.length());
        java.util.Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            out.writeShort(keys.get(k));
            writeJsonVal(out, obj.opt(k), keys);
        }
    }

    private static void writeJsonVal(java.io.DataOutputStream out, Object v, Map<String, Integer> keys) throws IOException {
        if (v == null || v == JSONObject.NULL) {
            out.writeByte(TAG_NULL);
        } else if (v instanceof Boolean) {
            out.writeByte(TAG_BOOL);
            out.writeBoolean((Boolean) v);
        } else if (v instanceof Integer) {
            out.writeByte(TAG_INT);
            out.writeInt((Integer) v);
        } else if (v instanceof Long) {
            out.writeByte(TAG_LONG);
            out.writeLong((Long) v);
        } else if (v instanceof Number) {
            out.writeByte(TAG_DOUBLE);
            out.writeDouble(((Number) v).doubleValue());
        } else if (v instanceof String) {
            out.writeByte(TAG_STRING);
            writeStr(out, (String) v);
        } else if (v instanceof JSONObject) {
            out.writeByte(TAG_OBJECT);
            writeJsonObj(out, (JSONObject) v, keys);
        } else if (v instanceof JSONArray) {
            out.writeByte(TAG_ARRAY);
            JSONArray arr = (JSONArray) v;
            out.writeInt(arr.length());
            for (int i = 0; i < arr.length(); i++) writeJsonVal(out, arr.opt(i), keys);
        } else {
            out.writeByte(TAG_STRING);
            writeStr(out, String.valueOf(v));
        }
    }

    static JSONObject readJsonObj(java.io.DataInputStream in, String[] keys) throws Exception {
        int count = in.readUnsignedShort();
        JSONObject obj = new JSONObject();
        for (int i = 0; i < count; i++) {
            String k = keys[in.readUnsignedShort()];
            obj.put(k, readJsonVal(in, keys));
        }
        return obj;
    }

    private static Object readJsonVal(java.io.DataInputStream in, String[] keys) throws Exception {
        byte tag = in.readByte();
        switch (tag) {
            case TAG_NULL: return JSONObject.NULL;
            case TAG_BOOL: return in.readBoolean();
            case TAG_INT: return in.readInt();
            case TAG_LONG: return in.readLong();
            case TAG_DOUBLE: return in.readDouble();
            case TAG_STRING: return readStr(in);
            case TAG_OBJECT: return readJsonObj(in, keys);
            case TAG_ARRAY:
                int len = in.readInt();
                JSONArray arr = new JSONArray();
                for (int i = 0; i < len; i++) arr.put(readJsonVal(in, keys));
                return arr;
            default: throw new IOException("Bad binary tag: " + tag);
        }
    }

    private static void writeStr(java.io.DataOutputStream out, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readStr(java.io.DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len == 0) return "";
        if (len < 0 || len > 32 * 1024 * 1024) throw new IOException("缓存字段大小异常");
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String readUtf8(java.io.File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        int offset = 0;
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read < 0) break;
                offset += read;
            }
        }
        return new String(bytes, 0, offset, java.nio.charset.StandardCharsets.UTF_8);
    }

    static TidalClient.Track downloaded(Context context, Uri uri, String title, String artist, String album)
            throws Exception {
        if (!"content".equals(uri.getScheme())) throw new IOException("音频文件地址无效");
        String identity = DocumentsContract.isDocumentUri(context, uri)
                ? uri.getAuthority() + ":" + DocumentsContract.getDocumentId(uri) : uri.toString();
        return new TidalClient.Track(new JSONObject().put("id", localId(identity)).put("local_uri", uri.toString())
                .put("title", title).put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)));
    }

    static TidalClient.Track inspect(Context context, Uri uri, Uri root) throws Exception {
        return inspect(context, uri, root, null);
    }

    static TidalClient.Track inspect(Context context, Uri uri, Uri root, String knownFileName) throws Exception {
        if (!"content".equals(uri.getScheme())) throw new IOException("音频文件地址无效");
        String filename = knownFileName == null ? "" : knownFileName;
        if (filename.isEmpty()) {
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) filename = cursor.getString(0);
            }
        }
        if (filename == null || filename.isEmpty()) filename = "本地音频";
        String identity = DocumentsContract.isDocumentUri(context, uri)
                ? uri.getAuthority() + ":" + DocumentsContract.getDocumentId(uri) : uri.toString();
        long id = localId(identity);
        if (DsdTags.isDsdName(filename)) {
            // Android's retriever does not read DSF/DFF; this app plays them with its own decoder.
            DsdTags dsd = DsdTags.read(context, uri, false);
            if (dsd != null) return dsdTrack(dsd, id, uri, root, filename);
        }
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            metadata.setDataSource(context, uri);
            String audio = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            if (!"yes".equals(audio)) throw new IOException("未找到音轨");
            String title = field(metadata, MediaMetadataRetriever.METADATA_KEY_TITLE);
            JSONObject data = new JSONObject().put("id", id)
                    .put("local_uri", uri.toString()).put("local_root", root == null ? "" : root.toString())
                    .put("file_name", filename)
                    .put("album_artist", field(metadata, MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))
                    .put("genre", field(metadata, MediaMetadataRetriever.METADATA_KEY_GENRE))
                    .put("year", trackYear(metadata))
                    .put("track_number", field(metadata, MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER))
                    .put("disc_number", field(metadata, MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER))
                    .put("title", title.isEmpty() ? filename : title)
                    .put("duration", length(metadata))
                    .put("mime", field(metadata, MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
                    .put("artist", new JSONObject().put("name", field(metadata, MediaMetadataRetriever.METADATA_KEY_ARTIST)))
                    .put("album", new JSONObject().put("title", field(metadata, MediaMetadataRetriever.METADATA_KEY_ALBUM)));
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input != null) {
                    JSONObject tags = AudioTags.read(input);
                    copyNotes(data, tags);
                    if (tags.has("codec")) {
                        data.put("codec", tags.getString("codec")).put("sampleRate", tags.getInt("sampleRate"))
                                .put("bitDepth", tags.getInt("bitDepth"));
                    }
                }
            } catch (Exception ignored) {}
            readAudioFormat(context, uri, metadata, data);
            if (data.optString("composer").isEmpty()) data.put("composer", field(metadata, MediaMetadataRetriever.METADATA_KEY_COMPOSER));
            if (data.optString("lyricist").isEmpty()) data.put("lyricist", field(metadata, MediaMetadataRetriever.METADATA_KEY_WRITER));
            TidalClient.Track track = new TidalClient.Track(data);
            data.put("lossless", AudioSpec.isLosslessCodec(data.optString("codec"))
                    || AudioSpec.isLosslessCodec(AudioSpec.catalogue(track).format));
            return track;
        } finally {
            metadata.release();
        }
    }

    private static TidalClient.Track dsdTrack(DsdTags dsd, long id, Uri uri, Uri root, String filename) throws Exception {
        JSONObject data = new JSONObject().put("id", id)
                .put("local_uri", uri.toString()).put("local_root", root == null ? "" : root.toString())
                .put("file_name", filename)
                .put("album_artist", dsd.albumArtist)
                .put("genre", dsd.genre)
                .put("year", dsd.year)
                .put("track_number", dsd.track)
                .put("disc_number", dsd.disc)
                .put("title", dsd.title.isEmpty() ? filename : dsd.title)
                .put("duration", dsd.durationSeconds())
                .put("mime", "audio/dsd")
                .put("artist", new JSONObject().put("name", dsd.artist))
                .put("album", new JSONObject().put("title", dsd.album))
                .put("codec", "dsd").put("sampleRate", dsd.dsdRate).put("bitDepth", 1)
                .put("lossless", true);
        if (dsd.channels > 0) data.put("channels", dsd.channels);
        copyNotes(data, dsd.notes);
        return new TidalClient.Track(data);
    }

    /** Length in whole seconds, as TIDAL and NetEase songs give it; 0 when unknown. */
    private static long length(MediaMetadataRetriever metadata) {
        try {
            return Math.round(Long.parseLong(field(metadata, MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000.0);
        } catch (NumberFormatException unknown) {
            return 0;
        }
    }

    private static void readAudioFormat(Context context, Uri uri, MediaMetadataRetriever metadata, JSONObject data)
            throws org.json.JSONException {
        putPositive(data, "bitrate", field(metadata, MediaMetadataRetriever.METADATA_KEY_BITRATE));
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            putPositive(data, "sampleRate", field(metadata, MediaMetadataRetriever.METADATA_KEY_SAMPLERATE));
            putPositive(data, "bitDepth", field(metadata, MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE));
        }
        if (data.has("codec")) return; // The FLAC STREAMINFO block already identified this track.
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat track = extractor.getTrackFormat(i);
                String mime = track.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                data.put("codec", mime);
                if (track.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    int rate = track.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (rate > 0) data.put("sampleRate", rate);
                }
                break;
            }
        } catch (IOException | RuntimeException unsupported) {
            // Import the song even when its provider or Android extractor cannot inspect the codec.
        } finally {
            extractor.release();
        }
    }

    private static void putPositive(JSONObject data, String key, String value) throws org.json.JSONException {
        if (data.has(key)) return;
        try {
            int number = Integer.parseInt(value);
            if (number > 0) data.put(key, number);
        } catch (NumberFormatException ignored) { }
    }

    private static String trackYear(MediaMetadataRetriever metadata) {
        String year = field(metadata, MediaMetadataRetriever.METADATA_KEY_YEAR);
        if (year.matches("[0-9]{4}")) return year;
        String date = field(metadata, MediaMetadataRetriever.METADATA_KEY_DATE);
        return date.matches("[0-9]{4}.*") ? date.substring(0, 4) : "";
    }

    private static void copyNotes(JSONObject data, JSONObject notes) throws org.json.JSONException {
        for (String key : new String[]{"description", "label", "copyright", "upc", "composer", "lyricist", "producer",
                "work", "part", "conductor", "ensemble", "disc_subtitle"}) {
            String value = notes.optString(key).trim();
            if (!value.isEmpty()) data.put(key, value);
        }
        for (String rgKey : new String[]{"rgTrackGain", "rgAlbumGain", "rgTrackPeak", "rgAlbumPeak"}) {
            if (notes.has(rgKey)) {
                double v = notes.optDouble(rgKey, Double.NaN);
                if (Double.isFinite(v)) data.put(rgKey, v);
            }
        }
    }

    private static String field(MediaMetadataRetriever metadata, int key) {
        String value = metadata.extractMetadata(key);
        return value == null ? "" : value.trim();
    }
}
