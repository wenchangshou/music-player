package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.text.format.Formatter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * On-device lossless offline cache for Cloud Media Server tracks.
 *
 * When a cloud album or track is cached, {@link PlaybackService} plays directly from the
 * local file with zero network usage (works offline on flights / trains) and {@link WebDavClient}
 * reads the companion cached {@code .lrc} lyrics file.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class CloudOfflineCache {

    private static final String DIR_NAME = "cloud_offline_cache";
    private static final String PREFS = "cloud_offline_cache_prefs";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cloud-offline-cache");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
            .build();
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    /** Songs fetched ahead of the play queue (weak signal on the subway); oldest are dropped. */
    private static final String KEY_AUTO = "auto_prefetched";
    private static final int AUTO_KEEP = 12;
    private static final Object AUTO_LOCK = new Object();
    private static final Set<Long> PREFETCHING = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final ExecutorService PREFETCH = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cloud-queue-prefetch");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    static final class Stats {
        final int cachedCount;
        final int totalCount;
        final long bytes;

        Stats(int cachedCount, int totalCount, long bytes) {
            this.cachedCount = cachedCount;
            this.totalCount = totalCount;
            this.bytes = bytes;
        }
    }

    static final class CachedAlbumInfo {
        final String album;
        final String artist;
        final List<TidalClient.Track> tracks;
        final long bytes;

        CachedAlbumInfo(String album, String artist, List<TidalClient.Track> tracks, long bytes) {
            this.album = album;
            this.artist = artist;
            this.tracks = tracks;
            this.bytes = bytes;
        }
    }

    private CloudOfflineCache() {}

    static boolean isBusy() {
        return BUSY.get();
    }

    static boolean wifiOnly(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("wifi_only", true);
    }

    static void setWifiOnly(Context context, boolean only) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("wifi_only", only).apply();
    }

    static long maxBytes(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong("max_bytes", 0L); // 0 = unlimited
    }

    static void setMaxBytes(Context context, long bytes) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong("max_bytes", Math.max(0L, bytes)).apply();
        if (bytes > 0L) evictIfNeeded(context, bytes);
    }

    static String maxBytesLabel(Context context) {
        long b = maxBytes(context);
        if (b <= 0L) return "不限";
        return Formatter.formatShortFileSize(context, b);
    }

    static boolean isOnWifi(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return false;
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Whether any network that can reach the internet is up right now (not whether it is fast). */
    static boolean isOnline(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Ids (absolute value, as in the file names) of every song whose audio is fully cached. */
    static Set<Long> cachedIds(Context context) {
        Set<Long> ids = new java.util.HashSet<>();
        if (context == null) return ids;
        File[] files = cacheDir(context).listFiles();
        if (files == null) return ids;
        for (File f : files) {
            String name = f.getName();
            if (!f.isFile() || !name.startsWith("t_") || name.endsWith(".tmp") || name.endsWith(".lrc")
                    || f.length() <= 4096) continue;
            int dot = name.indexOf('.');
            if (dot <= 2) continue;
            try {
                ids.add(Long.parseLong(name.substring(2, dot)));
            } catch (NumberFormatException ignored) {
                // Not one of ours.
            }
        }
        return ids;
    }

    private static volatile Set<Long> recentIds;
    private static volatile long recentIdsAt;

    /** {@link #cachedIds}, re-read at most every few seconds: for marking rows while a list draws. */
    static boolean isCachedRecently(Context context, TidalClient.Track track) {
        long now = android.os.SystemClock.elapsedRealtime();
        Set<Long> ids = recentIds;
        if (ids == null || now - recentIdsAt > 3_000) {
            ids = cachedIds(context);
            recentIds = ids;
            recentIdsAt = now;
        }
        return isCachedId(ids, track);
    }

    static boolean isCachedId(Set<Long> ids, TidalClient.Track track) {
        return ids != null && track != null && ids.contains(Math.abs(track.id));
    }

    static int evictIfNeeded(Context context, long limitBytes) {
        if (context == null || limitBytes <= 0L) return 0;
        File dir = cacheDir(context);
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return 0;
        List<File> audioFiles = new ArrayList<>();
        long total = 0L;
        for (File f : files) {
            if (!f.isFile() || f.getName().endsWith(".tmp")) continue;
            total += f.length();
            if (!f.getName().endsWith(".lrc")) audioFiles.add(f);
        }
        if (total <= limitBytes) return 0;
        audioFiles.sort(Comparator.comparingLong(File::lastModified));
        int evicted = 0;
        for (File f : audioFiles) {
            if (total <= limitBytes) break;
            long len = f.length();
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            if (f.delete()) {
                total -= len;
                evicted++;
                if (dot > 0) {
                    File lrc = new File(dir, name.substring(0, dot) + ".lrc");
                    if (lrc.isFile()) {
                        total -= lrc.length();
                        lrc.delete();
                    }
                }
            }
        }
        return evicted;
    }

    static List<CachedAlbumInfo> listCachedAlbums(Context context, LocalLibrary cloudLib) {
        List<CachedAlbumInfo> out = new ArrayList<>();
        if (context == null || cloudLib == null) return out;
        List<TidalClient.Track> all = cloudLib.search("", null);
        Map<String, List<TidalClient.Track>> byAlbum = new LinkedHashMap<>();
        Map<String, Long> bytesByAlbum = new LinkedHashMap<>();
        Map<String, String> artistByAlbum = new LinkedHashMap<>();
        for (TidalClient.Track t : all) {
            File f = cachedAudioFile(context, t);
            if (f == null) continue;
            String alb = (t.album == null || t.album.trim().isEmpty()) ? "单曲 / 未知专辑" : t.album.trim();
            byAlbum.computeIfAbsent(alb, k -> new ArrayList<>()).add(t);
            bytesByAlbum.put(alb, bytesByAlbum.getOrDefault(alb, 0L) + f.length());
            if (!artistByAlbum.containsKey(alb) && t.artist != null && !t.artist.trim().isEmpty()) {
                artistByAlbum.put(alb, t.artist.trim());
            }
        }
        for (Map.Entry<String, List<TidalClient.Track>> e : byAlbum.entrySet()) {
            String alb = e.getKey();
            out.add(new CachedAlbumInfo(
                    alb,
                    artistByAlbum.getOrDefault(alb, ""),
                    e.getValue(),
                    bytesByAlbum.getOrDefault(alb, 0L)));
        }
        out.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        return out;
    }

    private static File cacheDir(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), DIR_NAME);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static String safeStem(long trackId) {
        return "t_" + Math.abs(trackId);
    }

    private static String audioExtension(TidalClient.Track track) {
        String fname = track.payload == null ? "" : track.payload.optString("file_name", "");
        int dot = fname.lastIndexOf('.');
        if (dot > 0 && dot < fname.length() - 1) {
            String ext = fname.substring(dot + 1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (!ext.isEmpty() && ext.length() <= 6) return ext;
        }
        String codec = track.payload == null ? "" : track.payload.optString("codec", "flac").toLowerCase(Locale.ROOT);
        if (codec.contains("mp3")) return "mp3";
        if (codec.contains("aac") || codec.contains("m4a")) return "m4a";
        if (codec.contains("wav")) return "wav";
        return "flac";
    }

    static File cachedAudioFile(Context context, TidalClient.Track track) {
        if (context == null || track == null || track.id == 0) return null;
        File dir = cacheDir(context);
        String stem = safeStem(track.id);
        String ext = audioExtension(track);
        File exact = new File(dir, stem + "." + ext);
        if (exact.isFile() && exact.length() > 4096) return exact;
        // Fallback check for alternate audio extensions
        for (String alt : new String[]{"flac", "m4a", "mp3", "wav", "ogg", "opus"}) {
            if (alt.equals(ext)) continue;
            File f = new File(dir, stem + "." + alt);
            if (f.isFile() && f.length() > 4096) return f;
        }
        return null;
    }

    static String cachedLyricsText(Context context, TidalClient.Track track) {
        if (context == null || track == null || track.id == 0) return null;
        File lrc = new File(cacheDir(context), safeStem(track.id) + ".lrc");
        if (!lrc.isFile() || lrc.length() <= 0) return null;
        try {
            byte[] buf = new byte[(int) Math.min(lrc.length(), 512 * 1024)];
            try (InputStream in = new java.io.FileInputStream(lrc)) {
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
                String text = new String(buf, 0, off, StandardCharsets.UTF_8).trim();
                return text.isEmpty() ? null : text;
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    static Stats albumCacheStats(Context context, List<TidalClient.Track> tracks) {
        if (context == null || tracks == null || tracks.isEmpty()) return new Stats(0, 0, 0);
        int hit = 0;
        long bytes = 0;
        for (TidalClient.Track t : tracks) {
            File f = cachedAudioFile(context, t);
            if (f != null) {
                hit++;
                bytes += f.length();
            }
        }
        return new Stats(hit, tracks.size(), bytes);
    }

    static Stats totalCacheStats(Context context) {
        if (context == null) return new Stats(0, 0, 0);
        File dir = cacheDir(context);
        File[] files = dir.listFiles();
        if (files == null) return new Stats(0, 0, 0);
        int count = 0;
        long bytes = 0;
        for (File f : files) {
            if (!f.isFile() || f.getName().endsWith(".tmp")) continue;
            bytes += f.length();
            if (!f.getName().endsWith(".lrc")) count++;
        }
        return new Stats(count, count, bytes);
    }

    static int removeTracks(Context context, List<TidalClient.Track> tracks) {
        if (context == null || tracks == null) return 0;
        int removed = 0;
        File dir = cacheDir(context);
        for (TidalClient.Track t : tracks) {
            File f = cachedAudioFile(context, t);
            if (f != null && f.delete()) removed++;
            File lrc = new File(dir, safeStem(t.id) + ".lrc");
            if (lrc.isFile()) lrc.delete();
        }
        return removed;
    }

    static int clearAll(Context context) {
        if (context == null) return 0;
        File[] files = cacheDir(context).listFiles();
        if (files == null) return 0;
        int removed = 0;
        for (File f : files) {
            if (f.isFile() && f.delete() && !f.getName().endsWith(".lrc") && !f.getName().endsWith(".tmp")) {
                removed++;
            }
        }
        return removed;
    }

    static void cacheTracksAsync(MainActivity ui, List<TidalClient.Track> tracks, String label) {
        if (ui == null || tracks == null || tracks.isEmpty()) return;
        if (!MediaServerClient.canDownload(ui)) {
            ui.toast("当前账号未获下载授权，请联系管理员在云端开启");
            return;
        }
        if (wifiOnly(ui) && !isOnWifi(ui)) {
            ui.toast("当前处于移动网络且开启了「仅 Wi-Fi 缓存」，可在离线缓存管理中关闭限制");
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            ui.toast("已有云端下载/缓存任务正在进行中，请稍候…");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        ui.toast("开始离线缓存「" + label + "」（共 " + tracks.size() + " 首）");
        WORKER.submit(() -> {
            int ok = 0;
            int skipped = 0;
            int failed = 0;
            File dir = cacheDir(appCtx);
            try {
                for (int i = 0; i < tracks.size(); i++) {
                    TidalClient.Track t = tracks.get(i);
                    if (t == null || !t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(appCtx, t.webdavUrl)) {
                        skipped++;
                        continue;
                    }
                    if (cachedAudioFile(appCtx, t) != null) {
                        forgetAuto(appCtx, t.id); // cached on purpose now: keep it
                        skipped++;
                        continue;
                    }
                    final int step = i + 1;
                    final int total = tracks.size();
                    if (step == 1 || step % 3 == 0 || step == total) {
                        ui.runOnUiThread(() -> {
                            if (!ui.isDestroyed()) ui.toast("离线缓存 " + step + "/" + total + " · " + t.title);
                        });
                    }
                    try {
                        downloadOne(appCtx, t, true);
                        forgetAuto(appCtx, t.id);
                        ok++;
                    } catch (Exception err) {
                        failed++;
                    }
                }
            } finally {
                long limit = maxBytes(appCtx);
                if (limit > 0L) evictIfNeeded(appCtx, limit);
                BUSY.set(false);
                Stats st = albumCacheStats(appCtx, tracks);
                final int fOk = ok, fFail = failed;
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    String sizeStr = Formatter.formatShortFileSize(ui, st.bytes);
                    String msg = fFail > 0
                            ? "离线缓存完成：成功 " + fOk + " 首，失败 " + fFail + " 首（已缓存 " + sizeStr + "）"
                            : "「" + label + "」离线缓存完成（共 " + st.cachedCount + " 首 · " + sizeStr + "）";
                    ui.toast(msg);
                    ui.render();
                });
            }
        });
    }

    /**
     * Fetch the whole file of the next songs in the play queue while this one plays, so a weak or
     * lost signal (subway tunnels) does not stop playback at the next song. Runs one download at a
     * time at low priority; an interrupted download resumes where it stopped on the next try.
     */
    static void prefetchAsync(Context context, List<TidalClient.Track> tracks) {
        prefetchAsync(context, tracks, true);
    }

    /** As above; without {@code audio} only the guide and the lyrics translation are fetched. */
    static void prefetchAsync(Context context, List<TidalClient.Track> tracks, boolean withAudio) {
        if (context == null || tracks == null || tracks.isEmpty()) return;
        Context appCtx = context.getApplicationContext();
        PlaybackService playback = context instanceof PlaybackService ? (PlaybackService) context : null;
        boolean audio = withAudio && MediaServerClient.canDownload(appCtx);
        for (TidalClient.Track t : tracks) {
            if (t == null || !t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(appCtx, t.webdavUrl)) continue;
            boolean need = audio && cachedAudioFile(appCtx, t) == null;
            boolean extras = !EXTRAS_DONE.contains(t.id);
            if (!need && !extras || !PREFETCHING.add(t.id)) continue;
            PREFETCH.submit(() -> {
                try {
                    if (need) {
                        downloadOne(appCtx, t, true);
                        rememberAuto(appCtx, t.id);
                    }
                    if (extras) prefetchExtras(appCtx, playback, t);
                } catch (Exception ignored) {
                    // Retried on the next check while the queue still holds the song.
                } finally {
                    PREFETCHING.remove(t.id);
                }
            });
        }
    }

    /** Songs whose guide and translation were already looked for in this run of the app. */
    private static final Set<Long> EXTRAS_DONE = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * Keep the listening guide and the lyrics translation on the phone too, so they still show
     * without a signal. Only takes what already exists (the server's saved guide, NetEase or the
     * translation the lyrics page would fetch anyway); never writes a new guide with the AI.
     */
    private static void prefetchExtras(Context appCtx, PlaybackService playback, TidalClient.Track t) {
        boolean complete = true;
        if (ListeningGuide.cached(appCtx, t) == null) {
            try {
                org.json.JSONObject res = MediaServerClient.library(appCtx,
                        new org.json.JSONObject().put("action", "listening-guide").put("id", t.id));
                String guide = res.optString("subtitles", res.optString("lyrics", "")).trim();
                if (!guide.isEmpty()) AiNotes.write(appCtx, ListeningGuide.key(t), guide);
            } catch (Exception unavailable) {
                complete = false;
            }
        }
        String lrc = cachedLyricsText(appCtx, t);
        if (lrc == null) {
            try {
                org.json.JSONObject words = WebDavClient.lyrics(appCtx, t);
                lrc = words.optString("subtitles", "");
            } catch (Exception unavailable) {
                lrc = null;
            }
        }
        if (playback != null && lrc != null && !lrc.isEmpty() && LyricTranslation.wanted(appCtx, t, lrc)) {
            if (LyricTranslation.translate(playback, t, lrc) == null && LyricTranslation.wanted(appCtx, t, lrc)) complete = false;
        }
        if (complete) EXTRAS_DONE.add(t.id);
    }

    /** Download one cloud song (and its lyrics) into the cache, resuming a partial .tmp file. */
    private static void downloadOne(Context appCtx, TidalClient.Track t, boolean forDownload) throws IOException {
        File dir = cacheDir(appCtx);
        File dst = new File(dir, safeStem(t.id) + "." + audioExtension(t));
        File tmp = new File(dir, dst.getName() + ".tmp");
        IOException last = null;
        for (int attempt = 0; attempt < 6; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(Math.min(20_000L, 2_000L << attempt));
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IOException("已取消");
                }
            }
            try {
                MediaServerClient.ResolvedStream resolved = MediaServerClient.resolvePlaybackStream(appCtx, t.webdavUrl, forDownload);
                long have = tmp.isFile() ? tmp.length() : 0L;
                Request.Builder rb = new Request.Builder()
                        .url(resolved.url)
                        .header("User-Agent", resolved.userAgent);
                if (resolved.authHeader != null && !resolved.authHeader.isEmpty()) {
                    rb.header("Authorization", resolved.authHeader);
                }
                if (have > 0) rb.header("Range", "bytes=" + have + "-");
                try (Response resp = HTTP.newCall(rb.build()).execute()) {
                    if (resp.code() == 416 && have > 0) {
                        // Already complete on a previous try.
                    } else {
                        if (!resp.isSuccessful() || resp.body() == null) {
                            throw new IOException("HTTP " + resp.code());
                        }
                        boolean append = have > 0 && resp.code() == 206;
                        try (InputStream in = resp.body().byteStream();
                             FileOutputStream out = new FileOutputStream(tmp, append)) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                if (n > 0) out.write(buf, 0, n);
                            }
                        }
                    }
                }
                last = null;
                break;
            } catch (MediaServerClient.AuthRequiredException auth) {
                throw auth;
            } catch (IOException err) {
                last = err;
            }
        }
        if (last != null) throw last;
        if (tmp.length() < 4096) {
            tmp.delete();
            throw new IOException("音频文件过小");
        }
        if (dst.exists()) dst.delete();
        if (!tmp.renameTo(dst)) {
            tmp.delete();
            throw new IOException("保存缓存文件失败");
        }
        // Also cache companion lyrics quietly if available
        try {
            org.json.JSONObject lrcObj = WebDavClient.lyrics(appCtx, t);
            String lrcText = lrcObj == null ? "" : lrcObj.optString("subtitles", lrcObj.optString("lyrics", "")).trim();
            if (!lrcText.isEmpty()) {
                File lrcDst = new File(dir, safeStem(t.id) + ".lrc");
                try (FileOutputStream lw = new FileOutputStream(lrcDst)) {
                    lw.write(lrcText.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) {}
        long limit = maxBytes(appCtx);
        if (limit > 0L) evictIfNeeded(appCtx, limit);
    }

    private static List<Long> autoIds(SharedPreferences prefs) {
        List<Long> ids = new ArrayList<>();
        for (String part : prefs.getString(KEY_AUTO, "").split(",")) {
            try {
                if (!part.isEmpty()) ids.add(Long.parseLong(part));
            } catch (NumberFormatException ignored) {}
        }
        return ids;
    }

    private static void saveAutoIds(SharedPreferences prefs, List<Long> ids) {
        StringBuilder out = new StringBuilder();
        for (Long id : ids) {
            if (out.length() > 0) out.append(',');
            out.append(id);
        }
        prefs.edit().putString(KEY_AUTO, out.toString()).apply();
    }

    /** Remember a queue prefetch; drop the oldest ones beyond {@link #AUTO_KEEP}. */
    private static void rememberAuto(Context appCtx, long id) {
        synchronized (AUTO_LOCK) {
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            List<Long> ids = autoIds(prefs);
            ids.remove(Long.valueOf(id));
            ids.add(id);
            File dir = cacheDir(appCtx);
            while (ids.size() > AUTO_KEEP) {
                String stem = safeStem(ids.remove(0));
                File[] old = dir.listFiles((d, name) -> name.startsWith(stem + "."));
                if (old != null) for (File f : old) f.delete();
            }
            saveAutoIds(prefs, ids);
        }
    }

    /** A song the user cached on purpose is no longer a disposable prefetch. */
    private static void forgetAuto(Context appCtx, long id) {
        synchronized (AUTO_LOCK) {
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            List<Long> ids = autoIds(prefs);
            if (ids.remove(Long.valueOf(id))) saveAutoIds(prefs, ids);
        }
    }

    /**
     * Download authorized cloud library resources (original lossless audio + companion .lrc)
     * directly to the phone's download directory. Requires cloud-granted {@code allowDownload}.
     */
    static void downloadTracksToLocalAsync(MainActivity ui, List<TidalClient.Track> tracks, String label) {
        if (ui == null || tracks == null || tracks.isEmpty()) return;
        if (!MediaServerClient.canDownload(ui)) {
            ui.toast("当前账号未获下载授权，请联系管理员在云端开启");
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            ui.toast("已有云端下载任务正在进行中，请稍候…");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        ui.toast("开始下载云端资源「" + label + "」（共 " + tracks.size() + " 首）");
        WORKER.submit(() -> {
            int ok = 0;
            int failed = 0;
            String firstErr = "";
            try {
                for (int i = 0; i < tracks.size(); i++) {
                    TidalClient.Track t = tracks.get(i);
                    if (t == null || !t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(appCtx, t.webdavUrl)) {
                        continue;
                    }
                    final int step = i + 1;
                    final int total = tracks.size();
                    if (step == 1 || step % 3 == 0 || step == total) {
                        ui.runOnUiThread(() -> {
                            if (!ui.isDestroyed()) ui.toast("下载云端资源 " + step + "/" + total + " · " + t.title);
                        });
                    }
                    try {
                        MediaServerClient.ResolvedStream resolved = MediaServerClient.resolvePlaybackStream(appCtx, t.webdavUrl, true);
                        Request.Builder rb = new Request.Builder()
                                .url(resolved.url)
                                .header("User-Agent", resolved.userAgent);
                        if (resolved.authHeader != null && !resolved.authHeader.isEmpty()) {
                            rb.header("Authorization", resolved.authHeader);
                        }
                        String artist = t.payload.optString("album_artist", t.artist);
                        if (artist.isEmpty()) artist = t.artist;
                        String album = t.album.isEmpty() ? "云端单曲" : t.album;
                        int trackNum = t.payload.optInt("track_number", 0);
                        String prefix = trackNum > 0 ? String.format(Locale.ROOT, "%02d. ", trackNum) : "";
                        String stem = prefix + (t.title == null ? "未知歌曲" : t.title);
                        String ext = audioExtension(t);
                        try (Response resp = HTTP.newCall(rb.build()).execute()) {
                            if (!resp.isSuccessful() || resp.body() == null) {
                                throw new IOException("HTTP " + resp.code());
                            }
                            try (InputStream in = resp.body().byteStream()) {
                                MusicDownload.saveRawStream(appCtx, artist, album, stem, ext, in);
                            }
                        }
                        try {
                            org.json.JSONObject lrcObj = WebDavClient.lyrics(appCtx, t);
                            String lrcText = lrcObj == null ? "" : lrcObj.optString("subtitles", lrcObj.optString("lyrics", "")).trim();
                            if (!lrcText.isEmpty()) {
                                MusicDownload.saveRawCompanion(appCtx, artist, album, stem, "lrc",
                                        lrcText.getBytes(StandardCharsets.UTF_8));
                            }
                        } catch (Exception ignored) {}
                        ok++;
                    } catch (Exception err) {
                        failed++;
                        if (firstErr.isEmpty() && err.getMessage() != null) firstErr = err.getMessage();
                        if (firstErr.contains("未获下载授权")) break;
                    }
                }
            } finally {
                BUSY.set(false);
                final int fOk = ok, fFail = failed;
                final String fErr = firstErr;
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    String msg;
                    if (fOk == 0 && !fErr.isEmpty()) {
                        msg = "下载失败：" + fErr;
                    } else if (fFail > 0) {
                        msg = "云端下载完成：成功 " + fOk + " 首，失败 " + fFail + " 首";
                    } else {
                        msg = "已下载到本机下载目录（共 " + fOk + " 首）";
                    }
                    ui.toast(msg);
                    ui.render();
                });
            }
        });
    }
}
