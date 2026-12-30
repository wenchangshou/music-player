package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Built-in Cloud/Home Lossless Media Server integration (default: {@code https://stream.5ifly.art}).
 * Supports standalone multi-user login, independent client sessions, and OpenList / WebDAV 302 direct
 * cloud-CDN streaming so the Android player pulls Hi-Res FLAC directly from 115 / Aliyun / Quark CDNs
 * with zero audio traffic through the VPS.
 */
final class MediaServerClient {
    static final String DEFAULT_ORIGIN = "https://stream.5ifly.art";
    private static final String LEGACY_DEFAULT_ORIGIN = "https://music.zoolon.com.cn:8443";
    private static final String KEY_ORIGIN = "origin";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_SYNCED_REV = "synced_rev";
    private static final String KEY_STD_SOURCES = "std_sources";
    private static final String KEY_CLS_SOURCES = "cls_sources";
    private static final String KEY_STREAM_QUALITY = "stream_quality_v2";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_IS_ADMIN = "is_admin";
    private static final String KEY_PERMS_LOADED = "perms_loaded";
    private static final String KEY_ALLOW_DOWNLOAD = "allow_download";
    private static final String KEY_ALLOW_TIDAL = "allow_tidal";
    private static final String KEY_ALLOW_QOBUZ = "allow_qobuz";
    private static final String KEY_ALLOW_NETEASE = "allow_netease";
    private static final String KEY_ALLOW_CLOUD_LIBRARY = "allow_cloud_library";
    private static final String KEY_ALLOW_AI = "allow_ai";
    private static final String KEY_CLOUD_AI_CONFIGURED = "cloud_ai_configured";
    private static final String KEY_CLOUD_AI_MODEL = "cloud_ai_model";
    private static final String KEY_CLOUD_TIDAL_READY = "cloud_tidal_ready";
    private static final String KEY_CLOUD_TIDAL_USER = "cloud_tidal_user";
    private static final String KEY_CLOUD_TIDAL_COUNTRY = "cloud_tidal_country";
    private static final String KEY_CLOUD_TIDAL_HIRES = "cloud_tidal_hires";
    private static final String KEY_CLOUD_QOBUZ_READY = "cloud_qobuz_ready";
    private static final String KEY_CLOUD_QOBUZ_LABEL = "cloud_qobuz_label";
    private static final String KEY_CLOUD_QOBUZ_HIRES = "cloud_qobuz_hires";
    private static final String KEY_CLOUD_NETEASE_READY = "cloud_netease_ready";
    private static final String KEY_CLOUD_NETEASE_NICK = "cloud_netease_nick";
    private static final String KEY_MIGRATED_STREAM_V2 = "migrated_stream_5ifly_v1";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

    // A slow server must never hold the class monitor used for preconnect on the UI thread.
    static final class State {
        volatile String activeCustomHost = "stream.5ifly.art";
        volatile String cachedOrigin;
        volatile String cachedToken = "";
        volatile boolean cachedCloudNeteaseReady = false;
        final AtomicBoolean syncing = new AtomicBoolean(false);
        volatile String syncStatusMessage = "";
        volatile String lastSyncError = "";
        volatile String autoSyncedOrigin = "";
        volatile long lastPermsRefreshMs = 0L;
        volatile long lastLibrarySuccessMs = -1L;
        long lastConnect;
        final long[] warmedId = new long[2], warmedAt = new long[2];
        final Object ON_DEMAND_SYNC_LOCK = new Object();
        long lastOnDemandSyncMs = 0L;
        // A refresh must not roll back a tap whose write is queued or failed offline.
        final java.util.concurrent.ConcurrentMap<Long, Boolean> pendingLikes =
                new java.util.concurrent.ConcurrentHashMap<>();
        volatile CloudPersonal.Feedback feedback = new CloudPersonal.Feedback(new JSONObject());

        synchronized void acceptFeedback(CloudPersonal.Feedback incoming) {
            for (Map.Entry<Long, Boolean> edit : pendingLikes.entrySet())
                if (edit.getValue()) incoming = incoming.withHeart(edit.getKey());
            feedback = incoming;
        }

        synchronized void noteHeart(long id) {
            feedback = feedback.withHeart(id);
        }

        synchronized void applyChange(JSONObject result, CloudPersonal.Change action, java.util.Set<Long> ids)
                throws Exception {
            feedback = feedback.withResponse(result, action, ids);
        }

        final Object syncLock = new Object();
        volatile boolean manual, leaving;
        volatile Thread syncThread;
        volatile okhttp3.Call syncCall;

        State(String origin) { cachedOrigin = origin; }

        void checkActive() throws java.io.InterruptedIOException {
            if (leaving || !ServerProfiles.current().active()) {
                throw new java.io.InterruptedIOException("已切换服务器");
            }
        }

        Response execute(okhttp3.Call call) throws IOException {
            if (Thread.currentThread() == syncThread) {
                syncCall = call; // retained through response body parsing
                checkActive();
            }
            return call.execute();
        }

        void leave() {
            leaving = true;
            okhttp3.Call call = syncCall;
            if (call != null) call.cancel();
        }
    }

    static State state() { return ServerProfiles.current().media; }

    static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectionPool(new okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient HTTP_AI = HTTP.newBuilder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(55, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient HTTP_NO_REDIRECT = HTTP.newBuilder()
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    static final class AuthRequiredException extends IOException {
        AuthRequiredException(String message) {
            super(message);
        }
    }

    private MediaServerClient() {}

    private static final OkHttpClient WARM = HTTP_NO_REDIRECT.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS).build();
    private static final java.util.concurrent.ThreadPoolExecutor WARM_QUEUE =
            new java.util.concurrent.ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(2),
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());


    static synchronized void preconnect(Context context) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (state().lastConnect != 0 && now-state().lastConnect < 60000) return;
        state().lastConnect = now;
        Context app = context.getApplicationContext();
        WARM_QUEUE.execute(ServerProfiles.scoped(() -> {
            if (PureLocal.on(app) || !isActive(app)) return;
            try (Response response = WARM.newCall(new Request.Builder().url(origin(app)+"/health").build()).execute()) {
                // Closing the small response returns this connection to the shared pool.
            } catch (IOException ignored) {}
        }));
    }

    static synchronized void warmNext(Context context, TidalClient.Track track, boolean download) {
        if (track == null || track.id >= 0 || !track.isWebdav()) return;
        int slot = download ? 1 : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        if (track.id == state().warmedId[slot] && now - state().warmedAt[slot] < 90000) return;
        state().warmedId[slot] = track.id;
        state().warmedAt[slot] = now;
        Context app = context.getApplicationContext();
        WARM_QUEUE.execute(ServerProfiles.scoped(() -> {
            if (PureLocal.on(app) || !isMediaServerStreamUrl(app,track.webdavUrl)
                    || (download && !canDownload(app))) return;
            String url = origin(app) + "/api/warm-link";
            String auth = authHeaderForUrl(app,url);
            if (auth == null) return;
            try {
                JSONObject body = new JSONObject().put("id",track.id).put("download",download);
                Request req = new Request.Builder().url(url).header("Authorization",auth)
                        .header("User-Agent",browserUserAgent()).header("X-Client-ID",clientId(app))
                        .post(RequestBody.create(body.toString(),JSON_TYPE)).build();
                try (Response ignored = WARM.newCall(req).execute()) {}
            } catch (Exception ignored) { /* Optional on older servers. */ }
        }));
    }

    static String browserUserAgent() {
        String rel = Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "13";
        return "Mozilla/5.0 (Linux; Android " + rel + "; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    }

    static String clientId(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        String cid = prefs.getString(KEY_CLIENT_ID, "");
        if (cid == null || cid.isEmpty()) {
            cid = "apk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            prefs.edit().putString(KEY_CLIENT_ID, cid).apply();
        }
        return cid;
    }

    private static SharedPreferences accountPrefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("tidal", Context.MODE_PRIVATE);
    }

    static String token(Context context) {
        String tok = accountPrefs(context).getString(ServerProfiles.key("relay_key"), "");
        state().cachedToken = tok == null ? "" : tok.trim();
        return state().cachedToken;
    }

    static String username(Context context) {
        String u = accountPrefs(context).getString(ServerProfiles.key("player_account"), "");
        return u == null ? "" : u.trim();
    }

    static boolean isLoggedIn(Context context) {
        return context != null && !token(context).isEmpty();
    }

    static boolean isCloudAuthorized(Context context) {
        if (context == null || !isLoggedIn(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        return prefs.getBoolean(KEY_IS_ADMIN, false) || prefs.getBoolean(KEY_ALLOW_CLOUD_LIBRARY, false);
    }

    static boolean isAdmin(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_IS_ADMIN, true);
    }

    static boolean canDownload(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        if (!isLoggedIn(context)) return true;
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        if (prefs.getBoolean(KEY_IS_ADMIN, false)) return true;
        return prefs.getBoolean(KEY_ALLOW_DOWNLOAD, false);
    }

    /** A background save must have confirmed permissions for the same signed-in listener. */
    static boolean canSavePlaying(Context context, String user) {
        if (user == null || user.isEmpty() || !ServerProfiles.current().active() || state().leaving
                || PureLocal.on(context) || !user.equals(username(context))) return false;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_PERMS_LOADED, false) && user.equals(prefs.getString(KEY_USERNAME, ""))
                && isCloudAuthorized(context) && canDownload(context);
    }

    static boolean isSourceAllowed(Context context, SearchSource source) {
        if (source == null || source == SearchSource.LOCAL || context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        if (!isLoggedIn(context)) return true;
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        if (prefs.getBoolean(KEY_IS_ADMIN, false)) return true;
        if (source == SearchSource.TIDAL) return prefs.getBoolean(KEY_ALLOW_TIDAL, false);
        if (source == SearchSource.QOBUZ) return prefs.getBoolean(KEY_ALLOW_QOBUZ, false);
        if (source == SearchSource.NETEASE) return prefs.getBoolean(KEY_ALLOW_NETEASE, false);
        return true;
    }

    static boolean isCloudTidalReady(Context context) {
        if (context == null || PureLocal.on(context) || !isLoggedIn(context)
                || !isSourceAllowed(context, SearchSource.TIDAL)) return false;
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getBoolean(KEY_CLOUD_TIDAL_READY, false);
    }

    static boolean cloudTidalHiRes(Context context) {
        if (!isCloudTidalReady(context)) return false;
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getBoolean(KEY_CLOUD_TIDAL_HIRES, false);
    }

    static String cloudTidalLabel(Context context) {
        if (!isCloudTidalReady(context)) return "";
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        String user = prefs.getString(KEY_CLOUD_TIDAL_USER, "").trim();
        String country = prefs.getString(KEY_CLOUD_TIDAL_COUNTRY, "").trim();
        StringBuilder out = new StringBuilder("云端共享");
        if (!user.isEmpty()) out.append(" · ").append(user);
        if (!country.isEmpty()) out.append(" · ").append(country);
        return out.toString();
    }

    static boolean isCloudQobuzReady(Context context) {
        if (context == null || PureLocal.on(context) || !isLoggedIn(context)
                || !isSourceAllowed(context, SearchSource.QOBUZ)) return false;
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getBoolean(KEY_CLOUD_QOBUZ_READY, false);
    }

    static String cloudQobuzLabel(Context context) {
        if (!isCloudQobuzReady(context)) return "";
        String lbl = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getString(KEY_CLOUD_QOBUZ_LABEL, "").trim();
        return lbl.isEmpty() ? "云端共享" : "云端共享 · " + lbl;
    }

    static boolean isCloudNeteaseReady(Context context) {
        if (context == null || PureLocal.on(context) || !isLoggedIn(context)
                || !isSourceAllowed(context, SearchSource.NETEASE)) return false;
        boolean ready = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getBoolean(KEY_CLOUD_NETEASE_READY, false);
        state().cachedCloudNeteaseReady = ready;
        return ready;
    }

    static boolean isCloudNeteaseReadyCached() {
        return state().cachedCloudNeteaseReady && !PureLocal.on() && !state().cachedToken.isEmpty();
    }

    static String cloudNeteaseLabel(Context context) {
        if (!isCloudNeteaseReady(context)) return "";
        String nick = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getString(KEY_CLOUD_NETEASE_NICK, "").trim();
        return nick.isEmpty() ? "云端共享" : "云端共享 · " + nick;
    }

    static String cloudAuthHeader(Context context) {
        String tok = context == null ? state().cachedToken : token(context);
        return tok == null || tok.isEmpty() ? "" : "Bearer " + tok;
    }

    static String cloudOriginCached() {
        return state().cachedOrigin == null || state().cachedOrigin.isEmpty() ? DEFAULT_ORIGIN : state().cachedOrigin;
    }

    static int qTierForTidalQuality(String quality) {
        if ("HI_RES_LOSSLESS".equals(quality)) return 3;
        if ("LOSSLESS".equals(quality)) return 0;
        if ("HIGH".equals(quality)) return 1;
        return 2;
    }

    static int qTierForQobuzFormat(int formatId) {
        if (formatId >= 7) return 3;
        if (formatId == 6) return 0;
        return 1;
    }

    static int qTierForNeteaseLevel(String level) {
        if ("jymaster".equals(level) || "sky".equals(level) || "jyeffect".equals(level) || "hires".equals(level)) return 3;
        if ("lossless".equals(level)) return 0;
        if ("exhigh".equals(level) || "higher".equals(level)) return 1;
        return 2;
    }

    static Uri cloudOnlineStreamUri(Context context, long trackId, int qTier, boolean download) {
        String base = context == null ? cloudOriginCached() : origin(context);
        String tok = context == null ? state().cachedToken : token(context);
        if (base == null || base.isEmpty() || tok == null || tok.isEmpty() || trackId <= 0) return null;
        StringBuilder sb = new StringBuilder(base).append("/api/stream/").append(trackId).append("?q=").append(qTier);
        if (download) sb.append("&raw=1&download=1");
        return Uri.parse(sb.toString());
    }

    static final class CloudTidalReply {
        final int status;
        final String body;

        CloudTidalReply(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    static CloudTidalReply cloudTidalProxy(Context context, String method, String path, String form) throws IOException {
        if (context == null || !isLoggedIn(context)) {
            throw new IOException("请先登录播放器账号");
        }
        String base = origin(context);
        String tok = token(context);
        JSONObject payload = new JSONObject();
        try {
            payload.put("method", method == null ? "GET" : method);
            payload.put("path", path == null ? "" : path);
            if (form != null) payload.put("form", form);
        } catch (org.json.JSONException impossible) {
            throw new IOException("构造云端 TIDAL 请求失败");
        }
        Request req = new Request.Builder()
                .url(base + "/api/cloud/tidal")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + tok)
                .header("X-Client-ID", clientId(context))
                .post(RequestBody.create(payload.toString(), JSON_TYPE))
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            int code = resp.code();
            String raw = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                String msg = "云端 TIDAL 请求失败 (HTTP " + code + ")";
                try {
                    String err = new JSONObject(raw).optString("error", "").trim();
                    if (!err.isEmpty()) msg = err;
                } catch (Exception ignored) {}
                throw new IOException(msg);
            }
            try {
                JSONObject obj = new JSONObject(raw);
                return new CloudTidalReply(obj.optInt("status", 200), obj.optString("body", ""));
            } catch (org.json.JSONException bad) {
                throw new IOException("云端 TIDAL 返回格式无效");
            }
        }
    }

    static JSONObject cloudQobuzProxy(Context context, String path, String... params) throws IOException {
        if (context == null || !isLoggedIn(context)) {
            throw new QobuzClient.ApiError(401, "请先登录播放器账号");
        }
        String base = origin(context);
        String tok = token(context);
        JSONObject payload = new JSONObject();
        JSONObject p = new JSONObject();
        try {
            for (int i = 0; i + 1 < params.length; i += 2) {
                p.put(params[i], params[i + 1]);
            }
            payload.put("path", path == null ? "" : path);
            payload.put("params", p);
        } catch (org.json.JSONException impossible) {
            throw new QobuzClient.ApiError(400, "构造云端 Qobuz 请求失败");
        }
        Request req = new Request.Builder()
                .url(base + "/api/cloud/qobuz")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + tok)
                .header("X-Client-ID", clientId(context))
                .post(RequestBody.create(payload.toString(), JSON_TYPE))
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            int code = resp.code();
            String raw = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                String msg = "云端 Qobuz 请求失败 (HTTP " + code + ")";
                try {
                    String err = new JSONObject(raw).optString("error", "").trim();
                    if (!err.isEmpty()) msg = err;
                } catch (Exception ignored) {}
                throw new QobuzClient.ApiError(code, msg);
            }
            try {
                return new JSONObject(raw);
            } catch (org.json.JSONException bad) {
                throw new QobuzClient.ApiError(502, "云端 Qobuz 返回格式无效");
            }
        }
    }

    static boolean isCloudAiAllowed(Context context) {
        if (context == null || !isLoggedIn(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return false;
        return prefs.getBoolean(KEY_IS_ADMIN, false) || prefs.getBoolean(KEY_ALLOW_AI, false);
    }

    static boolean isCloudAiAvailable(Context context) {
        if (!isCloudAiAllowed(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_CLOUD_AI_CONFIGURED, false);
    }

    static String cloudAiModel(Context context) {
        if (context == null) return "";
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getString(KEY_CLOUD_AI_MODEL, "");
    }

    static void markCloudAiUnauthorized(Context context) {
        if (context == null) return;
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ALLOW_AI, false)
                .putBoolean(KEY_CLOUD_AI_CONFIGURED, false)
                .apply();
    }

    static void markCloudAiUnconfigured(Context context) {
        if (context == null) return;
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_CLOUD_AI_CONFIGURED, false)
                .apply();
    }

    static void refreshCloudAiConfig(Context context) {
        if (context == null || !isLoggedIn(context)) return;
        String base = origin(context);
        String tok = token(context);
        Request req = new Request.Builder()
                .url(base + "/api/ai/config")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + tok)
                .header("X-Client-ID", clientId(context))
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return;
            JSONObject obj = new JSONObject(resp.body().string());
            boolean allowed = obj.optBoolean("allowed", isCloudAiAllowed(context));
            boolean configured = allowed && obj.optBoolean("configured", false);
            String model = configured ? obj.optString("model", "").trim() : "";
            context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_ALLOW_AI, allowed)
                    .putBoolean(KEY_CLOUD_AI_CONFIGURED, configured)
                    .putString(KEY_CLOUD_AI_MODEL, model)
                    .apply();
        } catch (Exception ignored) {}
    }

    static JSONObject cloudAiChat(Context context, JSONObject input) throws IOException {
        if (context == null || !isLoggedIn(context)) {
            throw new IOException("请先登录播放器账号，或在「AI 服务设置」中填写自定义配置");
        }
        String base = origin(context);
        String tok = token(context);
        RequestBody body = RequestBody.create(input.toString(), JSON_TYPE);
        Request req = new Request.Builder()
                .url(base + "/api/ai")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + tok)
                .header("X-Client-ID", clientId(context))
                .post(body)
                .build();
        try (Response resp = HTTP_AI.newCall(req).execute()) {
            int code = resp.code();
            String raw = resp.body() == null ? "" : resp.body().string();
            if (code == 403) {
                markCloudAiUnauthorized(context);
                String msg = "当前账号未获云端 AI 授权，可在「AI 服务设置」中填写自己的大模型配置";
                try {
                    String err = new JSONObject(raw).optString("error", "").trim();
                    if (!err.isEmpty()) msg = err;
                } catch (Exception ignored) {}
                throw new IOException(msg);
            }
            if (code == 503) {
                markCloudAiUnconfigured(context);
                String msg = "云端全局 AI 尚未配置，可在「AI 服务设置」中填写自己的大模型配置";
                try {
                    String err = new JSONObject(raw).optString("error", "").trim();
                    if (!err.isEmpty()) msg = err;
                } catch (Exception ignored) {}
                throw new IOException(msg);
            }
            if (!resp.isSuccessful()) {
                String msg = "云端 AI 服务返回错误 (" + code + ")";
                try {
                    String err = new JSONObject(raw).optString("error", "").trim();
                    if (!err.isEmpty()) msg = err;
                } catch (Exception ignored) {}
                throw new IOException(msg);
            }
            try {
                JSONObject data = new JSONObject(raw);
                String text = data.optString("content", data.optString("reply", "")).trim();
                if (text.isEmpty()) throw new IOException("AI 返回内容为空");
                return new JSONObject()
                        .put("content", text)
                        .put("finish", data.optString("finish", ""));
            } catch (org.json.JSONException bad) {
                throw new IOException("云端 AI 返回格式无效");
            }
        }
    }

    private static boolean savePermissionsFromJson(SharedPreferences.Editor ed, JSONObject obj) {
        if (obj == null) return false;
        boolean admin = obj.optBoolean("isAdmin", "admin".equalsIgnoreCase(obj.optString("role", "")));
        JSONObject perms = obj.optJSONObject("permissions");
        boolean allowCloud = admin || (perms != null && perms.optBoolean("allowCloudLibrary", admin));
        boolean allowAi = admin || (perms != null && perms.optBoolean("allowAi", admin));
        ed.putBoolean(KEY_IS_ADMIN, admin);
        ed.putBoolean(KEY_PERMS_LOADED, true);
        ed.putBoolean(KEY_ALLOW_CLOUD_LIBRARY, allowCloud);
        ed.putBoolean(KEY_ALLOW_AI, allowAi);
        if (!allowAi) {
            ed.putBoolean(KEY_CLOUD_AI_CONFIGURED, false);
        }
        if (perms != null) {
            ed.putBoolean(KEY_ALLOW_DOWNLOAD, perms.optBoolean("allowDownload", admin));
            ed.putBoolean(KEY_ALLOW_TIDAL, perms.optBoolean("allowTidal", admin));
            ed.putBoolean(KEY_ALLOW_QOBUZ, perms.optBoolean("allowQobuz", admin));
            ed.putBoolean(KEY_ALLOW_NETEASE, perms.optBoolean("allowNetease", admin));
        } else {
            ed.putBoolean(KEY_ALLOW_DOWNLOAD, admin);
            ed.putBoolean(KEY_ALLOW_TIDAL, admin);
            ed.putBoolean(KEY_ALLOW_QOBUZ, admin);
            ed.putBoolean(KEY_ALLOW_NETEASE, admin);
        }
        JSONObject streaming = obj.optJSONObject("streaming");
        if (streaming != null) {
            boolean allowTidal = admin || perms == null || perms.optBoolean("allowTidal", admin);
            boolean allowQobuz = admin || perms == null || perms.optBoolean("allowQobuz", admin);
            boolean allowNetease = admin || perms == null || perms.optBoolean("allowNetease", admin);
            boolean tidalReady = allowTidal && streaming.optBoolean("tidal", false);
            boolean qobuzReady = allowQobuz && streaming.optBoolean("qobuz", false);
            boolean neteaseReady = allowNetease && streaming.optBoolean("netease", false);
            ed.putBoolean(KEY_CLOUD_TIDAL_READY, tidalReady)
                    .putString(KEY_CLOUD_TIDAL_USER, tidalReady ? streaming.optString("tidalUser", "") : "")
                    .putString(KEY_CLOUD_TIDAL_COUNTRY, tidalReady ? streaming.optString("tidalCountry", "") : "")
                    .putBoolean(KEY_CLOUD_TIDAL_HIRES, tidalReady && streaming.optBoolean("tidalHiRes", false))
                    .putBoolean(KEY_CLOUD_QOBUZ_READY, qobuzReady)
                    .putString(KEY_CLOUD_QOBUZ_LABEL, qobuzReady ? streaming.optString("qobuzLabel", "") : "")
                    .putBoolean(KEY_CLOUD_QOBUZ_HIRES, qobuzReady && streaming.optBoolean("qobuzHiRes", false))
                    .putBoolean(KEY_CLOUD_NETEASE_READY, neteaseReady)
                    .putString(KEY_CLOUD_NETEASE_NICK, neteaseReady ? streaming.optString("neteaseNickname", "") : "");
            state().cachedCloudNeteaseReady = neteaseReady;
        }
        if (!allowCloud) {
            ed.putBoolean(KEY_ACTIVE, false);
        }
        return allowCloud;
    }

    /** Automatically inherit cloud media authorization when the unified player account signs in. */
    static void onCloudAccountConnected(Context context, JSONObject loginResponse) {
        ServerProfiles.current().audioCache.clear();
        CloudOfflineCache.cancelPrefetch();
        if (context == null) return;
        String base = origin(context);
        state().cachedToken = loginResponse != null ? loginResponse.optString("key", "").trim() : token(context);
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        String prevUser = prefs.getString(KEY_USERNAME, "");
        String nextUser = loginResponse != null ? loginResponse.optString("username", username(context)).trim() : username(context);
        SharedPreferences.Editor ed = prefs.edit()
                .putString(KEY_ORIGIN, base)
                .putString(KEY_USERNAME, nextUser)
                .remove(KEY_TOKEN);
        if (!nextUser.equalsIgnoreCase(prevUser)) {
            ed.remove(KEY_SYNCED_REV);
            state().pendingLikes.clear();
            state().acceptFeedback(new CloudPersonal.Feedback(new JSONObject()));
        }
        savePermissionsFromJson(ed, loginResponse);
        ed.apply();
        state().lastSyncError = "";
        state().autoSyncedOrigin = "";
    }

    /** Clear cloud media state when the unified player account signs out. */
    static void onCloudAccountDisconnected(Context context) {
        ServerProfiles.current().audioCache.clear();
        CloudOfflineCache.cancelPrefetch();
        if (context == null) return;
        state().cachedToken = "";
        state().pendingLikes.clear();
        state().acceptFeedback(new CloudPersonal.Feedback(new JSONObject()));
        state().cachedCloudNeteaseReady = false;
        state().lastSyncError = "";
        state().autoSyncedOrigin = "";
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ACTIVE, false)
                .remove(KEY_TOKEN)
                .remove(KEY_USERNAME)
                .remove(KEY_SYNCED_REV)
                .remove(KEY_PERMS_LOADED)
                .remove(KEY_IS_ADMIN)
                .remove(KEY_ALLOW_DOWNLOAD)
                .remove(KEY_ALLOW_TIDAL)
                .remove(KEY_ALLOW_QOBUZ)
                .remove(KEY_ALLOW_NETEASE)
                .remove(KEY_ALLOW_CLOUD_LIBRARY)
                .remove(KEY_ALLOW_AI)
                .remove(KEY_CLOUD_AI_CONFIGURED)
                .remove(KEY_CLOUD_AI_MODEL)
                .remove(KEY_CLOUD_TIDAL_READY)
                .remove(KEY_CLOUD_TIDAL_USER)
                .remove(KEY_CLOUD_TIDAL_COUNTRY)
                .remove(KEY_CLOUD_TIDAL_HIRES)
                .remove(KEY_CLOUD_QOBUZ_READY)
                .remove(KEY_CLOUD_QOBUZ_LABEL)
                .remove(KEY_CLOUD_QOBUZ_HIRES)
                .remove(KEY_CLOUD_NETEASE_READY)
                .remove(KEY_CLOUD_NETEASE_NICK)
                .apply();
    }

    static void refreshPermissions(Context context) {
        if (context == null || !isLoggedIn(context)) return;
        String base = origin(context);
        String tok = token(context);
        Request req = new Request.Builder()
                .url(base + "/account/bootstrap")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + tok)
                .header("X-Client-ID", clientId(context))
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return;
            JSONObject obj = new JSONObject(resp.body().string());
            state().checkActive();
            if (!tok.equals(token(context))) return;
            SharedPreferences.Editor ed = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).edit();
            if (obj.optBoolean("authenticated", false)) {
                savePermissionsFromJson(ed, obj);
            } else {
                state().cachedCloudNeteaseReady = false;
                ed.putBoolean(KEY_ACTIVE, false)
                        .putBoolean(KEY_PERMS_LOADED, true)
                        .putBoolean(KEY_IS_ADMIN, false)
                        .putBoolean(KEY_ALLOW_CLOUD_LIBRARY, false)
                        .putBoolean(KEY_ALLOW_AI, false)
                        .putBoolean(KEY_CLOUD_AI_CONFIGURED, false)
                        .putBoolean(KEY_CLOUD_TIDAL_READY, false)
                        .putBoolean(KEY_CLOUD_QOBUZ_READY, false)
                        .putBoolean(KEY_CLOUD_NETEASE_READY, false);
            }
            ed.apply();
            if (isCloudAiAllowed(context)) {
                refreshCloudAiConfig(context);
            }
        } catch (Exception ignored) {}
    }

    static void refreshPermissionsAsync(Context context, Runnable onDone) {
        if (context == null) return;
        state().lastPermsRefreshMs = System.currentTimeMillis();
        final Context appCtx = context.getApplicationContext();
        new Thread(ServerProfiles.scoped(() -> {
            refreshPermissions(appCtx);
            if (onDone != null && ServerProfiles.current().active() && !state().leaving) onDone.run();
        }), "cloud-media-perms").start();
    }

    /**
     * Silent background maintenance: periodically refreshes cloud permissions and incrementally
     * syncs the cloud library + favorites/playlists without showing manual sync/auth buttons.
     */
    @UnstableApi
    static void backgroundRefreshIfStale(MainActivity ui) {
        if (ui == null || state().leaving || PureLocal.on(ui) || !isLoggedIn(ui)) return;
        CloudPersonal.retry(ui);
        long now = System.currentTimeMillis();
        if (now - state().lastPermsRefreshMs >= 5 * 60_000L) {
            boolean beforeCloud = isCloudAuthorized(ui);
            boolean beforeDl = canDownload(ui);
            boolean beforeSave = canSavePlaying(ui, username(ui));
            boolean beforeAi = isCloudAiAvailable(ui);
            boolean beforeTidal = isCloudTidalReady(ui);
            boolean beforeQobuz = isCloudQobuzReady(ui);
            boolean beforeNetease = isCloudNeteaseReady(ui);
            refreshPermissionsAsync(ui, () -> {
                boolean afterCloud = isCloudAuthorized(ui);
                boolean afterDl = canDownload(ui);
                boolean afterAi = isCloudAiAvailable(ui);
                boolean afterTidal = isCloudTidalReady(ui);
                boolean afterQobuz = isCloudQobuzReady(ui);
                boolean afterNetease = isCloudNeteaseReady(ui);
                if (afterCloud != beforeCloud || afterDl != beforeDl || afterAi != beforeAi
                        || beforeSave != canSavePlaying(ui, username(ui))
                        || afterTidal != beforeTidal || afterQobuz != beforeQobuz || afterNetease != beforeNetease) {
                    ui.runOnUiThread(() -> {
                        if (!ui.isDestroyed()) ui.render();
                    });
                }
            });
        }
        if (isActive(ui) && ui.playback != null && ui.playback.mediaServerLibrary != null && !isSyncing()) {
            final LocalLibrary target = ui.playback.mediaServerLibrary;
            if (!target.isReady()) {
                // Wait for the local disk cache to finish loading before deciding whether a network sync is needed!
                // Otherwise target.size()==0 would send knownRev="" and re-download the entire library on every cold start.
                target.whenReady(() -> ui.handler.post(() -> {
                    if (ui.started && !ui.isDestroyed()) backgroundRefreshIfStale(ui);
                }));
                return;
            }
            // Each switch has its own generation. Never suppress its first check
            // with the timestamp from a previous visit to this server.
            if (shouldRefreshLibrary(SystemClock.elapsedRealtime(), state().lastLibrarySuccessMs)) {
                final Context appCtx = ui.getApplicationContext();
                if (!state().syncing.compareAndSet(false, true)) return;
                state().manual = false;
                ui.worker.submit(() -> {
                    try {
                        long before = target.revision();
                        performSync(appCtx, target, false);
                        state().lastLibrarySuccessMs = SystemClock.elapsedRealtime();
                        state().lastSyncError = "";
                        if (target.revision() != before) {
                            target.popularSize();
                            target.cachedPopularGroups(1);
                            ui.runOnUiThread(() -> {
                                if (!ui.isDestroyed() && ui.activeLibrary() == target) ui.render();
                            });
                        }
                    } catch (Exception ignored) {
                    } finally {
                        state().syncing.set(false);
                        state().syncStatusMessage = "";
                    }
                });
            }
        }
    }

    /** Silently pushes current cloud playback position to the server for cross-device handoff. */
    @UnstableApi
    static void pushHandoffQuietly(PlaybackService service) {
        if (service == null || !isActive(service) || !isLoggedIn(service)) return;
        TidalClient.Track cur = service.current();
        if (cur == null || !cur.isWebdav() || !isMediaServerStreamUrl(service, cur.webdavUrl)) return;
        long posMs = Math.max(0L, service.playbackPosition());
        List<TidalClient.Track> q = new ArrayList<>(service.queue);
        int idx = service.index;
        int start = Math.max(0, idx - 15);
        int end = Math.min(q.size(), start + 80);
        JSONArray qIds = new JSONArray();
        int relIdx = 0;
        for (int i = start; i < end; i++) {
            if (i == idx) relIdx = qIds.length();
            qIds.put(q.get(i).id);
        }
        String model = Build.MODEL != null ? Build.MODEL.trim() : "Android";
        Context appCtx = service.getApplicationContext();
        int finalRelIdx = relIdx;
        boolean playingNow = service.isPlaying();
        new Thread(ServerProfiles.scoped(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("op", "handoff")
                        .put("action", "push")
                        .put("trackId", cur.id)
                        .put("title", cur.title)
                        .put("artist", cur.artist)
                        .put("album", cur.album)
                        .put("queueIds", qIds)
                        .put("index", finalRelIdx)
                        .put("positionMs", posMs)
                        .put("playing", playingNow)
                        .put("deviceName", "Android · " + model);
                postControl(appCtx, body);
            } catch (Exception ignored) {}
        }), "cloud-handoff-bg").start();
    }

    static boolean isMediaServerUrl(Context context, String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        String base = ServerProfiles.origin();
        // Never attach the selected server's credentials to a saved URL from a different profile.
        return base != null && !base.isEmpty() && rawUrl.startsWith(base + "/");
    }

    static boolean isMediaServerStreamUrl(Context context, String rawUrl) {
        return rawUrl != null && rawUrl.contains("/api/stream/") && isMediaServerUrl(context, rawUrl);
    }

    static String authHeaderForUrl(Context context, String rawUrl) {
        ServerProfiles.Profile owner = ServerProfiles.current();
        if (rawUrl == null || !rawUrl.startsWith(owner.origin + "/")) return null;
        String tok = context == null ? owner.media.cachedToken
                : accountPrefs(context).getString("relay_key" + owner.suffix, "").trim();
        if (!owner.active() || owner.media.leaving) return null;
        return (tok != null && !tok.isEmpty()) ? ("Bearer " + tok) : null;
    }

    static String authHeaderForUrl(String rawUrl) {
        return authHeaderForUrl(null, rawUrl);
    }

    static String normalizeOrigin(String raw) throws IOException {
        if (raw == null) throw new IOException("媒体服务地址不能为空");
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return DEFAULT_ORIGIN;
        int hash = trimmed.indexOf('#');
        if (hash >= 0) trimmed = trimmed.substring(0, hash);
        int query = trimmed.indexOf('?');
        if (query >= 0) trimmed = trimmed.substring(0, query);
        if (trimmed.endsWith("/index.html")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/index.html".length());
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "https://" + trimmed;
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || host.isEmpty() || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                throw new IOException("请输入有效的 HTTP/HTTPS 媒体服务地址");
            }
            String clean = scheme.toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority();
            if (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) {
                clean += uri.getRawPath();
            }
            return clean;
        } catch (Exception invalid) {
            throw new IOException("媒体服务地址格式无效");
        }
    }

    static String origin(Context context) {
        String configured = !ServerProfiles.origin().isEmpty() ? ServerProfiles.origin() : DEFAULT_ORIGIN;
        try {
            String clean = normalizeOrigin(configured);
            URI u = URI.create(clean);
            if (u.getHost() != null) state().activeCustomHost = u.getHost().toLowerCase(Locale.ROOT);
            state().cachedOrigin = clean;
            if (context != null) token(context);
            return clean;
        } catch (Exception ignored) {
            state().activeCustomHost = "stream.5ifly.art";
            state().cachedOrigin = DEFAULT_ORIGIN;
            return DEFAULT_ORIGIN;
        }
    }

    static String hostLabel(Context context) {
        try {
            URI u = URI.create(origin(context));
            int port = u.getPort();
            return u.getHost() + (port > 0 && port != 443 && port != 80 ? ":" + port : "");
        } catch (Exception ignored) {
            return "stream.5ifly.art";
        }
    }

    static boolean isDirectHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String low = host.toLowerCase(Locale.ROOT);
        return low.equals("stream.5ifly.art")
                || low.equals("music.zoolon.com.cn")
                || low.endsWith(".zoolon.com.cn")
                || low.equals("5ifly.art")
                || low.endsWith(".5ifly.art")
                || low.equals("115cdn.net")
                || low.endsWith(".115cdn.net")
                || low.equals("115.com")
                || low.endsWith(".115.com")
                || low.equals("aliyundrive.com")
                || low.endsWith(".aliyundrive.com")
                || low.equals("alipan.com")
                || low.endsWith(".alipan.com")
                || low.equals("aliyuncs.com")
                || low.endsWith(".aliyuncs.com")
                || low.equals("quark.cn")
                || low.endsWith(".quark.cn")
                || low.equals("uc.cn")
                || low.endsWith(".uc.cn")
                || low.equals("baidupcs.com")
                || low.endsWith(".baidupcs.com")
                || low.equals(state().activeCustomHost);
    }

    static int streamQuality(Context context) {
        int q = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getInt(KEY_STREAM_QUALITY, 3);
        return (q == 3 || q == 0 || q == 1) ? q : 3;
    }

    static void setStreamQuality(Context context, int q) {
        ServerProfiles.current().audioCache.clear();
        CloudOfflineCache.cancelPrefetch();
        int clean = (q == 3 || q == 0 || q == 1) ? q : 3;
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_STREAM_QUALITY, clean)
                .apply();
    }

    static String qualityShortLabel(int q) {
        if (q == 0) return "48k稳流";
        if (q == 1) return "省流320k";
        return "原盘302直连";
    }

    static String appendQualityParam(String rawUrl, int q) {
        if (rawUrl == null || rawUrl.isEmpty() || !rawUrl.contains("/api/stream/")) return rawUrl;
        if (rawUrl.contains("?q=") || rawUrl.contains("&q=")) return rawUrl;
        int clean = (q == 3 || q == 0 || q == 1) ? q : 3;
        return rawUrl + (rawUrl.contains("?") ? "&q=" : "?q=") + clean;
    }

    static String resolveStreamUrl(Context context, String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty() || !rawUrl.contains("/api/stream/")) return rawUrl;
        String url = appendQualityParam(rawUrl, streamQuality(context));
        if (!url.contains("cid=")) {
            url += (url.contains("?") ? "&cid=" : "?cid=") + Uri.encode(clientId(context));
        }
        // This app decodes DSF/DFF itself: the server may send the original file (302 to the drive).
        if (!url.contains("dsd=")) url += "&dsd=1";
        return url;
    }

    static Request.Builder streamRequest(Context context, String rawUrl, boolean forDownload) {
        String streamUrl = resolveStreamUrl(context, rawUrl);
        if (forDownload) {
            if (!streamUrl.contains("raw=1")) streamUrl += (streamUrl.contains("?") ? "&raw=1" : "?raw=1");
            if (!streamUrl.contains("download=1")) streamUrl += "&download=1";
        }
        String auth = authHeaderForUrl(context, streamUrl);
        String ua = browserUserAgent();
        Request.Builder rb = new Request.Builder()
                .url(streamUrl)
                .header("User-Agent", ua);
        if (auth != null && !auth.isEmpty()) {
            rb.header("Authorization", auth);
        }
        rb.header("X-Client-ID", clientId(context));

        return rb;
    }

    static void checkStreamAccess(Context context, int code, boolean forDownload) throws IOException {
        if (code == 401) {
            throw new AuthRequiredException("播放器账号登录已失效，请在「设置」重新登录");
        }
        if (code == 403) {
            SharedPreferences.Editor ed = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_PERMS_LOADED, true);
            if (forDownload) {
                ed.putBoolean(KEY_ALLOW_DOWNLOAD, false).apply();
                throw new IOException("当前账号未获下载授权，请联系管理员在云端开启");
            }
            ed.putBoolean(KEY_ALLOW_CLOUD_LIBRARY, false)
                    .putBoolean(KEY_ACTIVE, false)
                    .apply();
            throw new IOException("当前账号未获云端媒体授权，请联系管理员在云端开启");
        }
    }

    /** A read-only cloud library call ({@code op: library}); returns the server's reply. */
    static JSONObject library(Context context, JSONObject body) throws IOException {
        String tok = token(context);
        try {
            body.put("op", "library");
        } catch (Exception e) {
            throw new IOException("构造云端请求失败", e);
        }
        Request.Builder rb = new Request.Builder()
                .url(origin(context) + "/api/control")
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context))
                .post(RequestBody.create(body.toString(), JSON_TYPE));
        if (!tok.isEmpty()) rb.header("Authorization", "Bearer " + tok);
        try (Response resp = HTTP.newCall(rb.build()).execute()) {
            String text = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) throw new IOException("云端返回 HTTP " + resp.code());
            try {
                return new JSONObject(text);
            } catch (Exception broken) {
                throw new IOException("云端返回无效数据", broken);
            }
        }
    }

    static String saveLyrics(Context context, long trackId, String lrcText) throws IOException {
        if (lrcText == null || lrcText.trim().isEmpty()) {
            throw new IOException("歌词内容为空");
        }
        String base = origin(context);
        String tok = token(context);
        JSONObject payload = new JSONObject();
        try {
            payload.put("op", "library");
            payload.put("action", "lyrics-save");
            payload.put("id", trackId);
            payload.put("lyrics", lrcText);
        } catch (Exception e) {
            throw new IOException("构造歌词保存请求失败", e);
        }

        Request.Builder rb = new Request.Builder()
                .url(base + "/api/control")
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context))
                .post(RequestBody.create(payload.toString(), JSON_TYPE));
        if (!tok.isEmpty()) {
            rb.header("Authorization", "Bearer " + tok);
        }

        try (Response resp = HTTP.newCall(rb.build()).execute()) {
            int code = resp.code();
            String bodyText = resp.body() != null ? resp.body().string() : "";
            if (code == 401) {
                throw new AuthRequiredException("播放器账号登录已失效，请在「设置 › 设备与连接」重新登录");
            }
            if (code == 403) {
                throw new IOException("当前云端账号无权限保存歌词（需管理员权限）");
            }
            if (!resp.isSuccessful()) {
                String msg = "";
                try {
                    msg = new JSONObject(bodyText).optString("error", "");
                } catch (Exception ignored) {}
                throw new IOException(msg.isEmpty() ? ("云端保存歌词失败 (HTTP " + code + ")") : msg);
            }
            return base + "/api/lyrics/" + trackId + ".lrc";
        }
    }

    static void login(Context context, String originUrl, String username, String password) throws IOException {
        String cleanOrigin = normalizeOrigin(originUrl);
        String cleanUser = username == null ? "" : username.trim();
        String cleanPass = password == null ? "" : password;
        if (cleanUser.isEmpty() || cleanPass.isEmpty()) {
            throw new IOException("请输入流媒体独立账号的用户名和密码");
        }
        String model = Build.MODEL != null ? Build.MODEL : "Android";
        JSONObject payload = new JSONObject();
        try {
            payload.put("username", cleanUser);
            payload.put("password", cleanPass);
            payload.put("name", "Android · " + model);
        } catch (Exception ignored) {}

        Request req = new Request.Builder()
                .url(cleanOrigin + "/account/login")
                .header("X-Client-ID", clientId(context))
                .post(RequestBody.create(payload.toString(), JSON_TYPE))
                .build();

        try (Response resp = HTTP.newCall(req).execute()) {
            String text = resp.body() != null ? resp.body().string() : "";
            JSONObject obj;
            try {
                obj = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (Exception ignored) {
                obj = new JSONObject();
            }
            if (!resp.isSuccessful() || obj.optString("key", "").isEmpty()) {
                String errMsg = obj.optString("error", "");
                if (errMsg.isEmpty()) errMsg = "登录失败 (HTTP " + resp.code() + ")";
                throw new IOException(errMsg);
            }
            String key = obj.optString("key", "").trim();
            String acctName = obj.optString("username", cleanUser).trim();
            URI u = URI.create(cleanOrigin);
            if (u.getHost() != null) state().activeCustomHost = u.getHost().toLowerCase(Locale.ROOT);
            state().cachedOrigin = cleanOrigin;
            state().cachedToken = key;
            SharedPreferences.Editor loginEd = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ORIGIN, cleanOrigin)
                    .putString(KEY_USERNAME, acctName)
                    .putString(KEY_TOKEN, key)
                    .putBoolean(KEY_MIGRATED_STREAM_V2, true)
                    .remove(KEY_SYNCED_REV);
            savePermissionsFromJson(loginEd, obj);
            loginEd.apply();
        }
    }

    static void clearSession(Context context) {
        String oldOrigin = origin(context);
        String oldTok = token(context);
        state().cachedToken = "";
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_TOKEN)
                .remove(KEY_SYNCED_REV)
                .remove(KEY_PERMS_LOADED)
                .remove(KEY_IS_ADMIN)
                .remove(KEY_ALLOW_DOWNLOAD)
                .remove(KEY_ALLOW_TIDAL)
                .remove(KEY_ALLOW_QOBUZ)
                .remove(KEY_ALLOW_NETEASE)
                .apply();
        if (!oldTok.isEmpty()) {
            new Thread(ServerProfiles.scoped(() -> {
                try {
                    Request req = new Request.Builder()
                            .url(oldOrigin + "/account/logout")
                            .header("Authorization", "Bearer " + oldTok)
                            .post(RequestBody.create("{}", JSON_TYPE))
                            .build();
                    try (Response ignored = HTTP.newCall(req).execute()) {}
                } catch (Exception ignored) {}
            }), "media-server-logout").start();
        }
    }

    static boolean isActive(Context context) {
        return isCloudAuthorized(context)
                && context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getBoolean(KEY_ACTIVE, false);
    }

    static void setActive(Context context, boolean active) {
        origin(context); // refresh state().activeCustomHost
        context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ACTIVE, active)
                .apply();
    }

    static int standardSourcesCount(Context context) {
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getInt(KEY_STD_SOURCES, 0);
    }

    static int classicalSourcesCount(Context context) {
        return context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE).getInt(KEY_CLS_SOURCES, 0);
    }

    static boolean isSyncing() {
        return state().syncing.get();
    }

    static String statusMessage() {
        return state().syncStatusMessage;
    }

    static String lastError() {
        return state().lastSyncError;
    }

    @UnstableApi
    static void switchMode(MainActivity ui, boolean toCloudMedia) {
        if (toCloudMedia) {
            if (!isLoggedIn(ui)) {
                ui.toast("请先登录播放器账号，云端媒体由云端统一授权");
                ui.settingsScreens.playerAccountLogin();
                return;
            }
            if (!isCloudAuthorized(ui)) {
                ui.toast("当前账号未获云端媒体授权，请在云端后台开启");
                showSettingsDialog(ui);
                return;
            }
        }
        if (isActive(ui) == toCloudMedia) return;
        setActive(ui, toCloudMedia);
        ui.backStack.clear();
        ui.localPlaylist = null;
        ui.localGroup = null;
        ui.localGroupTrail.clear();
        ui.localSmart = null;
        ui.localFolder = null;
        if (ui.localTab == LibraryScreens.FOLDER_TAB && toCloudMedia) {
            ui.localTab = 1; // Land cleanly on Albums tab when switching from local folder tree
        }
        ui.classicalScreens.resetDetail();
        ui.classicalScreens.clearSearch();
        ui.toast(toCloudMedia ? "已切换至云端曲库" : "已切换至本机曲库");
        LocalLibrary target = ui.playback == null ? null : ui.playback.mediaServerLibrary;
        if (toCloudMedia && target != null && target.isReady() && target.size() == 0) {
            syncWithUi(ui, false);
            return;
        }
        ui.render();
        if (toCloudMedia) backgroundRefreshIfStale(ui);
    }

    @UnstableApi
    static void syncWithUi(MainActivity ui, boolean manual) {
        syncWithUi(ui, manual, false);
    }

    @UnstableApi
    static void rebuildWithUi(MainActivity ui) {
        new AlertDialog.Builder(ui).setTitle("重新下载完整曲库？")
                .setMessage("将重新下载全部曲目索引，适用于修复缓存。不会重新扫描服务器或下载音乐文件。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重新下载", (dialog, which) -> syncWithUi(ui, true, true)).show();
    }

    @UnstableApi
    private static void syncWithUi(MainActivity ui, boolean manual, boolean forceFull) {
        if (state().leaving || ui.isDestroyed()) return;
        if (ui.playback == null || ui.playback.mediaServerLibrary == null) {
            ui.render();
            return;
        }
        final LocalLibrary target = ui.playback.mediaServerLibrary;
        if (!target.isReady()) {
            target.whenReady(() -> ui.handler.post(() -> {
                if (!ui.isDestroyed() && ui.playback != null && ui.playback.mediaServerLibrary == target)
                    syncWithUi(ui, manual, forceFull);
            }));
            return;
        }
        if (!state().syncing.compareAndSet(false, true)) {
            if (manual) ui.toast("曲库正在同步");
            ui.render();
            return;
        }
        state().manual = manual;
        state().autoSyncedOrigin = origin(ui);
        state().lastSyncError = "";
        state().syncStatusMessage = "正在同步媒体服务 (" + hostLabel(ui) + ")…";
        ui.render();

        final Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                long before = target.revision();
                String[] summary = {""};
                int syncedCount = performSync(appCtx, target, forceFull, summary);
                boolean changed = target.revision() != before;
                if (changed) {
                    target.popularSize();
                    target.cachedPopularGroups(1);
                }
                state().syncing.set(false);
                state().syncStatusMessage = "";
                state().lastSyncError = "";
                state().lastLibrarySuccessMs = SystemClock.elapsedRealtime();
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || (!manual && ui.activeLibrary() != target)) return;
                    if (manual) {
                        ui.toast((!summary[0].isEmpty() ? summary[0] : !changed && syncedCount == 0 ? "曲库已是最新" : "曲库已同步")
                                + " · " + target.size() + " 首");
                    }
                    ui.render();
                });
            } catch (AuthRequiredException authErr) {
                state().syncing.set(false);
                state().syncStatusMessage = "";
                state().lastSyncError = authErr.getMessage() != null ? authErr.getMessage() : "请登录流媒体独立账号";
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    ui.toast(state().lastSyncError);
                    ui.render();
                    showSettingsDialog(ui);
                });
            } catch (Exception err) {
                state().syncing.set(false);
                state().syncStatusMessage = "";
                state().lastSyncError = err.getMessage() != null ? err.getMessage() : "连接媒体服务失败";
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    ui.toast("媒体服务同步失败：" + state().lastSyncError);
                    ui.render();
                });
            }
        });
    }



    /**
     * A remote controller asked for a cloud song this device has not synced yet (the library
     * grew on the server). Pull the incremental changes once; callers then look the song up
     * again. Several misses in a row share one sync.
     */
    static void syncForMissingTrack(Context context, LocalLibrary target) throws Exception {
        synchronized (state().ON_DEMAND_SYNC_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (state().lastOnDemandSyncMs != 0L && now - state().lastOnDemandSyncMs < 5000L) return;
            performSync(context, target, false);
            state().lastOnDemandSyncMs = SystemClock.elapsedRealtime();
        }
    }

    static boolean shouldRefreshLibrary(long now, long lastSuccess) {
        return lastSuccess < 0 || now - lastSuccess >= 5000L;
    }

    static int performSync(Context context, LocalLibrary target, boolean forceFull) throws Exception {
        return performSync(context,target,forceFull,new String[]{""});
    }

    private static int performSync(Context context, LocalLibrary target, boolean forceFull, String[] summary) throws Exception {
        State owner = state();
        synchronized (owner.syncLock) {
            owner.checkActive();
            owner.syncThread = Thread.currentThread();
            try {
                return loadSnapshot(context, target, forceFull, summary);
            } finally {
                owner.syncCall = null;
                owner.syncThread = null;
            }
        }
    }

    private static int loadSnapshot(Context context, LocalLibrary target, boolean forceFull, String[] summary) throws Exception {
        // The library endpoint enforces access. Avoid serial bootstrap and AI requests on refresh.
        if (System.currentTimeMillis() - state().lastPermsRefreshMs >= 5 * 60_000L)
            refreshPermissionsAsync(context, null);
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        String base = origin(context);
        String tok = token(context);
        String saved = prefs.getString(KEY_SYNCED_REV, "");
        // A process killed before a deferred snapshot write may have newer preferences.
        String knownRev = !forceFull && saved.equals(target.mobileRevision()) ? saved : "";
        String url = base + "/api/mobile-library" + (knownRev.isEmpty() ? "" : "?rev=" + Uri.encode(knownRev) + "&delta=1");

        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context));
        if (!tok.isEmpty()) {
            rb.header("Authorization", "Bearer " + tok);
        }

        int stdSrc = 0;
        int clsSrc = 0;
        String rev = "";
        boolean upToDate = false;
        MobileDelta patch = new MobileDelta();
        List<TidalClient.Track> loaded = new ArrayList<>();
        Map<String, List<Long>> playlists = new LinkedHashMap<>();

        try (Response response = state().execute(HTTP.newCall(rb.build()))) {
            state().checkActive();
            if (response.code() == 401) {
                throw new AuthRequiredException("播放器账号登录已失效，请重新登录");
            }
            if (response.code() == 403) {
                prefs.edit()
                        .putBoolean(KEY_PERMS_LOADED, true)
                        .putBoolean(KEY_ALLOW_CLOUD_LIBRARY, false)
                        .putBoolean(KEY_ACTIVE, false)
                        .apply();
                throw new IOException("当前账号未获云端媒体授权，请联系管理员在云端开启");
            }
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("HTTP " + response.code());
            }
            // Stream-parse directly with JsonReader: avoids allocating a giant multi-MB JSON String + JSONTokener.
            try (android.util.JsonReader reader = new android.util.JsonReader(
                    new java.io.BufferedReader(response.body().charStream(), 32768))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    String field = reader.nextName();
                    switch (field) {
                        case "standardSources": stdSrc = reader.nextInt(); break;
                        case "classicalSources": clsSrc = reader.nextInt(); break;
                        case "revision": rev = reader.nextString(); break;
                        case "upToDate": upToDate = reader.nextBoolean(); break;
                        case "playlistsUnchanged": patch.listsUnchanged = reader.nextBoolean(); break;
                        case "delta": patch.delta = reader.nextBoolean(); break;
                        case "baseRevision": patch.base = reader.nextString(); break;
                        case "total": patch.total = reader.nextInt(); break;
                        case "idsHash": patch.idsHash = reader.nextString(); break;
                        case "removed":
                            patch.hasRemoved = true;
                            reader.beginArray();
                            while (reader.hasNext()) patch.removed.add(reader.nextLong());
                            reader.endArray();
                            break;
                        case "positions":
                            patch.hasPositions = true;
                            reader.beginArray();
                            while (reader.hasNext()) patch.positions.add(reader.nextInt());
                            reader.endArray();
                            break;
                        case "order":
                            patch.order = new ArrayList<>();
                            reader.beginArray();
                            while (reader.hasNext()) patch.order.add(reader.nextLong());
                            reader.endArray();
                            break;
                        case "upserts":
                        case "tracks":
                            if (field.equals("tracks")) patch.hasFull = true;
                            else patch.hasUpserts = true;
                            reader.beginArray();
                            while (reader.hasNext()) {
                                TidalClient.Track t = readMobileTrack(reader, base);
                                if (t != null) loaded.add(t);
                            }
                            reader.endArray();
                            break;
                        case "playlists":
                            patch.hasPlaylists = true;
                            reader.beginObject();
                            while (reader.hasNext()) {
                                String plName = reader.nextName();
                                List<Long> idList = new ArrayList<>();
                                reader.beginArray();
                                while (reader.hasNext()) idList.add(reader.nextLong());
                                reader.endArray();
                                playlists.put(plName, idList);
                            }
                            reader.endObject();
                            break;
                        default:
                            reader.skipValue();
                            break;
                    }
                }
                reader.endObject();
                MobileDelta.check(reader.peek() == android.util.JsonToken.END_DOCUMENT);
            } catch (IOException | IllegalStateException | NumberFormatException malformed) {
                if (knownRev.isEmpty()) throw malformed;
                response.close();
                state().checkActive();
                return loadSnapshot(context, target, true, summary);
            }
        }

        try {
            MobileDelta.check(!rev.isEmpty());
            if (upToDate) {
                MobileDelta.check(!patch.delta && !knownRev.isEmpty() && knownRev.equals(rev));
                if (rev.startsWith("d1-")) MobileDelta.check(patch.total==target.size());
            } else if (patch.delta) {
                MobileDelta.check(!knownRev.isEmpty() && patch.base.equals(knownRev)
                        && rev.startsWith("d1-") && !rev.equals(knownRev));
                loaded = patch.merge(target.mobileBase(knownRev),loaded);
                summary[0] = patch.inserted + patch.updated + patch.removed.size() == 0
                        ? "已同步歌单或排序"
                        : "增量同步 · 新增 " + patch.inserted + " · 更新 " + patch.updated + " · 删除 " + patch.removed.size();
            } else {
                MobileDelta.check(patch.hasFull && !patch.hasUpserts);
                if (rev.startsWith("d1-")) {
                    MobileDelta.check(patch.hasPlaylists);
                    patch.verify(loaded);
                }
                java.util.HashSet<Long> ids = new java.util.HashSet<>();
                for (TidalClient.Track track : loaded) MobileDelta.check(track.id!=0 && ids.add(track.id));
                summary[0] = "已完整同步";
            }
        } catch (IOException mismatch) {
            if (knownRev.isEmpty()) throw mismatch;
            state().checkActive();
            return loadSnapshot(context, target, true, summary);
        }
        state().checkActive();
        if (!tok.equals(token(context))) throw new IOException("已切换账号");
        migratePlaylists(context, target);
        if (upToDate) {
            pullPlaylists(context, target);
            prefs.edit().putInt(KEY_STD_SOURCES, stdSrc).putInt(KEY_CLS_SOURCES, clsSrc).apply();
            return 0;
        }

        state().checkActive();
        if (!tok.equals(token(context))) throw new IOException("已切换账号");
        target.replaceMediaServerSnapshot(loaded, patch.delta && patch.listsUnchanged ? null : playlists,
                rev, patch.delta ? patch : null);
        if (!patch.delta || patch.updated > 0 || !patch.removed.isEmpty()) {
            ServerProfiles.current().audioCache.clear();
            CloudOfflineCache.cancelPrefetch();
        }
        state().checkActive();
        prefs.edit()
                .putString(KEY_SYNCED_REV, rev)
                .putInt(KEY_STD_SOURCES, stdSrc)
                .putInt(KEY_CLS_SOURCES, clsSrc)
                .apply();
        try {
            pullPlaylists(context, target);
        } catch (Exception ignored) {}
        return loaded.size();
    }

    private static TidalClient.Track readMobileTrack(android.util.JsonReader reader, String base) throws Exception {
        long id = 0L;
        String title = "未知曲目";
        String artistName = "";
        String albumTitle = "";
        String coverPath = "";
        String codec = "FLAC";
        int duration = 0;
        boolean lossless = true;
        boolean classical = false;
        boolean hasLyrics = false;
        JSONObject payload = new JSONObject();

        reader.beginObject();
        while (reader.hasNext()) {
            String k = reader.nextName();
            if (reader.peek() == android.util.JsonToken.NULL) {
                reader.nextNull();
                continue;
            }
            switch (k) {
                case "id": id = reader.nextLong(); break;
                case "title": title = reader.nextString(); break;
                case "artist": artistName = reader.nextString(); break;
                case "album": albumTitle = reader.nextString(); break;
                case "cover": coverPath = reader.nextString(); break;
                case "codec": codec = reader.nextString(); break;
                case "duration": duration = reader.nextInt(); break;
                case "lossless": lossless = reader.nextBoolean(); break;
                case "classical": classical = reader.nextBoolean(); break;
                case "hasLyrics": hasLyrics = reader.nextBoolean(); break;
                case "sampleRate":
                case "bitDepth":
                case "bitrate": {
                    int v = reader.nextInt();
                    if (v > 0) payload.put(k, v);
                    break;
                }
                case "rgTrackGain":
                case "rgAlbumGain":
                case "rgTrackPeak":
                case "rgAlbumPeak": {
                    if (reader.peek() == android.util.JsonToken.NUMBER) {
                        double v = reader.nextDouble();
                        if (Double.isFinite(v)) payload.put(k, v);
                    } else if (reader.peek() == android.util.JsonToken.STRING) {
                        try {
                            double v = Double.parseDouble(reader.nextString().trim());
                            if (Double.isFinite(v)) payload.put(k, v);
                        } catch (NumberFormatException ignored) {}
                    } else {
                        reader.skipValue();
                    }
                    break;
                }
                case "origNames": payload.put("orig_names", reader.nextString()); break;
                case "origTitle": payload.put("orig_title", reader.nextString()); break;
                case "origArtist":
                case "orig_artist": payload.put("orig_artist", reader.nextString()); break;
                case "origAlbum":
                case "orig_album": payload.put("orig_album", reader.nextString()); break;
                case "origAlbumArtist":
                case "orig_album_artist": payload.put("orig_album_artist", reader.nextString()); break;
                case "albumArtist": payload.put("album_artist", reader.nextString()); break;
                case "label":
                    if (reader.peek() == android.util.JsonToken.STRING) payload.put(k, reader.nextString());
                    else reader.skipValue();
                    break;
                case "folder": payload.put("cloud_folder", reader.nextString()); break;
                case "isCue": payload.put("is_cue", reader.nextBoolean()); break;
                case "album_artist":
                case "genre":
                case "country":
                case "year":
                case "track_number":
                case "disc_number":
                case "pinyin":
                case "composer":
                case "work":
                case "part":
                case "conductor":
                case "ensemble":
                case "disc_subtitle":
                    payload.put(k, reader.nextString());
                    break;
                default:
                    reader.skipValue();
                    break;
            }
        }
        reader.endObject();

        String fullCover = coverPath.startsWith("http") ? coverPath
                : (coverPath.isEmpty() ? "" : base + (coverPath.startsWith("/") ? coverPath : "/" + coverPath));
        payload.put("id", id);
        payload.put("title", title);
        payload.put("artist", new JSONObject().put("name", artistName));
        JSONObject albumObj = new JSONObject().put("title", albumTitle);
        if (!fullCover.isEmpty()) albumObj.put("cover", fullCover);
        payload.put("album", albumObj);
        payload.put("webdav_url", base + "/api/stream/" + id);
        payload.put("file_name", title + "." + codec.toLowerCase(Locale.ROOT));
        payload.put("duration", duration);
        payload.put("lossless", lossless);
        payload.put("classical", classical);
        payload.put("codec", codec);
        if (hasLyrics) {
            payload.put("lrc_url", base + "/api/lyrics/" + id + ".lrc");
        }
        return new TidalClient.Track(payload);
    }

    /** Global 1-tap pill placed in the top app bar for instant switching between On-Device and Cloud libraries. */
    @UnstableApi
    static Button globalSwitchPill(MainActivity ui) {
        boolean cloud = isActive(ui);
        Button btn = new Button(ui);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setText(cloud ? "☁️ 云端" : "📱 本机");
        btn.setTextSize(12.5f);
        btn.setTypeface(android.graphics.Typeface.DEFAULT, cloud ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        btn.setTextColor(cloud ? BG : INK);
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(0);
        btn.setMinimumHeight(ui.dp(32));
        btn.setMinWidth(0);
        btn.setMinimumWidth(ui.dp(66));
        btn.setPadding(ui.dp(11), 0, ui.dp(11), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(ui.dp(16));
        if (cloud) {
            bg.setColor(ACCENT);
        } else {
            bg.setColor(SURFACE);
            bg.setStroke(ui.dp(1), RAISED);
        }
        btn.setBackground(bg);
        btn.setContentDescription(cloud ? "当前为云端曲库，点击一键切回本机"
                : "当前为本机曲库，点击一键切换云端曲库");
        btn.setOnClickListener(v -> switchMode(ui, !cloud));
        return btn;
    }

    /**
     * Slim global alert strip: only shown while actively syncing, unauthenticated, or on error.
     * Normal cloud status, quality, and PEQ controls live in Settings to keep library headers uncluttered.
     */
    @UnstableApi
    static LinearLayout globalCloudStrip(MainActivity ui) {
        if (!isActive(ui)) return null;
        boolean authed = isLoggedIn(ui);
        // Auto-sync at most once per origin when signed in and cache is empty
        String curOrigin = origin(ui);
        if (authed && ui.playback != null && ui.playback.mediaServerLibrary != null
                && ui.playback.mediaServerLibrary.isReady()
                && ui.playback.mediaServerLibrary.size() == 0
                && !isSyncing() && lastError().isEmpty()
                && !curOrigin.equals(state().autoSyncedOrigin)) {
            state().autoSyncedOrigin = curOrigin;
            ui.handler.post(() -> syncWithUi(ui, false));
        }
        boolean showAlert = (isSyncing() && !statusMessage().isEmpty()) || !authed || !lastError().isEmpty();
        if (!showAlert) return null;

        LinearLayout wrap = ui.column();
        wrap.setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(4));

        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SURFACE);
        bg.setCornerRadius(ui.dp(10));
        bg.setStroke(ui.dp(1), RAISED);
        strip.setBackground(bg);
        strip.setPadding(ui.dp(10), ui.dp(4), ui.dp(8), ui.dp(4));

        String label;
        int color;
        if (isSyncing()) {
            label = statusMessage().isEmpty() ? "正在同步云端曲库…" : statusMessage();
            color = ACCENT;
        } else if (!authed) {
            label = "未登录 · 点此在设置中登录 " + hostLabel(ui);
            color = GOLD;
            strip.setOnClickListener(v -> ui.open(Page.SETTINGS));
        } else {
            label = "云端连接异常 · " + lastError();
            color = GOLD;
            strip.setOnClickListener(v -> syncWithUi(ui, true));
        }
        TextView hostText = ui.single(label, 12, color, false);
        strip.addView(hostText, new LinearLayout.LayoutParams(0, -2, 1));
        wrap.addView(strip);
        return wrap;
    }

    @UnstableApi
    static void showHandoffDialog(MainActivity ui) {
        CloudOfflineCache.Stats cacheStats = CloudOfflineCache.totalCacheStats(ui);
        String cacheItem = "下载管理（已下载 " + cacheStats.cachedCount + " 首 · "
                + android.text.format.Formatter.formatShortFileSize(ui, cacheStats.bytes) + "）";
        String[] choices = new String[]{
                "从云端接力续播（拉取 Web / 其他设备进度）",
                "推送本机播放到云端（供 Web / M7 接力续播）",
                "双向同步「我喜欢 / 歌单 / 播放记录」（Web ↔ 手机）",
                cacheItem,
                "10 段参数均衡器 PEQ（" + AudioPeq.shortLabel(ui) + " · 云端同步）",
                "听音统计报告（近 30 天时长 · Hi-Res 占比 · 常听艺人）"
        };
        ActionSheet.show(ui, "云端跨端中心", choices, which -> {
            if (which == 0) {
                pullCloudHandoff(ui);
            } else if (which == 1) {
                pushCloudHandoff(ui);
            } else if (which == 2) {
                syncProfileWithUi(ui);
            } else if (which == 3) {
                showOfflineCacheManager(ui);
            } else if (which == 4) {
                AudioPeq.showDialog(ui);
            } else if (which == 5) {
                showListeningStatsDialog(ui);
            }
        });
    }

    private static final java.util.concurrent.ExecutorService BG_SYNC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "cloud-profile-sync");
                t.setDaemon(true);
                return t;
            });

    static void pushFavoriteToggleAsync(Context context, long trackId, boolean liked) {
        String user = CloudPersonal.account(context);
        if (user.isEmpty() || trackId >= 0) return;
        State owner = state();
        owner.pendingLikes.put(trackId, liked);
        if (liked) owner.noteHeart(trackId);
        Context app = context.getApplicationContext();
        BG_SYNC.submit(ServerProfiles.scoped(() -> {
            synchronized (owner.syncLock) {
                try {
                    flushLikes(app, user);
                } catch (Exception ignored) { /* The next profile pull retries unconfirmed changes. */ }
            }
        }));
    }

    private static void flushLikes(Context context, String user) throws Exception {
        for (Map.Entry<Long, Boolean> edit : new LinkedHashMap<>(state().pendingLikes).entrySet()) {
            try {
                JSONObject response = CloudPersonal.request(context, user, CloudPersonal.preference(edit.getKey(), false, edit.getValue()));
                state().applyChange(response, CloudPersonal.Change.HEART, java.util.Collections.singleton(edit.getKey()));
                RadioController.heartConfirmed(user, edit.getKey(), response.optBoolean("favorite", edit.getValue()));
            } catch (ControlFailure failure) {
                if (failure.status != 404) throw failure;
            }
            state().pendingLikes.remove(edit.getKey(), edit.getValue());
        }
    }

    @UnstableApi
    static void editPersonal(MainActivity ui, TidalClient.Track track, boolean archive, boolean value) {
        editPersonal(ui, track, archive ? CloudPersonal.Change.ARCHIVE : CloudPersonal.Change.HEART, value, null);
    }

    @UnstableApi
    static void editPersonal(MainActivity ui, TidalClient.Track track, CloudPersonal.Change action,
                             boolean value, List<Long> batch) {
        if (ui.playback == null || !CloudPersonal.cloudTrack(track)) return;
        String user = CloudPersonal.account(ui);
        if (user.isEmpty()) return;
        LocalLibrary library = ui.playback.mediaServerLibrary;
        Context app = ui.getApplicationContext();
        ServerProfiles.Profile owner = ServerProfiles.current();
        boolean bulk = action == CloudPersonal.Change.ALBUM || action == CloudPersonal.Change.BATCH;
        BG_SYNC.submit(owner.wrap(() -> {
            try {
                final int count;
                synchronized (owner.media.syncLock) {
                    JSONObject result = CloudPersonal.request(app, user, action.request(track.id, value, batch));
                    if (result.getLong("id") != track.id) throw new IOException("歌曲已变更");
                    boolean liked = result.getBoolean("favorite");
                    java.util.Set<Long> ids = CloudPersonal.ids(result.optJSONArray("affectedIds"));
                    ids.add(track.id);
                    count = result.optInt("affected", ids.size());
                    owner.media.applyChange(result, action, ids);
                    if (action == CloudPersonal.Change.HEART) RadioController.heartConfirmed(user, track.id, liked);
                    if (bulk && value) {
                        for (Long id : ids) owner.media.pendingLikes.remove(id);
                        library.removeCloudLikes(ids);
                    } else {
                        owner.media.pendingLikes.remove(track.id);
                        library.setCloudLike(track.id, liked);
                    }
                }
                ui.runOnUiThread(() -> {
                    if (!owner.active() || ui.isDestroyed() || ui.playback == null
                            || ui.playback.mediaServerLibrary != library || !user.equals(CloudPersonal.account(ui))) return;
                    if (action == CloudPersonal.Change.HEART && value && CloudOfflineCache.saveLikes(ui)
                            && !CloudOfflineCache.isCachedRecently(ui, track))
                        CloudOfflineCache.enqueue(ui, java.util.Collections.singletonList(track), false);
                    ui.homeScreens.invalidatePersonal();
                    ui.playback.libraryIngested();
                    ui.toast((value ? action.enabled : action.disabled) + (bulk ? " · " + count + " 首" : ""));
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (owner.active() && !ui.isDestroyed() && user.equals(CloudPersonal.account(ui)))
                        ui.toast("偏好未更新 · " + error.getMessage());
                });
            }
        }));
    }

    // Older clients stored cloud edits on the phone until the next profile sync.
    private static void migratePlaylists(Context context, LocalLibrary library) throws Exception {
        SharedPreferences prefs = context.getSharedPreferences(ServerProfiles.key("media_server"), Context.MODE_PRIVATE);
        String user = CloudPersonal.account(context);
        String key = "playlist_migrated:" + origin(context) + ":" + user;
        if (prefs.getBoolean(key, false) || !library.isReady()) return;
        Map<String, List<Long>> old = library.snapshotPlaylists();
        old.remove(CloudPlaylists.LIKES);
        if (!old.isEmpty() && !prefs.getString(KEY_SYNCED_REV, "").isEmpty()) {
            JSONObject res = CloudPersonal.request(context, user, new JSONObject().put("op", "profile-sync")
                    .put("playlists", new JSONObject(old)));
            if (res.optJSONObject("playlists") == null) throw new IOException("未能同步旧歌单");
        }
        prefs.edit().putBoolean(key, true).apply();
    }

    private static JSONObject pullPlaylists(Context context, LocalLibrary lib) throws Exception {
        String user = CloudPersonal.account(context);
        flushLikes(context, user);
        long before = lib.revision();
        Map<Long, Boolean> edits = new LinkedHashMap<>(state().pendingLikes);
        JSONObject profile = CloudPersonal.request(context, user, new JSONObject().put("op", "profile-sync"));
        JSONArray likes = profile.optJSONArray("favorites");
        List<Long> ids = null;
        if (likes != null) {
            java.util.LinkedHashSet<Long> favorites = new java.util.LinkedHashSet<>();
            for (int i = 0; i < likes.length(); i++) favorites.add(likes.optLong(i));
            for (Map.Entry<Long, Boolean> edit : edits.entrySet()) {
                if (edit.getValue()) favorites.add(edit.getKey());
                else favorites.remove(edit.getKey());
            }
            ids = new ArrayList<>(favorites);
        }
        CloudVersionSearch versions = CloudVersions.snapshot(profile);
        if (!user.equals(CloudPersonal.account(context))) throw new IOException("已切换账号");
        lib.setVersionSearch(versions);
        if (profile.has("archiveIds") && lib.revision() == before) {
            state().acceptFeedback(new CloudPersonal.Feedback(profile));
        }
        applyPlaylists(lib, profile, ids, before);
        return profile;
    }

    @UnstableApi
    static void editPlaylist(MainActivity ui, String name, List<TidalClient.Track> tracks, boolean remove) {
        if (ui.playback == null || PureLocal.on(ui) || !isActive(ui)) {
            ui.toast("请先连接云端曲库");
            return;
        }
        Context ctx = ui.getApplicationContext();
        LocalLibrary lib = ui.playback.mediaServerLibrary;
        String account = token(ctx);
        String base = origin(ctx);
        List<TidalClient.Track> items = new ArrayList<>(tracks);
        BG_SYNC.submit(ServerProfiles.scoped(() -> {
            try {
                synchronized (state().syncLock) {
                    if (!base.equals(origin(ctx)) || !account.equals(token(ctx)) || !lib.isReady())
                        throw new IOException("请重新打开云端曲库");
                    migratePlaylists(ctx, lib);
                    JSONObject request = CloudPlaylists.request(name, items, remove);
                    JSONObject res = postControl(ctx, request);
                    if (!res.optBoolean("ok")) throw new IOException(res.optString("error", "服务器未确认"));
                    if ("library".equals(request.optString("op"))) {
                        for (TidalClient.Track t : items) lib.remove(name, t.id);
                    } else {
                        if (remove && CloudPlaylists.LIKES.equals(name))
                            for (TidalClient.Track t : items) lib.remove(name, t.id);
                        applyPlaylists(lib, res, null);
                    }
                }
                ui.runOnUiThread(() -> {
                    if (ui.playback == null || ui.isDestroyed()) return;
                    if (remove && items.isEmpty() && name.equals(ui.localPlaylist) && ui.activeLibrary() == lib)
                        ui.localPlaylist = null;
                    ui.playback.libraryIngested();
                    ui.render();
                    ui.toast(name == null ? "云端歌单已刷新" : remove ? "已移除" : items.isEmpty() ? "已创建云端歌单" : "已加入「" + name + "」");
                });
            } catch (Exception e) {
                ui.runOnUiThread(() -> ui.toast("云端歌单同步失败：" + e.getMessage()));
            }
        }));
    }

    /**
     * Shows a confirmation dialog asking whether to also delete underlying disk/cloud files,
     * then deletes cloud library track(s) or album via {@code library -> delete-tracks/delete-album}.
     */
    @UnstableApi
    static void confirmDeleteCloudItems(MainActivity ui, List<TidalClient.Track> tracks,
                                        boolean isAlbum, String title, Runnable onDeleted) {
        if (ui == null || ui.isDestroyed() || tracks == null || tracks.isEmpty()) return;
        if (!isAdmin(ui)) {
            ui.toast("仅管理员账号可删除云端曲库条目");
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (TidalClient.Track t : tracks) {
            if (t != null && t.id < 0) ids.add(t.id);
        }
        if (ids.isEmpty()) return;

        boolean isCueSingle = !isAlbum && tracks.size() == 1
                && tracks.get(0).payload != null
                && tracks.get(0).payload.optBoolean("is_cue", false);

        LinearLayout box = ui.column();
        box.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(6));
        String label = (title == null || title.trim().isEmpty()) ? (isAlbum ? "此专辑" : "此曲目") : title.trim();
        TextView msg = ui.text(
                (isAlbum ? "确定从云端曲库删除专辑「" + label + "」（共 " + ids.size() + " 首）？"
                        : "确定从云端曲库删除歌曲「" + label + "」？"),
                14, INK, true);
        box.addView(msg);

        CheckBox cb = new CheckBox(ui);
        cb.setText("同时删除服务器磁盘 / 网盘上的源文件");
        cb.setTextColor(INK);
        cb.setTextSize(13.5f);
        cb.setChecked(false);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.topMargin = ui.dp(10);
        box.addView(cb, cp);

        TextView hint = ui.text("", 12, MUTED, false);
        hint.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), 0);
        if (isCueSingle) {
            cb.setEnabled(false);
            hint.setText("该曲目属于整轨 CUE 分轨，删除单曲不会删除共享整轨源文件；如需删除源文件请删除整张专辑。");
        } else {
            hint.setText("不勾选时仅从曲库索引移除，保留原始音频文件（重新扫描可恢复）。");
            cb.setOnCheckedChangeListener((buttonView, checked) -> {
                hint.setText(checked
                        ? "⚠️ 将永久删除对应音频源文件（以及关联的 .cue / .lrc），无法撤销！"
                        : "不勾选时仅从曲库索引移除，保留原始音频文件（重新扫描可恢复）。");
                hint.setTextColor(checked ? 0xFFF87171 : MUTED);
            });
        }
        box.addView(hint);

        new AlertDialog.Builder(ui)
                .setTitle(isAlbum ? "删除云端专辑" : "删除云端歌曲")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (d, w) -> {
                    boolean deleteFiles = cb.isEnabled() && cb.isChecked();
                    Context appCtx = ui.getApplicationContext();
                    ui.toast("正在删除…");
                    BG_SYNC.submit(ServerProfiles.scoped(() -> {
                        try {
                            JSONArray idArr = new JSONArray();
                            for (Long id : ids) idArr.put(id);
                            JSONObject req = new JSONObject()
                                    .put("op", "library")
                                    .put("action", isAlbum ? "delete-album" : "delete-tracks")
                                    .put("ids", idArr)
                                    .put("title", label)
                                    .put("deleteFiles", deleteFiles);
                            JSONObject res = postControl(appCtx, req);
                            int removed = res.optInt("removed", ids.size());
                            int delFiles = res.optInt("deletedFiles", 0);
                            int skippedCue = res.optInt("skippedSharedCueFiles", 0);
                            if (ui.playback != null && ui.playback.mediaServerLibrary != null) {
                                LocalLibrary cloudLib = ui.playback.mediaServerLibrary;
                                for (Long id : ids) cloudLib.remove(null, id);
                            }
                            StringBuilder sb = new StringBuilder("已从曲库移除 ").append(removed).append(" 首");
                            if (deleteFiles) {
                                if (delFiles > 0) sb.append("，删除 ").append(delFiles).append(" 个源文件");
                                if (skippedCue > 0) sb.append("（保留 ").append(skippedCue).append(" 个共享 CUE 整轨）");
                            }
                            ui.runOnUiThread(() -> {
                                if (ui.playback != null) ui.playback.libraryIngested();
                                ui.toast(sb.toString());
                                if (onDeleted != null) onDeleted.run();
                            });
                        } catch (Exception e) {
                            ui.runOnUiThread(() -> ui.toast("删除失败：" + (e.getMessage() != null ? e.getMessage() : "网络错误")));
                        }
                    }));
                })
                .show();
    }

    /**
     * Shows a confirmation dialog asking whether to also delete on-device local audio file(s)
     * via {@link LocalLibrary#deleteFile(long)}, or only remove them from the local library index.
     */
    @UnstableApi
    static void confirmDeleteLocalItems(MainActivity ui, LocalLibrary owner, List<TidalClient.Track> tracks,
                                        boolean isAlbum, String title, Runnable onDeleted) {
        if (ui == null || ui.isDestroyed() || owner == null || tracks == null || tracks.isEmpty()) return;
        List<TidalClient.Track> items = new ArrayList<>();
        boolean anyDeletable = false;
        for (TidalClient.Track t : tracks) {
            if (t != null && t.isLocal()) {
                items.add(t);
                if (owner.deletable(t)) anyDeletable = true;
            }
        }
        if (items.isEmpty()) return;

        LinearLayout box = ui.column();
        box.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(6));
        String label = (title == null || title.trim().isEmpty()) ? (isAlbum ? "此专辑" : "此曲目") : title.trim();
        box.addView(ui.text(
                (isAlbum ? "确定从本机音乐库移除专辑「" + label + "」（共 " + items.size() + " 首）？"
                        : "确定从本机音乐库移除歌曲「" + label + "」？"),
                14, INK, true));

        CheckBox cb = new CheckBox(ui);
        cb.setText("同时删除手机存储中的原始音频文件");
        cb.setTextColor(INK);
        cb.setTextSize(13.5f);
        cb.setChecked(false);
        cb.setEnabled(anyDeletable);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.topMargin = ui.dp(10);
        box.addView(cb, cp);

        TextView hint = ui.text(
                anyDeletable
                        ? "不勾选时仅从音乐库列表移除，保留手机上的原始音频文件。"
                        : "当前目录未授予写入删除权限，仅支持从音乐库索引移除。",
                12, MUTED, false);
        hint.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), 0);
        if (anyDeletable) {
            cb.setOnCheckedChangeListener((buttonView, checked) -> {
                hint.setText(checked
                        ? "⚠️ 将永久删除手机本地音频文件，操作不可撤销！"
                        : "不勾选时仅从音乐库列表移除，保留手机上的原始音频文件。");
                hint.setTextColor(checked ? 0xFFF87171 : MUTED);
            });
        }
        box.addView(hint);

        new AlertDialog.Builder(ui)
                .setTitle(isAlbum ? "删除本机专辑" : "删除本机歌曲")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (d, w) -> {
                    boolean deleteFiles = cb.isEnabled() && cb.isChecked();
                    ui.worker.submit(() -> {
                        int removed = 0;
                        int deletedFiles = 0;
                        String lastErr = null;
                        for (TidalClient.Track t : items) {
                            if (deleteFiles && owner.deletable(t)) {
                                try {
                                    owner.deleteFile(t.id);
                                    deletedFiles++;
                                    removed++;
                                } catch (Exception e) {
                                    lastErr = e.getMessage();
                                    owner.remove(null, t.id);
                                    removed++;
                                }
                            } else {
                                owner.remove(null, t.id);
                                removed++;
                            }
                        }
                        final int fRemoved = removed;
                        final int fDel = deletedFiles;
                        final String fErr = lastErr;
                        ui.runOnUiThread(() -> {
                            if (ui.playback != null) {
                                for (TidalClient.Track t : items) ui.playback.fileDeleted(t.id);
                            }
                            String msg = "已移除 " + fRemoved + " 首"
                                    + (deleteFiles ? ("，删除 " + fDel + " 个本机文件") : "（保留原文件）")
                                    + (fErr != null ? (" · 部分失败：" + fErr) : "");
                            ui.toast(msg);
                            if (onDeleted != null) onDeleted.run();
                        });
                    });
                })
                .show();
    }

    // The recent queue contains titles, not measured play sessions. Never turn it into
    // history or upload a stale mirror of likes that the listener removed on another device.
    private static JSONObject syncProfileInternal(Context context, LocalLibrary cloudLib) throws Exception {
        synchronized (state().syncLock) {
            state().checkActive();
            migratePlaylists(context, cloudLib);
            return pullPlaylists(context, cloudLib);
        }
    }

    private static void applyPlaylists(LocalLibrary cloudLib, JSONObject res, List<Long> mergedFavs) throws IOException {
        applyPlaylists(cloudLib, res, mergedFavs, -1);
    }

    private static void applyPlaylists(LocalLibrary cloudLib, JSONObject res, List<Long> mergedFavs, long expectedRevision) throws IOException {
        Map<String, List<Long>> mergedPls = new LinkedHashMap<>();
        JSONObject rpl = res.optJSONObject("playlists");
        if (rpl == null) throw new IOException("未收到云端歌单");
        java.util.Iterator<String> keys = rpl.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            JSONArray arr = rpl.optJSONArray(k);
            List<Long> list = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) list.add(arr.optLong(i));
            }
            mergedPls.put(k, list);
        }
        synchronized (cloudLib) {
            if (expectedRevision < 0 || cloudLib.revision() == expectedRevision)
                cloudLib.mergeSyncedProfile(mergedFavs, mergedPls);
        }
    }

    @UnstableApi
    static void syncProfileWithUi(MainActivity ui) {
        if (ui.playback == null || ui.playback.mediaServerLibrary == null) return;
        if (!isLoggedIn(ui)) {
            ui.toast("请先登录云端曲库");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        LocalLibrary cloudLib = ui.playback.mediaServerLibrary;
        CloudPersonal.retry(ui);
        ui.toast("正在双向同步收藏、歌单与播放记录…");
        ui.worker.submit(() -> {
            try {
                JSONObject res = syncProfileInternal(appCtx, cloudLib);
                int favCnt = res.optJSONArray("favorites") != null ? res.optJSONArray("favorites").length() : 0;
                int plCnt = res.optJSONObject("playlists") != null ? res.optJSONObject("playlists").length() : 0;
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("跨端同步完成：收藏 " + favCnt + " 首 · 歌单 " + plCnt + " 个");
                        ui.render();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("跨端同步失败：" + err.getMessage());
                });
            }
        });
    }

    @UnstableApi
    static void showOfflineCacheManager(MainActivity ui) {
        new DownloadCenter(ui).open();
    }

    @UnstableApi
    static void showListeningStatsDialog(MainActivity ui) {
        if (!isLoggedIn(ui)) {
            ui.toast("请先登录云端曲库");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        ui.toast("正在生成听音统计报告…");
        ui.worker.submit(() -> {
            try {
                JSONObject res = postControl(appCtx, new JSONObject()
                        .put("op", "listening-stats")
                        .put("action", "get")
                        .put("days", 30));
                int plays = res.optInt("totalPlays", 0);
                long sec = res.optLong("totalSeconds", 0L);
                double hiresRatio = res.optDouble("hiresRatio", 0.0);
                double losslessRatio = res.optDouble("losslessRatio", 0.0);
                int uniqArtists = res.optInt("uniqueArtists", 0);

                String durStr = sec >= 3600
                        ? String.format(Locale.US, "%.1f 小时", sec / 3600.0)
                        : (sec / 60) + " 分钟";
                StringBuilder sb = new StringBuilder();
                sb.append("近 30 天跨端听音总览：\n");
                sb.append("• 累计听音：").append(durStr).append("（").append(plays).append(" 次播放）\n");
                sb.append("• Hi-Res 占比：").append(hiresRatio).append("% · 无损总占比：").append(losslessRatio).append("%\n");
                sb.append("• 涵盖艺人：").append(uniqArtists).append(" 位\n");

                JSONArray artists = res.optJSONArray("topArtists");
                if (artists != null && artists.length() > 0) {
                    sb.append("\n常听艺人 Top：\n");
                    for (int i = 0; i < Math.min(5, artists.length()); i++) {
                        JSONObject a = artists.optJSONObject(i);
                        if (a != null) {
                            sb.append(i + 1).append(". ").append(a.optString("name"))
                                    .append("（").append(a.optInt("plays")).append(" 次）\n");
                        }
                    }
                }
                JSONArray comps = res.optJSONArray("topComposers");
                if (comps != null && comps.length() > 0) {
                    sb.append("\n常听古典作曲家：\n");
                    for (int i = 0; i < Math.min(4, comps.length()); i++) {
                        JSONObject c = comps.optJSONObject(i);
                        if (c != null) {
                            sb.append(i + 1).append(". ").append(c.optString("name"))
                                    .append("（").append(c.optInt("plays")).append(" 次）\n");
                        }
                    }
                }
                final String report = sb.toString();
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        new AlertDialog.Builder(ui)
                                .setTitle("🎧 听音统计报告（近 30 天）")
                                .setMessage(report)
                                .setPositiveButton("确定", null)
                                .show();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("读取听音统计失败：" + err.getMessage());
                });
            }
        });
    }

    @UnstableApi
    private static void pushCloudHandoff(MainActivity ui) {
        if (ui.playback == null || ui.playback.current() == null) {
            ui.toast("当前没有正在播放的曲目");
            return;
        }
        TidalClient.Track cur = ui.playback.current();
        if (!cur.isWebdav() || !isMediaServerStreamUrl(ui, cur.webdavUrl)) {
            ui.toast("仅支持推送云端曲库曲目到跨端接力");
            return;
        }
        long posMs = Math.max(0, ui.playback.playbackPosition());
        List<TidalClient.Track> q = new ArrayList<>(ui.playback.queue);
        int curIdx = Math.max(0, ui.playback.index);
        int start = Math.max(0, curIdx - 15);
        int end = Math.min(q.size(), start + 60);
        JSONArray qIds = new JSONArray();
        for (int i = start; i < end; i++) qIds.put(q.get(i).id);
        int relIdx = Math.max(0, curIdx - start);
        String devName = android.os.Build.MODEL != null && !android.os.Build.MODEL.isEmpty()
                ? android.os.Build.MODEL : "Android 播放器";
        Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("op", "handoff")
                        .put("action", "push")
                        .put("trackId", cur.id)
                        .put("title", cur.title)
                        .put("artist", cur.artist)
                        .put("album", cur.album)
                        .put("queueIds", qIds)
                        .put("index", relIdx)
                        .put("positionMs", posMs)
                        .put("playing", true)
                        .put("deviceName", devName);
                postControl(appCtx, body);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("已推送至云端接力：" + cur.title + " (" + UiKit.formatTime(posMs) + ")");
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("推送接力失败：" + err.getMessage());
                });
            }
        });
    }

    @UnstableApi
    private static void pullCloudHandoff(MainActivity ui) {
        if (ui.playback == null || ui.playback.mediaServerLibrary == null) return;
        Context appCtx = ui.getApplicationContext();
        ui.toast("正在读取云端跨端接力进度…");
        ui.worker.submit(() -> {
            try {
                JSONObject res = postControl(appCtx, new JSONObject().put("op", "handoff").put("action", "get"));
                JSONObject ho = res.optJSONObject("handoff");
                if (ho == null || ho.optLong("trackId", 0) == 0) {
                    ui.runOnUiThread(() -> {
                        if (!ui.isDestroyed()) ui.toast("云端暂无可接力的播放记录");
                    });
                    return;
                }
                long targetId = ho.optLong("trackId");
                long posMs = Math.max(0, ho.optLong("positionMs", 0));
                String fromDev = ho.optString("deviceName", "云端设备");
                JSONArray qIds = ho.optJSONArray("queueIds");
                LocalLibrary cloudLib = ui.playback.mediaServerLibrary;
                List<TidalClient.Track> allCloud = cloudLib.search("", null);
                java.util.Map<Long, TidalClient.Track> byId = new java.util.HashMap<>(allCloud.size());
                for (TidalClient.Track t : allCloud) byId.put(t.id, t);

                List<TidalClient.Track> playQueue = new ArrayList<>();
                int playIdx = 0;
                if (qIds != null && qIds.length() > 0) {
                    for (int i = 0; i < qIds.length(); i++) {
                        TidalClient.Track found = byId.get(qIds.optLong(i));
                        if (found != null) {
                            if (found.id == targetId) playIdx = playQueue.size();
                            playQueue.add(found);
                        }
                    }
                }
                if (playQueue.isEmpty()) {
                    TidalClient.Track single = byId.get(targetId);
                    if (single != null) playQueue.add(single);
                }
                if (playQueue.isEmpty()) {
                    ui.runOnUiThread(() -> {
                        if (!ui.isDestroyed()) ui.toast("云端曲库尚未同步该曲目，请先点「同步」");
                    });
                    return;
                }
                final int finalIdx = playIdx;
                final TidalClient.Track startTrack = playQueue.get(finalIdx);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || ui.playback == null) return;
                    ui.playback.replaceQueue(playQueue, finalIdx, false, posMs);
                    ui.toast("已接力「" + fromDev + "」：" + startTrack.title + " (" + UiKit.formatTime(posMs) + ")");
                    ui.open(Page.PLAYER);
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("接力续播失败：" + err.getMessage());
                });
            }
        });
    }

    static final class ControlFailure extends IOException {
        final int status;
        ControlFailure(int status, String message) { super(message); this.status = status; }
    }

    static JSONObject postControl(Context context, JSONObject body) throws Exception {
        return postControl(context, body, token(context));
    }

    static JSONObject postControl(Context context, JSONObject body, String tok) throws Exception {
        String base = origin(context);
        Request.Builder rb = new Request.Builder()
                .url(base + "/api/control")
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context))
                .post(okhttp3.RequestBody.create(body.toString(), okhttp3.MediaType.parse("application/json; charset=utf-8")));
        if (!tok.isEmpty()) rb.header("Authorization", "Bearer " + tok);
        try (Response resp = state().execute(HTTP.newCall(rb.build()))) {
            String raw = resp.body() != null ? resp.body().string() : "{}";
            JSONObject obj = new JSONObject(raw.isEmpty() ? "{}" : raw);
            if (!resp.isSuccessful()) {
                throw new ControlFailure(resp.code(), obj.optString("error", "HTTP " + resp.code()));
            }
            return obj;
        }
    }

    @UnstableApi
    static void showQualityDialog(MainActivity ui) {
        final int[] codes = new int[]{3, 0, 1};
        final String[] labels = new String[]{
                "原盘直通 · 302网盘直连（默认 · 115等直连CDN不占服务器带宽）",
                "无损 48kHz FLAC（弱网防缓冲备选）",
                "移动省流 · 320kbps AAC"
        };
        int cur = streamQuality(ui);
        int checked = 0;
        for (int i = 0; i < codes.length; i++) {
            if (codes[i] == cur) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(ui)
                .setTitle("云端曲库传输档位")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    int picked = codes[which];
                    setStreamQuality(ui, picked);
                    dialog.dismiss();
                    ui.toast("已切换云端音质：" + qualityShortLabel(picked));
                    ui.render();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * Cloud Media authorization status sheet. Cloud media requires zero phone-side server or
     * credential configuration: it automatically inherits the unified PlayerAccount session and
     * cloud-managed {@code allowCloudLibrary} permission from {@code stream.5ifly.art}.
     */
    @UnstableApi
    static void showSettingsDialog(MainActivity ui) {
        if (!isLoggedIn(ui)) {
            ui.toast("请先登录播放器账号，云端媒体由云端统一授权");
            ui.settingsScreens.playerAccountLogin();
            return;
        }
        boolean authorized = isCloudAuthorized(ui);
        String user = username(ui);
        String status = authorized
                ? "已由云端授权访问云端媒体（无需在手机端配置服务地址或独立账号）。"
                : "当前账号尚未获得云端媒体授权，请联系管理员在云端后台「用户与权限」开启「云端媒体授权」。";

        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(8));
        body.addView(ui.text("云端账号：" + (user.isEmpty() ? "已登录" : user) + " · " + hostLabel(ui), 13, GOLD, true));
        TextView detail = ui.text(status, 12, MUTED, false);
        detail.setPadding(0, ui.dp(8), 0, ui.dp(4));
        body.addView(detail);
        if (authorized) {
            TextView qLine = ui.text("当前传输档位：" + qualityShortLabel(streamQuality(ui)), 12, INK, false);
            qLine.setPadding(0, ui.dp(4), 0, 0);
            body.addView(qLine);
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(ui)
                .setTitle("☁️ 云端媒体 · 云端授权")
                .setView(body)
                .setNegativeButton("关闭", null)
                .setNeutralButton("刷新云端授权", (dialog, which) -> {
                    ui.toast("正在刷新云端授权状态…");
                    refreshPermissionsAsync(ui, () -> ui.runOnUiThread(() -> {
                        if (ui.isDestroyed()) return;
                        boolean ok = isCloudAuthorized(ui);
                        ui.toast(ok ? "云端媒体已授权" : "当前账号暂未获云端媒体授权");
                        ui.render();
                    }));
                });
        if (authorized) {
            builder.setPositiveButton("立即同步", (dialog, which) -> {
                setActive(ui, true);
                syncWithUi(ui, true);
            });
        } else {
            builder.setPositiveButton("账号管理", (dialog, which) -> ui.open(Page.CONNECTIONS));
        }
        builder.show();
    }

    /** Fetch custom user tags for a cloud entity key (e.g. {@code album:<groupKey>}). */
    static List<String> fetchAlbumTags(Context context, String entityKey) throws IOException {
        List<String> out = new ArrayList<>();
        if (context == null || entityKey == null || entityKey.isEmpty() || !isLoggedIn(context)) return out;
        try {
            JSONObject res = library(context, new JSONObject()
                    .put("action", "local-tags")
                    .put("subOp", "get")
                    .put("entityKey", entityKey));
            JSONArray arr = res.optJSONArray("tags");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String t = arr.optString(i, "").trim();
                    if (!t.isEmpty()) out.add(t);
                }
            }
        } catch (org.json.JSONException ignored) {}
        return out;
    }

    /** Add or remove a custom user tag for a cloud entity key. */
    static List<String> mutateAlbumTag(Context context, String entityKey, String tag, boolean add) throws IOException {
        List<String> out = new ArrayList<>();
        if (context == null || entityKey == null || entityKey.isEmpty() || tag == null || tag.trim().isEmpty()) return out;
        try {
            JSONObject res = library(context, new JSONObject()
                    .put("action", "local-tags")
                    .put("subOp", add ? "add" : "remove")
                    .put("entityKey", entityKey)
                    .put("tag", tag.trim()));
            JSONArray arr = res.optJSONArray("tags");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String t = arr.optString(i, "").trim();
                    if (!t.isEmpty()) out.add(t);
                }
            }
        } catch (org.json.JSONException ignored) {}
        return out;
    }

    /** Fetch clickable album credits (label, conductor, ensemble, producer, composer, etc.). */
    static JSONArray fetchAlbumCredits(Context context, List<TidalClient.Track> tracks) throws IOException {
        if (context == null || tracks == null || tracks.isEmpty() || !isLoggedIn(context)) return new JSONArray();
        try {
            JSONArray ids = new JSONArray();
            int limit = Math.min(tracks.size(), 60);
            for (int i = 0; i < limit; i++) {
                TidalClient.Track t = tracks.get(i);
                if (t != null && t.id != 0) ids.put(t.id);
            }
            JSONObject res = library(context, new JSONObject()
                    .put("action", "album-credits")
                    .put("trackIds", ids));
            JSONArray arr = res.optJSONArray("credits");
            return arr != null ? arr : new JSONArray();
        } catch (org.json.JSONException ignored) {
            return new JSONArray();
        }
    }

    /** Fetch matching tracks & albums for a clicked credit role/value. */
    static JSONObject fetchCreditWorks(Context context, String field, String value) throws IOException {
        if (context == null || field == null || value == null || !isLoggedIn(context)) return new JSONObject();
        try {
            return library(context, new JSONObject()
                    .put("action", "credit-works")
                    .put("field", field)
                    .put("value", value));
        } catch (org.json.JSONException ignored) {
            return new JSONObject();
        }
    }

    /** Fetch alternate editions/versions of the same album in the cloud library. */
    static JSONArray fetchAlbumVersions(Context context, String album, String artist, String groupId) throws IOException {
        if (context == null || album == null || album.trim().isEmpty() || !isLoggedIn(context)) return new JSONArray();
        try {
            JSONObject res = library(context, new JSONObject()
                    .put("action", "album-versions")
                    .put("subOp", "list")
                    .put("album", album.trim())
                    .put("artist", artist == null ? "" : artist.trim())
                    .put("group", groupId == null ? "" : groupId));
            JSONArray arr = res.optJSONArray("versions");
            return arr != null ? arr : new JSONArray();
        } catch (org.json.JSONException ignored) {
            return new JSONArray();
        }
    }

    /** Fetch Roon-style Home Discover magazine payload (KPIs, continue listening, blind-box unplayed albums). */
    static JSONObject fetchHomeDiscover(Context context, long seed) throws IOException {
        if (context == null || !isLoggedIn(context)) return new JSONObject();
        try {
            return library(context, new JSONObject().put("action", "home-discover").put("seed", seed));
        } catch (org.json.JSONException ignored) {
            return new JSONObject();
        }
    }

    /** Fetch dynamic smart playlists list. */
    static JSONArray fetchSmartPlaylists(Context context) throws IOException {
        if (context == null || !isLoggedIn(context)) return new JSONArray();
        try {
            JSONObject res = library(context, new JSONObject().put("action", "smart-playlists"));
            JSONArray arr = res.optJSONArray("playlists");
            return arr != null ? arr : new JSONArray();
        } catch (org.json.JSONException ignored) {
            return new JSONArray();
        }
    }

    /** Fetch tracks inside a smart dynamic playlist. */
    static JSONArray fetchSmartPlaylistTracks(Context context, String smartId) throws IOException {
        if (context == null || smartId == null || smartId.isEmpty() || !isLoggedIn(context)) return new JSONArray();
        try {
            JSONObject res = library(context, new JSONObject().put("action", "smart-playlist-tracks").put("id", smartId));
            JSONArray arr = res.optJSONArray("tracks");
            return arr != null ? arr : new JSONArray();
        } catch (org.json.JSONException ignored) {
            return new JSONArray();
        }
    }

    /** Fetch latest persisted classical work introductions keyed by "composerKey::code". */
    static Map<String, String> fetchClassicalGuideIntroductions(Context context) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (context == null || !isLoggedIn(context)) return out;
        try {
            JSONObject res = library(context, new JSONObject().put("action", "classical-guide-introductions"));
            JSONObject map = res.optJSONObject("introductions");
            if (map != null) {
                java.util.Iterator<String> keys = map.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    String v = map.optString(k, "");
                    if (!k.isEmpty()) out.put(k, v);
                }
            }
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    /** Fetch all personal classical recording notes & 1–5 star ratings from server. */
    static Map<String, ClassicalRoonHelper.RecordingNote> fetchClassicalNotes(Context context) throws IOException {
        Map<String, ClassicalRoonHelper.RecordingNote> out = new LinkedHashMap<>();
        if (context == null || !isLoggedIn(context)) return out;
        try {
            JSONObject res = library(context, new JSONObject().put("action", "classical-notes-list"));
            JSONArray items = res.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.optJSONObject(i);
                    if (o == null) continue;
                    String wk = o.optString("workKey", "");
                    String rk = o.optString("recordingKey", "");
                    if (wk.isEmpty() || rk.isEmpty()) continue;
                    ClassicalRoonHelper.RecordingNote rn = new ClassicalRoonHelper.RecordingNote(
                            wk, rk,
                            o.optString("note", ""),
                            o.optInt("rating", 0),
                            o.optLong("updatedAt", 0L),
                            o.optString("workTitle", ""),
                            o.optString("composer", ""),
                            o.optString("performerLine", ""),
                            o.optString("album", "")
                    );
                    out.put(ClassicalRoonHelper.noteStorageKey(wk, rk), rn);
                }
            }
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    /** Save or clear a personal classical recording note & 1–5 star rating on server. */
    static ClassicalRoonHelper.RecordingNote saveClassicalRecordingNote(
            Context context, String workKey, String recordingKey, String note, int rating) throws IOException {
        if (context == null || !isLoggedIn(context)) throw new IOException("未登录云端听音室");
        try {
            JSONObject payload = new JSONObject()
                    .put("action", "classical-recording-note")
                    .put("workKey", workKey == null ? "" : workKey)
                    .put("recordingKey", recordingKey == null ? "" : recordingKey)
                    .put("note", note == null ? "" : note)
                    .put("rating", Math.max(0, Math.min(5, rating)));
            JSONObject res = library(context, payload);
            return new ClassicalRoonHelper.RecordingNote(
                    res.optString("workKey", workKey),
                    res.optString("recordingKey", recordingKey),
                    res.optString("note", ""),
                    res.optInt("rating", 0),
                    res.optLong("updatedAt", 0L),
                    "", "", "", ""
            );
        } catch (org.json.JSONException e) {
            throw new IOException(e.getMessage());
        }
    }

    /** Discover PDF booklets (local / WebDAV / SMB) for the given negative server track IDs. */
    static List<ClassicalRoonHelper.BookletInfo> fetchAlbumBooklets(Context context, List<Long> trackIds) throws IOException {
        List<ClassicalRoonHelper.BookletInfo> out = new ArrayList<>();
        if (context == null || !isLoggedIn(context) || trackIds == null || trackIds.isEmpty()) return out;
        try {
            JSONArray ids = new JSONArray();
            for (Long id : trackIds) {
                if (id != null && id < 0) ids.put(id.longValue());
            }
            if (ids.length() == 0) return out;
            JSONObject res = library(context, new JSONObject().put("action", "album-booklets").put("trackIds", ids));
            JSONArray arr = res.optJSONArray("booklets");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String url = o.optString("url", "");
                    if (url.isEmpty()) continue;
                    out.add(new ClassicalRoonHelper.BookletInfo(
                            o.optLong("trackId", 0L),
                            o.optString("name", "唱片小册子.pdf"),
                            o.optString("scope", "dir"),
                            url,
                            o.optLong("size", 0L)
                    ));
                }
            }
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    /**
     * Build a clean, token-free PDF booklet URL (never embed bearer tokens in query parameters).
     * Use {@link #downloadBookletPdf(Context, String, String)} to fetch via {@code Authorization: Bearer}.
     */
    static Uri bookletUri(Context context, String relUrl) {
        if (context == null || relUrl == null || relUrl.isEmpty()) return null;
        String base = origin(context);
        if (base == null || base.isEmpty()) return null;
        String full = relUrl.startsWith("http") ? relUrl
                : base + (relUrl.startsWith("/") ? relUrl : "/" + relUrl);
        return Uri.parse(full);
    }

    /**
     * Fetches a PDF booklet using authenticated OkHttp ({@code Authorization: Bearer}) into
     * {@code cacheDir/booklets/} so it can be rendered in-app via {@code PdfRenderer} or shared
     * via {@code FileProvider} {@code content://} URI without leaking credentials in URLs.
     */
    static java.io.File downloadBookletPdf(Context context, String relUrl, String displayName) throws IOException {
        if (context == null || relUrl == null || relUrl.isEmpty()) {
            throw new IOException("小册子地址无效");
        }
        Uri targetUri = bookletUri(context, relUrl);
        if (targetUri == null) throw new IOException("未配置云端服务器地址");
        String url = targetUri.toString();

        java.io.File dir = new java.io.File(context.getCacheDir(), "booklets");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建小册子缓存目录");
        }
        String keyHash;
        try {
            byte[] dig = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((url + "|" + (displayName == null ? "" : displayName))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 12; i++) hex.append(String.format(Locale.ROOT, "%02x", dig[i] & 0xff));
            keyHash = hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            keyHash = Long.toHexString(url.hashCode() & 0xffffffffL);
        }
        java.io.File dst = new java.io.File(dir, "booklet_" + keyHash + ".pdf");
        if (dst.isFile() && dst.length() >= 8) {
            //noinspection ResultOfMethodCallIgnored
            dst.setLastModified(System.currentTimeMillis());
            return dst;
        }

        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("Accept", "application/pdf,*/*")
                .header("User-Agent", browserUserAgent())
                .header("X-Client-ID", clientId(context));
        String auth = authHeaderForUrl(context, url);
        if (auth != null && !auth.isEmpty()) {
            rb.header("Authorization", auth);
        }
        java.io.File tmp = java.io.File.createTempFile("booklet-", ".tmp", dir);
        try (Response resp = HTTP.newCall(rb.build()).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("下载 PDF 小册子失败 (HTTP " + resp.code() + ")");
            }
            long total = 0L;
            byte[] head = new byte[5];
            int headRead = 0;
            try (java.io.InputStream in = resp.body().byteStream();
                 java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) continue;
                    total += n;
                    if (total > 80L * 1024L * 1024L) {
                        throw new IOException("PDF 小册子体积超过 80 MB 上限");
                    }
                    if (headRead < 5) {
                        int take = Math.min(5 - headRead, n);
                        System.arraycopy(buf, 0, head, headRead, take);
                        headRead += take;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (headRead < 4 || head[0] != '%' || head[1] != 'P' || head[2] != 'D' || head[3] != 'F') {
                throw new IOException("返回内容不是有效的 PDF 文档");
            }
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) throw new IOException("保存 PDF 缓存失败");
            pruneBookletCache(dir, 20);
            return dst;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void pruneBookletCache(java.io.File dir, int maxFiles) {
        java.io.File[] files = dir.listFiles((d, name) -> name.endsWith(".pdf"));
        if (files == null || files.length <= maxFiles) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = maxFiles; i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }

    /** Instant cross-category search supporting pinyin initials and full-text lyrics FTS. */
    static JSONObject quickSearch(Context context, String user, String query) throws Exception {
        return CloudPersonal.request(context, user, new JSONObject().put("op", "library")
                .put("action", "quick-search").put("query", query.trim()));
    }
}
