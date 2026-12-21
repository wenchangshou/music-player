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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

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

    static final class State {
        final CloudQueue QUEUE = new CloudQueue();
        final Set<Long> PREFETCHING = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Set<Long> EXTRAS_DONE = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
        final java.util.concurrent.atomic.AtomicLong prefetchEpoch = new java.util.concurrent.atomic.AtomicLong();
        volatile okhttp3.Call prefetchCall;
        volatile OfflineIndex snapshot;
        volatile long revision;
    }

    // Supersede queued work as well as cancelling a currently blocked read. Manual
    // downloads have their own jobs and never publish a call to prefetchCall.
    static void cancelPrefetch() {
        State state = state();
        state.prefetchEpoch.incrementAndGet();
        okhttp3.Call call = state.prefetchCall;
        if (call != null) call.cancel();
    }

    static boolean prefetchAllowed(long epoch) {
        return state().prefetchEpoch.get() == epoch && ServerProfiles.current().active()
                && !MediaServerClient.state().leaving && !PureLocal.on();
    }

    static State state() { return ServerProfiles.current().offline; }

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
    private static final OkHttpClient FIRST_HOP = MediaServerClient.HTTP.newBuilder().readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build();

    // Only the serial cache worker writes this. A manual job can interrupt a blocked read.

    private static Response executeDownload(okhttp3.Call call, long epoch) throws IOException {
        if (epoch >= 0) {
            state().prefetchCall = call;
            if (!prefetchAllowed(epoch)) throw new IOException("预取已取消");
            if (state().QUEUE.busy()) throw new IOException("优先手动下载");
        }
        return call.execute();
    }

    // Consume a direct response immediately. Rebuild redirected requests without account headers.
    static Response openDownload(Context context, String url, long offset, boolean background) throws IOException {
        return openDownload(context, url, offset, background ? state().prefetchEpoch.get() : -1);
    }

    private static Response openDownload(Context context, String url, long offset, long epoch) throws IOException {
        Request.Builder builder = MediaServerClient.streamRequest(context, url, true);
        if (offset > 0) builder.header("Range", "bytes=" + offset + "-");
        Request request = builder.build();
        Response first = executeDownload(FIRST_HOP.newCall(request), epoch);
        boolean transfer = false;
        okhttp3.HttpUrl target;
        try {
            MediaServerClient.checkStreamAccess(context, first.code(), true);
            if (!first.isRedirect()) {
                transfer = true;
                return first;
            }
            String location = first.header("Location");
            target = location == null ? null : request.url().resolve(location);
            if (target == null) throw new IOException("下载跳转地址无效");
        } finally {
            if (!transfer) first.close();
        }
        Request.Builder direct = new Request.Builder().url(target)
                .header("User-Agent", request.header("User-Agent"));
        if (offset > 0) direct.header("Range", "bytes=" + offset + "-");
        Response cdn = executeDownload(HTTP.newCall(direct.build()), epoch);
        if ((cdn.code()==401 || cdn.code()==403 || cdn.code()==410)
                && request.url().queryParameter("renew")==null) {
            cdn.close();
            String renewed = request.url().newBuilder().addQueryParameter("renew","1").build().toString();
            return openDownload(context,renewed,offset,epoch);
        }
        return cdn;
    }


    /** Songs fetched ahead of the play queue (weak signal on the subway); oldest are dropped. */
    private static final String KEY_AUTO = "auto_prefetched";
    private static final int AUTO_KEEP = 12;
    private static final Object AUTO_LOCK = new Object();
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

    static synchronized OfflineIndex index(Context ctx) {
        if (state().snapshot == null) {
            state().snapshot = new OfflineIndex(cacheDirs(ctx), new java.util.HashSet<>(
                    autoIds(ctx.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE))));
        }
        return state().snapshot;
    }

    static synchronized void changed() {
        state().snapshot = null;
        state().revision++;
    }

    private static synchronized void saved(Context context, long id, long bytes) {
        state().snapshot = new OfflineIndex(index(context), id, bytes);
        state().revision++;
    }

    private CloudOfflineCache() {}

    static boolean isBusy() {
        return state().QUEUE.busy();
    }

    static boolean saveLikes(Context context) {
        return context.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE).getBoolean("save_likes", false);
    }

    static void setSaveLikes(Context context, boolean on) {
        context.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE).edit().putBoolean("save_likes", on).apply();
    }

    static boolean wifiOnly(Context context) {
        return context.getApplicationContext().getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE)
                .getBoolean("wifi_only", true);
    }

    static void setWifiOnly(Context context, boolean only) {
        context.getApplicationContext().getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE)
                .edit().putBoolean("wifi_only", only).apply();
    }

    static long maxBytes(Context context) {
        return context.getApplicationContext().getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE)
                .getLong("max_bytes", 0L); // 0 = unlimited
    }

    static void setMaxBytes(Context context, long bytes) {
        context.getApplicationContext().getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE)
                .edit().putLong("max_bytes", Math.max(0L, bytes)).apply();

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

    /** An unvalidated Wi-Fi or Ethernet LAN can still reach Home. */
    static boolean isOnline(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Ids (absolute value, as in the file names) of every song whose audio is fully cached. */
    static Set<Long> cachedIds(Context context) {
        return index(context).saved.keySet();
    }

    static boolean isCachedRecently(Context context, TidalClient.Track track) {
        return isCachedId(cachedIds(context), track);
    }

    static boolean isCachedId(Set<Long> ids, TidalClient.Track track) {
        return ids != null && track != null && ids.contains(Math.abs(track.id));
    }

    private static File[] cacheDirs(Context context) {
        File[] standard = StorageLocations.get(context, StorageLocations.AUDIO).dirs;
        File[] classical = StorageLocations.get(context, StorageLocations.CLASSICAL).dirs;
        File[] all = java.util.Arrays.copyOf(standard, standard.length + classical.length);
        System.arraycopy(classical, 0, all, standard.length, classical.length);
        return all;
    }

    private static File cacheDir(Context context, TidalClient.Track track) {
        File dir = StorageLocations.get(context, CloudMusicKind.of(track).storage).target;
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
        for (File dir : cacheDirs(context)) {
            File found = audioIn(dir, track);
            if (found != null) return found;
        }
        return null;
    }

    private static File audioIn(File dir, TidalClient.Track track) {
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
        File audio = cachedAudioFile(context, track);
        if (audio == null) return null;
        File lrc = new File(audio.getParentFile(), safeStem(track.id) + ".lrc");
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
        OfflineIndex idx = index(context);
        for (TidalClient.Track t : tracks) {
            Long size = idx.saved.get(Math.abs(t.id));
            if (size != null) { hit++; bytes += size; }
        }
        return new Stats(hit, tracks.size(), bytes);
    }

    static Stats totalCacheStats(Context context) {
        OfflineIndex idx = index(context);
        return new Stats(idx.saved.size(), idx.saved.size(), idx.savedBytes);
    }

    static int removeTracks(Context context, List<TidalClient.Track> tracks) {
        if (context == null || tracks == null) return 0;
        int removed = 0;
        for (TidalClient.Track t : tracks) {
            if (!isCachedRecently(context, t)) continue;
            boolean deleted = false;
            for (File dir : cacheDirs(context)) {
                File f = audioIn(dir, t);
                if (f != null && f.delete()) {
                    deleted = true;
                    new File(dir, safeStem(t.id) + ".lrc").delete();
                }
            }
            if (deleted) removed++;
        }
        changed();
        return removed;
    }

    private static void removePrefetch(Context ctx, long id) {
        String prefix = safeStem(id) + ".";
        for (File dir : cacheDirs(ctx)) {
            File[] files = dir.listFiles((d, n) -> n.startsWith(prefix));
            if (files != null) for (File file : files) if (file.isFile()) file.delete();
        }
    }

    static void clearTemporary(Context ctx) {
        WORKER.execute(ServerProfiles.scoped(() -> {
            synchronized (AUTO_LOCK) {
                SharedPreferences prefs = ctx.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE);
                for (long id : autoIds(prefs)) {
                    removePrefetch(ctx, id);
                }
                saveAutoIds(prefs, new ArrayList<>());
                changed();
            }
        }));
    }

    static void cacheTracksAsync(MainActivity ui, List<TidalClient.Track> tracks, String label) {
        enqueue(ui, tracks, false);
        if (isBusy()) MediaServerClient.showOfflineCacheManager(ui);
    }

    private static void awaitResume() {
        while (state().QUEUE.paused) android.os.SystemClock.sleep(200);
    }

    static void enqueue(MainActivity ui, List<TidalClient.Track> tracks, boolean export) {
        if (ui == null || tracks == null || tracks.isEmpty()) return;
        if (PureLocal.on(ui)) { ui.toast("请先关闭纯本地模式再下载"); return; }
        if (!MediaServerClient.canDownload(ui)) {
            ui.toast("当前账号未获下载授权");
            return;
        }
        if (!export && wifiOnly(ui) && !isOnWifi(ui)) {
            ui.toast("仅 Wi-Fi 下载已开启，可在下载管理中调整");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        List<CloudQueue.Job> jobs = state().QUEUE.add(tracks, export);
        if (jobs.isEmpty()) { ui.toast("歌曲已在下载队列中"); return; }
        cancelPrefetch();
        ServerProfiles.current().audioCache.cancelPrefetch();
        ui.toast("已加入下载队列 · " + jobs.size() + " 首");
        WORKER.execute(ServerProfiles.scoped(() -> {
            int failed = 0;
            for (int i=0; i<jobs.size(); i++) {
                CloudQueue.Job job = jobs.get(i);
                TidalClient.Track t = job.track;
                state().QUEUE.active = job;
                job.detail = "连接中";
                String error = null;
                try {
                    awaitResume();
                    if (!t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(appCtx, t.webdavUrl))
                        throw new IOException("曲目不属于当前服务器");
                    if (!MediaServerClient.canDownload(appCtx)) throw new IOException("账号未获下载授权");
                    if (i+1<jobs.size()) MediaServerClient.warmNext(appCtx,jobs.get(i+1).track,true);
                    if (job.export) exportOne(appCtx, job);
                    else {
                        File audio = cachedAudioFile(appCtx, t);
                        if (audio == null) {
                            downloadOne(appCtx, t, job, -1);
                            audio = cachedAudioFile(appCtx, t);
                            if (audio == null) throw new IOException("保存后无法读取文件");
                        } else if (!isCachedRecently(appCtx, t)
                                && !index(appCtx).fits(maxBytes(appCtx), audio.length())) {
                            throw new DownloadLimit();
                        }
                        forgetAuto(appCtx, t.id);
                        saved(appCtx, t.id, audio.length());
                    }
                } catch (Exception err) {
                    failed++;
                    error = err instanceof DownloadLimit ? "已达下载上限，请调整下载设置" : CloudQueue.reason(err);
                } finally {
                    state().QUEUE.finish(job, error);
                }
            }
            final int errors = failed;
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed()) return;
                if (errors > 0) ui.toast(errors + " 首失败，进入下载管理查看原因");
                else if (!state().QUEUE.busy()) ui.toast("下载队列已完成");
                ui.render();
            });
        }));
    }

    /**
     * Fetch the whole file of the next songs in the play queue while this one plays, so a weak or
     * lost signal (subway tunnels) does not stop playback at the next song. Runs one download at a
     * time at low priority; an interrupted download resumes where it stopped on the next try.
     */
    static void prefetchAsync(Context context, List<TidalClient.Track> tracks, boolean withAudio, long epoch) {
        if (!prefetchAllowed(epoch) || tracks.isEmpty()) return;
        Context appCtx = context.getApplicationContext();
        PlaybackService playback = context instanceof PlaybackService ? (PlaybackService) context : null;
        boolean audio = withAudio && (!wifiOnly(appCtx) || isOnWifi(appCtx)) && MediaServerClient.canDownload(appCtx);
        for (TidalClient.Track t : tracks) {
            if (t == null || !t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(appCtx, t.webdavUrl)) continue;
            boolean need = audio && cachedAudioFile(appCtx, t) == null;
            boolean extras = !state().EXTRAS_DONE.contains(t.id);
            if (!need && !extras || !state().PREFETCHING.add(t.id)) continue;
            PREFETCH.submit(ServerProfiles.scoped(() -> {
                try {
                    if (!prefetchAllowed(epoch)) return;
                    if (need && !state().QUEUE.busy()) {
                        // Serialize audio writes and promotions so prefetch cannot reclaim a saved track.
                        WORKER.submit(ServerProfiles.scoped(() -> {
                            if (!prefetchAllowed(epoch) || state().QUEUE.busy() || cachedAudioFile(appCtx, t) != null
                                    || !MediaServerClient.canDownload(appCtx)) return;
                            try {
                                downloadOne(appCtx, t, null, epoch);
                                rememberAuto(appCtx, t.id);
                                changed();
                            } catch (IOException ignored) {}
                            finally { state().prefetchCall = null; }
                        })).get();
                    }
                    if (extras && prefetchAllowed(epoch)) prefetchExtras(appCtx, playback, t);
                } catch (Exception ignored) {
                    // Retried on the next check while the queue still holds the song.
                } finally {
                    state().PREFETCHING.remove(t.id);
                }
            }));
        }
    }

    /** Songs whose guide and translation were already looked for in this run of the app. */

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
        if (complete) state().EXTRAS_DONE.add(t.id);
    }

    private static final class DownloadLimit extends IOException {}

    /** Download one cloud song (and its lyrics) into the cache, resuming a partial .tmp file. */
    private static void downloadOne(Context appCtx, TidalClient.Track t, CloudQueue.Job job, long epoch) throws IOException {
        boolean manual = job != null;
        File dir = cacheDir(appCtx, t);
        File dst = new File(dir, safeStem(t.id) + "." + audioExtension(t));
        File tmp = new File(dir, dst.getName() + ".tmp");
        if (manual && !index(appCtx).fits(maxBytes(appCtx), 4097)) throw new DownloadLimit();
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
            if (manual) awaitResume();
            if (wifiOnly(appCtx) && !isOnWifi(appCtx)) throw new IOException("等待 Wi-Fi");
            try {
                long have = tmp.isFile() ? tmp.length() : 0L;
                try (Response resp = openDownload(appCtx, t.webdavUrl, have, epoch)) {
                    if (resp.code() == 416 && have > 0) {
                        if (!("bytes */" + have).equals(resp.header("Content-Range"))) {
                            tmp.delete();
                            throw new IOException("下载文件长度不一致");
                        }
                    } else {
                        if (!resp.isSuccessful() || resp.body() == null) {
                            throw new IOException("HTTP " + resp.code());
                        }
                        boolean append = have > 0 && resp.code() == 206;
                        OfflineAudio.checkType(resp.header("Content-Type"));
                        long expected;
                        try {
                            expected = OfflineAudio.responseSize(resp.code(), resp.header("Content-Range"), have, resp.body().contentLength());
                        } catch (IOException mismatch) {
                            tmp.delete();
                            throw mismatch;
                        }
                        if (manual && expected >= 0 && !index(appCtx).fits(maxBytes(appCtx), expected)) {
                            throw new DownloadLimit();
                        }
                        if (manual) {
                            job.bytes = append ? have : 0;
                            job.total = expected;
                            job.detail = "下载中";
                        }
                        long nextCheck = android.os.SystemClock.elapsedRealtime() + 1000;
                        try (InputStream in = resp.body().byteStream();
                             FileOutputStream out = new FileOutputStream(tmp, append)) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                if (manual) awaitResume();
                                if (android.os.SystemClock.elapsedRealtime() >= nextCheck) {
                                    if (wifiOnly(appCtx) && !isOnWifi(appCtx)) throw new IOException("等待 Wi-Fi");
                                    nextCheck = android.os.SystemClock.elapsedRealtime() + 1000;
                                }
                                if (n > 0) { out.write(buf, 0, n); if (manual) job.bytes += n; }
                            }
                        }
                        if (expected >= 0 && tmp.length() != expected) throw new IOException("下载尚未完整");
                    }
                }
                last = null;
                break;
            } catch (DownloadLimit full) {
                throw full;
            } catch (MediaServerClient.AuthRequiredException auth) {
                throw auth;
            } catch (IOException err) {
                if (!manual || !MediaServerClient.canDownload(appCtx)) throw err;
                if (manual) job.detail = "重试 " + (attempt + 1) + "/5 · " + CloudQueue.reason(err);
                last = err;
            }
        }
        if (last != null) throw last;
        try {
            OfflineAudio.check(tmp);
        } catch (IOException invalid) {
            tmp.delete();
            throw invalid;
        }
        if (manual && !index(appCtx).fits(maxBytes(appCtx), tmp.length())) {
            tmp.delete();
            throw new DownloadLimit();
        }
        if (dst.exists()) dst.delete();
        if (!tmp.renameTo(dst)) {
            tmp.delete();
            throw new IOException("保存缓存文件失败");
        }
        if (manual) job.detail = "保存歌词";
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
            SharedPreferences prefs = appCtx.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE);
            List<Long> ids = autoIds(prefs);
            ids.remove(Long.valueOf(id));
            ids.add(id);
            while (ids.size() > AUTO_KEEP) removePrefetch(appCtx, ids.remove(0));
            saveAutoIds(prefs, ids);
        }
    }

    /** A song the user cached on purpose is no longer a disposable prefetch. */
    private static void forgetAuto(Context appCtx, long id) {
        synchronized (AUTO_LOCK) {
            SharedPreferences prefs = appCtx.getSharedPreferences(ServerProfiles.key("cloud_offline_cache_prefs"), Context.MODE_PRIVATE);
            List<Long> ids = autoIds(prefs);
            if (ids.removeIf(value -> Math.abs(value) == Math.abs(id))) saveAutoIds(prefs, ids);
        }
    }

    /**
     * Download authorized cloud library resources (original lossless audio + companion .lrc)
     * directly to the phone's download directory. Requires cloud-granted {@code allowDownload}.
     */
    static void downloadTracksToLocalAsync(MainActivity ui, List<TidalClient.Track> tracks, String label) {
        enqueue(ui, tracks, true);
        if (isBusy()) MediaServerClient.showOfflineCacheManager(ui);
    }

    private static void exportOne(Context appCtx, CloudQueue.Job job) throws Exception {
        TidalClient.Track t = job.track;
        android.net.Uri directory = MusicDownload.exportDirectory(appCtx, job.kind);
        String[] path = MusicDownload.cloudPath(t);
        int trackNum = t.payload.optInt("track_number", 0);
        String prefix = trackNum > 0 ? String.format(Locale.ROOT, "%02d. ", trackNum) : "";
        String stem = prefix + (t.title == null ? "未知歌曲" : t.title);
        String ext = audioExtension(t);
        try (Response resp = openDownload(appCtx, t.webdavUrl, 0, false)) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("HTTP " + resp.code());
            }
            OfflineAudio.checkType(resp.header("Content-Type"));
            try (InputStream in = resp.body().byteStream()) {
                job.total = resp.body().contentLength();
                job.detail = "正在导出";
                MusicDownload.saveRawStream(appCtx, directory, path, stem, ext, new java.io.FilterInputStream(in) {
                    @Override public int read(byte[] buffer, int offset, int len) throws IOException {
                        awaitResume();
                        int n = super.read(buffer, offset, len);
                        if (n > 0) job.bytes += n;
                        return n;
                    }
                });
                job.detail = "保存歌词";
            }
        }
        try {
            org.json.JSONObject lrcObj = WebDavClient.lyrics(appCtx, t);
            String lrcText = lrcObj == null ? "" : lrcObj.optString("subtitles", lrcObj.optString("lyrics", "")).trim();
            if (!lrcText.isEmpty()) {
                MusicDownload.saveRawCompanion(appCtx, directory, path, stem, "lrc",
                        lrcText.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }
}
