package com.tidalgui.player;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** The phone only pairs and checks its current server. Library IDs never cross servers here. */
final class PersonalSync {
    enum Action { STATUS, ISSUE, LINK, SYNC, UNLINK }
    // Never forward a pairing code or repeat a non-idempotent POST following a redirect.
    static final OkHttpClient HTTP = MediaServerClient.HTTP.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .readTimeout(60, TimeUnit.SECONDS).callTimeout(65, TimeUnit.SECONDS).build();
    final boolean linked, home, canIssue, canLink;
    final long lastSync, expiresAt;
    final int pending;
    final String cloudOrigin, error, code;

    PersonalSync(JSONObject data, String account, Action action) throws Exception {
        if (account.isEmpty() || !account.equals(data.getString("username")) || !data.optBoolean("ok", true))
            throw new IOException("未确认当前账号");
        linked = data.getBoolean("linked");
        String role = data.getString("role");
        home = "home".equals(role);
        if (linked ? !home && !"cloud".equals(role) : !"unlinked".equals(role))
            throw new IOException("无法识别绑定状态");
        canIssue = !linked && data.optBoolean("canIssue", true);
        canLink = !linked && data.optBoolean("canLink", true);
        cloudOrigin = data.optString("cloudOrigin");
        lastSync = Math.max(0, data.optLong("lastSync"));
        pending = Math.max(0, data.optInt("pending"));
        error = data.optString("error").trim();
        code = action == Action.ISSUE ? normalize(data.optString("code")) : "";
        expiresAt = code.isEmpty() ? 0 : data.optLong("expiresAt");
        if (action == Action.ISSUE && (linked || code.isEmpty() || expiresAt <= 0)
                || action == Action.LINK && (!linked || !home)
                || action == Action.UNLINK && linked) throw new IOException("绑定状态未确认");
    }

    static String normalize(String raw) {
        if (raw == null || raw.length() > 64) return "";
        String code = raw.replaceAll("[-\\s]", "");
        return code.matches("[a-zA-Z0-9]{12}") ? code.toUpperCase(Locale.ROOT) : "";
    }

    static Request request(String origin, String account, String token, Action action, String raw) throws Exception {
        if (token.isEmpty() || account.isEmpty() || !ServerProfiles.normalize(origin).equals(origin))
            throw new IOException("请重新登录当前服务器");
        JSONObject body = new JSONObject().put("action", action.name().toLowerCase(Locale.ROOT))
                .put("expectedUsername", account);
        if (action == Action.LINK) {
            String code = normalize(raw);
            if (code.isEmpty()) throw new IOException("请输入 12 位配对码");
            body.put("code", code);
        }
        return new Request.Builder().url(origin + "/account/personal-sync")
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .post(RequestBody.create(body.toString(), MediaType.get("application/json; charset=utf-8")))
                .build();
    }

    static PersonalSync execute(Request request, String user, Action action) throws Exception {
        try (Response response = HTTP.newCall(request).execute()) {
            if (!response.isSuccessful())
                throw new MediaServerClient.ControlFailure(response.code(), "跨服同步请求失败");
            if (response.body() == null || response.body().source().request(64 * 1024))
                throw new IOException("同步响应异常");
            return new PersonalSync(new JSONObject(response.body().string()), user, action);
        }
    }

    static String problem(Action action, int status) {
        if (status == 404 || status == 405) return "当前服务器不支持跨服同步，请将 Home 和云端都更新到 0.8.6 或更高版本。";
        if (status == 409 && action == Action.LINK)
            return "请确认云端已升级到 0.8.6 或更高版本，且账号未绑定其他服务器。请刷新后重试。";
        if (status == 409) return "可能正在同步，或绑定状态已变化。请稍后刷新。";
        if (status == 429) return "操作过于频繁，请稍后再试。";
        if (action == Action.LINK && (status == 400 || status == 401 || status == 403 || status == 410))
            return "请核对两端的账号名和配对码。配对码限用一次，过期后需在云端重新生成。";
        if (status == 401 || status == 403) return "请重新登录，确认账号已获曲库授权。";
        return "暂时无法确认结果，请检查网络和两端服务后刷新状态。";
    }
}
