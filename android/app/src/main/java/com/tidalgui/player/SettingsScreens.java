package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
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
        boolean signedIn = ui.playback != null && ui.playback.client != null;
        String status = ui.playback == null ? "播放服务正在启动" : signedIn ? "已登录" : "尚未登录";
        String detail = ui.playback != null && !ui.playback.error.isEmpty() ? ui.playback.error
                : signedIn ? "" : "用设备链接在 TIDAL 网页完成授权。";
        LinearLayout account = ui.panel("账号状态", detail.isEmpty() ? status : status + " · " + detail);
        account.addView(ui.toolbar(ui.withIcon(ui.primary(signedIn ? "重新登录" : "设备链接登录",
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

    private Switch toggle(LinearLayout parent, String label, boolean checked,
                          CompoundButton.OnCheckedChangeListener change) {
        Switch control = new Switch(ui);
        control.setText(label);
        control.setTextColor(new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}},
                new int[] {MUTED, INK}));
        control.setTextSize(15);
        control.setMinHeight(ui.dp(48));
        control.setSingleLine(false);
        control.setSwitchPadding(ui.dp(12));
        control.setPadding(0, ui.dp(6), 0, ui.dp(6));
        control.setChecked(checked);
        control.setOnCheckedChangeListener(change);
        parent.addView(control, new LinearLayout.LayoutParams(-1, -2));
        return control;
    }

    /** 纯本地模式的开关，放在设置最上面。 */
    void pureLocalPanel() {
        boolean pure = PureLocal.on(ui);
        LinearLayout box = ui.panel("播放模式", "纯本地模式只播放本机音乐，暂停在线服务和下载。关闭后即可恢复。");
        toggle(box, "纯本地模式", pure, (view, enabled) -> togglePureLocal(enabled))
                .setEnabled(ui.playback != null);
        toggle(box, "纯本地模式下保留局域网遥控", PureLocal.lan(ui), (view, keep) -> {
            if (ui.playback != null) ui.playback.setPureLocalLan(keep);
            else PureLocal.prefs(ui).edit().putBoolean(PureLocal.LAN, keep).apply();
        });
        box.addView(ui.text("需同时开启下方的局域网遥控。", 13, MUTED, false));
    }

    /** Turn pure local mode on or off from the settings switch or the home page button. */
    void togglePureLocal(boolean enabled) {
        if (enabled == PureLocal.on(ui)) return;
        if (ui.playback == null) {
            ui.toast("正在连接播放服务，请稍后切换");
            return;
        }
        ui.playback.setPureLocal(enabled);
        ui.navigation.clear();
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

    void themePanel() {
        LinearLayout box = ui.panel("外观主题", "默认暗色，可随时切换为亮色主题。");
        box.addView(ui.pills(new String[] {"暗色", "亮色"}, ListeningRoomColors.isLight() ? 1 : 0, index -> {
            boolean light = index == 1;
            if (light == ListeningRoomColors.isLight()) return;
            ListeningRoomColors.save(ui, light);
            ui.recreate();
        }));
    }

    void accountPanel() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString("player_account", "");
        if (username.isEmpty()) {
            LinearLayout box = ui.panel("账号", "登录账号后，系统将自动同步云端授权与多端状态。");
            box.addView(ui.toolbar(ui.withIcon(ui.primary("登录账号", this::playerAccountLogin), "user", BG)));
        } else {
            LinearLayout box = ui.panel("账号", "当前已登录 · " + username);
            box.addView(ui.toolbar(ui.secondary("退出登录", this::playerAccountLogout)));
        }
    }

    void directOutputPanel() {
        DirectOutput direct = ui.playback == null ? null : ui.playback.directOutput;
        DirectOutput.Status st = direct != null ? direct.status() : null;
        boolean on = direct != null ? direct.isEnabled() : DirectOutput.isEnabled(ui);
        String subtitle = st != null
                ? st.headline + " · " + st.detail
                : "接入支持 Android 14+ Bit-Perfect 的 USB DAC 时绕过系统 48 kHz 重采样，并自动旁路 PEQ。";
        LinearLayout box = ui.panel("输出直通（USB DAC）", subtitle);
        toggle(box, "USB DAC 源码直通 (Bit-Perfect)", on, (view, enabled) -> {
            if (ui.playback == null) {
                ui.toast("播放服务尚未就绪");
                return;
            }
            ui.playback.setDirectOutput(enabled);
            DirectOutput.Status next = ui.playback.directOutput.status();
            ui.toast(enabled ? ("已开启源码直通 · " + next.headline) : "已关闭源码直通（恢复常规音轨与 PEQ）");
            ui.render();
        }).setEnabled(ui.playback != null);
        if (st != null && st.usbConnected && !st.supportedRates.isEmpty()) {
            box.addView(ui.text("已连接：" + st.deviceName + " · 支持直通采样率：" + st.supportedRates, 13, MUTED, false));
        }
        box.addView(ui.toolbar(ui.secondary("检测 USB DAC 能力", this::showDirectOutputDiagnostics)));
        box.addView(ui.text("开启后会自动旁路 10 段 PEQ、锁定 1× 播放速度与满幅数字输出，避免 Android AudioFlinger 混音重采样。", 13, MUTED, false));
    }

    void showDirectOutputDiagnostics() {
        String report = (ui.playback != null && ui.playback.directOutput != null)
                ? ui.playback.directOutput.diagnosticReport()
                : "播放服务尚未启动，请稍后再试。";
        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        TextView tv = ui.text(report, 13, INK, false);
        tv.setTextIsSelectable(true);
        tv.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        scroll.addView(tv);
        new AlertDialog.Builder(ui)
                .setTitle("USB DAC 与输出能力检测")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    void settings() {
        accountPanel();
        pureLocalPanel();
        themePanel();
        directOutputPanel();
        LinearLayout lan = ui.panel("局域网遥控", lanStatus());
        lanRemoteControls(lan, false);
        lan.addView(ui.menuRow("设备与连接", "管理播放器账号、配对与文件权限", () -> ui.open(Page.CONNECTIONS)));

        String proxy = PlayerNetwork.endpoint(ui);
        String scopeDesc = PlayerNetwork.scopeSummary(ui);
        LinearLayout network = ui.panel("网络", PlayerNetwork.enabled(ui) && !proxy.isEmpty()
                ? "当前生效范围：" + scopeDesc + "（其余服务及局域网直连）"
                : "可按平台单独指定走代理或直连，例如仅 Qobuz 走代理、TIDAL 直连。");
        android.widget.CheckBox proxyEnabled = new android.widget.CheckBox(ui);
        proxyEnabled.setText("启用应用内代理");
        proxyEnabled.setChecked(PlayerNetwork.enabled(ui));
        proxyEnabled.setEnabled(!proxy.isEmpty());
        proxyEnabled.setOnClickListener(view -> {
            if (!PlayerNetwork.setEnabled(ui, proxyEnabled.isChecked())) {
                proxyEnabled.setChecked(PlayerNetwork.enabled(ui));
                ui.toast("代理设置保存失败");
            } else {
                ui.render();
            }
        });
        network.addView(proxyEnabled);
        network.addView(ui.menuRow(
                proxy.isEmpty() ? "应用内代理 · 未配置" : "应用内代理 · " + proxy,
                proxy.isEmpty() ? "配置 HTTP / SOCKS5 代理及生效范围" : "生效范围：" + scopeDesc + "（点击配置）",
                this::editAppProxy));

        LinearLayout sound = ui.panel("播放设置", "");
        toggle(sound, "无缝播放本地文件", ui.playback == null || ui.playback.gapless, (view, enabled) -> {
            if (ui.playback != null) ui.playback.setGapless(enabled);
        }).setEnabled(ui.playback != null);
        toggle(sound, "记住长曲目播放位置", ui.playback == null || ui.playback.resumeLong, (view, enabled) -> {
            if (ui.playback != null) ui.playback.setResumeLong(enabled);
        }).setEnabled(ui.playback != null);
        sound.addView(ui.text("适用于 10 分钟以上的本地歌曲。", 13, MUTED, false));
        sound.addView(ui.menuRow("TIDAL 音质 · " + (ui.playback == null ? PlaybackService.QUALITY_NAMES[0]
                : PlaybackService.QUALITY_NAMES[ui.playback.quality]), "选择 TIDAL 播放音质", ui.nowPlaying::chooseTidalQuality));
        sound.addView(ui.menuRow("网易云音质 · " + (ui.playback == null ? "无损" : NeteaseClient.levelName(ui.playback.neteaseLevel)),
                "选择网易云播放音质", ui.nowPlaying::chooseNeteaseQuality));
        sound.addView(ui.menuRow("播放屏保 · " + ui.screensaver.timeoutLabel(),
                "设置播放无操作自动进入极简屏保的等待时间", ui.screensaver::chooseTimeout));
        sound.addView(ui.toolbar(ui.secondary("立即预览屏保", ui.screensaver::enter)));
        sound.addView(ui.text("正在播放及屏保显示期间始终保持屏幕常亮不休眠；进入屏保后自动调暗亮度，上滑或点击右上角「退出」恢复。", 13, MUTED, false));
        Uri directory = MusicDownload.directory(ui);
        LinearLayout download = ui.panel("音乐与存储", "下载目录 · " + (directory == null ? "系统默认"
                : android.provider.DocumentsContract.getTreeDocumentId(directory)));
        download.addView(ui.menuRow("管理标准音乐目录", "添加或重新扫描标准音乐库文件夹", () -> ui.importExport.chooseFolders(false)));
        download.addView(ui.menuRow("管理古典音乐目录", "添加或重新扫描古典音乐馆文件夹（独立源）", () -> ui.importExport.chooseFolders(true)));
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
        ui.aiScreens.settingsPanel();
        LinearLayout updates = ui.panel("应用更新", "当前版本 " + BuildConfig.VERSION_NAME);
        ui.checkUpdateButton = ui.secondary("检查更新", this::checkUpdate);
        updates.addView(ui.toolbar(ui.checkUpdateButton));
        ui.updateStatus = ui.text("", 13, MUTED, false);
        ui.updateStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        updates.addView(ui.updateStatus);
        syncUpdateControls();
    }

    void connections() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString("player_account", "");
        LinearLayout account = ui.panel("播放器账号", username.isEmpty()
                ? "登录后可查看和遥控同一账号的设备。" : username);
        if (username.isEmpty()) {
            account.addView(ui.menuRow("登录播放器账号", "登录播放器账号", this::playerAccountLogin));
        } else {
            ui.relayStatus = ui.text(PureLocal.on(ui) ? "纯本地模式 · 已暂停连接"
                    : ui.playback != null && ui.playback.relay != null ? ui.playback.relay.status : "正在连接…",
                    14, MUTED, false);
            ui.relayStatus.setPadding(0, 0, 0, ui.dp(8));
            account.addView(ui.relayStatus);
            account.addView(ui.menuRow("我的设备", "查看并遥控同一账号的所有设备", () -> ui.open(Page.DEVICES)));
            if (!PlayerAccount.ORIGIN.isEmpty()) {
                account.addView(ui.menuRow("网页遥控", "在浏览器打开多端遥控",
                        () -> ui.loginFlow.openTidalBrowser(Uri.parse(PlayerAccount.ORIGIN))));
            }
            toggle(account, "允许其他设备借用音乐账号", ui.playback != null && ui.playback.lendTidal, (view, enabled) -> {
                if (ui.playback != null) ui.playback.setLendTidal(enabled);
            }).setEnabled(ui.playback != null);
            account.addView(ui.text("同一播放器账号的设备可借用本机登录，浏览 TIDAL 收藏、网易云推荐和歌单。登录凭据保存在本机。", 13, MUTED, false));
            account.addView(ui.menuRow("退出播放器账号", "退出播放器账号", this::playerAccountLogout));
        }
        LinearLayout lan = ui.panel("局域网遥控", lanStatus());
        boolean remoteEnabled = ui.playback != null && !ui.playback.remoteLink().isEmpty();
        lanRemoteControls(lan, true);
        if (remoteEnabled) {
            toggle(lan, "允许其他私有网段", ui.playback.remoteRoutedLan, (view, allowed) -> {
                if (ui.playback != null) ui.playback.setRemoteRoutedLan(allowed);
            });
            lan.addView(ui.text("适用于网络允许互访的不同私有网段。", 13, MUTED, false));
        }
        boolean hasFolders = ui.playback != null && ui.playback.localLibrary.hasFolders();
        LinearLayout storage = ui.panel("远程文件管理", hasFolders
                ? "已配对的局域网网页可浏览和上传音乐，同账号云端网页可浏览已授权目录。"
                : "先在扫描目录中授权音乐文件夹，再开启网页文件管理。");
        toggle(storage, "允许遥控网页管理音乐文件", ui.playback != null && ui.playback.remoteFiles, (view, enabled) -> {
            if (ui.playback != null) ui.playback.setRemoteFiles(enabled);
        }).setEnabled(hasFolders);
        storage.addView(ui.menuRow("管理标准音乐目录", "管理标准音乐库扫描目录", () -> ui.importExport.chooseFolders(false)));
        storage.addView(ui.menuRow("管理古典音乐目录", "管理古典音乐馆扫描目录", () -> ui.importExport.chooseFolders(true)));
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
            if (name.isEmpty() || pass.isEmpty()) {
                EditText missing = name.isEmpty() ? username : password;
                missing.setError(name.isEmpty() ? "请输入用户名" : "请输入密码");
                missing.requestFocus();
                return;
            }
            submit.setEnabled(false);
            ui.worker.submit(() -> {
                try {
                    JSONObject account = PlayerAccount.login(ui, name, pass);
                    ui.runOnUiThread(() -> {
                        if (ui.isDestroyed() || ui.playback == null || !dialog.isShowing()) return;
                        try {
                            ui.playback.connectPlayerAccount(account);
                            ui.remoteScreens.syncDevices();
                            MediaServerClient.refreshPermissionsAsync(ui, () -> ui.runOnUiThread(() -> {
                                if (!ui.isDestroyed()) ui.render();
                            }));
                            password.setText("");
                            dialog.dismiss();
                            ui.toast("已登录：" + name);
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
                            if (!key.isEmpty()) PlayerAccount.logout(key);
                        } catch (Exception ignored) {
                            // Always clear local session even when offline or token already expired.
                        }
                        ui.runOnUiThread(() -> {
                            if (ui.playback == null || ui.isDestroyed()) return;
                            ui.playback.disconnectPlayerAccount();
                            ui.remoteScreens.syncDevices();
                            ui.toast("已退出登录");
                            ui.render();
                        });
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
        if (!ui.playback.remoteLink().isEmpty()) return "已开启 · 同一 Wi-Fi 下可用浏览器打开遥控地址。";
        if (ui.playback.remoteRequested()) return ui.playback.remoteIssue();
        return "已关闭 · 开启后可在同一 Wi-Fi 下点歌、调音量和管理下载。";
    }

    /** Both pages show the connection details. The device page also contains its configuration. */
    private void lanRemoteControls(LinearLayout into, boolean configure) {
        if (ui.playback == null) return;
        boolean running = !ui.playback.remoteLink().isEmpty();
        toggle(into, "开启局域网遥控", ui.playback.remoteRequested(), (view, on) -> {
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
        boolean codeRequired = LanRemote.codeRequired(lanSettings());
        if (running) {
            TextView address = ui.text(ui.playback.remoteAddress(), 17, INK, true);
            address.setTextIsSelectable(true);
            address.setPadding(0, ui.dp(2), 0, ui.dp(4));
            into.addView(address);
            Button copyAddress = ui.secondary("复制遥控地址", () -> ui.loginFlow.copyAuthorization(ui.playback.remoteLink()));
            if (codeRequired) {
                TextView code = ui.text("配对码  " + ui.playback.remoteCode(), 17, INK, true);
                code.setTextIsSelectable(true);
                into.addView(code);
                into.addView(ui.toolbar(copyAddress,
                        ui.secondary("复制配对码", () -> ui.loginFlow.copyAuthorization(ui.playback.remoteCode()))));
            } else {
                into.addView(ui.toolbar(copyAddress));
            }
        }
        if (!configure) return;
        int port = LanRemote.port(lanSettings());
        into.addView(ui.menuRow("遥控端口 · " + (port == 0 ? "自动分配" : port),
                "修改局域网遥控端口", this::editLanPort));
        toggle(into, "需要配对码", codeRequired, (view, on) -> {
            lanSettings().edit().putBoolean("require_code", on).commit();
            ui.render();
        });
        into.addView(ui.text(codeRequired
                ? "浏览器首次连接时需输入配对码。"
                : "同一 Wi-Fi 下打开地址即可遥控。在公共网络上建议启用配对码。",
                13, MUTED, false));
        if (running && codeRequired) {
            into.addView(ui.menuRow("刷新配对码", "刷新配对码", () ->
                    new AlertDialog.Builder(ui).setTitle("刷新配对码？")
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

    private void editAppProxy() {
        EditText input = new EditText(ui);
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("http://192.168.1.10:7890 或 socks5://192.168.1.10:1080");
        input.setText(PlayerNetwork.endpoint(ui));
        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8));
        scroll.addView(box);
        box.addView(input);
        android.widget.CheckBox enabled = new android.widget.CheckBox(ui);
        enabled.setText("启用应用内代理");
        enabled.setChecked(PlayerNetwork.enabled(ui) || PlayerNetwork.endpoint(ui).isEmpty());
        box.addView(enabled);

        TextView scopeTitle = ui.text("代理生效范围（未勾选的服务自动直连）", 13, MUTED, true);
        scopeTitle.setPadding(0, ui.dp(10), 0, ui.dp(4));
        box.addView(scopeTitle);

        android.widget.CheckBox tidal = new android.widget.CheckBox(ui);
        tidal.setText("TIDAL（登录 / 浏览 / 播放 / 下载）");
        tidal.setChecked(PlayerNetwork.scopeEnabled(ui, PlayerNetwork.SCOPE_TIDAL));
        android.widget.CheckBox qobuz = new android.widget.CheckBox(ui);
        qobuz.setText("Qobuz（登录 / 浏览 / 播放 / 下载）");
        qobuz.setChecked(PlayerNetwork.scopeEnabled(ui, PlayerNetwork.SCOPE_QOBUZ));
        android.widget.CheckBox netease = new android.widget.CheckBox(ui);
        netease.setText("网易云音乐（默认直连）");
        netease.setChecked(PlayerNetwork.scopeEnabled(ui, PlayerNetwork.SCOPE_NETEASE));
        android.widget.CheckBox lyrics = new android.widget.CheckBox(ui);
        lyrics.setText("在线歌词 LRCLIB（默认直连）");
        lyrics.setChecked(PlayerNetwork.scopeEnabled(ui, PlayerNetwork.SCOPE_LYRICS));
        android.widget.CheckBox other = new android.widget.CheckBox(ui);
        other.setText("AI 及其他外网服务（默认直连）");
        other.setChecked(PlayerNetwork.scopeEnabled(ui, PlayerNetwork.SCOPE_OTHER));

        box.addView(ui.toolbar(
                ui.secondary("仅 Qobuz", () -> {
                    tidal.setChecked(false);
                    qobuz.setChecked(true);
                    netease.setChecked(false);
                    lyrics.setChecked(false);
                    other.setChecked(false);
                }),
                ui.secondary("仅 TIDAL", () -> {
                    tidal.setChecked(true);
                    qobuz.setChecked(false);
                    netease.setChecked(false);
                    lyrics.setChecked(false);
                    other.setChecked(false);
                }),
                ui.secondary("TIDAL+Qobuz", () -> {
                    tidal.setChecked(true);
                    qobuz.setChecked(true);
                    netease.setChecked(false);
                    lyrics.setChecked(false);
                    other.setChecked(false);
                })
        ));
        box.addView(tidal);
        box.addView(qobuz);
        box.addView(netease);
        box.addView(lyrics);
        box.addView(other);

        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("应用内代理与分流范围")
                .setMessage("输入 http://主机:端口 或 socks5://主机:端口。局域网与自建听音室服务器始终直连。")
                .setView(scroll).setNegativeButton("取消", null).setPositiveButton("保存", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                if (!PlayerNetwork.save(ui, input.getText().toString(), enabled.isChecked(),
                        tidal.isChecked(), qobuz.isChecked(), netease.isChecked(),
                        lyrics.isChecked(), other.isChecked())) {
                    input.setError("保存失败，请重试");
                    return;
                }
            } catch (IllegalArgumentException invalid) {
                input.setError("请输入有效的 HTTP 或 SOCKS5 代理地址");
                return;
            }
            dialog.dismiss();
            ui.toast("代理设置已保存 · " + (enabled.isChecked() ? PlayerNetwork.scopeSummary(ui) : "已关闭"));
            ui.render();
        });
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
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("局域网遥控端口")
                .setMessage("端口固定后，浏览器书签里的地址一直有效。若提示端口被占用，换一个即可。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int port;
            try {
                port = Integer.parseInt(input.getText().toString().trim());
            } catch (NumberFormatException bad) {
                port = -1;
            }
            if (!LanRemote.setPort(lanSettings(), port)) {
                input.setError("请输入 " + LanRemote.MIN_PORT + " 到 " + LanRemote.MAX_PORT + " 之间的端口号");
                input.requestFocus();
                return;
            }
            dialog.dismiss();
            if (ui.playback != null && ui.playback.remoteRequested()) {
                ui.playback.disableRemote();
                try {
                    ui.playback.enableRemote();
                    ui.toast("局域网遥控已改用端口 " + port);
                } catch (Exception problem) {
                    ui.toast("端口 " + port + " 暂时无法使用：" + UiKit.readable(problem));
                }
            }
            ui.render();
        });
    }
}
