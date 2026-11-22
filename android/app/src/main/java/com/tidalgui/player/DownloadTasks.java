package com.tidalgui.player;

import android.app.DownloadManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;

final class DownloadTasks {
    static final int HIGHEST = 4;
    static final String[] QUALITY_NAMES = {"High", "Low", "Low 96k", "Max", "最高可用（Max 或 High）"};

    static final class QualityUnavailable extends IOException {
        QualityUnavailable(String reason) { super(reason); }
    }

    static Audio resolveQuality(Resolve source, long track, int quality) throws Exception {
        if (quality != HIGHEST) return source.resolve(track, quality);
        Audio audio;
        try {
            audio = source.resolve(track, 3);
        } catch (QualityUnavailable | TidalClient.DownloadAccessDenied unavailable) {
            try {
                audio = source.resolve(track, 0);
            } catch (QualityUnavailable failure) {
                throw new QualityUnavailable("没有可保存的无损音源 · " + failure.getMessage());
            }
        }
        return new Audio(audio.uri, audio.format, "最高可用 · " + audio.resolution, audio.dash);
    }

    private static boolean requiresLossless(int quality) {
        return quality == 0 || quality == 3 || quality == HIGHEST;
    }

    /** Downloads of TIDAL tracks through this TIDAL login. */
    static Resolve tidal(TidalClient api) {
        return new Resolve() {
            @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
            @Override public Audio resolve(long track, int quality) throws Exception {
                TidalClient.DownloadAudio audio = api.downloadAudio(track, PlaybackService.QUALITIES[quality]);
                return new Audio(audio.uri, audio.extension, audio.resolution, audio.dash);
            }

            @Override public JSONObject lyrics(long track) throws Exception {
                return api.lyrics(track);
            }

            @Override public JSONObject albumNotes(String albumId) throws Exception {
                return api.releaseNotes(albumId);
            }

            @Override public JSONObject credits(long track) throws Exception {
                return api.trackCredits(track);
            }
        };
    }

    static Resolve netease(NeteaseClient api) {
        if (api == null) return null;
        return new Resolve() {
            @Override public Audio resolve(long track, int quality) throws Exception {
                NeteaseClient.Audio audio = api.audio(track, quality);
                NeteaseClient.verifyDownloadQuality(audio, quality);
                String resolution = NeteaseClient.levelName(audio.actualLevel);
                if (audio.bitrate > 0) resolution += " · " + audio.bitrate / 1000 + " kbps";
                return new Audio(audio.stream.uri, audio.format, resolution);
            }

            @Override public JSONObject lyrics(long track) throws Exception {
                return api.lyrics(track);
            }

            @Override public JSONObject albumNotes(String albumId) throws Exception {
                return api.albumNotes(albumId);
            }
        };
    }

    static Resolve qobuz(QobuzClient api) {
        if (api == null || !api.signedIn()) return null;
        return (track, quality) -> {
            QobuzClient.Audio audio = api.audio(track, QobuzClient.formatFor(quality));
            if ((quality == 0 || quality == 3) && !"flac".equals(audio.format)) {
                throw new QualityUnavailable("Qobuz 只返回了 " + audio.resolution() + "，未满足所选无损音质");
            }
            if (quality == 3 && audio.bitDepth <= 16) {
                throw new QualityUnavailable("这首歌在 Qobuz 上没有 Hi-Res 版本（最高 " + audio.resolution() + "）");
            }
            return new Audio(audio.stream.uri, audio.format, "Qobuz · " + audio.resolution() + (audio.downgraded ? "（已降级）" : ""));
        };
    }

    /** The album with its full metadata, or the fallback when it cannot be read. */
    static TidalClient.Collection album(TidalClient api, String id, TidalClient.Collection fallback) {
        try { return api.downloadAlbum(id); }
        catch (Exception ignored) { return fallback; }
    }

    /** The tracks with their album title, artist and disc count, for tags and album folders. */
    static List<TidalClient.Track> withAlbums(TidalClient api, List<TidalClient.Track> selected) throws Exception {
        java.util.Map<Long, TidalClient.Collection> albums = new java.util.HashMap<>();
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (TidalClient.Track track : selected) {
            if (track.albumId <= 0) {
                tracks.add(track);
                continue;
            }
            if (!albums.containsKey(track.albumId)) {
                albums.put(track.albumId, album(api, Long.toString(track.albumId), null));
            }
            TidalClient.Collection album = albums.get(track.albumId);
            if (album == null) {
                tracks.add(track);
                continue;
            }
            JSONObject data = new JSONObject(track.payload.toString());
            JSONObject release = data.getJSONObject("album");
            release.put("title", album.title).put("numberOfVolumes", album.volumes);
            if (!album.albumArtist.isEmpty()) release.put("artist", new JSONObject().put("name", album.albumArtist));
            tracks.add(new TidalClient.Track(data));
        }
        return tracks;
    }

    enum State { QUEUED, PREPARING, TRANSFERRING, WAITING, COMPLETE, FAILED, CANCELLED }

    interface Resolve {
        Audio resolve(long track, int quality) throws Exception;

        /** Lyrics in the TIDAL shape ("subtitles" holds synced LRC), or null when unavailable. */
        default JSONObject lyrics(long track) throws Exception { return null; }

        /** Album description, label, copyright, UPC and date. Empty when this source has none. */
        default JSONObject albumNotes(String albumId) throws Exception { return new JSONObject(); }

        /** Composer, lyricist and producer. Empty when this source has none. */
        default JSONObject credits(long track) throws Exception { return new JSONObject(); }
    }

    static final class Audio {
        final Uri uri;
        final String format;
        final String resolution;
        final byte[] dash;
        Audio(Uri uri, String format, String resolution) {
            this(uri, format, resolution, null);
        }

        Audio(Uri uri, String format, String resolution, byte[] dash) {
            this.dash = dash;
            this.uri = uri;
            this.format = format;
            this.resolution = resolution;
        }
    }

    static final class Job {
        final String id;
        final long track;
        final String title;
        final String artist;
        final String source;
        final int quality;
        String albumId = "";
        String albumTitle = "";
        String albumArtist = "";
        /** The release version of the song, e.g. "Live" or "2011 Remaster"; empty when none. */
        String version = "";
        /** Album cover: a TIDAL image id or a NetEase image URL. */
        String cover = "";
        String resolution = "";
        boolean verifiedLossless;
        boolean checkedDash;
        /**
         * The song was already in the local music library, saved some other way: the record only
         * points at that file, which is never replaced, repaired or given cover and lyrics files.
         */
        boolean adopted;
        /** A lossy file at this song's place, set aside once the lossless download is saved. */
        volatile Uri replaces;
        int number;
        int disc;
        int volumes;
        /** Tracks on this disc of the album (0 when unknown) and the release date, for tags. */
        int totalTracks;
        String date = "";
        String description = "";
        String label = "";
        String copyright = "";
        String upc = "";
        String composer = "";
        String lyricist = "";
        String producer = "";
        String batch = "";
        int order = Integer.MAX_VALUE;
        boolean hidden;
        Uri directory;
        State state = State.QUEUED;
        String error = "";
        long systemId;
        long bytes;
        long total = -1;
        /** When the download last ended (completed, failed or cancelled), epoch millis; 0 while running. */
        long finished;
        Uri document;
        Future<?> worker;
        int attempt;

        Job(String id, long track, String title, String artist, String source, int quality, Uri directory) {
            this.id = id;
            this.track = track;
            this.title = title;
            this.artist = artist;
            this.source = source;
            this.quality = quality;
            this.directory = directory;
        }

        Job(JSONObject saved) {
            this(saved.optString("id"), saved.optLong("track"), saved.optString("title"),
                    saved.optString("artist"), saved.optString("source"), saved.optInt("quality"),
                    parse(saved.optString("directory")));
            state = State.valueOf(saved.optString("state"));
            error = saved.optString("error");
            systemId = saved.optLong("systemId");
            document = parse(saved.optString("document"));
            albumId = saved.optString("albumId");
            albumTitle = saved.optString("albumTitle");
            albumArtist = saved.optString("albumArtist");
            version = saved.optString("version");
            cover = saved.optString("cover");
            totalTracks = saved.optInt("totalTracks");
            date = saved.optString("date");
            description = saved.optString("description");
            label = saved.optString("label");
            copyright = saved.optString("copyright");
            upc = saved.optString("upc");
            composer = saved.optString("composer");
            lyricist = saved.optString("lyricist");
            producer = saved.optString("producer");
            resolution = saved.optString("resolution");
            verifiedLossless = saved.optBoolean("verifiedLossless");
            checkedDash = saved.optBoolean("checkedDash");
            adopted = saved.optBoolean("adopted");
            number = saved.optInt("number");
            disc = saved.optInt("disc");
            volumes = saved.optInt("volumes");
            batch = saved.optString("batch");
            order = saved.optInt("order", Integer.MAX_VALUE);
            hidden = saved.optBoolean("hidden");
            finished = saved.optLong("finished");
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("id", id).put("track", track).put("title", title).put("artist", artist)
                    .put("source", source).put("quality", quality).put("directory", directory == null ? "" : directory.toString())
                    .put("state", state.name()).put("error", error).put("systemId", systemId)
                    .put("document", document == null ? "" : document.toString())
                    .put("albumId", albumId).put("albumTitle", albumTitle).put("batch", batch)
                    .put("albumArtist", albumArtist).put("version", version).put("cover", cover).put("totalTracks", totalTracks).put("date", date)
                    .put("description", description).put("label", label).put("copyright", copyright).put("upc", upc)
                    .put("composer", composer).put("lyricist", lyricist).put("producer", producer)
                    .put("resolution", resolution).put("verifiedLossless", verifiedLossless).put("checkedDash", checkedDash).put("number", number)
                    .put("disc", disc).put("volumes", volumes)
                    .put("order", order).put("hidden", hidden).put("adopted", adopted).put("finished", finished);
        }

        boolean active() {
            return state == State.QUEUED || state == State.PREPARING || state == State.TRANSFERRING || state == State.WAITING;
        }

        static Uri parse(String uri) { return uri.isEmpty() ? null : Uri.parse(uri); }
    }

    private static DownloadTasks instance;
    static synchronized DownloadTasks get(Context context) {
        if (instance == null) instance = new DownloadTasks(context.getApplicationContext());
        return instance;
    }

    /** Told about each finished download (after its cover and lyrics are saved), on the download thread. */
    interface Saved {
        void saved(Uri document);
    }

    private volatile Saved saved;

    void setSavedListener(Saved listener) {
        saved = listener;
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final DownloadManager system;
    /** Songs downloaded at the same time; the user picks 1–{@link #MAX_PARALLEL} in settings. */
    static final int MAX_PARALLEL = 5;
    private static final String PARALLEL = "parallel_downloads";
    private final java.util.concurrent.ThreadPoolExecutor queue;
    private final Map<String, Job> jobs = new LinkedHashMap<>();

    private DownloadTasks(Context context) {
        this.context = context;
        preferences = context.getSharedPreferences("music_downloads", Context.MODE_PRIVATE);
        int parallel = Math.max(1, Math.min(MAX_PARALLEL, preferences.getInt(PARALLEL, 3)));
        queue = new java.util.concurrent.ThreadPoolExecutor(parallel, parallel, 30, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
        queue.allowCoreThreadTimeOut(true);
        system = context.getSystemService(DownloadManager.class);
        boolean interrupted = false;
        try {
            JSONArray saved = new JSONArray(preferences.getString("jobs", "[]"));
            for (int i = 0; i < saved.length(); i++) {
                Job job = new Job(saved.getJSONObject(i));
                if (job.active() && job.systemId == 0) {
                    deleteDocument(job.document);
                    job.document = null;
                    job.state = State.FAILED;
                    job.error = "下载中断，可重新下载";
                    interrupted = true;
                }
                jobs.put(job.id, job);
            }
        } catch (Exception ignored) { /* Keep previously decoded jobs. */ }
        if (interrupted) save();
    }

    /** What has been downloaded, for marking songs and albums in lists so they are not fetched twice. */
    static final class Downloaded {
        private final Map<String, String> tracks = new java.util.HashMap<>();
        private final Map<String, Integer> albums = new java.util.HashMap<>();
        /**
         * Songs in the local music library by title and artist, for files with no download record,
         * with the lengths in seconds of the copies, e.g. "215,0" (0 when a length is unknown).
         */
        private final Map<String, String> named = new java.util.HashMap<>();
        /** {@link #named} as another device sent it: hashed keys (see {@link #hash}) and lengths. */
        private final Map<String, String> hashed = new java.util.HashMap<>();
        /** Songs of each local album by album title and album artist. */
        private final Map<String, Integer> namedAlbums = new java.util.HashMap<>();

        private static String source(TidalClient.Track track) {
            return track.isNetease() ? "网易云" : track.isQobuz() ? "Qobuz" : "TIDAL";
        }

        /** "已下载 · Max", "本地已有", or null when the song is on neither list. */
        String label(TidalClient.Track track) {
            if (track.isLocal()) return null;
            String quality = tracks.get(source(track) + ":" + track.id);
            if (quality != null) return quality.isEmpty() ? "已下载" : "已下载 · " + quality;
            for (String key : nameKeys(track)) {
                String lengths = named.get(key);
                if (lengths == null && !hashed.isEmpty()) lengths = hashed.get(hash(key));
                if (lengths != null && anySameLength(lengths, length(track))) return "本地已有";
            }
            return null;
        }

        /** Whether one of the comma-separated lengths matches {@code length} (see {@link #sameLength}). */
        private static boolean anySameLength(String lengths, long length) {
            if (lengths.isEmpty()) return true;
            for (String value : lengths.split(",")) {
                try {
                    if (sameLength(Long.parseLong(value), length)) return true;
                } catch (NumberFormatException unknown) {
                    return true;
                }
            }
            return false;
        }

        /** Songs of this album already downloaded, or found in the local music library. */
        int album(TidalClient.Collection album) {
            Integer count = albums.get((album.isNetease() ? "网易云" : album.isQobuz() ? "Qobuz" : "TIDAL") + ":" + album.id);
            Integer local = album.kind == TidalClient.Collection.Kind.ALBUM
                    ? namedAlbums.get(albumKey(album.title, album.albumArtist.isEmpty() ? album.subtitle : album.albumArtist))
                    : null;
            return Math.max(count == null ? 0 : count, local == null ? 0 : local);
        }

        boolean isEmpty() {
            return tracks.isEmpty() && named.isEmpty() && hashed.isEmpty();
        }

        void addLibrary(List<TidalClient.Track> library) {
            for (TidalClient.Track track : library) {
                String title = fileTitle(track.title);
                String key = nameKey(title, track.artist);
                if (key == null) continue;
                String lengths = named.get(key);
                named.put(key, (lengths == null ? "" : lengths + ",") + length(track));
                if (lengths != null) continue;
                String albumArtist = track.payload.optString("album_artist");
                String album = albumKey(track.album, albumArtist.isEmpty() ? track.artist : albumArtist);
                if (album == null) continue;
                Integer count = namedAlbums.get(album);
                namedAlbums.put(album, count == null ? 1 : count + 1);
            }
        }

        /** Sent to devices that control this one, so their lists mark what is saved here. */
        JSONObject toJson() throws org.json.JSONException {
            JSONObject result = new JSONObject().put("tracks", new JSONObject(tracks))
                    .put("albums", new JSONObject(albums)).put("namedAlbums", new JSONObject(namedAlbums));
            // The reply travels through the relay (1 MB per request), so library songs go as
            // compact "hash=length,length;…" entries, as many as fit.
            int room = 850_000 - result.toString().length();
            StringBuilder songs = new StringBuilder();
            for (Map.Entry<String, String> song : named.entrySet()) {
                String entry = hash(song.getKey()) + "=" + song.getValue();
                if (songs.length() + entry.length() + 1 > room) break;
                if (songs.length() > 0) songs.append(';');
                songs.append(entry);
            }
            return result.put("namedHashes", songs.toString());
        }

        static Downloaded fromJson(JSONObject data) {
            Downloaded result = new Downloaded();
            if (data == null) return result;
            JSONObject tracks = data.optJSONObject("tracks");
            for (java.util.Iterator<String> keys = tracks == null ? null : tracks.keys(); keys != null && keys.hasNext(); ) {
                String key = keys.next();
                result.tracks.put(key, tracks.optString(key));
            }
            JSONObject albums = data.optJSONObject("albums");
            for (java.util.Iterator<String> keys = albums == null ? null : albums.keys(); keys != null && keys.hasNext(); ) {
                String key = keys.next();
                result.albums.put(key, albums.optInt(key));
            }
            JSONObject named = data.optJSONObject("named");
            for (java.util.Iterator<String> keys = named == null ? null : named.keys(); keys != null && keys.hasNext(); ) {
                String key = keys.next();
                result.named.put(key, named.optString(key));
            }
            for (String entry : data.optString("namedHashes").split(";")) {
                int split = entry.indexOf('=');
                if (split > 0) result.hashed.put(entry.substring(0, split), entry.substring(split + 1));
            }
            // Devices from before lengths were sent list the keys only.
            JSONArray listed = named == null ? data.optJSONArray("named") : null;
            for (int i = 0; listed != null && i < listed.length(); i++) result.named.put(listed.optString(i), "");
            JSONObject namedAlbums = data.optJSONObject("namedAlbums");
            for (java.util.Iterator<String> keys = namedAlbums == null ? null : namedAlbums.keys(); keys != null && keys.hasNext(); ) {
                String key = keys.next();
                result.namedAlbums.put(key, namedAlbums.optInt(key));
            }
            return result;
        }
    }

    /** A 48-bit FNV-1a hash of a song key, in hex: short, and a false match is about one in 10¹⁰. */
    static String hash(String key) {
        long value = 0xcbf29ce484222325L;
        for (byte part : key.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            value ^= part & 0xff;
            value *= 0x100000001b3L;
        }
        return Long.toHexString(value & 0xffffffffffffL);
    }

    /** A song's length in seconds; 0 when unknown. */
    static long length(TidalClient.Track track) {
        return Math.max(0, track.payload.optLong("duration"));
    }

    /**
     * Whether two lengths in seconds may be the same recording: within 3 seconds, or either
     * unknown. Live and other versions of the same title usually differ by more.
     */
    static boolean sameLength(long a, long b) {
        return a <= 0 || b <= 0 || Math.abs(a - b) <= 3;
    }

    /** Whether a local music library file is lossless, from its scan or else its file name. */
    static boolean lossless(TidalClient.Track local) {
        if (local.payload.has("lossless")) return local.payload.optBoolean("lossless");
        String name = local.payload.optString("file_name", local.title).toLowerCase(java.util.Locale.ROOT);
        return name.matches(".*\\.(flac|wav|ape|wv|aiff?|alac|dsf|dff)$");
    }

    /** Title and artist as one comparable key, e.g. "yellow|coldplay"; null when either is unknown. */
    static String nameKey(String title, String artist) {
        String name = normalize(title);
        String by = normalize(firstArtist(artist));
        return name.isEmpty() || by.isEmpty() ? null : name + "|" + by;
    }

    private static String albumKey(String album, String artist) {
        String name = normalize(album);
        String by = normalize(firstArtist(artist));
        return name.isEmpty() || by.isEmpty() ? null : name + "|" + by;
    }

    /** Keys a TIDAL or NetEase song may be stored under: with and without its version, e.g. "(Live)". */
    static List<String> nameKeys(TidalClient.Track track) {
        List<String> keys = new ArrayList<>();
        String plain = nameKey(track.title, track.artist);
        if (plain != null) keys.add(plain);
        String version = track.payload.optString("version");
        if (!version.isEmpty() && !"null".equals(version)) {
            String full = nameKey(track.title + " (" + version + ")", track.artist);
            if (full != null) keys.add(full);
        }
        return keys;
    }

    private static final java.util.regex.Pattern FILE_NAME = java.util.regex.Pattern.compile(
            "(?i)^(?:\\d{1,2}-)?\\d{1,3}[ .\\-_]+(.+)\\.(flac|wav|mp3|m4a|aac|ogg|oga|opus|ape|wv|aiff?|alac|dsf|dff|wma)$");
    private static final java.util.regex.Pattern EXTENSION = java.util.regex.Pattern.compile(
            "(?i)\\.(flac|wav|mp3|m4a|aac|ogg|oga|opus|ape|wv|aiff?|alac|dsf|dff|wma)$");

    /** A song title; untagged files are titled by file name, e.g. "01. Yellow.flac". */
    static String fileTitle(String title) {
        java.util.regex.Matcher numbered = FILE_NAME.matcher(title);
        if (numbered.matches()) return numbered.group(1);
        return EXTENSION.matcher(title).replaceFirst("");
    }

    private static String firstArtist(String artist) {
        if (artist == null) return "";
        return artist.split("\\s*(,|;|&|/|、|，| feat\\.? | ft\\.? )\\s*", 2)[0];
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String text = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        return text.replaceAll("[\\s\\p{Punct}·・—–‘’“”「」『』《》（）【】]+", "");
    }

    private Downloaded downloadedCache;
    private String downloadedStamp = "";

    /**
     * Saved songs: the download records plus, for files saved some other way or before records
     * were kept, the local music library. {@code libraryRevision} changes whenever the library does.
     */
    synchronized Downloaded downloaded(long libraryRevision) {
        String stamp = revision + ":" + jobs.size() + ":" + libraryRevision + ":" + (library != null);
        if (downloadedCache != null && stamp.equals(downloadedStamp)) return downloadedCache;
        Downloaded result = new Downloaded();
        for (Job job : jobs.values()) {
            if (job.state != State.COMPLETE) continue;
            // The quality actually saved, e.g. "Max" from "Max · HiRes FLAC · 24 bit / 96 kHz".
            String quality = job.resolution.isEmpty() ? (job.quality < QUALITY_NAMES.length && job.quality != HIGHEST
                    ? QUALITY_NAMES[job.quality] : "") : job.resolution.split(" · ")[0];
            if (result.tracks.put(job.source + ":" + job.track, quality) == null && !job.albumId.isEmpty()) {
                String albumKey = job.source + ":" + job.albumId;
                Integer count = result.albums.get(albumKey);
                result.albums.put(albumKey, count == null ? 1 : count + 1);
            }
        }
        if (library != null) result.addLibrary(library.search("", null));
        downloadedCache = result;
        downloadedStamp = stamp;
        return result;
    }

    private LocalLibrary library;

    /** The local music library, consulted so songs already on the phone are not downloaded again. */
    synchronized void attach(LocalLibrary library) {
        this.library = library;
        checkFiles();
    }

    private final ExecutorService checker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean checking = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Look for downloaded songs whose files were deleted outside the app, so lists stop marking
     * them downloaded: their records turn into failed downloads ("文件已不存在") that can be
     * retried, or are dropped when already removed from the list. Runs in the background.
     */
    void checkFiles() {
        if (!checking.compareAndSet(false, true)) return;
        checker.submit(() -> {
            try {
                List<Job> complete = new ArrayList<>();
                synchronized (this) {
                    for (Job job : jobs.values()) if (job.state == State.COMPLETE) complete.add(job);
                }
                List<Job> missing = new ArrayList<>();
                for (Job job : complete) if (available(job) == null) missing.add(job);
                // Most files gone at once more likely means the storage or folder access is
                // unavailable for now (an SD card, a revoked folder) than that they were deleted.
                if (missing.isEmpty() || (missing.size() > 10 && missing.size() * 2 > complete.size())) return;
                synchronized (this) {
                    for (Job job : missing) {
                        if (jobs.get(job.id) != job || job.state != State.COMPLETE) continue;
                        if (job.hidden) {
                            jobs.remove(job.id);
                            continue;
                        }
                        job.state = State.FAILED;
                        job.error = "文件已不存在";
                        job.document = null;
                    }
                    revision++;
                    save();
                }
            } finally {
                checking.set(false);
            }
        });
    }

    /** Goes up whenever a download adds or removes a file, so file browsers know to reload. */
    private long revision;
    /** Album notes fetched once per source and album while a batch is downloading. */
    private final java.util.concurrent.ConcurrentHashMap<String, JSONObject> releaseNoteCache = new java.util.concurrent.ConcurrentHashMap<>();

    int parallel() {
        return queue.getCorePoolSize();
    }

    /** Change how many songs download at once; running downloads continue, the queue adapts. */
    synchronized void setParallel(int count) {
        int parallel = Math.max(1, Math.min(MAX_PARALLEL, count));
        preferences.edit().putInt(PARALLEL, parallel).apply();
        if (parallel > queue.getMaximumPoolSize()) {
            queue.setMaximumPoolSize(parallel);
            queue.setCorePoolSize(parallel);
        } else {
            queue.setCorePoolSize(parallel);
            queue.setMaximumPoolSize(parallel);
        }
    }

    synchronized long revision() {
        refreshActive();
        return revision;
    }

    synchronized int add(List<TidalClient.Track> tracks, String source, int quality, Uri directory, Resolve resolve) {
        return add(tracks, source, quality, directory, resolve, null);
    }

    synchronized int add(List<TidalClient.Track> tracks, String source, int quality, Uri directory, Resolve resolve,
                        TidalClient.Collection album) {
        refreshActive();
        String batchId = album == null ? "" : source + ":" + album.id + ":" + quality + ":" + directory;
        int skipped = 0;
        // Tracks per disc of the album, for TOTALTRACKS tags.
        Map<Integer, Integer> perDisc = new java.util.HashMap<>();
        if (album != null) {
            for (TidalClient.Track track : tracks) {
                int disc = track.payload.optInt("volumeNumber", 1);
                Integer count = perDisc.get(disc);
                perDisc.put(disc, count == null ? 1 : count + 1);
            }
        }
        Resolve batch = new Resolve() {
            private volatile TidalClient.DownloadAccessDenied denied;

            @Override public Audio resolve(long track, int quality) throws Exception {
                if (denied != null) throw denied;
                try {
                    return resolve.resolve(track, quality);
                } catch (TidalClient.DownloadAccessDenied error) {
                    if (error.sessionDenied) denied = error;
                    throw error;
                }
            }

            @Override public JSONObject lyrics(long track) throws Exception {
                return resolve.lyrics(track);
            }

            @Override public JSONObject albumNotes(String albumId) throws Exception {
                return resolve.albumNotes(albumId);
            }

            @Override public JSONObject credits(long track) throws Exception {
                return resolve.credits(track);
            }
        };
        Map<String, List<TidalClient.Track>> libraryIndex = libraryIndex();
        for (int index = 0; index < tracks.size(); index++) {
            TidalClient.Track track = tracks.get(index);
            Job reusable = null;
            Job failed = null;
            for (Job job : jobs.values()) {
                if (job.track != track.id || !job.source.equals(source) || job.quality != quality
                        || !java.util.Objects.equals(job.directory, directory)) continue;
                if (job.active() || (job.state == State.COMPLETE && (job.verifiedLossless || !requiresLossless(quality))
                        && (quality != HIGHEST || !"TIDAL".equals(source) || job.checkedDash)
                        && available(job) != null)) {
                    reusable = job;
                    break;
                }
                if (job.state == State.FAILED || job.state == State.CANCELLED) failed = job;
            }
            if (reusable != null) {
                if (album != null) {
                    assignAlbum(reusable, track, album, batchId, index, perDisc);
                }
                reusable.hidden = false;
                // Already downloaded: check its tags, cover and lyrics, and repair what is missing.
                if (reusable.state == State.COMPLETE) verify(reusable, batch);
                skipped++;
                continue;
            }
            TidalClient.Track owned = libraryCopy(track, libraryIndex, quality);
            if (owned != null) {
                // Already on the phone, e.g. copied over or downloaded before records were kept.
                if (failed != null) jobs.remove(failed.id);
                Job job = new Job(UUID.randomUUID().toString(), track.id, track.title, track.artist, source, quality, directory);
                assignAlbum(job, track, album, batchId, index, perDisc);
                job.state = State.COMPLETE;
                job.document = owned.localUri;
                job.resolution = "本地已有";
                job.adopted = true;
                job.verifiedLossless = true;
                job.checkedDash = true;
                jobs.put(job.id, job);
                revision++;
                skipped++;
                continue;
            }
            if (failed != null) {
                if (album != null) assignAlbum(failed, track, album, batchId, index, perDisc);
                reset(failed, directory, batch);
                continue;
            }
            Job job = new Job(UUID.randomUUID().toString(), track.id, track.title, track.artist, source, quality, directory);
            assignAlbum(job, track, album, batchId, index, perDisc);
            jobs.put(job.id, job);
            submit(job, batch);
        }
        save();
        return skipped;
    }

    /** Local music library songs by title and artist (see {@link #nameKey}). */
    private Map<String, List<TidalClient.Track>> libraryIndex() {
        Map<String, List<TidalClient.Track>> index = new java.util.HashMap<>();
        if (library == null) return index;
        for (TidalClient.Track track : library.search("", null)) {
            if (track.localUri == null) continue;
            String key = nameKey(fileTitle(track.title), track.artist);
            if (key == null) continue;
            List<TidalClient.Track> copies = index.get(key);
            if (copies == null) index.put(key, copies = new ArrayList<>());
            copies.add(track);
        }
        return index;
    }

    /**
     * A copy of the song in the local music library: same title, first artist and length, and
     * lossless when a lossless quality is asked for, so a local MP3 does not stop a FLAC download.
     */
    private TidalClient.Track libraryCopy(TidalClient.Track track, Map<String, List<TidalClient.Track>> index,
                                          int quality) {
        for (String key : nameKeys(track)) {
            List<TidalClient.Track> copies = index.get(key);
            if (copies == null) continue;
            for (TidalClient.Track owned : copies) {
                if (!sameLength(length(owned), length(track))) continue;
                if (requiresLossless(quality) && !lossless(owned)) continue;
                if (openable(owned.localUri)) return owned;
            }
        }
        return null;
    }

    private boolean openable(Uri uri) {
        try (android.content.res.AssetFileDescriptor file = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            return file != null;
        } catch (Exception missing) {
            return false;
        }
    }

    private void assignAlbum(Job job, TidalClient.Track track, TidalClient.Collection album, String batch, int index,
                             Map<Integer, Integer> perDisc) {
        job.albumId = album == null ? (track.albumId == 0 ? "" : Long.toString(track.albumId)) : album.id;
        job.albumTitle = album == null ? track.album : album.title;
        String version = track.payload == null ? "" : track.payload.optString("version");
        job.version = "null".equals(version) ? "" : version.trim();
        job.cover = album != null && !album.cover.isEmpty() ? album.cover : track.cover;
        JSONObject release = track.payload.optJSONObject("album");
        JSONObject author = release == null ? null : release.optJSONObject("artist");
        job.albumArtist = album != null && !album.albumArtist.isEmpty() ? album.albumArtist
                : author == null ? track.artist : author.optString("name", track.artist);
        job.number = track.payload.optInt("trackNumber", album == null ? 0 : index + 1);
        job.disc = track.payload.optInt("volumeNumber", 1);
        job.volumes = album == null ? (release == null ? 1 : release.optInt("numberOfVolumes", 1)) : album.volumes;
        Integer count = perDisc.get(job.disc);
        job.totalTracks = count == null ? 0 : count;
        job.date = releaseDate(track, album);
        job.batch = batch;
        job.order = album == null ? track.payload.optInt("trackNumber", Integer.MAX_VALUE) : index;
    }

    synchronized void retry(String id, Uri directory, Resolve resolve) {
        Job job = jobs.get(id);
        if (job == null || (job.state != State.FAILED && job.state != State.CANCELLED)) return;
        reset(job, directory, resolve);
        save();
    }

    /** Why a download failed, which decides the fix offered for it. */
    enum Failure {
        /** The chosen quality is not available: retry at a lower one. */
        QUALITY("音质不满足"),
        /** Needs a membership, a purchase or account rights: try the other source. */
        MEMBER("需会员或权限"),
        /** No copyright, taken down or not in this region: try the other source. */
        UNAVAILABLE("无版权或不可用"),
        /** Network and everything else: retry as is. */
        OTHER("其他原因");

        final String label;

        Failure(String label) { this.label = label; }
    }

    static Failure failure(String error) {
        if (error == null) return Failure.OTHER;
        if (error.contains("曲目不可用") || error.contains("版权") || error.contains("下架")) return Failure.UNAVAILABLE;
        if (error.contains("试听") || error.contains("会员") || error.contains("拒绝了当前会话")) return Failure.MEMBER;
        if (error.contains("未满足所选") || error.contains("无损音源") || error.contains("只返回")
                || error.contains("无法确认 Max")) return Failure.QUALITY;
        return Failure.OTHER;
    }

    /** The next quality down (Max or 最高可用 → High → Low → Low 96k); -1 below the lowest. */
    static int lowerQuality(int quality) {
        switch (quality) {
            case HIGHEST: return 1;
            case 3: return 0;
            case 0: return 1;
            case 1: return 2;
            default: return -1;
        }
    }

    /** The other catalogue to look for a song in when this one cannot provide it. */
    static String otherSource(String source) {
        return "网易云".equals(source) ? "TIDAL" : "网易云";
    }

    /** A new download in place of a failed or cancelled one, keeping its album, folder and place in the album. */
    private Job successor(Job from, long track, String title, String artist, String source, int quality) {
        Job job = new Job(UUID.randomUUID().toString(), track, title, artist, source, quality, from.directory);
        job.albumId = from.albumId;
        job.albumTitle = from.albumTitle;
        job.albumArtist = from.albumArtist;
        job.version = from.version;
        job.cover = from.cover;
        job.number = from.number;
        job.disc = from.disc;
        job.volumes = from.volumes;
        job.totalTracks = from.totalTracks;
        job.date = from.date;
        job.batch = from.batch;
        job.order = from.order;
        return job;
    }

    /** Download a failed song again at {@code quality}; false when it is not failed or cancelled. */
    synchronized boolean retryAt(String id, int quality, Resolve resolve) {
        Job old = jobs.get(id);
        if (old == null || quality < 0 || (old.state != State.FAILED && old.state != State.CANCELLED)) return false;
        Job job = successor(old, old.track, old.title, old.artist, old.source, quality);
        jobs.remove(id);
        jobs.put(job.id, job);
        submit(job, resolve);
        save();
        return true;
    }

    /**
     * Download {@code track} from {@code source} instead of the failed song {@code id}: the file
     * keeps the failed one's album folder, track number and place in its album group.
     */
    synchronized boolean replace(String id, TidalClient.Track track, String source, Resolve resolve) {
        Job old = jobs.get(id);
        if (old == null || (old.state != State.FAILED && old.state != State.CANCELLED)) return false;
        Job job = successor(old, track.id, track.title, track.artist, source, old.quality);
        String version = track.payload.optString("version");
        if (!version.isEmpty() && !"null".equals(version)) job.version = version.trim();
        if (job.cover.isEmpty()) job.cover = track.cover;
        jobs.remove(id);
        jobs.put(job.id, job);
        submit(job, resolve);
        save();
        return true;
    }

    synchronized Job job(String id) {
        return jobs.get(id);
    }

    synchronized List<Job> batch(String batch) {
        List<Job> result = new ArrayList<>();
        if (batch == null || batch.isEmpty()) return result;
        for (Job job : jobs.values()) if (batch.equals(job.batch)) result.add(job);
        java.util.Collections.sort(result, (a, b) -> Integer.compare(a.order, b.order));
        return result;
    }

    /** Problems found in a downloaded album by {@link #checkAlbum}. */
    static final class AlbumCheck {
        int total;
        int complete;
        int active;
        final List<String> notSaved = new ArrayList<>();
        final List<String> missingFiles = new ArrayList<>();
        final List<String> incompleteTags = new ArrayList<>();
        /** e.g. "第 1 碟缺 3、5 号" or "7 号重复". */
        final List<String> numbering = new ArrayList<>();

        boolean ok() {
            return notSaved.isEmpty() && missingFiles.isEmpty() && incompleteTags.isEmpty() && numbering.isEmpty();
        }

        /** Something a repair can fix (numbering problems need a different download). */
        boolean repairable() {
            return !notSaved.isEmpty() || !missingFiles.isEmpty() || !incompleteTags.isEmpty();
        }

        String summary() {
            if (active > 0) return "还有 " + active + " 首在下载，完成后再检查";
            if (ok()) return "完整 · " + complete + "/" + total + " 首，标签与封面齐全";
            StringBuilder text = new StringBuilder("已保存 " + complete + "/" + total + " 首");
            part(text, "未下载", notSaved);
            part(text, "文件丢失", missingFiles);
            part(text, "标签或封面不完整", incompleteTags);
            if (!numbering.isEmpty()) text.append("\n曲目号：").append(android.text.TextUtils.join("；", numbering));
            return text.toString();
        }

        private static void part(StringBuilder text, String label, List<String> names) {
            if (names.isEmpty()) return;
            text.append("\n").append(label).append(" ").append(names.size()).append(" 首：");
            int shown = Math.min(6, names.size());
            for (int i = 0; i < shown; i++) text.append(i == 0 ? "" : "、").append(names.get(i));
            if (names.size() > shown) text.append(" 等");
        }

        JSONObject json() throws org.json.JSONException {
            return new JSONObject().put("total", total).put("complete", complete).put("active", active)
                    .put("ok", ok()).put("repairable", repairable()).put("summary", summary())
                    .put("notSaved", notSaved.size()).put("missingFiles", missingFiles.size())
                    .put("incompleteTags", incompleteTags.size()).put("numbering", numbering.size());
        }
    }

    /**
     * Check a downloaded album: every song saved, its file still there with tags and cover, and
     * track numbers without gaps or repeats on each disc. Reads the files: not on the main thread.
     */
    AlbumCheck checkAlbum(String batch) {
        AlbumCheck check = new AlbumCheck();
        List<Job> album = batch(batch);
        check.total = album.size();
        Map<Integer, java.util.TreeMap<Integer, Integer>> discs = new java.util.TreeMap<>();
        Map<Integer, Integer> discTotals = new java.util.HashMap<>();
        for (Job job : album) {
            if (job.active()) {
                check.active++;
                continue;
            }
            if (job.state != State.COMPLETE) {
                check.notSaved.add(job.title);
                continue;
            }
            Uri file = available(job);
            if (file == null) {
                check.missingFiles.add(job.title);
                continue;
            }
            check.complete++;
            if (!job.adopted) {
                try (java.io.InputStream input = context.getContentResolver().openInputStream(file)) {
                    if (input != null && !AudioTags.complete(input)) check.incompleteTags.add(job.title);
                } catch (Exception unreadable) {
                    check.incompleteTags.add(job.title);
                }
            }
            if (job.number > 0) {
                int disc = Math.max(1, job.disc);
                java.util.TreeMap<Integer, Integer> numbers = discs.get(disc);
                if (numbers == null) discs.put(disc, numbers = new java.util.TreeMap<>());
                Integer seen = numbers.get(job.number);
                numbers.put(job.number, seen == null ? 1 : seen + 1);
                if (job.totalTracks > 0) discTotals.put(disc, Math.max(job.totalTracks, discTotals.containsKey(disc) ? discTotals.get(disc) : 0));
            }
        }
        boolean several = discs.size() > 1;
        for (Map.Entry<Integer, java.util.TreeMap<Integer, Integer>> disc : discs.entrySet()) {
            java.util.TreeMap<Integer, Integer> numbers = disc.getValue();
            String prefix = several ? "第 " + disc.getKey() + " 碟" : "";
            List<String> repeated = new ArrayList<>();
            for (Map.Entry<Integer, Integer> number : numbers.entrySet()) {
                if (number.getValue() > 1) repeated.add(String.valueOf(number.getKey()));
            }
            if (!repeated.isEmpty()) check.numbering.add(prefix + android.text.TextUtils.join("、", repeated) + " 号重复");
            // Only songs that were never part of the download count as gaps: failed ones are listed above.
            Integer last = discTotals.get(disc.getKey());
            int end = Math.max(numbers.lastKey(), last == null ? 0 : last);
            if (end - numbers.size() > 30) continue;
            List<String> gaps = new ArrayList<>();
            for (int n = 1; n <= end; n++) {
                if (!numbers.containsKey(n) && !numberedIn(album, disc.getKey(), n)) gaps.add(String.valueOf(n));
            }
            if (!gaps.isEmpty()) check.numbering.add(prefix + "缺 " + android.text.TextUtils.join("、", gaps) + " 号");
        }
        return check;
    }

    private static boolean numberedIn(List<Job> album, int disc, int number) {
        for (Job job : album) if (Math.max(1, job.disc) == disc && job.number == number) return true;
        return false;
    }

    /**
     * Fix what {@link #checkAlbum} finds: download failed, cancelled and missing songs again, and
     * re-check saved ones, which redownloads untagged files and adds a missing cover or lyrics.
     * {@code resolve} gives the source of each song; returns how many songs it acted on.
     */
    interface Sources {
        /** The download source for "TIDAL" or "网易云"; null when it is not connected. */
        Resolve of(String source);
    }

    int repairAlbum(String batch, Sources resolve) {
        // Files are looked at outside the lock, as in checkFiles: storage can be slow.
        List<Job> album = batch(batch);
        java.util.Set<Job> missing = new java.util.HashSet<>();
        for (Job job : album) if (job.state == State.COMPLETE && available(job) == null) missing.add(job);
        int count = 0;
        synchronized (this) {
            for (Job job : album) {
                if (jobs.get(job.id) != job || job.active()) continue;
                Resolve source = resolve.of(job.source);
                if (source == null) continue;
                if (job.state == State.COMPLETE && !missing.contains(job)) verify(job, source);
                else {
                    job.document = null;
                    reset(job, job.directory, source);
                }
                count++;
            }
            save();
        }
        return count;
    }

    /** Release date from the album or the track's album, e.g. "2004-01-01"; "" when unknown. */
    private static String releaseDate(TidalClient.Track track, TidalClient.Collection album) {
        JSONObject release = track.payload.optJSONObject("album");
        String date = release == null ? "" : release.optString("releaseDate");
        if (date.isEmpty()) date = track.payload.optString("releaseDate");
        if (date.isEmpty()) date = track.payload.optString("streamStartDate");
        if (date.isEmpty() && track.payload.optLong("publishTime") > 0) {
            date = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                    .format(new java.util.Date(track.payload.optLong("publishTime")));
        }
        return date.length() >= 10 ? date.substring(0, 10) : date;
    }

    /**
     * For a song already downloaded: when it lacks tags or an embedded cover (as downloads from
     * before tagging do), delete it and download it again; otherwise add a missing cover.jpg or
     * .lrc. Runs on the download queue.
     */
    private void verify(Job job, Resolve resolve) {
        if (job.adopted) return;
        Uri file = available(job);
        if (file == null) return;
        int attempt = job.attempt;
        queue.submit(() -> {
            boolean tagged;
            try (java.io.InputStream input = context.getContentResolver().openInputStream(file)) {
                tagged = input == null || AudioTags.complete(input);
            } catch (Exception unreadable) {
                tagged = true;
            }
            if (tagged) {
                MusicDownload.saveExtras(context, job, MusicDownload.extension(context, file), job.directory, job.document, resolve);
                synchronized (this) { revision++; }
                return;
            }
            synchronized (this) {
                if (job.attempt != attempt || job.state != State.COMPLETE) return;
                if (job.systemId == 0) deleteDocument(job.document);
                job.document = null;
                revision++;
                reset(job, job.directory, resolve);
                save();
            }
        });
    }

    private void reset(Job job, Uri directory, Resolve resolve) {
        if (job.systemId > 0) system.remove(job.systemId);
        job.systemId = 0;
        job.directory = directory;
        job.error = "";
        job.resolution = "";
        job.verifiedLossless = false;
        job.total = -1;
        job.bytes = 0;
        job.state = State.QUEUED;
        submit(job, resolve);
    }

    private void submit(Job job, Resolve resolve) {
        int attempt = ++job.attempt;
        if (PureLocal.on()) {
            // No network in pure local mode: wait, and continue when it is turned off (see release).
            job.state = State.CANCELLED;
            job.error = HELD;
            job.worker = null;
            return;
        }
        job.worker = queue.submit(() -> run(job, attempt, resolve));
    }

    private void run(Job job, int attempt, Resolve resolve) {
        final Uri directory;
        synchronized (this) {
            if (!current(job, attempt)) return;
            directory = job.directory;
            job.state = State.PREPARING;
            save();
        }
        try {
            if (adoptSaved(job, attempt, directory, resolve)) return;
            Audio audio = resolveQuality(resolve, job.track, job.quality);
            if (!audio.format.matches("mp3|flac|m4a|aac|wav|ogg|opus")) throw new IOException("未知音频格式");
            applyCatalogue(job, resolve);
            synchronized (this) {
                if (!current(job, attempt)) return;
                job.state = State.TRANSFERRING;
                job.resolution = audio.resolution;
                job.verifiedLossless = requiresLossless(job.quality);
                job.checkedDash = true;
                save();
            }
            final MusicDownload.Transfer result = MusicDownload.save(context, job, audio, directory, new MusicDownload.Progress() {
                        @Override public void created(Uri document) throws IOException {
                            synchronized (DownloadTasks.this) {
                                if (!current(job, attempt)) throw new IOException("下载已取消");
                                job.document = document;
                                save();
                            }
                        }

                        @Override public void transferred(long bytes, long total) throws IOException {
                            synchronized (DownloadTasks.this) {
                                if (!current(job, attempt)) throw new IOException("下载已取消");
                                job.bytes = bytes;
                                job.total = total;
                            }
                        }
                    });
            synchronized (this) {
                if (!current(job, attempt)) {
                    if (result.systemId > 0) system.remove(result.systemId);
                    deleteDocument(result.document);
                    return;
                }
                job.systemId = result.systemId;
                job.document = result.document;
                job.state = result.document == null ? State.WAITING : State.COMPLETE;
                if (job.state == State.COMPLETE) revision++;
                save();
            }
            Uri replaced = job.replaces;
            job.replaces = null;
            if (replaced != null && result.document != null && !replaced.equals(result.document)) {
                MusicDownload.setAside(context, replaced);
            }
            // Cover and synced lyrics next to the song, as Shanling and most players expect.
            // Best effort: the song counts as downloaded either way.
            MusicDownload.saveExtras(context, job, audio.format, directory, result.document, resolve);
            synchronized (this) { revision++; }
            Saved listener = saved;
            if (listener != null && result.document != null) listener.saved(result.document);
        } catch (Exception error) {
            synchronized (this) {
                if (!current(job, attempt)) return;
                job.document = null;
                job.state = State.FAILED;
                job.error = error.getMessage() == null ? "下载失败" : error.getMessage();
                save();
            }
        }
    }

    /**
     * When the song's file is already where this download would save it (with no record of it,
     * e.g. after the records were cleared), keep that file instead of downloading it again. Files
     * without tags or cover, from before tagging, are renamed to "….bak" and downloaded again; an
     * MP3 or M4A where a lossless quality is asked for is set aside once the new file is saved.
     */
    private boolean adoptSaved(Job job, int attempt, Uri directory, Resolve resolve) {
        Uri found;
        try {
            found = MusicDownload.saved(context, job, directory);
        } catch (Exception unreadable) {
            return false;
        }
        if (found == null) return false;
        boolean tagged;
        try (java.io.InputStream input = context.getContentResolver().openInputStream(found)) {
            tagged = input != null && AudioTags.complete(input);
        } catch (Exception unreadable) {
            return false;
        }
        boolean lossy = !"flac".equals(MusicDownload.extension(context, found));
        synchronized (this) {
            if (!current(job, attempt)) return true;
            if (!tagged) {
                // Kept rather than deleted: it may be a file the owner put there.
                MusicDownload.setAside(context, found);
                return false;
            }
            if (lossy && requiresLossless(job.quality)) {
                job.replaces = found;
                return false;
            }
            job.document = found;
            job.state = State.COMPLETE;
            job.resolution = "已存在";
            job.verifiedLossless = requiresLossless(job.quality);
            job.checkedDash = true;
            revision++;
            save();
        }
        MusicDownload.saveExtras(context, job, MusicDownload.extension(context, found), directory, found, resolve);
        synchronized (this) { revision++; }
        return true;
    }

    private boolean current(Job job, int attempt) {
        return job.attempt == attempt && job.active();
    }

    /** Fills tags from the album page and the track credits. A failed lookup leaves the song downloading. */
    private void applyCatalogue(Job job, Resolve resolve) {
        JSONObject notes = notesFor(job, resolve);
        JSONObject credits = new JSONObject();
        try {
            JSONObject found = resolve.credits(job.track);
            if (found != null) credits = found;
        } catch (Exception ignored) {}
        if (job.description.isEmpty()) job.description = AudioTags.clip(notes.optString("description"), 8000);
        if (job.label.isEmpty()) job.label = notes.optString("label").trim();
        if (job.copyright.isEmpty()) job.copyright = notes.optString("copyright").trim();
        if (job.upc.isEmpty()) job.upc = notes.optString("upc").trim();
        if (job.date.isEmpty()) job.date = notes.optString("date").trim();
        if (job.composer.isEmpty()) job.composer = credits.optString("composer").trim();
        if (job.lyricist.isEmpty()) job.lyricist = credits.optString("lyricist").trim();
        if (job.producer.isEmpty()) job.producer = credits.optString("producer").trim();
    }

    private JSONObject notesFor(Job job, Resolve resolve) {
        if (job.albumId.isEmpty()) return new JSONObject();
        String key = job.source + "\0" + job.albumId;
        JSONObject cached = releaseNoteCache.get(key);
        if (cached != null) return cached;
        JSONObject notes;
        try {
            notes = resolve.albumNotes(job.albumId);
        } catch (Exception ignored) {
            notes = new JSONObject();
        }
        if (notes == null) notes = new JSONObject();
        JSONObject raced = releaseNoteCache.putIfAbsent(key, notes);
        return raced == null ? notes : raced;
    }

    /** Details of one task and its saved file, for a remote that opens it. */
    JSONObject info(String id) throws Exception {
        JSONObject result = new JSONObject();
        Uri document;
        Uri directory;
        long systemId;
        synchronized (this) {
            Job job = jobs.get(id);
            if (job == null || job.hidden) throw new IOException("下载记录已不存在");
            result.put("id", job.id).put("track", job.track).put("title", job.title).put("artist", job.artist)
                    .put("source", job.source).put("state", job.state.name().toLowerCase(java.util.Locale.ROOT))
                    .put("error", job.error).put("resolution", job.resolution)
                    .put("verifiedLossless", job.verifiedLossless).put("adopted", job.adopted)
                    .put("album", job.albumTitle).put("albumArtist", job.albumArtist).put("albumId", job.albumId)
                    .put("version", job.version)
                    .put("number", job.number).put("disc", job.disc).put("volumes", job.volumes)
                    .put("date", job.date).put("bytes", job.bytes).put("total", job.total)
                    .put("attempts", job.attempt);
            document = job.document;
            directory = job.directory;
            systemId = job.systemId;
        }
        if (directory != null) result.put("folder", readable(directory));
        if (document != null) {
            result.put("path", readable(document));
            try (Cursor row = context.getContentResolver().query(document, new String[]{
                    android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE},
                    null, null, null)) {
                if (row != null && row.moveToFirst()) {
                    result.put("name", row.getString(0));
                    if (!row.isNull(1)) result.put("size", row.getLong(1));
                    result.put("exists", true);
                } else result.put("exists", false);
            } catch (Exception missing) {
                result.put("exists", false);
            }
            if (result.optBoolean("exists")) audioDetails(document, result);
        } else if (systemId > 0) result.put("path", "系统下载 #" + systemId);
        return result;
    }

    /** Duration, bitrate, sample rate, bit depth and format, as read from the saved file. */
    private void audioDetails(Uri document, JSONObject result) throws org.json.JSONException {
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, document);
            String duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            String bitrate = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE);
            String mime = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            if (duration != null) result.put("duration", Long.parseLong(duration) / 1000.0);
            if (bitrate != null) result.put("bitrate", Long.parseLong(bitrate));
            if (mime != null) result.put("mime", mime);
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                String rate = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_SAMPLERATE);
                String depth = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE);
                if (rate != null) result.put("sampleRate", Integer.parseInt(rate));
                if (depth != null) result.put("bitDepth", Integer.parseInt(depth));
            }
        } catch (Exception unreadable) {
            // Some providers or formats do not report these; the rest of the details still show.
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
        // Average bitrate from size and length when the file does not report it (e.g. FLAC).
        long size = result.optLong("size");
        double seconds = result.optDouble("duration", 0);
        if (!result.has("bitrate") && size > 0 && seconds > 0) result.put("bitrate", Math.round(size * 8 / seconds));
    }

    /** "Music/Album/01 Song.flac" for a storage-framework document, else the URI. */
    private String readable(Uri uri) {
        try {
            String id = DocumentsContract.isDocumentUri(context, uri) ? DocumentsContract.getDocumentId(uri)
                    : DocumentsContract.getTreeDocumentId(uri);
            int colon = id.indexOf(':');
            return colon >= 0 ? id.substring(colon + 1) : id;
        } catch (Exception notDocument) {
            return uri.getScheme() != null && uri.getScheme().equals("file") ? uri.getPath() : uri.toString();
        }
    }

    /** The error of downloads paused by pure local mode; they continue when it is turned off. */
    static final String HELD = "纯本地模式，已暂停";

    /** The error of downloads the user paused with 「全部暂停」. */
    static final String PAUSED = "已暂停";

    /** Paused by the user or by pure local mode: not a failure, continues with 「全部继续」. */
    static boolean paused(Job job) {
        return job.state == State.CANCELLED && (PAUSED.equals(job.error) || HELD.equals(job.error));
    }

    /** Pause every unfinished download for pure local mode. Returns how many were paused. */
    synchronized int hold() {
        return hold(HELD);
    }

    /** 「全部暂停」: stop every unfinished download, to continue later with {@link #resumeAll}. */
    synchronized int pauseAll() {
        return hold(PAUSED);
    }

    private int hold(String reason) {
        int held = 0;
        for (Job job : jobs.values()) {
            if (!job.active()) continue;
            cancel(job.id);
            job.error = reason;
            held++;
        }
        if (held > 0) save();
        return held;
    }

    /** Continue the downloads {@link #hold} paused, each from its own source when it is connected. */
    synchronized int release(Sources sources) {
        return release(HELD, sources);
    }

    /** 「全部继续」: continue every paused download (also those pure local mode paused). */
    synchronized int resumeAll(Sources sources) {
        return release(PAUSED, sources) + release(HELD, sources);
    }

    private int release(String reason, Sources sources) {
        int resumed = 0;
        for (Job job : new ArrayList<>(jobs.values())) {
            if (job.state != State.CANCELLED || !reason.equals(job.error)) continue;
            Resolve resolve = sources.of(job.source);
            if (resolve == null) continue;
            retry(job.id, job.directory, resolve);
            resumed++;
        }
        return resumed;
    }

    synchronized void cancel(String id) {
        Job job = jobs.get(id);
        if (job == null || !job.active()) return;
        job.attempt++;
        if (job.worker != null) job.worker.cancel(true);
        if (job.systemId > 0) system.remove(job.systemId);
        job.systemId = 0;
        deleteDocument(job.document);
        job.document = null;
        job.state = State.CANCELLED;
        save();
    }

    synchronized boolean remove(String id, boolean deleteFile) {
        Job job = jobs.get(id);
        if (job == null || job.active()) return false;
        if (deleteFile && job.state == State.COMPLETE) {
            if (job.systemId > 0 && system.remove(job.systemId) == 0) return false;
            if (job.document != null && !deleteDocument(job.document)) return false;
            revision++;
        }
        if (!deleteFile && job.state == State.COMPLETE) job.hidden = true;
        else jobs.remove(id);
        save();
        return true;
    }

    synchronized TidalClient.Track playable(String id) {
        Job job = jobs.get(id);
        return job == null ? null : playable(job);
    }

    synchronized List<OfflineAlbum> offlineAlbums() {
        refreshActive();
        Map<String, OfflineAlbum> albums = new LinkedHashMap<>();
        List<Job> completed = new ArrayList<>(jobs.values());
        java.util.Collections.sort(completed, (a, b) -> Integer.compare(a.order, b.order));
        for (Job job : completed) {
            TidalClient.Track track = playable(job);
            if (track == null) continue;
            String key = job.source + ":" + (job.albumId.isEmpty() ? job.albumTitle : job.albumId);
            OfflineAlbum album = albums.get(key);
            if (album == null) {
                album = new OfflineAlbum(job.albumTitle.isEmpty() ? "未归档歌曲" : job.albumTitle, job.source);
                albums.put(key, album);
            }
            if (album.ids.add(job.track)) album.tracks.add(track);
        }
        return new ArrayList<>(albums.values());
    }

    static final class OfflineAlbum {
        final String title;
        final String source;
        final List<TidalClient.Track> tracks = new ArrayList<>();
        private final java.util.Set<Long> ids = new java.util.HashSet<>();

        OfflineAlbum(String title, String source) {
            this.title = title;
            this.source = source;
        }
    }

    private TidalClient.Track playable(Job job) {
        if (job.state != State.COMPLETE) return null;
        Uri uri = available(job);
        if (uri == null) return null;
        try {
            return LocalLibrary.downloaded(context, uri, job.title, job.artist, job.albumTitle);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Uri available(Job job) {
        try {
            Uri uri = job.document != null ? job.document
                    : job.systemId > 0 ? system.getUriForDownloadedFile(job.systemId) : null;
            if (uri == null) return null;
            try (android.content.res.AssetFileDescriptor file = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                return file == null ? null : uri;
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    synchronized List<Job> snapshot() {
        refreshActive();
        List<Job> copy = new ArrayList<>();
        for (Job job : jobs.values()) {
            if (job.hidden) continue;
            Job item = new Job(job.id, job.track, job.title, job.artist, job.source, job.quality, job.directory);
            item.state = job.state;
            item.error = job.error;
            item.bytes = job.bytes;
            item.total = job.total;
            item.albumId = job.albumId;
            item.albumTitle = job.albumTitle;
            item.version = job.version;
            item.resolution = job.resolution;
            item.batch = job.batch;
            item.order = job.order;
            item.finished = job.finished;
            item.cover = job.cover;
            copy.add(0, item);
        }
        return copy;
    }

    private void refreshActive() {
        List<Long> ids = new ArrayList<>();
        for (Job job : jobs.values()) if (job.systemId > 0 && job.active()) ids.add(job.systemId);
        if (!ids.isEmpty()) refreshSystem(ids);
    }

    private void refreshSystem(List<Long> ids) {
        long[] queryIds = new long[ids.size()];
        Map<Long, Job> byId = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) queryIds[i] = ids.get(i);
        for (Job job : jobs.values()) if (job.systemId > 0 && job.active()) byId.put(job.systemId, job);
        boolean changed = false;
        try (Cursor rows = system.query(new DownloadManager.Query().setFilterById(queryIds))) {
            if (rows == null) return;
            while (rows.moveToNext()) {
                Job job = byId.remove(rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)));
                if (job == null) continue;
                job.bytes = rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                job.total = rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                int status = rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                State previous = job.state;
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    if (job.state != State.COMPLETE) revision++;
                    job.state = State.COMPLETE;
                }
                else if (status == DownloadManager.STATUS_RUNNING) job.state = State.TRANSFERRING;
                else if (status == DownloadManager.STATUS_FAILED) {
                    job.state = State.FAILED;
                    job.error = "系统下载失败（" + rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)) + "）";
                } else job.state = State.WAITING;
                changed |= previous != job.state;
            }
            for (Job job : byId.values()) {
                job.state = State.FAILED;
                job.error = "系统下载记录已移除";
                changed = true;
            }
        } catch (RuntimeException ignored) { }
        if (changed) save();
    }

    private boolean deleteDocument(Uri document) {
        if (document == null) return true;
        try {
            if (DocumentsContract.isDocumentUri(context, document)) {
                return DocumentsContract.deleteDocument(context.getContentResolver(), document);
            }
            return context.getContentResolver().delete(document, null, null) > 0;
        }
        catch (Exception error) { return false; }
    }

    private void save() {
        JSONArray data = new JSONArray();
        long now = System.currentTimeMillis();
        for (Job job : jobs.values()) {
            if (job.active()) job.finished = 0;
            else if (job.finished == 0) job.finished = now;
        }
        try {
            for (Job job : jobs.values()) data.put(job.json());
            preferences.edit().putString("jobs", data.toString()).apply();
        } catch (Exception ignored) { }
    }
}
