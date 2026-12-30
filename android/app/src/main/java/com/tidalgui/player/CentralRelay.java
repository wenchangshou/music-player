package com.tidalgui.player;

import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@UnstableApi
final class CentralRelay implements AutoCloseable {
    private final PlaybackService playback;
    private final String origin;
    private final String id;
    private final String key;
    private final String version;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Thread loop;
    // Slow I/O and online commands run off the poll thread so device heartbeats never stall.
    private final ThreadPoolExecutor searches = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), ServerProfiles.workers());
    private final ExecutorCompletionService<JSONObject> searchReceipts = new ExecutorCompletionService<>(searches);
    private final java.util.concurrent.ExecutorService librarySyncWorker = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
        Thread t = new Thread(ServerProfiles.scoped(task), "tidal-library-mirror-sync");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean librarySyncRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long nextLibrarySyncAllowedAt;
    private volatile long lastSyncedLibraryRev = -1;
    private volatile long lastLibrarySyncOkAt;
    private volatile boolean closed;
    volatile String status = "正在连接…";
    /** Woken early by {@link #networkAvailable()} while waiting to retry. */
    private final Object pause = new Object();
    /** Consecutive failed polls: without a network the retries slow down to one a minute. */
    private volatile int failures;

    private static final class SessionRejected extends IOException {
        SessionRejected() { super("播放器账号登录已失效，请重新登录"); }
    }

    static String normalizeOrigin(String input) throws IOException {
        String address = cleanInput(input);
        if (ServerProfiles.HOME.equals(address)) return address;
        if (!address.contains("://") && !address.startsWith("//")) address = "https://" + address;
        try {
            URI endpoint = new URI(address);
            if (endpoint.getRawFragment() != null) {
                throw new IOException("请填后台地址，如 https://relay.example.com，设备配对密钥请填在第三栏");
            }
            String path = endpoint.getRawPath();
            if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                    || (path != null && !path.isEmpty() && !"/".equals(path))
                    || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null
                    || endpoint.getPort() == 0 || endpoint.getPort() > 65535) {
                throw new IOException("请输入 HTTPS 后台地址，如 https://relay.example.com");
            }
            return "https://" + endpoint.getRawAuthority();
        } catch (java.net.URISyntaxException invalid) {
            throw new IOException("请输入 HTTPS 后台地址，如 https://relay.example.com");
        }
    }

    static String cleanInput(String input) {
        int start = 0;
        int end = input.length();
        while (start < end && padding(input.charAt(start))) start++;
        while (end > start && padding(input.charAt(end - 1))) end--;
        return input.substring(start, end);
    }

    private static boolean padding(char character) {
        return Character.isWhitespace(character) || Character.isSpaceChar(character)
                || character == '`' || character == '\ufeff';
    }

    CentralRelay(PlaybackService playback, String url, String id, String key) throws Exception {
        origin = normalizeOrigin(url);
        if (!id.matches("[a-zA-Z0-9_-]{1,64}")) throw new IOException("设备标识格式无效");
        if (!key.matches("[A-Za-z0-9_-]{32,128}")) throw new IOException("设备配对密钥格式无效");
        this.playback = playback;
        this.id = id;
        this.key = key;
        searches.allowCoreThreadTimeOut(true);
        version = playback.getPackageManager().getPackageInfo(playback.getPackageName(), 0).versionName;
        loop = new Thread(ServerProfiles.scoped(this::run), "tidal-central-relay");
        loop.start();
    }

    /** The current local track, whose cover other devices cannot open themselves. */
    private static final class LocalCover {
        final String key;
        final android.net.Uri uri;
        LocalCover(String key, android.net.Uri uri) { this.key = key; this.uri = uri; }
    }

    private LocalCover localCover() {
        TidalClient.Track track = playback.current();
        if (track == null || !track.isLocal()) return null;
        return new LocalCover(track.id + ":" + track.payload.optLong("scan_modified") + ":"
                + track.payload.optLong("scan_size"), track.localUri);
    }

    private void run() {
        JSONObject receipt = null;
        JSONObject artwork = null;
        long nextSessionSync = 0;
        long lastSentRev = -1;
        int lastSentIndex = -1;
        while (!closed) {
            boolean held = false;
            try {
                while (receipt == null) {
                    Future<JSONObject> ready = searchReceipts.poll();
                    if (ready == null) break;
                    receipt = ready.get();
                }
                final long sentRev = lastSentRev;
                final int sentIdx = lastSentIndex;
                JSONObject state = onMain(() -> snapshot(sentRev, sentIdx));
                // "wait" asks the relay to hold the poll until a command arrives (long polling).
                JSONObject body = new JSONObject().put("state", state).put("wait", true);
                if (playback.localLibrary != null) {
                    body.put("library_rev", "v2:" + playback.localLibrary.revision());
                }
                if (receipt != null) body.put("result", receipt);
                LocalCover local = onMain(this::localCover);
                if (local != null) body.put("artwork_key", local.key);
                if (artwork != null && local != null && local.key.equals(artwork.optString("key"))) body.put("artwork", artwork);
                long now = android.os.SystemClock.elapsedRealtime();
                boolean sync = now >= nextSessionSync && onMain(playback::canSyncDesktopSession);
                if (sync) body.put("sync_desktop_session", true);
                JSONObject reply = json("/device/poll", body);
                held = reply.optBoolean("wait");
                if (reply.optBoolean("queue_needed")) {
                    lastSentRev = -1;
                    lastSentIndex = -1;
                } else {
                    lastSentRev = state.optLong("revision", -1);
                    lastSentIndex = state.optInt("rawIndex", -1);
                }
                if (reply.optBoolean("library_sync_needed")) {
                    triggerLibrarySync();
                }
                artwork = null;
                // The relay asks once per track for a cover thumbnail, which it then links for viewers.
                if (local != null && local.key.equals(reply.optString("artwork_needed"))) {
                    byte[] jpeg = ArtworkLoader.localJpeg(playback, local.uri, 320, 90 * 1024);
                    artwork = new JSONObject().put("key", local.key);
                    if (jpeg == null) artwork.put("none", true);
                    else artwork.put("jpeg", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
                }
                if (sync) {
                    nextSessionSync = now + 10_000;
                    JSONObject account = reply.optJSONObject("desktop_session");
                    if (account != null) {
                        onMain(() -> {
                            playback.syncDesktopSession(account);
                            return null;
                        });
                    }
                }
                receipt = null;
                failures = 0;
                status = "已连接";
                JSONObject command = reply.optJSONObject("command");
                if (command != null) {
                    String commandId = reply.getString("id");
                    if (isAsyncCommand(command)) {
                        try {
                            searchReceipts.submit(() -> {
                                JSONObject done = commandReceipt(commandId, command);
                                // Deliver immediately via /device/receipt instead of waiting for POLL_HOLD to expire.
                                try {
                                    json("/device/receipt", done);
                                    return null;
                                } catch (Exception fallbackToPoll) {
                                    synchronized (pause) { pause.notifyAll(); }
                                    return done;
                                }
                            });
                        } catch (RejectedExecutionException busy) {
                            receipt = new JSONObject().put("id", commandId)
                                    .put("payload", new JSONObject().put("error", "设备请求繁忙，请重试"));
                        }
                    } else {
                        receipt = commandReceipt(commandId, command);
                    }
                    continue;
                }
            } catch (SessionRejected rejected) {
                searches.shutdownNow();
                status = rejected.getMessage();
                main.post(() -> {
                    if (playback.relay == this) playback.disconnectPlayerAccount();
                });
                return;
            } catch (Exception error) {
                status = "连接失败 · " + readable(error);
                failures++;
            }
            // A relay that held the request can be polled again right away.
            if (held && "已连接".equals(status)) continue;
            long wait = "已连接".equals(status) ? 1500 : retryDelay(failures);
            try {
                synchronized (pause) {
                    if (!closed) pause.wait(wait);
                }
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }

    static boolean isOnlineSearch(JSONObject command) {
        if (!"library".equals(command.optString("op")) || command.optString("query").isEmpty()) return false;
        switch (command.optString("action")) {
            case "tidal-search": case "qobuz-search": case "netease-search":
            case "tidal-collections": case "qobuz-collections": case "netease-collections":
                return true;
            default:
                return false;
        }
    }

    /**
     * Commands that perform network calls, SAF directory traversal, or heavy I/O must run off the
     * heartbeat loop so the relay never marks the device offline while they execute.
     */
    static boolean isAsyncCommand(JSONObject command) {
        if (isOnlineSearch(command)) return true;
        switch (command.optString("op")) {
            case "library": case "tidal": case "netease":
            case "download": case "downloads": case "library-scan":
            case "files": case "file-directory":
            case "ai": case "ai-config":
            case "search": case "add": case "tracks":
            case "artwork":
                return true;
            default:
                return false;
        }
    }

    private JSONObject commandReceipt(String commandId, JSONObject command) throws org.json.JSONException {
        JSONObject payload;
        try {
            payload = execute(command);
        } catch (Exception error) {
            payload = new JSONObject().put("error", readable(error));
        }
        return new JSONObject().put("id", commandId).put("payload", payload);
    }

    private JSONObject execute(JSONObject command) throws Exception {
        String operation = command.getString("op");
        // A transfer needs the position at the time of the request, not the last heartbeat.
        if ("state".equals(operation)) return onMain(() -> decorateSnapshot(playback.remoteSnapshot(-1, -1, 500)));
        if ("queue".equals(operation)) {
            int offset = command.optInt("offset", 0);
            int limit = command.optInt("limit", 100);
            boolean around = command.optBoolean("aroundCurrent");
            return onMain(() -> playback.remoteQueuePage(offset, limit, around));
        }
        if ("artwork".equals(operation)) {
            long trackId = command.getLong("id");
            byte[] jpeg = LanRemote.loadLocalArtwork(playback,
                    new java.io.File(playback.getCacheDir(), "lan-artwork-v1"), this::onMain, trackId);
            if (jpeg == null || jpeg.length == 0) return new JSONObject().put("none", true);
            return new JSONObject().put("jpeg", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
        }
        if ("library".equals(operation)) {
            JSONObject result = RemoteLibrary.execute(playback, this::onMain, command);
            // Library mutations return a playback snapshot just like transport controls.
            return result.has("queueRevision") ? onMain(() -> decorateSnapshot(result)) : result;
        }
        if (RemoteTidal.handles(operation)) return RemoteTidal.execute(playback, this::onMain, command);
        if ("files".equals(operation) || "file-directory".equals(operation)) return files(operation, command);
        if ("ai-config".equals(operation)) return RemoteAi.config(playback, command);
        if ("ai".equals(operation)) return RemoteAi.chat(playback, command);
        if ("library-scan".equals(operation)) {
            return RemoteLibrary.scan(playback, command, () -> main.post(playback::libraryChanged));
        }
        if ("search".equals(operation)) {
            TidalClient api = onMain(playback::tidal);
            if (api == null) throw new IOException("请先在此设备登录 TIDAL");
            String query = command.getString("query").trim();
            if (query.isEmpty() || query.length() > 160) throw new IOException("请输入 1–160 个字符");
            JSONArray tracks = new JSONArray();
            for (TidalClient.Track track : api.search(query, 0)) tracks.put(PlaybackService.remoteTrack(track));
            return new JSONObject().put("tracks", tracks);
        }
        if ("add".equals(operation)) {
            JSONObject sent = command.optJSONObject("track");
            long id = sent != null && sent.has("id") ? sent.getLong("id") : command.getLong("id");
            TidalClient.Track track = RemoteLibrary.resolveTrack(playback, this::onMain, id, sent);
            return onMain(() -> {
                playback.enqueue(track, command.optBoolean("next"));
                return snapshot();
            });
        }
        if ("tracks".equals(operation)) return playTracks(command);
        if ("login".equals(operation) || "cancel-login".equals(operation)) {
            throw new IOException("请在此设备登录 TIDAL");
        }
        boolean slim = command.optBoolean("slim");
        return onMain(() -> {
            playback.remoteControl(operation, command);
            return slim ? slimSnapshot() : snapshot();
        });
    }

    /**
     * Browsing this device's music folders from the web page through the relay: the storage roots
     * ("files", always roots only, since every song would not fit in a relay reply) and one folder's
     * contents. Needs the same 「允许远程文件管理」 as the LAN remote; uploads stay LAN-only.
     */
    private JSONObject files(String operation, JSONObject command) throws Exception {
        if (!onMain(() -> playback.remoteFiles)) throw new IOException("请先在手机允许远程文件管理");
        LocalLibrary library = playback.localLibrary;
        if ("files".equals(operation)) {
            JSONArray folders = new JSONArray();
            for (android.net.Uri root : library.folders()) {
                folders.put(new JSONObject().put("id", root.toString())
                        .put("name", android.provider.DocumentsContract.getTreeDocumentId(root)));
            }
            return new JSONObject().put("files", new JSONArray()).put("folders", folders);
        }
        synchronized (library.fileOperations) {
            return library.fileDirectoryRequest(command);
        }
    }

    /** Play or queue a list of tracks (Cloud, Local, TIDAL, Qobuz, NetEase) sent by another device. */
    private JSONObject playTracks(JSONObject command) throws Exception {
        JSONArray sentTracks = command.optJSONArray("tracks");
        JSONArray ids = command.optJSONArray("ids");
        int count = sentTracks != null ? sentTracks.length() : (ids != null ? ids.length() : 0);
        if (count < 1 || count > 50) throw new IOException("每次可发送 1–50 首歌曲");
        String mode = command.getString("mode");
        if (!"play".equals(mode) && !"next".equals(mode) && !"end".equals(mode)) throw new IOException("无效播放操作");
        // Look tracks up in parallel so a whole album arrives within the receipt window.
        java.util.concurrent.ExecutorService lookups = java.util.concurrent.Executors.newFixedThreadPool(6);
        List<TidalClient.Track> tracks = new ArrayList<>();
        try {
            List<java.util.concurrent.Future<TidalClient.Track>> pending = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                JSONObject sent = sentTracks != null ? sentTracks.optJSONObject(i) : null;
                long id = sent != null && sent.has("id") ? sent.getLong("id") : ids.getLong(i);
                pending.add(lookups.submit(() -> RemoteLibrary.resolveTrack(playback, this::onMain, id, sent)));
            }
            for (java.util.concurrent.Future<TidalClient.Track> track : pending) {
                try {
                    tracks.add(track.get(15, TimeUnit.SECONDS));
                } catch (java.util.concurrent.ExecutionException error) {
                    if (error.getCause() instanceof IOException) throw (IOException) error.getCause();
                    throw new IOException("读取曲目失败");
                }
            }
        } finally {
            lookups.shutdownNow();
        }
        int start = Math.max(0, Math.min(command.optInt("index"), tracks.size() - 1));
        boolean shuffled = command.optBoolean("shuffle");
        long position = Math.max(0, command.optLong("position"));
        return onMain(() -> {
            if ("play".equals(mode)) {
                if (!shuffled && playback.shuffle) playback.toggleShuffle();
                playback.replaceQueue(tracks, start, shuffled, position);
            }
            else playback.enqueueTracks(tracks, "next".equals(mode));
            return snapshot();
        });
    }

    private JSONObject snapshot() throws Exception {
        return snapshot(-1, -1);
    }

    private JSONObject slimSnapshot() throws Exception {
        return decorateSnapshot(playback.remoteStateSlim());
    }

    private JSONObject snapshot(long sinceRevision, int sinceIndex) throws Exception {
        return decorateSnapshot(playback.remoteSnapshot(sinceRevision, sinceIndex, 50));
    }

    private JSONObject decorateSnapshot(JSONObject result) throws Exception {
        // Other devices of the account may always start and manage downloads here; browsing
        // TIDAL with this device's login needs the owner's consent in the settings.
        JSONArray features = new JSONArray().put("downloads").put("library").put("pause")
                .put("state").put("volumePercent").put("orderedPlayList");
        if (playback.lendTidal && playback.client != null) features.put("tidal");
        if (playback.lendTidal && playback.netease().ownSignedIn()) features.put("netease");
        result.put("features", features);
        result.remove("login");
        result.remove("loginError");
        result.remove("loginPending");
        result.remove("remoteFiles");
        result.put("version", version);
        return result;
    }

    private <T> T onMain(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(() -> {
            if (closed) throw new IOException("后台连接已关闭");
            return action.call();
        });
        main.post(task);
        try {
            return task.get(6, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException error) {
            if (error.getCause() instanceof IOException) throw (IOException) error.getCause();
            throw error;
        } finally {
            task.cancel(false);
        }
    }

    JSONObject json(String path, JSONObject body) throws Exception {
        HttpURLConnection connection = connection(path);
        boolean reusable = false;
        try {
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(data.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(data); }
            }
            int code = connection.getResponseCode();
            if (code == 404 && path.endsWith("/latest")) {
                drainError(connection);
                reusable = true;
                return new JSONObject();
            }
            if (code == 401) {
                drainError(connection);
                throw new SessionRejected();
            }
            if (code != 200) {
                drainError(connection);
                throw new IOException("后台 HTTP " + code);
            }
            try (InputStream in = connection.getInputStream()) {
                JSONObject parsed = new JSONObject(TidalClient.readText(in, 1024 * 1024));
                reusable = true;
                return parsed;
            }
        } finally {
            // Keep the pooled TLS/TCP connection alive on clean responses; tear down only on errors.
            if (!reusable) connection.disconnect();
        }
    }

    private static void drainError(HttpURLConnection connection) {
        try (InputStream err = connection.getErrorStream()) {
            if (err == null) return;
            byte[] buf = new byte[1024];
            while (err.read(buf) != -1) { /* drain so connection can be closed cleanly */ }
        } catch (IOException ignored) {}
    }

    HttpURLConnection connection(String path) throws IOException {
        if (closed) throw new IOException("后台连接已关闭");
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", "Bearer " + key);
        connection.setRequestProperty("X-Device-ID", id);
        return connection;
    }

    static String pair(String origin, String device, String code) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + "/device/pair").openConnection();
        try {
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            byte[] data = new JSONObject().put("device", device).put("code", code)
                    .toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(data); }
            int status = connection.getResponseCode();
            if (status == 401) throw new IOException("配对码错误、过期或已用过。请在后台重新生成");
            if (status == 404) throw new IOException("设备标识不存在，或后台还不支持六位码");
            if (status != 200) throw new IOException("后台配对失败（HTTP " + status + "）");
            try (InputStream in = connection.getInputStream()) {
                String token = new JSONObject(TidalClient.readText(in, 4096)).getString("key");
                if (!token.matches("[A-Za-z0-9_-]{32,128}")) throw new IOException("后台返回了无效凭据");
                return token;
            }
        } finally {
            connection.disconnect();
        }
    }

    static String readable(Exception error) {
        return error instanceof IOException && error.getMessage() != null
                ? error.getMessage() : "设备请求失败";
    }

    /** 2 s after the first failure, doubling to at most a minute. */
    static long retryDelay(int failures) {
        return Math.min(60_000L, 2_000L << Math.min(5, Math.max(0, failures - 1)));
    }

    /** A network came up: retry now instead of finishing the back-off wait. */
    void networkAvailable() {
        if (failures == 0) return;
        synchronized (pause) {
            pause.notifyAll();
        }
    }

    private void triggerLibrarySync() {
        if (closed || playback.localLibrary == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now < nextLibrarySyncAllowedAt) return;
        long curRev = playback.localLibrary.revision();
        if (curRev == lastSyncedLibraryRev && lastLibrarySyncOkAt > 0 && now - lastLibrarySyncOkAt < 120_000L) {
            return;
        }
        if (!librarySyncRunning.compareAndSet(false, true)) return;
        librarySyncWorker.submit(() -> {
            try {
                long snapRev = playback.localLibrary.revision();
                JSONObject payload = playback.localLibrary.exportMirrorPayload();
                byte[] raw = payload.toString().getBytes(StandardCharsets.UTF_8);
                java.io.ByteArrayOutputStream gzBuf = new java.io.ByteArrayOutputStream(Math.max(4096, raw.length / 4));
                try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(gzBuf)) {
                    gz.write(raw);
                }
                byte[] compressed = gzBuf.toByteArray();
                HttpURLConnection conn = connection("/device/library-sync");
                conn.setReadTimeout(30_000);
                boolean reusable = false;
                try {
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Content-Encoding", "gzip");
                    conn.setFixedLengthStreamingMode(compressed.length);
                    try (OutputStream out = conn.getOutputStream()) { out.write(compressed); }
                    int code = conn.getResponseCode();
                    if (code == 200) {
                        try (InputStream in = conn.getInputStream()) {
                            TidalClient.readText(in, 4096);
                        }
                        reusable = true;
                        long doneAt = android.os.SystemClock.elapsedRealtime();
                        lastSyncedLibraryRev = snapRev;
                        lastLibrarySyncOkAt = doneAt;
                        // Minimum 25 s debounce between mirror uploads so active scans never spam the relay.
                        nextLibrarySyncAllowedAt = doneAt + 25_000L;
                    } else {
                        drainError(conn);
                        nextLibrarySyncAllowedAt = android.os.SystemClock.elapsedRealtime() + 20_000L;
                    }
                } finally {
                    if (!reusable) conn.disconnect();
                }
            } catch (Exception ignored) {
                nextLibrarySyncAllowedAt = android.os.SystemClock.elapsedRealtime() + 20_000L;
            } finally {
                librarySyncRunning.set(false);
            }
        });
    }

    @Override public void close() {
        closed = true;
        searches.shutdownNow();
        librarySyncWorker.shutdownNow();
        synchronized (pause) {
            pause.notifyAll();
        }
        loop.interrupt();
    }
}
