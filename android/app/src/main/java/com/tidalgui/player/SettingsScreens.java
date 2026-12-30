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
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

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
        boolean cloudShared = !signedIn && MediaServerClient.isCloudTidalReady(ui);
        String status = ui.playback == null ? "播放服务正在启动"
                : signedIn ? "本机已登录"
                : cloudShared ? MediaServerClient.cloudTidalLabel(ui) : "尚未登录";
        String detail = ui.playback != null && !ui.playback.error.isEmpty() ? ui.playback.error
                : signedIn ? ""
                : cloudShared ? "当前免登复用云端 TIDAL 账号；如需单独使用其他账号可在本机登录覆盖。"
                : "用设备链接在 TIDAL 网页完成授权。";
        LinearLayout account = ui.panel("账号状态", detail.isEmpty() ? status : status + " · " + detail);
        account.addView(ui.toolbar(ui.withIcon(ui.primary(signedIn ? "重新登录" : cloudShared ? "本机单独登录" : "设备链接登录",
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
        ui.backStack.clear();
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
        LinearLayout box = ui.panel("外观主题", "支持暗色、亮色或跟随系统深浅色切换。");
        box.addView(ui.pills(new String[] {"暗色", "亮色", "跟随系统"}, ListeningRoomColors.mode(ui), index -> {
            if (index == ListeningRoomColors.mode(ui)) return;
            ListeningRoomColors.saveMode(ui, index);
            ui.recreate();
        }));
    }

    void accountPanel() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString(ServerProfiles.key("player_account"), "");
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

    // --- Modern Grouped Settings Primitives ---

    private LinearLayout settingsGroup(String title) {
        TextView header = ui.text(title, 12, MUTED, true);
        header.setLetterSpacing(0.04f);
        header.setPadding(ui.dp(12), ui.dp(14), ui.dp(12), ui.dp(6));
        ui.content.addView(header);

        LinearLayout card = ui.column();
        card.setBackground(ui.shapeWithStroke(SURFACE, BORDER, 1, 14));
        card.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(4);
        ui.content.addView(card, lp);
        return card;
    }

    private void maybeDivider(LinearLayout card) {
        if (card.getChildCount() == 0) return;
        View line = new View(ui);
        line.setBackgroundColor(BORDER);
        line.setAlpha(0.65f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, ui.dp(1) / 2));
        lp.setMarginStart(ui.dp(52));
        lp.setMarginEnd(ui.dp(14));
        card.addView(line, lp);
    }

    private android.widget.FrameLayout iconBadge(String icon, int tint) {
        android.widget.FrameLayout badge = new android.widget.FrameLayout(ui);
        badge.setBackground(ui.shape(RAISED, 8));
        android.widget.ImageView iv = new android.widget.ImageView(ui);
        iv.setImageDrawable(new PlayerIcon(icon, tint, ui.dp(15)));
        android.widget.FrameLayout.LayoutParams ip = new android.widget.FrameLayout.LayoutParams(ui.dp(15), ui.dp(15));
        ip.gravity = android.view.Gravity.CENTER;
        badge.addView(iv, ip);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28));
        bp.setMarginEnd(ui.dp(12));
        badge.setLayoutParams(bp);
        return badge;
    }

    private LinearLayout settingRow(LinearLayout card, String icon, int tint, String title,
                                    String subtitle, String value, boolean highlightValue, Runnable onClick) {
        TextView val = value == null || value.isEmpty() ? null
                : ui.single(value, 13, highlightValue ? GOLD : MUTED, highlightValue);
        return settingRow(card, icon, tint, title, subtitle, val, onClick);
    }

    private LinearLayout settingRow(LinearLayout card, String icon, int tint, String title,
                                    String subtitle, TextView val, Runnable onClick) {
        maybeDivider(card);
        LinearLayout row = ui.row();
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(subtitle == null || subtitle.isEmpty() ? 50 : 58));
        row.setPadding(ui.dp(14), ui.dp(10), ui.dp(12), ui.dp(10));
        row.addView(iconBadge(icon, tint));

        LinearLayout textCol = ui.column();
        textCol.addView(ui.single(title, 15, INK, false));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = ui.single(subtitle, 11, MUTED, false);
            sub.setPadding(0, ui.dp(2), 0, 0);
            textCol.addView(sub);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));

        if (val != null) {
            val.setMaxWidth(ui.dp(145));
            val.setPadding(ui.dp(8), 0, ui.dp(4), 0);
            row.addView(val);
        }
        android.widget.ImageView chevron = new android.widget.ImageView(ui);
        chevron.setImageDrawable(new PlayerIcon("forward", MUTED, ui.dp(14)));
        chevron.setAlpha(0.7f);
        row.addView(chevron, new LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)));

        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> onClick.run());
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private Switch settingSwitchRow(LinearLayout card, String icon, int tint, String title,
                                    String subtitle, boolean checked, boolean enabled,
                                    CompoundButton.OnCheckedChangeListener onChange) {
        maybeDivider(card);
        LinearLayout row = ui.row();
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(subtitle == null || subtitle.isEmpty() ? 50 : 58));
        row.setPadding(ui.dp(14), ui.dp(8), ui.dp(12), ui.dp(8));
        row.addView(iconBadge(icon, tint));

        LinearLayout textCol = ui.column();
        textCol.addView(ui.single(title, 15, enabled ? INK : MUTED, false));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = ui.single(subtitle, 11, MUTED, false);
            sub.setPadding(0, ui.dp(2), 0, 0);
            textCol.addView(sub);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));

        Switch sw = new Switch(ui);
        sw.setChecked(checked);
        sw.setEnabled(enabled);
        sw.setThumbTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{GOLD, MUTED}));
        sw.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{0x55C8A252, RAISED}));
        sw.setOnCheckedChangeListener(onChange);
        row.addView(sw, new LinearLayout.LayoutParams(-2, -2));
        row.setOnClickListener(v -> { if (sw.isEnabled()) sw.toggle(); });
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return sw;
    }

    private void settingSegmentRow(LinearLayout card, String icon, int tint, String title,
                                   String[] options, int selected, UiKit.Choice onPick) {
        maybeDivider(card);
        LinearLayout row = ui.row();
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(50));
        row.setPadding(ui.dp(14), ui.dp(8), ui.dp(12), ui.dp(8));
        row.addView(iconBadge(icon, tint));
        row.addView(ui.single(title, 15, INK, false), new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout seg = ui.row();
        seg.setBackground(ui.shape(RAISED, 10));
        seg.setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(2));
        for (int i = 0; i < options.length; i++) {
            int idx = i;
            boolean active = i == selected;
            TextView opt = ui.single(options[i], 12, active ? BG : MUTED, active);
            opt.setGravity(android.view.Gravity.CENTER);
            opt.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
            if (active) opt.setBackground(ui.shape(GOLD, 8));
            opt.setOnClickListener(v -> { if (idx != selected) onPick.at(idx); });
            seg.addView(opt);
        }
        row.addView(seg);
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildAccountHeroCard() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString(ServerProfiles.key("player_account"), "");
        boolean signedIn = !username.isEmpty();
        boolean cloudActive = !PureLocal.on(ui) && MediaServerClient.isActive(ui);

        LinearLayout card = ui.row();
        card.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.setBackground(ui.shapeWithStroke(SURFACE, BORDER, 1, 16));
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.topMargin = ui.dp(4);
        cp.bottomMargin = ui.dp(4);

        android.widget.FrameLayout avatar = new android.widget.FrameLayout(ui);
        avatar.setBackground(ui.shapeWithStroke(RAISED, signedIn ? GOLD : BORDER, 1, 22));
        if (signedIn) {
            TextView init = ui.single(username.substring(0, 1).toUpperCase(java.util.Locale.ROOT), 17, GOLD, true);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(-2, -2);
            lp.gravity = android.view.Gravity.CENTER;
            avatar.addView(init, lp);
        } else {
            android.widget.ImageView iv = new android.widget.ImageView(ui);
            iv.setImageDrawable(new PlayerIcon("user", MUTED, ui.dp(20)));
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(ui.dp(20), ui.dp(20));
            lp.gravity = android.view.Gravity.CENTER;
            avatar.addView(iv, lp);
        }
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44));
        ap.setMarginEnd(ui.dp(12));
        card.addView(avatar, ap);

        LinearLayout info = ui.column();
        info.addView(ui.single(signedIn ? username : "未登录账号", 16, INK, true));
        String sub = !signedIn ? "登录以同步云端无损曲库与多端状态"
                : cloudActive ? ("云端已连接 · " + MediaServerClient.hostLabel(ui))
                : "已登录 · 本机曲库模式";
        TextView subView = ui.single(sub, 12, cloudActive ? GOLD : MUTED, false);
        subView.setPadding(0, ui.dp(2), 0, 0);
        info.addView(subView);
        card.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        TextView btn = ui.single(signedIn ? "退出" : "登录", 12, signedIn ? MUTED : BG, true);
        btn.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        btn.setBackground(signedIn ? ui.shapeWithStroke(RAISED, BORDER, 1, 16) : ui.shape(GOLD, 16));
        btn.setOnClickListener(v -> {
            if (signedIn) playerAccountLogout();
            else playerAccountLogin();
        });
        card.addView(btn);
        ui.content.addView(card, cp);
    }

    private void showScreensaverMenu() {
        ActionSheet.show(ui, "播放屏保", new String[]{
                "自动进入时间 · " + ui.screensaver.timeoutLabel(),
                "屏保亮度模式 · " + ui.screensaver.brightnessLabel(),
                "立即预览极简屏保"
        }, which -> {
            if (which == 0) ui.screensaver.chooseTimeout();
            else if (which == 1) ui.screensaver.chooseBrightnessMode();
            else ui.screensaver.enter();
        });
    }

    private void chooseExportDirectory() { chooseExportDirectory(false); }

    private void chooseExportDirectory(boolean classical) {
        ui.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), classical ? MainActivity.CLASSICAL_DOWNLOAD_DIRECTORY : MainActivity.DOWNLOAD_DIRECTORY);
    }

    private void showStorageMenu() {
        Uri directory = MusicDownload.directory(ui);
        boolean resumeLong = ui.playback == null || ui.playback.resumeLong;
        java.util.List<String> opts = new java.util.ArrayList<>();
        java.util.List<Runnable> acts = new java.util.ArrayList<>();
        opts.add("管理标准音乐目录");
        acts.add(() -> ui.importExport.chooseFolders(false));
        opts.add("管理古典音乐目录");
        acts.add(() -> ui.importExport.chooseFolders(true));
        opts.add("同时下载数 · " + ui.downloadTasks.parallel() + " 首");
        acts.add(ui.downloadScreens::chooseParallelDownloads);
        opts.add("标准音乐导出目录" + (directory == null ? "（默认）" : ""));
        acts.add(this::chooseExportDirectory);
        opts.add("古典音乐导出目录");
        acts.add(() -> chooseExportDirectory(true));
        if (ui.getSharedPreferences("tidal", 0).contains(MusicDownload.CLASSICAL_DIRECTORY)) {
            opts.add("古典导出跟随标准目录");
            acts.add(() -> {
                ui.getSharedPreferences("tidal", 0).edit().remove(MusicDownload.CLASSICAL_DIRECTORY).apply();
                ui.render();
            });
        }
        opts.add("古典音乐离线目录");
        acts.add(() -> StorageLocations.choose(ui, StorageLocations.CLASSICAL));
        opts.add("标准音乐离线目录");
        acts.add(() -> StorageLocations.choose(ui, StorageLocations.AUDIO));
        opts.add("封面缓存目录");
        acts.add(() -> StorageLocations.choose(ui, StorageLocations.ART));
        if (directory != null) {
            opts.add("恢复默认下载目录");
            acts.add(() -> {
                ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).edit().remove(MusicDownload.DIRECTORY).apply();
                ui.toast("已恢复默认下载目录");
                ui.render();
            });
        }
        opts.add("记住长曲目位置 · " + (resumeLong ? "已开启" : "已关闭"));
        acts.add(() -> {
            if (ui.playback != null) {
                ui.playback.setResumeLong(!resumeLong);
                ui.toast(!resumeLong ? "已开启记住长曲目位置" : "已关闭记住长曲目位置");
                ui.render();
            }
        });
        ActionSheet.show(ui, "目录与存储", opts.toArray(new String[0]), which -> {
            if (which >= 0 && which < acts.size()) acts.get(which).run();
        });
    }

    private void showOnlineQualityMenu() {
        String tidalQ = ui.playback == null ? PlaybackService.QUALITY_NAMES[0]
                : PlaybackService.QUALITY_NAMES[ui.playback.quality];
        String neteaseQ = ui.playback == null ? "无损" : NeteaseClient.levelName(ui.playback.neteaseLevel);
        ActionSheet.show(ui, "在线音源音质", new String[]{
                "TIDAL 音质 · " + tidalQ,
                "网易云音质 · " + neteaseQ
        }, which -> {
            if (which == 0) ui.nowPlaying.chooseTidalQuality();
            else ui.nowPlaying.chooseNeteaseQuality();
        });
    }

    private void chooseArtworkLimit() {
        int[] sizes = ArtworkBudget.OPTIONS;
        String[] labels = new String[sizes.length];
        int selected = -1;
        for (int i = 0; i < sizes.length; i++) {
            labels[i] = ArtworkBudget.label(sizes[i]) + (sizes[i] == ArtworkBudget.DEFAULT_MB ? "（默认）" : "");
            if (sizes[i] == ui.artwork.limitMb()) selected = i;
        }
        new AlertDialog.Builder(ui).setTitle("封面缓存上限")
                .setSingleChoiceItems(labels, selected, (dialog, index) -> {
                    dialog.dismiss();
                    ui.artwork.setLimitMb(sizes[index]);
                    ui.render();
                }).setNegativeButton("取消", null).show();
    }

    private static final String SAVE_ON_PLAY_VALUE = "save-on-play-value";

    void refreshSaveOnPlay() {
        if (ui.page != Page.SETTINGS || ui.content == null) return;
        TextView value = ui.content.findViewWithTag(SAVE_ON_PLAY_VALUE);
        if (value == null) return;
        value.setText(DownloadCenter.saveOnPlaySummary(ui));
        boolean active = DownloadCenter.saveOnPlayBlocked(ui) == null
                && (CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.STANDARD)
                || CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.CLASSICAL));
        value.setTextColor(active ? GOLD : MUTED);
    }

    void settings() {
        boolean pure = PureLocal.on(ui);
        boolean cloudAuth = !pure && MediaServerClient.isCloudAuthorized(ui);
        boolean cloudActive = !pure && MediaServerClient.isActive(ui);

        buildAccountHeroCard();

        // 1. 曲库与音源
        LinearLayout libGroup = settingsGroup("曲库与音源");
        settingRow(libGroup, "cloud", ACCENT, "媒体服务器", MediaServerClient.hostLabel(ui), ServerProfiles.label(ui), true, () -> new ServerPicker(ui).show());
        if (cloudAuth) {
            if (ui.homeScreens.learningSupported()) {
                settingRow(libGroup, "heart", ACCENT, "我的音乐画像", "查看听歌偏好、推荐效果与学习设置",
                        "查看", false, () -> MusicProfileDialog.show(ui));
            }
            settingRow(libGroup, "refresh", ACCENT, "跨服同步", "在 Home 和云端共享音乐画像、听歌记录与偏好",
                    "管理", false, () -> PersonalSyncDialog.show(ui));
            int preferred = ui.getPreferences(0).getInt("library_start", -1);
            String[] modes = {"本机优先", "云端优先", "混合歌曲", "沿用上次"};
            settingRow(libGroup, "library", GOLD, "启动曲库", "混合模式在歌曲页合并本机与云端",
                    modes[preferred < 0 ? 3 : preferred], true, () ->
                    new AlertDialog.Builder(ui).setTitle("启动曲库").setItems(modes, (d,i) -> {
                        ui.getPreferences(0).edit().putInt("library_start", i == 3 ? -1 : i).apply();
                        if (i != 3 && (i != 0) != cloudActive) MediaServerClient.switchMode(ui, i != 0);
                        else ui.render();
                    }).show());
            settingSegmentRow(libGroup, "library", GOLD, "曲库来源",
                    new String[]{"本机", "云端"}, cloudActive ? 1 : 0, index -> {
                        boolean wantCloud = index == 1;
                        if (wantCloud != MediaServerClient.isActive(ui)) {
                            MediaServerClient.switchMode(ui, wantCloud);
                        }
                    });
        }
        if (!cloudActive && CloudOfflineCache.totalCacheStats(ui).cachedCount > 0) {
            settingRow(libGroup, "download", ACCENT, "已下载的云端音乐", "直接播放手机中的离线副本",
                    "查看", true, () -> new DownloadCenter(ui).savedLibrary(null));
        }
        if (cloudActive) {
            settingRow(libGroup, "spectrum", GOLD, "云端传输音质", null,
                    MediaServerClient.qualityShortLabel(MediaServerClient.streamQuality(ui)), true,
                    () -> MediaServerClient.showQualityDialog(ui));
            CloudOfflineCache.Stats oc = CloudOfflineCache.totalCacheStats(ui);
            settingRow(libGroup, "download", ACCENT, "下载管理",
                    ServerDownloadPanel.available(ui) ? "手机离线与 " + ServerProfiles.label(ui) + " 服务器入库进度" : "队列、失败重试与离线音乐",
                    oc.cachedCount > 0 ? oc.cachedCount + " 首" : "管理", oc.cachedCount > 0,
                    () -> MediaServerClient.showOfflineCacheManager(ui));
            settingRow(libGroup, "refresh", ACCENT, "同步云端曲库", "优先检查版本，只在曲库变化时下载索引",
                    MediaServerClient.isSyncing() ? "同步中…" : "立即同步", MediaServerClient.isSyncing(),
                    () -> MediaServerClient.syncWithUi(ui, true));
            settingRow(libGroup, "refresh", MUTED, "重新下载完整曲库", "修复曲库缓存", "重建", false,
                    () -> MediaServerClient.rebuildWithUi(ui));
        } else {
            if (ServerDownloadPanel.available(ui)) {
                settingRow(libGroup, "download", ACCENT, "下载管理", "查看当前服务器的下载和入库进度",
                        ServerProfiles.label(ui), true, () -> new QueuePanel(ui).show(true));
            }
            settingRow(libGroup, "folder", GOLD, "导入本地音乐", null, "目录 / 文件", false, ui.localScreens::importMenu);
            settingRow(libGroup, "library", ACCENT, "本机曲库工具", null, "查重 / 歌词", false, ui.localScreens::libraryTools);
            settingRow(libGroup, "note", GOLD, "更新古典曲库", null, "重扫目录", false, () -> {
                if (ui.playback != null && ui.playback.localLibrary.hasClassicalFolders()) {
                    ui.importExport.scanDirectories(ui.playback.localLibrary.classicalFolders());
                } else {
                    ui.importExport.pickFolder(true);
                }
            });
        }
        String blocked = DownloadCenter.saveOnPlayBlocked(ui);
        TextView saveOnPlay = ui.single("", 13, MUTED, false);
        saveOnPlay.setTag(SAVE_ON_PLAY_VALUE);
        settingRow(libGroup, "download", ACCENT, "边听边下载",
                blocked != null ? blocked : "本机自动保存云端曲目 · 不限量", saveOnPlay,
                () -> new DownloadCenter(ui).chooseSaveOnPlay());
        refreshSaveOnPlay();
        Uri exportDir = MusicDownload.directory(ui);
        settingRow(libGroup, "folder", GOLD, "标准音乐导出目录",
                exportDir == null ? "原文件导出 · 系统默认" : LocalMusicFiles.displayPath(exportDir),
                "选择", false, this::chooseExportDirectory);
        Uri classicalDir = MusicDownload.exportDirectory(ui, CloudMusicKind.CLASSICAL);
        settingRow(libGroup, "folder", GOLD, "古典音乐导出目录",
                classicalDir == null ? "系统默认 / 古典音乐" : LocalMusicFiles.displayPath(classicalDir) + " / 古典音乐",
                "选择", false, () -> chooseExportDirectory(true));
        settingRow(libGroup, "folder", GOLD, "标准音乐离线目录",
                "离线下载与播放预取 · " + StorageLocations.get(ui, StorageLocations.AUDIO).label,
                "选择", false, () -> StorageLocations.choose(ui, StorageLocations.AUDIO));
        settingRow(libGroup, "folder", GOLD, "古典音乐离线目录",
                "离线下载与播放预取 · " + StorageLocations.get(ui, StorageLocations.CLASSICAL).label,
                "选择", false, () -> StorageLocations.choose(ui, StorageLocations.CLASSICAL));
        settingRow(libGroup, "folder", GOLD, "封面缓存目录",
                StorageLocations.get(ui, StorageLocations.ART).label, "选择", false,
                () -> StorageLocations.choose(ui, StorageLocations.ART));
        settingRow(libGroup, "folder", GOLD, "封面缓存上限", "本机和云端共用，按需占用空间",
                ArtworkBudget.label(ui.artwork.limitMb()), true, this::chooseArtworkLimit);
        settingSwitchRow(libGroup, "offline", MUTED, "纯本地模式", "仅播本机音乐，暂停联网与云端",
                pure, ui.playback != null, (v, on) -> togglePureLocal(on));
        if (pure) {
            settingSwitchRow(libGroup, "devices", MUTED, "保留局域网遥控", "纯本地模式下仍可被局域网遥控",
                    PureLocal.lan(ui), true, (v, keep) -> {
                        if (ui.playback != null) ui.playback.setPureLocalLan(keep);
                        else PureLocal.prefs(ui).edit().putBoolean(PureLocal.LAN, keep).apply();
                    });
        }

        // 2. 音效与播放
        LinearLayout audioGroup = settingsGroup("音效与播放");
        String peqLabel = AudioPeq.shortLabel(ui);
        settingRow(audioGroup, "spectrum", GOLD, "参数均衡器 (PEQ)", null,
                peqLabel, !"PEQ".equals(peqLabel) && !peqLabel.contains("关"),
                () -> AudioPeq.showDialog(ui));
        DirectOutput direct = ui.playback == null ? null : ui.playback.directOutput;
        DirectOutput.Status dacSt = direct != null ? direct.status() : null;
        boolean dacOn = direct != null ? direct.isEnabled() : DirectOutput.isEnabled(ui);
        String dacSub = (dacSt != null && dacSt.usbConnected)
                ? ("已连接 " + dacSt.deviceName) : "绕过系统重采样，开启时旁路 PEQ";
        settingSwitchRow(audioGroup, "note", GOLD, "USB DAC 源码直通", dacSub,
                dacOn, ui.playback != null, (v, enabled) -> {
                    if (ui.playback == null) return;
                    ui.playback.setDirectOutput(enabled);
                    DirectOutput.Status next = ui.playback.directOutput.status();
                    ui.toast(enabled ? ("已开启源码直通 · " + next.headline) : "已关闭源码直通");
                    ui.render();
                });
        settingSwitchRow(audioGroup, "play", ACCENT, "无缝播放", null,
                ui.playback == null || ui.playback.gapless, ui.playback != null,
                (v, on) -> { if (ui.playback != null) ui.playback.setGapless(on); });
        if (ui.playback != null) {
            settingSwitchRow(audioGroup, "shuffle", ACCENT, "智能续播 (Auto-DJ)", null,
                    ui.playback.autoDj, true, (v, on) -> {
                        if (ui.playback != null) {
                            ui.playback.setAutoDj(on);
                            ui.toast(on ? "已开启智能续播" : "已关闭智能续播");
                        }
                    });
        }
        settingRow(audioGroup, "screensaver", ACCENT, "播放屏保", null,
                ui.screensaver.timeoutLabel(), false, this::showScreensaverMenu);

        // 3. 发现与跨端
        LinearLayout toolsGroup = settingsGroup("发现与工具");
        if (ui.devices != null) {
            boolean remote = ui.remoteScreens.remoteMode();
            settingRow(toolsGroup, "devices", remote ? GOLD : ACCENT, "切换播放设备", null,
                    remote ? ui.devices.targetName() : "本机", remote, ui.remoteScreens::showDevicePicker);
        }
        if (cloudActive && MediaServerClient.isLoggedIn(ui) && ui.activeLibrary() != null) {
            settingRow(toolsGroup, "heart", GOLD, "今日听音室", null, "每日推荐", false,
                    () -> ui.localScreens.openCloudHomeDiscoverDialog(ui.activeLibrary()));
            settingRow(toolsGroup, "sources", ACCENT, "云端跨端中心", null, "接力 / 同步", false,
                    () -> MediaServerClient.showHandoffDialog(ui));
        }
        settingRow(toolsGroup, "spectrum", ACCENT, "聆听统计", null, "", false, () -> ui.open(Page.STATS));
        if (MediaServerClient.canDownload(ui) || !cloudActive) {
            settingRow(toolsGroup, "download", ACCENT, "在线音源下载", null, "", false, () -> ui.open(Page.DOWNLOADS));
        }

        // 4. 外观与 AI
        LinearLayout prefGroup = settingsGroup("外观与智能");
        settingSegmentRow(prefGroup, "settings", GOLD, "外观主题",
                new String[]{"暗色", "亮色", "跟随系统"}, ListeningRoomColors.mode(ui), index -> {
                    if (index == ListeningRoomColors.mode(ui)) return;
                    ListeningRoomColors.saveMode(ui, index);
                    ui.recreate();
                });
        String aiVal = AiProxy.usingLocal(ui) ? "自定义 AI"
                : AiProxy.usingCloud(ui) ? "云端 AI" : "未配置";
        settingRow(prefGroup, "info", GOLD, "AI 音乐助理", null,
                aiVal, AiProxy.available(ui), ui.aiScreens::editSettings);

        // 5. 高级与系统
        LinearLayout advGroup = settingsGroup("高级与系统");
        settingRow(advGroup, "folder", MUTED, "目录与存储", null, "目录 / 并发", false, this::showStorageMenu);
        if (!pure) {
            settingRow(advGroup, "sources", MUTED, "在线音源音质", null, "TIDAL / 网易云", false, this::showOnlineQualityMenu);
        }
        boolean lanRunning = ui.playback != null && !ui.playback.remoteLink().isEmpty();
        settingRow(advGroup, "devices", lanRunning ? GOLD : MUTED, "局域网与多端连接", null,
                lanRunning ? "已开启" : "未开启", lanRunning, () -> ui.open(Page.CONNECTIONS));
        String proxy = PlayerNetwork.endpoint(ui);
        boolean proxyOn = PlayerNetwork.enabled(ui) && !proxy.isEmpty();
        settingRow(advGroup, "settings", proxyOn ? GOLD : MUTED, "应用内代理", null,
                proxyOn ? PlayerNetwork.scopeSummary(ui) : "直连", proxyOn, this::editAppProxy);
        settingRow(advGroup, "info", MUTED, "USB DAC 能力检测", null, "", false, this::showDirectOutputDiagnostics);

        // 检查更新行（复用 updateStatus 实时反馈）
        LinearLayout updRow = settingRow(advGroup, "refresh", ACCENT, "检查应用更新", null,
                updateBusy ? "检查中…" : ("v" + BuildConfig.VERSION_NAME), false, this::checkUpdate);
        ui.updateStatus = ui.text("", 12, GOLD, false);
        ui.updateStatus.setPadding(ui.dp(54), 0, ui.dp(14), ui.dp(10));
        ui.updateStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        advGroup.addView(ui.updateStatus);
        // Keep checkUpdateButton hooked cleanly for syncUpdateControls()
        ui.checkUpdateButton = null;
        updRow.setEnabled(!updateBusy);
        syncUpdateControls();
    }

    void connections() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        String username = saved.getString(ServerProfiles.key("player_account"), "");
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
            if (!ServerProfiles.origin().isEmpty()) {
                account.addView(ui.menuRow("网页遥控", "在浏览器打开多端遥控",
                        () -> ui.loginFlow.openTidalBrowser(Uri.parse(ServerProfiles.origin()))));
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

    private AlertDialog accountLogin;

    void dismissAccountLogin() {
        if (accountLogin != null) accountLogin.dismiss();
        accountLogin = null;
    }

    void playerAccountLogin() {
        if (ui.playback == null || ui.isFinishing() || ui.isDestroyed()
                || (accountLogin != null && accountLogin.isShowing())) return;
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
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("登录 " + ServerProfiles.label(ui)).setMessage(MediaServerClient.hostLabel(ui))
                .setView(fields).setNegativeButton("取消", null).setPositiveButton("登录", null).show();
        accountLogin = dialog;
        dialog.setOnDismissListener(d -> {
            password.setText("");
            if (accountLogin == dialog) accountLogin = null;
        });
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
                            if (!PureLocal.on(ui) && MediaServerClient.isCloudAuthorized(ui)) {
                                MediaServerClient.setActive(ui, true);
                            }
                            ui.remoteScreens.syncDevices();
                            MediaServerClient.refreshPermissionsAsync(ui, () -> ui.runOnUiThread(() -> {
                                if (!ui.isDestroyed()) ui.render();
                            }));
                            MediaServerClient.backgroundRefreshIfStale(ui);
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
        String key = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).getString(ServerProfiles.key("relay_key"), "");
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
