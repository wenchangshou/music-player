package com.tidalgui.player;

import android.content.ContentResolver;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Lyrics for songs of the local music library: saved as a .lrc named after the song, next to it,
 * where players such as Shanling's look. Found on TIDAL, LRCLIB or NetEase by title, artist and length,
 * either for all songs without lyrics ("补全歌词") or picked by hand from the search results.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class LyricsFill {
    private static final java.util.regex.Pattern SYNCED = java.util.regex.Pattern.compile("(?m)^\\s*\\[\\d{1,4}:\\d{2}");
    private static LyricsFill instance;

    private final PlaybackService playback;
    private final ExecutorService runner = Executors.newSingleThreadExecutor();
    private Future<?> task;
    // Progress of the running or last fill, read by the phone and by remotes.
    private volatile boolean running;
    private volatile int total, done, saved, missing;
    private volatile String current = "";

    private LyricsFill(PlaybackService playback) {
        this.playback = playback;
    }

    static synchronized LyricsFill get(PlaybackService playback) {
        if (instance == null || instance.playback != playback) instance = new LyricsFill(playback);
        return instance;
    }

    /** One search result that may have the song's lyrics. */
    static final class Candidate {
        final String source;
        final TidalClient.Track track;
        final boolean match;

        Candidate(String source, TidalClient.Track track, boolean match) {
            this.source = source;
            this.track = track;
            this.match = match;
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("source", source).put("id", track.id).put("title", track.title)
                    .put("artist", track.artist).put("album", track.album)
                    .put("duration", DownloadTasks.length(track)).put("match", match);
        }
    }

    JSONObject status() throws Exception {
        return new JSONObject().put("running", running).put("total", total).put("done", done)
                .put("saved", saved).put("missing", missing).put("current", current)
                .put("without", playback.localLibrary.withoutLyrics().size());
    }

    /** Fill in the lyrics of these songs, or of every song without them (ids null), in the background. */
    synchronized void start(List<Long> ids, boolean retry) throws IOException {
        if (PureLocal.on()) throw new IOException("纯本地模式下不联网查找歌词");
        if (running) throw new IOException("正在补全歌词");
        List<TidalClient.Track> songs = new ArrayList<>();
        if (ids == null) {
            for (TidalClient.Track track : playback.localLibrary.withoutLyrics()) {
                if (retry || !track.payload.optBoolean("lyrics_missing")) songs.add(track);
            }
        } else {
            for (long id : ids) songs.add(playback.localLibrary.track(id));
        }
        if (songs.isEmpty()) throw new IOException(ids == null ? "所有歌曲都已有歌词" : "请选择歌曲");
        total = songs.size();
        done = saved = missing = 0;
        current = "";
        running = true;
        task = runner.submit(() -> {
            try {
                for (TidalClient.Track song : songs) {
                    if (Thread.currentThread().isInterrupted()) break;
                    current = song.title;
                    try {
                        if (fill(song)) saved++; else missing++;
                    } catch (Exception failed) {
                        missing++;
                    }
                    done++;
                }
            } finally {
                running = false;
                current = "";
                new android.os.Handler(android.os.Looper.getMainLooper()).post(playback::libraryChanged);
            }
        });
    }

    synchronized void stop() {
        if (task != null) task.cancel(true);
    }

    /** Find and save the lyrics of one song; false when none of the matching results has synced lyrics. */
    boolean fill(TidalClient.Track song) throws Exception {
        if (hasLyrics(song)) return true;
        for (Candidate candidate : candidates(song)) {
            if (!candidate.match) continue;
            String lyrics = synced(fetch(candidate.source, candidate.track.id));
            if (lyrics.isEmpty()) continue;
            save(song, lyrics);
            return true;
        }
        if (!song.isWebdav() && !song.isSmb()) playback.localLibrary.lyricsFound(song.id, null);
        return false;
    }

    private void rememberRemoteLyrics(TidalClient.Track song, String dest) throws Exception {
        song.payload.put("lrc_url", dest);
        stampLyrics(playback.queue, song.id, dest);
        stampLyrics(playback.history, song.id, dest);
    }

    private static void stampLyrics(List<TidalClient.Track> tracks, long id, String dest) {
        for (TidalClient.Track track : tracks) {
            if (track.id != id) continue;
            try {
                track.payload.put("lrc_url", dest);
            } catch (Exception ignored) {}
        }
    }

    private static boolean hasLyrics(TidalClient.Track song) {
        return !song.payload.optString("lrc_uri").isEmpty() || !song.payload.optString("lrc_url").isEmpty();
    }

    /** TIDAL, LRCLIB and NetEase results for the song, matching ones (same title, artist and length) first. */
    List<Candidate> candidates(TidalClient.Track song) throws Exception {
        return candidates(song, null, null);
    }

    /**
     * Same as {@link #candidates(TidalClient.Track)}, allowing the user to override the search
     * title and/or artist (e.g. stripping tags, fixing typos, or clearing artist to broaden results).
     */
    List<Candidate> candidates(TidalClient.Track song, String customTitle, String customArtist) throws Exception {
        if (PureLocal.on()) throw new IOException("纯本地模式下不联网查找歌词");
        String origTitle = song.rawOrigTitle();
        String origArtist = song.rawOrigArtist();
        String origAlbum = song.rawOrigAlbum();
        String dispTitle = song.title == null ? "" : song.title.trim();
        String dispFileTitle = DownloadTasks.fileTitle(dispTitle);
        String dispArtist = song.artist == null ? "" : song.artist.trim();

        String title;
        if (customTitle != null && !customTitle.trim().isEmpty()) {
            String ct = customTitle.trim();
            // If caller auto-filled the translated display title, revert to the original untranslated title.
            if (!origTitle.isEmpty() && (ct.equalsIgnoreCase(dispTitle) || ct.equalsIgnoreCase(dispFileTitle))) {
                title = DownloadTasks.fileTitle(origTitle);
            } else {
                title = ct;
            }
        } else {
            title = DownloadTasks.fileTitle(!origTitle.isEmpty() ? origTitle : dispTitle);
        }

        String artist;
        if (customArtist != null) {
            String ca = customArtist.trim();
            if (!origArtist.isEmpty() && !ca.isEmpty() && ca.equalsIgnoreCase(dispArtist)) {
                artist = origArtist;
            } else {
                artist = ca;
            }
        } else {
            artist = !origArtist.isEmpty() ? origArtist : dispArtist;
        }
        String query = (title + " " + artist).trim();
        if (query.isEmpty()) throw new IOException("请输入歌曲名或关键词");
        List<String> keys = new ArrayList<>();
        String key = DownloadTasks.nameKey(title, artist);
        if (key != null) keys.add(simplified(key));
        if (!origTitle.isEmpty() || !origArtist.isEmpty()) {
            String origKey = DownloadTasks.nameKey(
                    DownloadTasks.fileTitle(!origTitle.isEmpty() ? origTitle : dispTitle),
                    !origArtist.isEmpty() ? origArtist : dispArtist);
            if (origKey != null && !keys.contains(simplified(origKey))) keys.add(simplified(origKey));
            String dispKey = DownloadTasks.nameKey(dispFileTitle, dispArtist);
            if (dispKey != null && !keys.contains(simplified(dispKey))) keys.add(simplified(dispKey));
        }
        long length = DownloadTasks.length(song);
        List<Candidate> matching = new ArrayList<>();
        List<Candidate> others = new ArrayList<>();
        TidalClient tidal = playback.client;
        if (tidal != null) {
            try {
                add(tidal.search(query, 0), "TIDAL", keys, length, matching, others);
            } catch (Exception unavailable) {
                // NetEase may still have it.
            }
        }
        // Chinese titles try NetEase before LRCLIB, others the other way round.
        boolean chinese = HAN.matcher(title + artist).find();
        if (!chinese) addLrcLib(title, artist, keys, length, matching, others);
        try {
            NeteaseClient netease = playback.netease();
            if (netease != null) add(netease.search(query, 0), "网易云", keys, length, matching, others);
        } catch (Exception unavailable) {
            // TIDAL or LRCLIB may have had it.
        }
        if (chinese) addLrcLib(title, artist, keys, length, matching, others);
        // Same album first (preferring original album name): a studio recording before its live version.
        String albumOrig = !origAlbum.isEmpty() ? simplified(DownloadTasks.nameKey(origAlbum, "album")) : null;
        String albumDisp = simplified(DownloadTasks.nameKey(song.album, "album"));
        if (albumOrig != null || albumDisp != null) {
            java.util.Collections.sort(matching, (left, right) -> {
                String lAlb = simplified(DownloadTasks.nameKey(left.track.album, "album"));
                String rAlb = simplified(DownloadTasks.nameKey(right.track.album, "album"));
                boolean lMatch = (albumOrig != null && albumOrig.equals(lAlb)) || (albumDisp != null && albumDisp.equals(lAlb));
                boolean rMatch = (albumOrig != null && albumOrig.equals(rAlb)) || (albumDisp != null && albumDisp.equals(rAlb));
                return Boolean.compare(!lMatch, !rMatch);
            });
        }
        matching.addAll(others);
        return matching;
    }

    private static final java.util.regex.Pattern HAN = java.util.regex.Pattern.compile("[\\u3400-\\u9fff]");
    private static final java.util.regex.Pattern CLEAN_TITLE_SUFFIX = java.util.regex.Pattern.compile(
            "(?i)\\s*(?:[(\\[（【][^)\\]）】]*(?:remaster|deluxe|anniversary|edition|version|explicit|clean|live|bonus|mono|stereo|feat\\.?|ft\\.?|重制|现场|版)[^)\\]）】]*[)\\]）】]|-\\s*(?:remaster(?:ed)?(?:\\s+\\d{4})?|live|album version|single version|explicit|mono|stereo).*)$");

    private static String cleanTitleForLyrics(String title) {
        if (title == null) return "";
        return CLEAN_TITLE_SUFFIX.matcher(title.trim()).replaceAll("").trim();
    }

    private static void addLrcLib(String title, String artist, List<String> keys, long length,
                                  List<Candidate> matching, List<Candidate> others) {
        try {
            String safeArtist = artist == null ? "" : artist;
            List<TidalClient.Track> found = LrcLib.search(title, safeArtist);
            if (found.isEmpty()) {
                String cleaned = cleanTitleForLyrics(title);
                if (!cleaned.isEmpty() && !cleaned.equalsIgnoreCase(title)) {
                    found = LrcLib.search(cleaned, safeArtist);
                }
            }
            add(found, LrcLib.SOURCE, keys, length, matching, others);
        } catch (Exception unavailable) {
            // The other sources may have it.
        }
    }

    private static Object toSimplified;

    /** Traditional Chinese as simplified, so 謝謝你 matches 谢谢你 (Android 10 and later). */
    static synchronized String simplified(String text) {
        if (text == null || android.os.Build.VERSION.SDK_INT < 29) return text;
        try {
            if (toSimplified == null) toSimplified = android.icu.text.Transliterator.getInstance("Traditional-Simplified");
            return ((android.icu.text.Transliterator) toSimplified).transliterate(text);
        } catch (Exception unavailable) {
            return text;
        }
    }

    private static void add(List<TidalClient.Track> results, String source, List<String> keys, long length,
                            List<Candidate> matching, List<Candidate> others) {
        int count = 0;
        for (TidalClient.Track result : results) {
            if (count++ >= 10) break;
            boolean named = false;
            for (String found : DownloadTasks.nameKeys(result)) named |= keys.contains(simplified(found));
            boolean match = named && DownloadTasks.sameLength(length, DownloadTasks.length(result));
            (match ? matching : others).add(new Candidate(source, result, match));
        }
    }

    /** {"synced": LRC or "", "plain": text or ""} of one TIDAL, LRCLIB or NetEase song. */
    JSONObject fetch(String source, long id) throws Exception {
        if (PureLocal.on()) throw new IOException("纯本地模式下不联网查找歌词");
        if (LrcLib.SOURCE.equals(source)) return LrcLib.lyrics(id);
        JSONObject words;
        if ("网易云".equals(source) || NeteaseClient.owns(id)) {
            words = playback.netease().lyrics(id);
        } else {
            TidalClient tidal = playback.client;
            if (tidal == null) throw new IOException("此设备尚未登录 TIDAL");
            try {
                words = tidal.lyrics(id);
            } catch (IOException none) {
                // TIDAL answers 404 for songs without lyrics.
                words = new JSONObject();
            }
        }
        String subtitles = words.isNull("subtitles") ? "" : words.optString("subtitles");
        String plain = words.isNull("lyrics") ? "" : words.optString("lyrics");
        return new JSONObject().put("synced", synced(words)).put("plain", plain.isEmpty() ? subtitles : plain);
    }

    private static String synced(JSONObject words) {
        String text = words.isNull("subtitles") ? "" : words.optString("subtitles");
        if (text.isEmpty()) text = words.optString("synced");
        return SYNCED.matcher(text).find() ? text.trim() : "";
    }

    /** Save lyrics as the song's .lrc, replacing an earlier one. Remote songs get the file beside them. */
    void save(TidalClient.Track song, String lyrics) throws Exception {
        if (song.isWebdav() && MediaServerClient.isMediaServerStreamUrl(playback, song.webdavUrl)) {
            String dest = MediaServerClient.saveLyrics(playback, song.id, lyrics);
            rememberRemoteLyrics(song, dest);
            if (playback.mediaServerLibrary != null) {
                playback.mediaServerLibrary.remoteLyricsFound(song.id, dest);
            }
            return;
        }
        if (song.isWebdav()) {
            String dest = song.payload.optString("lrc_url");
            if (dest.isEmpty()) dest = WebDavClient.siblingLrcUrl(song.webdavUrl);
            if (dest.isEmpty()) throw new IOException("无法确定歌词要保存的位置");
            WebDavClient.writeText(dest, song.webdavAuth, lyrics);
            rememberRemoteLyrics(song, dest);
            return;
        }
        if (song.isSmb()) {
            SmbClient.Server server = SmbClient.findServer(playback, song.smbServerId);
            if (server == null) throw new IOException("找不到这首歌所在的 SMB 共享");
            String dest = song.payload.optString("lrc_url");
            if (dest.isEmpty()) dest = WebDavClient.siblingLrcUrl(song.smbUrl);
            SmbClient.writeText(server, dest, lyrics);
            rememberRemoteLyrics(song, dest);
            return;
        }
        Uri audio = song.localUri;
        if (audio == null || !DocumentsContract.isDocumentUri(playback, audio)
                || !"tree".equals(audio.getPathSegments().get(0))) {
            throw new IOException("这首歌不在已授权的音乐目录中，无法在旁边保存歌词");
        }
        ContentResolver resolver = playback.getContentResolver();
        byte[] data = lyrics.getBytes(StandardCharsets.UTF_8);
        String existing = song.payload.optString("lrc_uri");
        Uri target = existing.isEmpty() ? null : Uri.parse(existing);
        if (target == null) {
            String tree = DocumentsContract.getTreeDocumentId(audio);
            String document = DocumentsContract.getDocumentId(audio);
            int slash = document.lastIndexOf('/');
            String parent = slash > 0 ? document.substring(0, slash) : tree;
            Uri folder = DocumentsContract.buildDocumentUriUsingTree(audio, parent);
            String name = song.payload.optString("file_name", song.title);
            int dot = name.lastIndexOf('.');
            String lrcName = (dot > 0 ? name.substring(0, dot) : name) + ".lrc";
            target = DocumentsContract.createDocument(resolver, folder, "application/octet-stream", lrcName);
            if (target == null) throw new IOException("无法创建歌词文件");
        }
        try (OutputStream output = resolver.openOutputStream(target, "wt")) {
            if (output == null) throw new IOException("无法写入歌词文件");
            output.write(data);
        }
        playback.localLibrary.lyricsFound(song.id, target.toString());
    }

    static JSONArray json(List<Candidate> candidates) throws Exception {
        JSONArray items = new JSONArray();
        for (Candidate candidate : candidates) items.put(candidate.json());
        return items;
    }
}
