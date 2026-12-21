package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import org.json.JSONObject;

@UnstableApi
final class ServerPicker {
    private final MainActivity ui;

    ServerPicker(MainActivity ui) { this.ui = ui; }

    void show() {
        LinearLayout list = ui.column();
        list.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        scroll.addView(list);
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("媒体服务器")
                .setView(scroll).setNegativeButton("关闭", null)
                .setPositiveButton("添加服务器", (d,w) -> edit(null, "")).create();
        for (Map.Entry<String,String> entry : ServerProfiles.list(ui).entrySet()) {
            String url = entry.getKey(), label = entry.getValue();
            boolean active = url.equals(ServerProfiles.origin());
            String account = ui.getSharedPreferences("tidal", 0)
                    .getString("player_account" + ServerProfiles.suffix(url), "");
            TextView row = new TextView(ui);
            row.setTextSize(16);
            row.setPadding(0, ui.dp(14), 0, ui.dp(14));
            String title = (active ? "✓ " : "") + label + "  ·  " + (account.isEmpty() ? "未登录" : account)
                    + "\n" + url + "   ";
            row.setText(title + "检测中…");
            row.setOnClickListener(v -> {
                dialog.dismiss();
                if (!active) confirm(url, label);
                else if (account.isEmpty()) ui.settingsScreens.playerAccountLogin();
                else ui.open(Page.SETTINGS);
            });
            row.setOnLongClickListener(v -> { dialog.dismiss(); edit(url, label); return true; });
            list.addView(row);
            ui.worker.submit(() -> {
                boolean online = reachable(url);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) row.setText(title + (online ? "在线" : "未连接"));
                });
            });
        }
        dialog.setMessage("点按切换或登录，长按管理服务器。");
        dialog.show();
    }

    static boolean reachable(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection)new URL(url + "/health").openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(3500);
            c.setReadTimeout(3500);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return false;
            try (java.io.InputStream in = c.getInputStream()) {
                return new JSONObject(TidalClient.readText(in, 4096)).optBoolean("ok");
            }
        } catch (Exception e) { return false; }
        finally { if (c != null) c.disconnect(); }
    }

    private void edit(String old, String label) {
        LinearLayout form = ui.column();
        form.setPadding(ui.dp(20),0,ui.dp(20),0);
        EditText name = new EditText(ui), address = new EditText(ui);
        name.setHint("名称"); name.setText(label); name.setSingleLine();
        address.setHint("https://music.example.com"); address.setText(old); address.setSingleLine();
        boolean fixed = ServerProfiles.STREAM.equals(old) || ServerProfiles.HOME.equals(old);
        boolean current = ServerProfiles.origin().equals(old);
        address.setEnabled(!fixed && !current);
        form.addView(name); form.addView(address);
        AlertDialog.Builder builder = new AlertDialog.Builder(ui).setTitle(old == null ? "添加媒体服务器" : "管理媒体服务器")
                .setView(form).setPositiveButton("保存", null).setNegativeButton("取消",null);
        if (old != null && !fixed && !current) builder.setNeutralButton("移除", (d,w) ->
            new AlertDialog.Builder(ui).setMessage("移除 " + label + " 并清除本机登录信息？离线文件会保留。")
                .setPositiveButton("移除",(dd,ww) -> { remove(old); show(); }).setNegativeButton("取消",null).show());
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = name.getText().toString().trim();
            if (text.isEmpty() || text.length()>32) { name.setError("请输入 1 至 32 个字符"); return; }
            try {
                String url = fixed || current ? old : ServerProfiles.normalize(address.getText().toString());
                if (!url.equals(old) && ServerProfiles.list(ui).containsKey(url)) {
                    address.setError("该服务器已存在"); return;
                }
                if (old != null && !old.equals(url)) remove(old);
                ServerProfiles.prefs(ui).edit().putString("name:"+url, text).apply();
                dialog.dismiss();
                ui.render();
                show();
            } catch (IllegalArgumentException invalid) { address.setError("请输入有效的 HTTPS 根地址"); }
        });
    }

    private void remove(String url) {
        String suf = ServerProfiles.suffix(url);
        ServerProfiles.prefs(ui).edit().remove("name:"+url).apply();
        android.content.SharedPreferences.Editor e = ui.getSharedPreferences("tidal",0).edit();
        for (String key : new String[]{
                "player_account","relay_key","relay_id","relay_origin","session",
                "session_from_desktop","netease_session","queue","queueIndex","position",
                "queueRevision","history","resume_points"})
            e.remove(key + suf);
        e.apply();
        ui.getSharedPreferences(QobuzClient.PREFS + suf, 0).edit().clear().apply();
        ui.getSharedPreferences("audio_peq_v1" + suf, 0).edit().clear().apply();
        java.io.File filesDir = ui.getFilesDir();
        for (String name : new String[]{
                "media_server" + suf + ".db",
                "media_server" + suf + ".db-wal",
                "media_server" + suf + ".db-shm",
                "media_server" + suf + ".json",
                "playback_queue" + suf + ".json"}) {
            java.io.File f = new java.io.File(filesDir, name);
            if (f.exists()) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }
    }

    private void confirm(String url, String label) {
        String warning = url.startsWith("http://")
                ? "\n\nHome 使用未加密的 HTTP，仅限可信局域网。外网访问请添加 HTTPS 地址。" : "";
        new AlertDialog.Builder(ui).setTitle("切换到 " + label + "？")
                .setMessage(url + "\n\n将暂停播放并切换曲库。各服务器单独保存登录状态、曲库和播放队列。" + warning)
                .setNegativeButton("取消",null).setPositiveButton("切换", (d,w) -> switchTo(url)).show();
    }

    void switchTo(String url) {
        if (ui.playback == null) { ui.toast("播放服务尚未就绪"); return; }
        if (ServerProfiles.origin().equals(url) || !ServerProfiles.list(ui).containsKey(url)) return;
        if (DownloadTasks.get(ui).hasActive() || CloudOfflineCache.isBusy()) {
            ui.toast("请等待下载结束后再切换"); return;
        }
        MediaServerClient.State old = MediaServerClient.state();
        if (old.leaving) return;
        if (old.syncing.get() && old.manual) {
            ui.toast("请等待手动曲库同步结束后再切换"); return;
        }
        old.leave();
        ServerProfiles.current().audioCache.clear();
        CloudOfflineCache.cancelPrefetch();
        ui.playback.prepareServerSwitch();
        ui.startActivity(new Intent(ui, ServerSwitchActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(ServerSwitchActivity.TARGET, url));
    }
}
