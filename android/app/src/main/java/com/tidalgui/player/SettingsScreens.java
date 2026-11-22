package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.io.IOException;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** Part of {@link MainActivity}: SettingsScreens. */
@UnstableApi
final class SettingsScreens {
    final MainActivity ui;

    SettingsScreens(MainActivity ui) {
        this.ui = ui;
    }

    boolean updateBusy;
    String updateMessage = "";

    void tidalSettings() {
        ui.section("账号状态");
        ui.empty(ui.playback != null && ui.playback.client != null ? "已登录" : "尚未登录",
                ui.playback != null && !ui.playback.error.isEmpty() ? ui.playback.error : "用设备链接在 TIDAL 网页完成授权，无需 PC");
        ui.content.addView(ui.toolbar(ui.withIcon(ui.primary(ui.playback != null && ui.playback.client != null ? "重新登录" : "设备链接登录",
                ui.loginFlow::login), "user", BG)));
        ui.section("其他方式");
        ui.content.addView(ui.menuRow("浏览器登录", "浏览器登录", ui.loginFlow::startBrowserLogin));
        ui.content.addView(ui.menuRow("设备授权配置", "设备授权配置", ui.loginFlow::configureTidalDevice));
        ui.content.addView(ui.menuRow("导入已有会话", "导入已有会话", ui.importExport::pickSession));
        if (ui.playback != null && ui.playback.client == null && ui.playback.relay != null) {
            ui.content.addView(ui.menuRow("同步 PC 登录", "同步 PC 登录", () -> {
                ui.playback.enableDesktopSessionSync();
                ui.toast("等待 PC 同步 TIDAL 登录");
            }));
        }
        if (ui.playback != null && ui.playback.client != null) {
            ui.content.addView(ui.menuRow("退出账号", "退出账号", () -> new AlertDialog.Builder(ui)
                    .setTitle("退出 TIDAL 账号？").setNegativeButton("取消", null)
                    .setPositiveButton("退出", (dialog, which) -> {
                        ui.loginFlow.cancelLogin();
                        ui.playback.signOutFromUi();
                        ui.importExport.clearFavorites();
                        ui.render();
                    }).show()));
        }
    }

    /** 纯本地模式的开关，放在设置最上面。 */
    void pureLocalPanel() {
        boolean pure = PureLocal.on(ui);
        LinearLayout box = ui.panel("纯本地模式", pure
                ? "已开启 · 只播放本机的音乐，不使用网络。登录、下载记录和设置都保留。"
                : "只播放本机的音乐，不使用网络：隐藏 TIDAL、网易云和网络存储，不连播放器账号的服务器，"
                + "不用 AI，未完成的下载暂停。关闭后立刻恢复。");
        android.widget.Switch main = new android.widget.Switch(ui);
        main.setText("开启纯本地模式");
        main.setTextColor(INK);
        main.setChecked(pure);
        main.setOnCheckedChangeListener((view, enabled) -> togglePureLocal(enabled));
        box.addView(main, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        android.widget.Switch lan = new android.widget.Switch(ui);
        lan.setText("纯本地模式下保留局域网遥控");
        lan.setTextColor(INK);
        lan.setChecked(PureLocal.lan(ui));
        lan.setOnCheckedChangeListener((view, keep) -> {
            if (ui.playback != null) ui.playback.setPureLocalLan(keep);
            else PureLocal.prefs(ui).edit().putBoolean(PureLocal.LAN, keep).apply();
        });
        box.addView(lan, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        TextView about = ui.text("默认关闭。打开后，同一局域网的电脑或手机仍可遥控本机播放本机的音乐（需已在“局域网遥控”中开启）。",
                13, MUTED, false);
        about.setPadding(0, 0, 0, ui.dp(6));
        box.addView(about);
    }

    /** Turn pure local mode on or off from the settings switch or the home page button. */
    void togglePureLocal(boolean enabled) {
        if (enabled == PureLocal.on(ui)) return;
        if (ui.playback != null) ui.playback.setPureLocal(enabled);
        else PureLocal.set(ui, enabled);
        if (enabled) {
            ui.homeSource = SearchSource.LOCAL;
            ui.switchSearchSource(SearchSource.LOCAL);
        }
        ui.remoteScreens.syncDevices();
        ui.toast(enabled ? "已开启纯本地模式 · 只播放本机音乐" : "已关闭纯本地模式");
        if (!enabled || ui.page == Page.HOME || ui.page == Page.SETTINGS || ui.page == Page.LOCAL) ui.render();
        else ui.navigate(Page.HOME);
    }

    /** Once, when the app opens with no network: offer pure local mode. Never switches by itself. */
    void offerPureLocal() {
        android.content.SharedPreferences prefs = PureLocal.prefs(ui);
        if (PureLocal.on(ui) || prefs.getBoolean(PureLocal.ASKED, false) || online()) return;
        prefs.edit().putBoolean(PureLocal.ASKED, true).apply();
        new AlertDialog.Builder(ui).setTitle("当前没有网络")
                .setMessage("要切换到纯本地模式吗？只播放本机的音乐，界面更精简，也不会在后台尝试联网。"
                        + "\n\n之后可以在首页右上角或 设置 › 纯本地模式 随时开关。这个提示只出现一次。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("切换", (dialog, which) -> togglePureLocal(true)).show();
    }

    private boolean online() {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                ui.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
        if (cm == null) return true;
        android.net.Network network = cm.getActiveNetwork();
        android.net.NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
        return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    void settings() {
        pureLocalPanel();
        // 局域网遥控放在设置页最上面：一眼看到地址，一下开关。
        LinearLayout lan = ui.panel("局域网遥控", lanStatus());
        lanRemoteControls(lan);
        String version = "";
        try {
            version = ui.getPackageManager().getPackageInfo(ui.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
        LinearLayout updates = ui.panel("应用更新", "当前版本 " + version);
        ui.checkUpdateButton = ui.primary("检查更新", this::checkUpdate);
        updates.addView(ui.checkUpdateButton, new LinearLayout.LayoutParams(-2, ui.dp(44)));
        ui.updateStatus = ui.text("", 13, MUTED, false);
        ui.updateStatus.setPadding(0, ui.dp(8), 0, 0);
        ui.updateStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        updates.addView(ui.updateStatus);
        syncUpdateControls();
        Uri directory = MusicDownload.directory(ui);
        LinearLayout download = ui.panel("下载目录", directory == null ? "系统默认下载目录"
                : android.provider.DocumentsContract.getTreeDocumentId(directory));
        download.addView(ui.menuRow("下载管理", "下载管理", () -> ui.open(Page.DOWNLOADS)));
        download.addView(ui.menuRow("同时下载 · " + ui.downloadTasks.parallel() + " 首", "设置同时下载的歌曲数",
                ui.downloadScreens::chooseParallelDownloads));
        download.addView(ui.menuRow("选择下载目录", "选择下载目录", () ->
                ui.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), MainActivity.DOWNLOAD_DIRECTORY)));
        if (directory != null) {
            download.addView(ui.menuRow("恢复默认目录", "恢复默认下载目录", () -> {
                ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).edit().remove(MusicDownload.DIRECTORY).apply();
                ui.render();
            }));
        }
        LinearLayout storage = ui.panel("音乐目录", "添加或重新扫描文件夹。");
        storage.addView(ui.menuRow("管理扫描目录", "管理扫描目录", ui.importExport::chooseFolders));
        LinearLayout connection = ui.panel("设备与连接", "局域网遥控、文件管理和多端后台。");
        connection.addView(ui.menuRow("设备与连接", "设备与连接", () -> ui.open(Page.CONNECTIONS)));
        LinearLayout sound = ui.panel("播放设置", "TIDAL 默认流媒体音质。");
        android.widget.Switch gapless = new android.widget.Switch(ui);
        gapless.setText("无缝播放（本地文件）");
        gapless.setTextColor(INK);
        gapless.setChecked(ui.playback == null || ui.playback.gapless);
        gapless.setOnCheckedChangeListener((view, enabled) -> {
            if (ui.playback != null) ui.playback.setGapless(enabled);
        });
        sound.addView(gapless, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        android.widget.Switch resume = new android.widget.Switch(ui);
        resume.setText("长曲目续播（10 分钟以上的本地歌曲记住播放位置）");
        resume.setTextColor(INK);
        resume.setChecked(ui.playback == null || ui.playback.resumeLong);
        resume.setOnCheckedChangeListener((view, enabled) -> {
            if (ui.playback != null) ui.playback.setResumeLong(enabled);
        });
        sound.addView(resume, new LinearLayout.LayoutParams(-1, ui.dp(56)));
        sound.addView(ui.menuRow("TIDAL 音质 · " + (ui.playback == null ? PlaybackService.QUALITY_NAMES[0]
                : PlaybackService.QUALITY_NAMES[ui.playback.quality]), "选择 TIDAL 播放音质", ui.nowPlaying::chooseTidalQuality));
        sound.addView(ui.menuRow("网易云音质 · " + (ui.playback == null ? "无损" : NeteaseClient.levelName(ui.playback.neteaseLevel)),
                "选择网易云播放音质", ui.nowPlaying::chooseNeteaseQuality));
        ui.aiScreens.settingsPanel();
    }

    void connections() {
        ui.section("播放器账号");
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString("player_account", "");
        if (username.isEmpty()) {
            ui.content.addView(ui.menuRow("登录播放器账号", "登录播放器账号", this::playerAccountLogin));
        } else {
            ui.content.addView(ui.text(username, 17, INK, true));
            ui.relayStatus = ui.text(ui.playback != null && ui.playback.relay != null ? ui.playback.relay.status : "正在连接…",
                    14, MUTED, false);
            ui.content.addView(ui.relayStatus);
            ui.content.addView(ui.menuRow("我的设备", "查看并遥控同一账号的所有设备", () -> ui.open(Page.DEVICES)));
            if (!PlayerAccount.ORIGIN.isEmpty()) {
                ui.content.addView(ui.menuRow("网页遥控", "在浏览器打开多端遥控",
                        () -> ui.loginFlow.openTidalBrowser(Uri.parse(PlayerAccount.ORIGIN))));
            }
            android.widget.Switch lend = new android.widget.Switch(ui);
            lend.setText("允许我的其他设备使用本机的 TIDAL、网易云登录和下载");
            lend.setTextColor(INK);
            lend.setChecked(ui.playback != null && ui.playback.lendTidal);
            lend.setOnCheckedChangeListener((view, enabled) -> {
                if (ui.playback != null) ui.playback.setLendTidal(enabled);
            });
            ui.content.addView(lend);
            ui.content.addView(ui.text("开启后，同一播放器账号的设备遥控本机时，可以通过本机的 TIDAL 登录浏览、收藏，"
                    + "读取本机网易云账号的每日推荐和歌单，并在本机下载和管理下载。它们拿不到本机的登录凭据。", 13, MUTED, false));
            ui.content.addView(ui.menuRow("退出播放器账号", "退出播放器账号", this::playerAccountLogout));
        }
        ui.section("局域网遥控");
        boolean remoteEnabled = ui.playback != null && !ui.playback.remoteLink().isEmpty();
        ui.content.addView(ui.text(lanStatus(), 13, MUTED, false));
        lanRemoteControls(ui.content);
        if (remoteEnabled) {
            android.widget.Switch routed = new android.widget.Switch(ui);
            routed.setText("允许其他私有网段");
            routed.setTextColor(INK);
            routed.setChecked(ui.playback.remoteRoutedLan);
            routed.setOnCheckedChangeListener((view, allowed) -> {
                if (ui.playback != null) ui.playback.setRemoteRoutedLan(allowed);
            });
            ui.content.addView(routed);
            ui.content.addView(ui.text("电脑与手机在不同私有网段时，且网络允许互访，可打开此项。", 13, MUTED, false));
        }
        ui.section("远程文件管理");
        android.widget.Switch files = new android.widget.Switch(ui);
        files.setText("允许遥控网页管理音乐文件");
        files.setTextColor(INK);
        files.setEnabled(ui.playback != null && ui.playback.localLibrary.hasFolders());
        files.setChecked(ui.playback != null && ui.playback.remoteFiles);
        files.setOnCheckedChangeListener((view, enabled) -> {
            if (ui.playback != null) ui.playback.setRemoteFiles(enabled);
        });
        ui.content.addView(files);
        ui.content.addView(ui.text("已配对的局域网网页可浏览和上传；登录同一播放器账号的云端网页只能浏览。管理范围仅限已授权的音乐目录。", 13, MUTED, false));
        ui.content.addView(ui.menuRow("管理扫描目录", "管理扫描目录", ui.importExport::chooseFolders));
    }

    void playerAccountLogin() {
        if (ui.playback == null) return;
        LinearLayout fields = ui.column();
        fields.setPadding(ui.dp(24), 0, ui.dp(24), 0);
        EditText username = new EditText(ui);
        username.setHint("用户名");
        username.setSingleLine(true);
        EditText password = new EditText(ui);
        password.setHint("密码");
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSingleLine(true);
        fields.addView(username);
        fields.addView(password);
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("登录播放器账号")
                .setView(fields).setNegativeButton("取消", null).setPositiveButton("登录", null).show();
        Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setOnClickListener(view -> {
            String name = username.getText().toString().trim();
            String pass = password.getText().toString();
            submit.setEnabled(false);
            ui.worker.submit(() -> {
                try {
                    JSONObject account = PlayerAccount.login(name, pass);
                    ui.runOnUiThread(() -> {
                        if (ui.isDestroyed() || ui.playback == null || !dialog.isShowing()) return;
                        try {
                            ui.playback.connectPlayerAccount(account);
                            password.setText("");
                            dialog.dismiss();
                            ui.render();
                        } catch (Exception problem) {
                            submit.setEnabled(true);
                            password.setError(CentralRelay.readable(problem));
                        }
                    });
                } catch (Exception problem) {
                    ui.runOnUiThread(() -> {
                        if (!dialog.isShowing()) return;
                        submit.setEnabled(true);
                        password.setError(CentralRelay.readable(problem));
                    });
                }
            });
        });
    }

    void playerAccountLogout() {
        String key = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).getString("relay_key", "");
        new AlertDialog.Builder(ui).setTitle("退出播放器账号？")
                .setNegativeButton("取消", null).setPositiveButton("退出", (dialog, button) ->
                    ui.worker.submit(() -> {
                        try {
                            PlayerAccount.logout(key);
                            ui.runOnUiThread(() -> {
                                if (ui.playback == null || ui.isDestroyed()) return;
                                ui.playback.disconnectPlayerAccount();
                                ui.render();
                            });
                        } catch (Exception problem) {
                            ui.runOnUiThread(() -> ui.toast(CentralRelay.readable(problem)));
                        }
                    })).show();
    }

    void syncUpdateControls() {
        if (ui.checkUpdateButton != null) {
            ui.checkUpdateButton.setEnabled(!updateBusy);
            ui.checkUpdateButton.setText(updateBusy ? "请稍候…" : "检查更新");
        }
        if (ui.updateStatus != null) {
            ui.updateStatus.setText(updateMessage);
            ui.updateStatus.setVisibility(updateMessage.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    void updateState(boolean busy, String message) {
        updateBusy = busy;
        updateMessage = message;
        syncUpdateControls();
    }

    void checkUpdate() {
        if (updateBusy) return;
        updateState(true, "正在检查更新…");
        ui.worker.submit(() -> {
            try {
                org.json.JSONObject update = AppUpdate.latest();
                long current = AppUpdate.version(ui.getPackageManager().getPackageInfo(ui.getPackageName(), 0));
                long latest = update.optLong("versionCode");
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    if (latest <= current) {
                        updateState(false, "当前已是最新版本。");
                        return;
                    }
                    showUpgradePrompt(update);
                });
            } catch (Exception problem) {
                reportUpdateFailure(problem);
            }
        });
    }

    void showUpgradePrompt(org.json.JSONObject update) {
        String version = update.optString("versionName", Long.toString(update.optLong("versionCode")));
        String notes = update.optString("notes").trim();
        updateState(false, "可升级至 " + version);
        if (!ui.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return;
        new AlertDialog.Builder(ui).setTitle("升级到 " + version + "？")
                .setMessage(notes.isEmpty() ? "下载后由 Android 系统确认安装。" : notes)
                .setNegativeButton("稍后", null)
                .setPositiveButton("立即升级", (dialog, which) -> downloadUpdate(update)).show();
    }

    void downloadUpdate(org.json.JSONObject update) {
        if (updateBusy) return;
        if (android.os.Build.VERSION.SDK_INT >= 26 && !ui.getPackageManager().canRequestPackageInstalls()) {
            try {
                ui.installManifest = update;
                ui.startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ui.getPackageName())), MainActivity.INSTALL_PERMISSION);
            } catch (android.content.ActivityNotFoundException unavailable) {
                ui.installManifest = null;
                updateState(false, "当前设备无法从应用内安装更新。");
            }
            return;
        }
        updateState(true, "正在下载和验证更新…");
        ui.worker.submit(() -> {
            try {
                java.io.File apk = AppUpdate.download(ui, update);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    updateState(false, "APK 已验证，请在系统界面确认安装。");
                    Uri contentUri = androidx.core.content.FileProvider.getUriForFile(
                            ui, ui.getPackageName() + ".updates", apk);
                    try {
                        ui.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(
                                contentUri, "application/vnd.android.package-archive")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    } catch (android.content.ActivityNotFoundException unavailable) {
                        ui.toast("此设备没有可用的 APK 安装程序");
                    }
                });
            } catch (Exception problem) {
                reportUpdateFailure(problem);
            }
        });
    }

    void reportUpdateFailure(Exception problem) {
        ui.runOnUiThread(() -> {
            if (ui.isDestroyed()) return;
            String message = "更新失败 · " + CentralRelay.readable(problem);
            updateState(false, message);
            if (ui.page != Page.SETTINGS) ui.toast(message);
        });
    }

    // --- 局域网遥控 ---

    private android.content.SharedPreferences lanSettings() {
        return ui.getSharedPreferences("lan_remote", android.content.Context.MODE_PRIVATE);
    }

    String lanStatus() {
        if (ui.playback == null) return "播放服务正在启动";
        if (!ui.playback.remoteLink().isEmpty()) return "已开启 · 同一 Wi-Fi 下用浏览器打开下面的地址即可遥控";
        if (ui.playback.remoteRequested()) return ui.playback.remoteIssue();
        return "已关闭 · 开启后，同一 Wi-Fi 下的电脑或手机用浏览器即可点歌、调音量、管理下载";
    }

    /** Switch, address, port and pairing options; used on the settings page and on 设备与连接. */
    void lanRemoteControls(LinearLayout into) {
        if (ui.playback == null) return;
        boolean running = !ui.playback.remoteLink().isEmpty();
        boolean wanted = ui.playback.remoteRequested();
        android.widget.Switch power = new android.widget.Switch(ui);
        power.setText("局域网遥控");
        power.setTextColor(INK);
        power.setTextSize(15);
        power.setChecked(wanted);
        power.setPadding(0, ui.dp(6), 0, ui.dp(6));
        power.setOnCheckedChangeListener((view, on) -> {
            if (ui.playback == null) return;
            if (on) {
                try {
                    ui.playback.enableRemote();
                } catch (Exception problem) {
                    ui.toast(UiKit.readable(problem));
                }
            } else {
                ui.playback.disableRemote();
            }
            ui.render();
        });
        into.addView(power);
        if (running) {
            TextView address = ui.text(ui.playback.remoteAddress(), 20, INK, true);
            address.setTextIsSelectable(true);
            address.setPadding(0, ui.dp(2), 0, ui.dp(4));
            into.addView(address);
            into.addView(ui.menuRow("复制遥控地址", "复制遥控地址", () -> ui.loginFlow.copyAuthorization(ui.playback.remoteLink())));
        }
        int port = LanRemote.port(lanSettings());
        into.addView(ui.menuRow("端口 · " + (port == 0 ? "首次开启时自动分配" : port + "（固定不变）"),
                "修改局域网遥控端口", this::editLanPort));
        boolean codeRequired = LanRemote.codeRequired(lanSettings());
        android.widget.Switch code = new android.widget.Switch(ui);
        code.setText("需要配对码");
        code.setTextColor(INK);
        code.setChecked(codeRequired);
        code.setOnCheckedChangeListener((view, on) -> {
            lanSettings().edit().putBoolean("require_code", on).commit();
            ui.render();
        });
        into.addView(code);
        into.addView(ui.text(codeRequired
                ? "浏览器首次打开时需输入下面的配对码。"
                : "同一 Wi-Fi 下打开地址即可使用，无需配对码。在咖啡馆、酒店、公司等公共 Wi-Fi 时建议开启。",
                12, MUTED, false));
        if (running && codeRequired) {
            TextView digits = ui.text(ui.playback.remoteCode(), 25, INK, true);
            digits.setTextIsSelectable(true);
            into.addView(digits);
            into.addView(ui.menuRow("复制配对码", "复制配对码", () -> ui.loginFlow.copyAuthorization(ui.playback.remoteCode())));
            into.addView(ui.menuRow("刷新认证码", "刷新认证码", () ->
                    new AlertDialog.Builder(ui).setTitle("刷新认证码？")
                            .setMessage("已配对的浏览器需要用新码重新配对。")
                            .setNegativeButton("取消", null).setPositiveButton("刷新", (dialog, button) -> {
                                try {
                                    ui.playback.refreshRemoteCode();
                                } catch (IOException problem) {
                                    ui.toast(UiKit.readable(problem));
                                }
                                ui.render();
                            }).show()));
        }
    }

    /** Set the port by hand (1024–65535); a running remote restarts on it. */
    void editLanPort() {
        EditText input = new EditText(ui);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        int current = LanRemote.port(lanSettings());
        if (current > 0) input.setText(String.valueOf(current));
        input.setHint(LanRemote.MIN_PORT + "–" + LanRemote.MAX_PORT);
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
        box.addView(input);
        new AlertDialog.Builder(ui).setTitle("局域网遥控端口")
                .setMessage("端口固定后，浏览器书签里的地址一直有效。若提示端口被占用，换一个即可。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, which) -> {
                    int port;
                    try {
                        port = Integer.parseInt(input.getText().toString().trim());
                    } catch (NumberFormatException bad) {
                        port = -1;
                    }
                    if (!LanRemote.setPort(lanSettings(), port)) {
                        ui.toast("端口需在 " + LanRemote.MIN_PORT + " 到 " + LanRemote.MAX_PORT + " 之间");
                        return;
                    }
                    if (ui.playback != null && ui.playback.remoteRequested()) {
                        // Restart on the new port with the existing service methods.
                        ui.playback.disableRemote();
                        try {
                            ui.playback.enableRemote();
                            ui.toast("局域网遥控已改用端口 " + port);
                        } catch (Exception problem) {
                            ui.toast("端口 " + port + " 暂时无法使用：" + UiKit.readable(problem));
                        }
                    }
                    ui.render();
                }).show();
    }
}
