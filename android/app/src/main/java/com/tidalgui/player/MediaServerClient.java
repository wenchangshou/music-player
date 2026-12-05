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
    private static final String PREFS = "media_server";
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
    private static final String KEY_MIGRATED_STREAM_V2 = "migrated_stream_5ifly_v1";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

    private static volatile String activeCustomHost = "stream.5ifly.art";
    private static volatile String cachedOrigin = DEFAULT_ORIGIN;
    private static volatile String cachedToken = "";
    private static final AtomicBoolean syncing = new AtomicBoolean(false);
    private static volatile String syncStatusMessage = "";
    private static volatile String lastSyncError = "";
    private static volatile String autoSyncedOrigin = "";
    private static volatile long lastPermsRefreshMs = 0L;
    private static volatile long lastBgSyncMs = 0L;

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient HTTP_AI = new OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(55, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient HTTP_NO_REDIRECT = new OkHttpClient.Builder()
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

    static final class ResolvedStream {
        final String url;
        final String authHeader;
        final String userAgent;
        final boolean directCdn;

        ResolvedStream(String url, String authHeader, String userAgent, boolean directCdn) {
            this.url = url;
            this.authHeader = authHeader;
            this.userAgent = userAgent;
            this.directCdn = directCdn;
        }
    }

    private MediaServerClient() {}

    static String browserUserAgent() {
        String rel = Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "13";
        return "Mozilla/5.0 (Linux; Android " + rel + "; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    }

    static String clientId(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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
        String tok = accountPrefs(context).getString("relay_key", "");
        cachedToken = tok == null ? "" : tok.trim();
        return cachedToken;
    }

    static String username(Context context) {
        String u = accountPrefs(context).getString("player_account", "");
        return u == null ? "" : u.trim();
    }

    static boolean isLoggedIn(Context context) {
        return context != null && !token(context).isEmpty();
    }

    static boolean isCloudAuthorized(Context context) {
        if (context == null || !isLoggedIn(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        return prefs.getBoolean(KEY_IS_ADMIN, false) || prefs.getBoolean(KEY_ALLOW_CLOUD_LIBRARY, false);
    }

    static boolean isAdmin(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_IS_ADMIN, true);
    }

    static boolean canDownload(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!isLoggedIn(context)) return true;
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        if (prefs.getBoolean(KEY_IS_ADMIN, false)) return true;
        return prefs.getBoolean(KEY_ALLOW_DOWNLOAD, false);
    }

    static boolean isSourceAllowed(Context context, SearchSource source) {
        if (source == null || source == SearchSource.LOCAL || context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!isLoggedIn(context)) return true;
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return true;
        if (prefs.getBoolean(KEY_IS_ADMIN, false)) return true;
        if (source == SearchSource.TIDAL) return prefs.getBoolean(KEY_ALLOW_TIDAL, false);
        if (source == SearchSource.QOBUZ) return prefs.getBoolean(KEY_ALLOW_QOBUZ, false);
        if (source == SearchSource.NETEASE) return prefs.getBoolean(KEY_ALLOW_NETEASE, false);
        return true;
    }

    static boolean isCloudAiAllowed(Context context) {
        if (context == null || !isLoggedIn(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_PERMS_LOADED, false)) return false;
        return prefs.getBoolean(KEY_IS_ADMIN, false) || prefs.getBoolean(KEY_ALLOW_AI, false);
    }

    static boolean isCloudAiAvailable(Context context) {
        if (!isCloudAiAllowed(context)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_CLOUD_AI_CONFIGURED, false);
    }

    static String cloudAiModel(Context context) {
        if (context == null) return "";
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CLOUD_AI_MODEL, "");
    }

    static void markCloudAiUnauthorized(Context context) {
        if (context == null) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ALLOW_AI, false)
                .putBoolean(KEY_CLOUD_AI_CONFIGURED, false)
                .apply();
    }

    static void markCloudAiUnconfigured(Context context) {
        if (context == null) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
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
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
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
        if (!allowCloud) {
            ed.putBoolean(KEY_ACTIVE, false);
        }
        return allowCloud;
    }

    /** Automatically inherit cloud media authorization when the unified player account signs in. */
    static void onCloudAccountConnected(Context context, JSONObject loginResponse) {
        if (context == null) return;
        String base = origin(context);
        cachedToken = loginResponse != null ? loginResponse.optString("key", "").trim() : token(context);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String prevUser = prefs.getString(KEY_USERNAME, "");
        String nextUser = loginResponse != null ? loginResponse.optString("username", username(context)).trim() : username(context);
        SharedPreferences.Editor ed = prefs.edit()
                .putString(KEY_ORIGIN, base)
                .putString(KEY_USERNAME, nextUser)
                .remove(KEY_TOKEN);
        if (!nextUser.equalsIgnoreCase(prevUser)) {
            ed.remove(KEY_SYNCED_REV);
        }
        savePermissionsFromJson(ed, loginResponse);
        ed.apply();
        lastSyncError = "";
        autoSyncedOrigin = "";
    }

    /** Clear cloud media state when the unified player account signs out. */
    static void onCloudAccountDisconnected(Context context) {
        if (context == null) return;
        cachedToken = "";
        lastSyncError = "";
        autoSyncedOrigin = "";
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
            SharedPreferences.Editor ed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
            if (obj.optBoolean("authenticated", false)) {
                savePermissionsFromJson(ed, obj);
            } else {
                ed.putBoolean(KEY_ACTIVE, false)
                        .putBoolean(KEY_PERMS_LOADED, true)
                        .putBoolean(KEY_IS_ADMIN, false)
                        .putBoolean(KEY_ALLOW_CLOUD_LIBRARY, false)
                        .putBoolean(KEY_ALLOW_AI, false)
                        .putBoolean(KEY_CLOUD_AI_CONFIGURED, false);
            }
            ed.apply();
            if (isCloudAiAllowed(context)) {
                refreshCloudAiConfig(context);
            }
        } catch (Exception ignored) {}
    }

    static void refreshPermissionsAsync(Context context, Runnable onDone) {
        if (context == null) return;
        lastPermsRefreshMs = System.currentTimeMillis();
        final Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            refreshPermissions(appCtx);
            if (onDone != null) onDone.run();
        }, "cloud-media-perms").start();
    }

    /**
     * Silent background maintenance: periodically refreshes cloud permissions and incrementally
     * syncs the cloud library + favorites/playlists without showing manual sync/auth buttons.
     */
    @UnstableApi
    static void backgroundRefreshIfStale(MainActivity ui) {
        if (ui == null || PureLocal.on(ui) || !isLoggedIn(ui)) return;
        long now = System.currentTimeMillis();
        if (now - lastPermsRefreshMs >= 5 * 60_000L) {
            boolean beforeCloud = isCloudAuthorized(ui);
            boolean beforeDl = canDownload(ui);
            boolean beforeAi = isCloudAiAvailable(ui);
            refreshPermissionsAsync(ui, () -> {
                boolean afterCloud = isCloudAuthorized(ui);
                boolean afterDl = canDownload(ui);
                boolean afterAi = isCloudAiAvailable(ui);
                if (afterCloud != beforeCloud || afterDl != beforeDl || afterAi != beforeAi) {
                    ui.runOnUiThread(() -> {
                        if (!ui.isDestroyed()) ui.render();
                    });
                }
            });
        }
        if (isActive(ui) && ui.playback != null && ui.playback.mediaServerLibrary != null
                && !isSyncing() && (now - lastBgSyncMs >= 10 * 60_000L || ui.playback.mediaServerLibrary.size() == 0)) {
            lastBgSyncMs = now;
            final Context appCtx = ui.getApplicationContext();
            final LocalLibrary target = ui.playback.mediaServerLibrary;
            if (!syncing.compareAndSet(false, true)) return;
            ui.worker.submit(() -> {
                try {
                    int n = performSync(appCtx, target, false);
                    target.popularSize();
                    target.cachedPopularGroups(1);
                    if (ui.classicalScreens != null) ui.classicalScreens.catalogue(target);
                    lastSyncError = "";
                    if (n > 0) {
                        ui.runOnUiThread(() -> {
                            if (!ui.isDestroyed()) ui.render();
                        });
                    }
                } catch (Exception ignored) {
                } finally {
                    syncing.set(false);
                    syncStatusMessage = "";
                }
            });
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
        new Thread(() -> {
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
                        .put("playing", false)
                        .put("deviceName", "Android · " + model);
                postControl(appCtx, body);
            } catch (Exception ignored) {}
        }, "cloud-handoff-bg").start();
    }

    static boolean isMediaServerUrl(Context context, String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        String base = context != null ? origin(context) : cachedOrigin;
        if (base != null && !base.isEmpty() && rawUrl.startsWith(base + "/")) {
            return true;
        }
        try {
            URI u = URI.create(rawUrl);
            String host = u.getHost();
            String path = u.getPath();
            if (host == null || path == null) return false;
            String low = host.toLowerCase(Locale.ROOT);
            boolean hostMatch = low.equals(activeCustomHost)
                    || low.equals("stream.5ifly.art")
                    || low.equals("music.zoolon.com.cn");
            return hostMatch && (path.startsWith("/api/") || path.startsWith("/artwork/"));
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isMediaServerStreamUrl(Context context, String rawUrl) {
        return rawUrl != null && rawUrl.contains("/api/stream/") && isMediaServerUrl(context, rawUrl);
    }

    static String authHeaderForUrl(Context context, String rawUrl) {
        if (!isMediaServerUrl(context, rawUrl)) return null;
        String tok = context != null ? token(context) : cachedToken;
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
        String configured = !PlayerAccount.ORIGIN.isEmpty() ? PlayerAccount.ORIGIN : DEFAULT_ORIGIN;
        try {
            String clean = normalizeOrigin(configured);
            URI u = URI.create(clean);
            if (u.getHost() != null) activeCustomHost = u.getHost().toLowerCase(Locale.ROOT);
            cachedOrigin = clean;
            if (context != null) token(context);
            return clean;
        } catch (Exception ignored) {
            activeCustomHost = "stream.5ifly.art";
            cachedOrigin = DEFAULT_ORIGIN;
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
                || low.equals(activeCustomHost);
    }

    static int streamQuality(Context context) {
        int q = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_STREAM_QUALITY, 3);
        return (q == 3 || q == 0 || q == 1) ? q : 3;
    }

    static void setStreamQuality(Context context, int q) {
        int clean = (q == 3 || q == 0 || q == 1) ? q : 3;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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

    /**
     * Resolves a media server stream URL while safely handling OpenList / WebDAV HTTP 302 redirects:
     * - Sends Authorization: Bearer ONLY to the media server (never leaked to 115 / AliyunOSS CDNs!)
     * - When the media server returns 302 Location, hands the direct cloud-CDN URL to ExoPlayer with
     *   zero auth header and browser UA so all audio bytes + seeks bypass the VPS completely.
     */
    static ResolvedStream resolvePlaybackStream(Context context, String rawUrl) throws IOException {
        return resolvePlaybackStream(context, rawUrl, false);
    }

    static ResolvedStream resolvePlaybackStream(Context context, String rawUrl, boolean forDownload) throws IOException {
        String streamUrl = resolveStreamUrl(context, rawUrl);
        if (forDownload) {
            if (!streamUrl.contains("raw=1")) streamUrl += (streamUrl.contains("?") ? "&raw=1" : "?raw=1");
            if (!streamUrl.contains("download=1")) streamUrl += "&download=1";
        }
        String auth = authHeaderForUrl(context, streamUrl);
        String ua = browserUserAgent();
        Request.Builder rb = new Request.Builder()
                .url(streamUrl)
                .header("User-Agent", ua)
                .header("Range", "bytes=0-1");
        if (auth != null && !auth.isEmpty()) {
            rb.header("Authorization", auth);
        }
        rb.header("X-Client-ID", clientId(context));

        try (Response resp = HTTP_NO_REDIRECT.newCall(rb.build()).execute()) {
            int code = resp.code();
            if (code == 401) {
                throw new AuthRequiredException("播放器账号登录已失效，请在「设置」重新登录");
            }
            if (code == 403) {
                SharedPreferences.Editor ed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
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
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = resp.header("Location");
                if (loc != null && !loc.trim().isEmpty()) {
                    String directUrl = loc.trim();
                    if (directUrl.startsWith("/")) {
                        directUrl = origin(context) + directUrl;
                    }
                    return new ResolvedStream(directUrl, null, ua, true);
                }
            }
            if (code >= 400) {
                throw new IOException("媒体服务返回 HTTP " + code);
            }
            return new ResolvedStream(streamUrl, auth, ua, false);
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
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_PERMS_LOADED, true)
                        .putBoolean(KEY_ALLOW_CLOUD_LIBRARY, false)
                        .putBoolean(KEY_ACTIVE, false)
                        .apply();
                throw new IOException("当前账号未获云端媒体授权，请联系管理员在云端开启");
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
            if (u.getHost() != null) activeCustomHost = u.getHost().toLowerCase(Locale.ROOT);
            cachedOrigin = cleanOrigin;
            cachedToken = key;
            SharedPreferences.Editor loginEd = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
        cachedToken = "";
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
            new Thread(() -> {
                try {
                    Request req = new Request.Builder()
                            .url(oldOrigin + "/account/logout")
                            .header("Authorization", "Bearer " + oldTok)
                            .post(RequestBody.create("{}", JSON_TYPE))
                            .build();
                    try (Response ignored = HTTP.newCall(req).execute()) {}
                } catch (Exception ignored) {}
            }, "media-server-logout").start();
        }
    }

    static boolean isActive(Context context) {
        return isCloudAuthorized(context)
                && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ACTIVE, false);
    }

    static void setActive(Context context, boolean active) {
        origin(context); // refresh activeCustomHost
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ACTIVE, active)
                .apply();
    }

    static int standardSourcesCount(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_STD_SOURCES, 0);
    }

    static int classicalSourcesCount(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_CLS_SOURCES, 0);
    }

    static boolean isSyncing() {
        return syncing.get();
    }

    static String statusMessage() {
        return syncStatusMessage;
    }

    static String lastError() {
        return lastSyncError;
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
        ui.localPlaylist = null;
        ui.localGroup = null;
        ui.localSmart = null;
        ui.localFolder = "";
        if (ui.localTab == LibraryScreens.FOLDER_TAB && toCloudMedia) {
            ui.localTab = 1; // Land cleanly on Albums tab when switching from local folder tree
        }
        ui.classicalScreens.resetDetail();
        ui.toast(toCloudMedia ? "已切换至云端曲库" : "已切换至本机曲库");
        if (toCloudMedia) {
            autoSyncedOrigin = origin(ui);
            syncWithUi(ui, false);
        } else {
            ui.render();
        }
    }

    @UnstableApi
    static void syncWithUi(MainActivity ui, boolean forceFull) {
        if (ui.playback == null || ui.playback.mediaServerLibrary == null) {
            ui.render();
            return;
        }
        if (!syncing.compareAndSet(false, true)) {
            ui.render();
            return;
        }
        autoSyncedOrigin = origin(ui);
        lastSyncError = "";
        syncStatusMessage = "正在同步媒体服务 (" + hostLabel(ui) + ")…";
        ui.render();

        final Context appCtx = ui.getApplicationContext();
        final LocalLibrary target = ui.playback.mediaServerLibrary;
        ui.worker.submit(() -> {
            try {
                int syncedCount = performSync(appCtx, target, forceFull);
                // Pre-warm popular albums & 4D classical catalogue off the UI thread so render() takes <5ms!
                target.popularSize();
                target.cachedPopularGroups(1);
                if (ui.classicalScreens != null) {
                    ui.classicalScreens.catalogue(target);
                }
                syncing.set(false);
                syncStatusMessage = "";
                lastSyncError = "";
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    if (forceFull && syncedCount >= 0) {
                        ui.toast("媒体服务已同步 · 共 " + target.size() + " 首曲目");
                    }
                    ui.render();
                });
            } catch (AuthRequiredException authErr) {
                syncing.set(false);
                syncStatusMessage = "";
                lastSyncError = authErr.getMessage() != null ? authErr.getMessage() : "请登录流媒体独立账号";
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    ui.toast(lastSyncError);
                    ui.render();
                    showSettingsDialog(ui);
                });
            } catch (Exception err) {
                syncing.set(false);
                syncStatusMessage = "";
                lastSyncError = err.getMessage() != null ? err.getMessage() : "连接媒体服务失败";
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    ui.toast("媒体服务同步失败：" + lastSyncError);
                    ui.render();
                });
            }
        });
    }

    private static final Object ON_DEMAND_SYNC_LOCK = new Object();
    private static long lastOnDemandSyncMs = 0L;

    /**
     * A remote controller asked for a cloud song this device has not synced yet (the library
     * grew on the server). Pull the incremental changes once; callers then look the song up
     * again. Several misses in a row share one sync.
     */
    static void syncForMissingTrack(Context context, LocalLibrary target) throws Exception {
        synchronized (ON_DEMAND_SYNC_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (lastOnDemandSyncMs != 0L && now - lastOnDemandSyncMs < 5000L) return;
            performSync(context, target, false);
            lastOnDemandSyncMs = SystemClock.elapsedRealtime();
        }
    }

    static int performSync(Context context, LocalLibrary target, boolean forceFull) throws Exception {
        refreshPermissions(context);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String base = origin(context);
        String tok = token(context);
        String knownRev = (!forceFull && target.size() > 0) ? prefs.getString(KEY_SYNCED_REV, "") : "";
        String url = base + "/api/mobile-library" + (knownRev.isEmpty() ? "" : "?rev=" + Uri.encode(knownRev));

        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context));
        if (!tok.isEmpty()) {
            rb.header("Authorization", "Bearer " + tok);
        }

        String bodyText;
        try (Response response = HTTP.newCall(rb.build()).execute()) {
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
            bodyText = response.body().string();
        }

        JSONObject root = new JSONObject(bodyText);
        int stdSrc = root.optInt("standardSources", 0);
        int clsSrc = root.optInt("classicalSources", 0);
        String rev = root.optString("revision", "");
        if (root.optBoolean("upToDate", false) && target.size() > 0) {
            prefs.edit().putInt(KEY_STD_SOURCES, stdSrc).putInt(KEY_CLS_SOURCES, clsSrc).apply();
            return 0;
        }

        JSONArray arr = root.optJSONArray("tracks");
        List<TidalClient.Track> loaded = new ArrayList<>(arr == null ? 0 : arr.length());
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                long id = item.getLong("id");
                String title = item.optString("title", "未知曲目");
                String artistName = item.optString("artist", "");
                String albumTitle = item.optString("album", "");
                String coverPath = item.optString("cover", "");
                String fullCover = coverPath.startsWith("http") ? coverPath
                        : (coverPath.isEmpty() ? "" : base + (coverPath.startsWith("/") ? coverPath : "/" + coverPath));
                String codec = item.optString("codec", "FLAC");

                JSONObject payload = new JSONObject();
                payload.put("id", id);
                payload.put("title", title);
                payload.put("artist", new JSONObject().put("name", artistName));
                JSONObject albumObj = new JSONObject().put("title", albumTitle);
                if (!fullCover.isEmpty()) albumObj.put("cover", fullCover);
                payload.put("album", albumObj);
                payload.put("webdav_url", base + "/api/stream/" + id);
                payload.put("file_name", title + "." + codec.toLowerCase(Locale.ROOT));
                payload.put("duration", item.optInt("duration", 0));
                payload.put("lossless", item.optBoolean("lossless", true));
                payload.put("classical", item.optBoolean("classical", false));
                payload.put("codec", codec);

                if (item.has("album_artist")) payload.put("album_artist", item.optString("album_artist"));
                if (item.has("genre")) payload.put("genre", item.optString("genre"));
                if (item.has("country")) payload.put("country", item.optString("country"));
                if (item.has("year")) payload.put("year", item.optString("year"));
                if (item.has("track_number")) payload.put("track_number", item.optString("track_number"));
                if (item.has("disc_number")) payload.put("disc_number", item.optString("disc_number"));
                if (item.optInt("sampleRate", 0) > 0) payload.put("sampleRate", item.optInt("sampleRate"));
                if (item.optInt("bitDepth", 0) > 0) payload.put("bitDepth", item.optInt("bitDepth"));
                if (item.optInt("bitrate", 0) > 0) payload.put("bitrate", item.optInt("bitrate"));
                if (item.optBoolean("hasLyrics", false)) {
                    payload.put("lrc_url", base + "/api/lyrics/" + id + ".lrc");
                }
                for (String k : new String[]{"composer", "work", "part", "conductor", "ensemble", "disc_subtitle"}) {
                    if (item.has(k)) payload.put(k, item.optString(k));
                }
                loaded.add(new TidalClient.Track(payload));
            }
        }

        Map<String, List<Long>> playlists = new LinkedHashMap<>();
        JSONObject plObj = root.optJSONObject("playlists");
        if (plObj != null) {
            Iterator<String> keys = plObj.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                JSONArray ids = plObj.optJSONArray(name);
                if (ids == null) continue;
                List<Long> idList = new ArrayList<>(ids.length());
                for (int i = 0; i < ids.length(); i++) idList.add(ids.optLong(i));
                playlists.put(name, idList);
            }
        }

        target.replaceMediaServerSnapshot(loaded, playlists);
        prefs.edit()
                .putString(KEY_SYNCED_REV, rev)
                .putInt(KEY_STD_SOURCES, stdSrc)
                .putInt(KEY_CLS_SOURCES, clsSrc)
                .apply();
        try {
            syncProfileInternal(context, target, null);
        } catch (Exception ignored) {}
        return loaded.size();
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

    /** Slim global status bar shown directly under the app header only while Cloud mode is active. */
    @UnstableApi
    static LinearLayout globalCloudStrip(MainActivity ui) {
        if (!isActive(ui)) return null;
        LinearLayout wrap = ui.column();
        wrap.setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(6));

        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SURFACE);
        bg.setCornerRadius(ui.dp(10));
        bg.setStroke(ui.dp(1), RAISED);
        strip.setBackground(bg);
        strip.setPadding(ui.dp(10), ui.dp(3), ui.dp(4), ui.dp(3));

        String label;
        int color;
        String user = username(ui);
        boolean authed = isLoggedIn(ui);
        if (isSyncing()) {
            label = statusMessage().isEmpty() ? "正在同步云端曲库…" : statusMessage();
            color = ACCENT;
        } else if (!authed) {
            label = "未登录 · 点此登录 " + hostLabel(ui);
            color = GOLD;
        } else if (!lastError().isEmpty()) {
            label = "连接异常 · " + lastError();
            color = GOLD;
        } else {
            label = "☁️ " + (user.isEmpty() ? "" : (user + " · ")) + hostLabel(ui);
            color = GOLD;
        }
        TextView hostText = ui.single(label, 12, color, false);
        strip.addView(hostText, new LinearLayout.LayoutParams(0, -2, 1));

        Button qBtn = ui.action(qualityShortLabel(streamQuality(ui)), "切换云端传输音质档位", () -> showQualityDialog(ui));
        qBtn.setTextSize(12);
        Button eqBtn = ui.action(AudioPeq.shortLabel(ui), "10 段参数均衡器 (PEQ)", () -> AudioPeq.showDialog(ui));
        eqBtn.setTextSize(12);
        strip.addView(qBtn);
        strip.addView(eqBtn);
        wrap.addView(strip);

        // Auto-sync at most once per origin when signed in and cache is empty
        String curOrigin = origin(ui);
        if (authed && ui.playback != null && ui.playback.mediaServerLibrary != null
                && ui.playback.mediaServerLibrary.isReady()
                && ui.playback.mediaServerLibrary.size() == 0
                && !isSyncing() && lastError().isEmpty()
                && !curOrigin.equals(autoSyncedOrigin)) {
            autoSyncedOrigin = curOrigin;
            ui.handler.post(() -> syncWithUi(ui, false));
        }
        return wrap;
    }

    @UnstableApi
    static void showHandoffDialog(MainActivity ui) {
        CloudOfflineCache.Stats cacheStats = CloudOfflineCache.totalCacheStats(ui);
        String cacheItem = "云端离线缓存中心（已缓存 " + cacheStats.cachedCount + " 首 · "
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

    static void recordCloudPlayAsync(Context context, TidalClient.Track track) {
        if (context == null || track == null || track.id >= 0 || !isLoggedIn(context)) return;
        Context appCtx = context.getApplicationContext();
        String dev = android.os.Build.MODEL != null && !android.os.Build.MODEL.isEmpty()
                ? android.os.Build.MODEL : "Android 播放器";
        BG_SYNC.submit(() -> {
            try {
                postControl(appCtx, new JSONObject()
                        .put("op", "listening-stats")
                        .put("action", "record")
                        .put("trackId", track.id)
                        .put("playedMs", track.payload != null ? Math.max(0L, track.payload.optLong("duration", 0L) * 1000L) : 0L)
                        .put("device", dev));
            } catch (Exception ignored) {}
        });
    }

    static void pushFavoriteToggleAsync(Context context, long trackId, boolean liked) {
        if (context == null || trackId >= 0 || !isLoggedIn(context)) return;
        Context appCtx = context.getApplicationContext();
        BG_SYNC.submit(() -> {
            try {
                JSONArray arr = new JSONArray().put(trackId);
                JSONObject req = new JSONObject().put("op", "profile-sync");
                req.put(liked ? "favoritesAdd" : "favoritesRemove", arr);
                postControl(appCtx, req);
            } catch (Exception ignored) {}
        });
    }

    private static JSONObject syncProfileInternal(Context context, LocalLibrary cloudLib, List<TidalClient.Track> recentHistory)
            throws Exception {
        Map<String, List<Long>> snap = cloudLib.snapshotPlaylists();
        JSONArray favAdd = new JSONArray();
        List<Long> likes = snap.get("我喜欢的");
        if (likes != null) {
            for (Long id : likes) if (id != null && id < 0) favAdd.put(id);
        }
        JSONObject plObj = new JSONObject();
        for (Map.Entry<String, List<Long>> e : snap.entrySet()) {
            if ("我喜欢的".equals(e.getKey())) continue;
            JSONArray ids = new JSONArray();
            for (Long id : e.getValue()) if (id != null && id < 0) ids.put(id);
            plObj.put(e.getKey(), ids);
        }
        JSONArray histArr = new JSONArray();
        if (recentHistory != null) {
            long nowSec = System.currentTimeMillis() / 1000L;
            for (int i = 0; i < Math.min(30, recentHistory.size()); i++) {
                TidalClient.Track t = recentHistory.get(i);
                if (t != null && t.id < 0) {
                    histArr.put(new JSONObject()
                            .put("trackId", t.id)
                            .put("playedMs", t.payload != null ? Math.max(0L, t.payload.optLong("duration", 0L) * 1000L) : 0L)
                            .put("playedAt", nowSec - i * 180L));
                }
            }
        }
        String dev = android.os.Build.MODEL != null && !android.os.Build.MODEL.isEmpty()
                ? android.os.Build.MODEL : "Android 播放器";
        JSONObject req = new JSONObject()
                .put("op", "profile-sync")
                .put("favoritesAdd", favAdd)
                .put("playlists", plObj)
                .put("history", histArr)
                .put("device", dev);
        JSONObject res = postControl(context, req);

        List<Long> mergedFavs = new ArrayList<>();
        JSONArray rf = res.optJSONArray("favorites");
        if (rf != null) {
            for (int i = 0; i < rf.length(); i++) mergedFavs.add(rf.optLong(i));
        }
        Map<String, List<Long>> mergedPls = new LinkedHashMap<>();
        JSONObject rpl = res.optJSONObject("playlists");
        if (rpl != null) {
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
        }
        cloudLib.mergeSyncedProfile(mergedFavs, mergedPls);
        return res;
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
        List<TidalClient.Track> histCopy = new ArrayList<>(ui.playback.history);
        ui.toast("正在双向同步收藏、歌单与播放记录…");
        ui.worker.submit(() -> {
            try {
                JSONObject res = syncProfileInternal(appCtx, cloudLib, histCopy);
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
        Context appCtx = ui.getApplicationContext();
        CloudOfflineCache.Stats total = CloudOfflineCache.totalCacheStats(appCtx);
        LocalLibrary cloudLib = ui.playback != null ? ui.playback.mediaServerLibrary : null;
        List<CloudOfflineCache.CachedAlbumInfo> albums = CloudOfflineCache.listCachedAlbums(appCtx, cloudLib);

        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        LinearLayout root = new LinearLayout(ui);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(16);
        root.setPadding(pad, ui.dp(10), pad, ui.dp(8));
        scroll.addView(root);

        TextView summary = new TextView(ui);
        summary.setText("已离线缓存 " + total.cachedCount + " 首无损曲目 · 占用 "
                + android.text.format.Formatter.formatShortFileSize(ui, total.bytes)
                + " · 空间上限：" + CloudOfflineCache.maxBytesLabel(appCtx));
        summary.setTextSize(13);
        summary.setPadding(0, 0, 0, ui.dp(8));
        root.addView(summary);

        android.widget.CheckBox wifiCb = new android.widget.CheckBox(ui);
        wifiCb.setText("仅在 Wi-Fi 下执行离线缓存下载");
        wifiCb.setChecked(CloudOfflineCache.wifiOnly(appCtx));
        wifiCb.setOnCheckedChangeListener((b, chk) -> CloudOfflineCache.setWifiOnly(appCtx, chk));
        root.addView(wifiCb);

        android.widget.Button quotaBtn = new android.widget.Button(ui);
        quotaBtn.setText("调整离线缓存上限（当前：" + CloudOfflineCache.maxBytesLabel(appCtx) + "）");
        quotaBtn.setOnClickListener(v -> {
            final long GB = 1024L * 1024L * 1024L;
            final long[] vals = new long[]{GB, 4 * GB, 8 * GB, 16 * GB, 0L};
            final String[] labels = new String[]{"1 GB", "4 GB", "8 GB", "16 GB", "不限制"};
            new AlertDialog.Builder(ui)
                    .setTitle("离线缓存空间上限（超出自动按最久未播清理）")
                    .setItems(labels, (d, idx) -> {
                        CloudOfflineCache.setMaxBytes(appCtx, vals[idx]);
                        ui.toast("已将离线缓存上限设为 " + labels[idx]);
                        quotaBtn.setText("调整离线缓存上限（当前：" + labels[idx] + "）");
                    })
                    .show();
        });
        root.addView(quotaBtn);

        if (albums.isEmpty()) {
            TextView empty = new TextView(ui);
            empty.setText("\n暂无已缓存的云端专辑。进入任意云端专辑页点击「离线缓存」即可下载无损副本。");
            empty.setTextSize(12.5f);
            root.addView(empty);
        } else {
            TextView hdr = new TextView(ui);
            hdr.setText("\n已离线专辑（" + albums.size() + " 张，无网可直接点播）：");
            hdr.setTextSize(13);
            hdr.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            root.addView(hdr);

            for (CloudOfflineCache.CachedAlbumInfo alb : albums) {
                LinearLayout row = new LinearLayout(ui);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, ui.dp(6), 0, ui.dp(6));

                LinearLayout info = new LinearLayout(ui);
                info.setOrientation(LinearLayout.VERTICAL);
                TextView t1 = new TextView(ui);
                t1.setText(alb.album);
                t1.setTextSize(13.5f);
                t1.setMaxLines(1);
                TextView t2 = new TextView(ui);
                t2.setText((alb.artist.isEmpty() ? "" : alb.artist + " · ")
                        + alb.tracks.size() + " 首 · "
                        + android.text.format.Formatter.formatShortFileSize(ui, alb.bytes));
                t2.setTextSize(11.5f);
                info.addView(t1);
                info.addView(t2);
                row.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

                android.widget.Button playBtn = new android.widget.Button(ui);
                playBtn.setText("播");
                playBtn.setMinimumWidth(0);
                playBtn.setMinWidth(ui.dp(44));
                playBtn.setOnClickListener(v -> {
                    if (ui.playback != null && !alb.tracks.isEmpty()) {
                        ui.playback.replaceQueue(alb.tracks, 0, false, 0L);
                        ui.toast("离线无损播放：" + alb.album);
                        ui.open(Page.PLAYER);
                    }
                });
                android.widget.Button delBtn = new android.widget.Button(ui);
                delBtn.setText("删");
                delBtn.setMinimumWidth(0);
                delBtn.setMinWidth(ui.dp(44));
                delBtn.setOnClickListener(v -> {
                    int n = CloudOfflineCache.removeTracks(appCtx, alb.tracks);
                    ui.toast("已清除「" + alb.album + "」的 " + n + " 首离线缓存");
                    root.removeView(row);
                    ui.render();
                });
                row.addView(playBtn);
                row.addView(delBtn);
                root.addView(row);
            }
        }

        AlertDialog.Builder dlg = new AlertDialog.Builder(ui)
                .setTitle("离线缓存管理中心")
                .setView(scroll)
                .setNegativeButton("关闭", null);
        if (total.cachedCount > 0) {
            dlg.setPositiveButton("清空全部离线缓存", (d, w) -> {
                int n = CloudOfflineCache.clearAll(appCtx);
                ui.toast("已清空 " + n + " 首离线缓存");
                ui.render();
            });
        }
        dlg.show();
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

    static JSONObject postControl(Context context, JSONObject body) throws Exception {
        String base = origin(context);
        String tok = token(context);
        Request.Builder rb = new Request.Builder()
                .url(base + "/api/control")
                .header("Accept", "application/json")
                .header("X-Client-ID", clientId(context))
                .post(okhttp3.RequestBody.create(body.toString(), okhttp3.MediaType.parse("application/json; charset=utf-8")));
        if (!tok.isEmpty()) rb.header("Authorization", "Bearer " + tok);
        try (Response resp = HTTP.newCall(rb.build()).execute()) {
            String raw = resp.body() != null ? resp.body().string() : "{}";
            JSONObject obj = new JSONObject(raw.isEmpty() ? "{}" : raw);
            if (!resp.isSuccessful()) {
                throw new IOException(obj.optString("error", "HTTP " + resp.code()));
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
}
