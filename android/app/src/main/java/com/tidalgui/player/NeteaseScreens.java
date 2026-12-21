package com.tidalgui.player;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: NeteaseScreens. */
@UnstableApi
final class NeteaseScreens {
    final MainActivity ui;

    NeteaseScreens(MainActivity ui) {
        this.ui = ui;
    }

    final List<TidalClient.Collection> neteaseCreated = new ArrayList<>();
    final List<TidalClient.Collection> neteaseCollected = new ArrayList<>();
    String squareCategory = MainActivity.SQUARE_CATEGORIES[0];
    boolean showCollected;
    boolean neteasePlaylistLoading;
    boolean neteasePlaylistMore;
    int neteasePlaylistOffset;
    long neteasePlaylistUser;
    int neteasePlaylistGeneration;
    String neteasePlaylistNotice = "";

    void openNeteasePlaylists(Page target) {
        if (ui.page == target) return;
        neteasePlaylistGeneration++;
        neteasePlaylistLoading = false;
        neteasePlaylistMore = false;
        neteasePlaylistNotice = "";
        neteaseCreated.clear();
        neteaseCollected.clear();
        ui.open(target);
        loadNeteasePlaylists(false);
    }

    void neteasePlaylistPage() {
        boolean mine = ui.page == Page.NETEASE_PLAYLISTS;
        if (mine) {
            ui.content.addView(ui.tabs(new String[]{"我创建的", "我收藏的"}, showCollected ? 1 : 0, index -> {
                showCollected = index == 1;
                ui.render();
            }));
        } else {
            String[] categories = MainActivity.SQUARE_CATEGORIES;
            ui.content.addView(ui.pills(categories, java.util.Arrays.asList(categories).indexOf(squareCategory), index -> {
                squareCategory = categories[index];
                loadNeteasePlaylists(false);
            }));
        }
        NeteaseClient account = ui.remoteScreens.neteaseApi();
        if (mine && !account.signedIn()) {
            ui.empty("登录后查看个人歌单", "查看你创建和收藏的网易云歌单");
            if (account.usesDefaultBackend()) ui.content.addView(ui.primary("登录网易云", () -> showNeteaseLogin(account)));
            return;
        }
        List<TidalClient.Collection> items = mine && showCollected ? neteaseCollected : neteaseCreated;
        for (TidalClient.Collection item : items) ui.catalogueScreens.collectionRow(item);
        if (neteasePlaylistLoading) {
            if (items.isEmpty()) ui.empty("正在加载歌单…", "");
        } else if (!neteasePlaylistNotice.isEmpty()) {
            ui.empty(neteasePlaylistNotice, "");
            ui.content.addView(ui.action("重试", "重新加载歌单", () -> loadNeteasePlaylists(neteasePlaylistOffset > 0)));
        } else if (items.isEmpty() && !neteasePlaylistMore) {
            ui.empty("暂无歌单", "");
        }
        if (!neteasePlaylistLoading && neteasePlaylistMore && neteasePlaylistNotice.isEmpty()) {
            ui.content.addView(ui.action("加载更多", "加载更多歌单", () -> loadNeteasePlaylists(true)));
        }
    }

    void loadNeteasePlaylists(boolean append) {
        Page target = ui.page;
        NeteaseClient account = ui.remoteScreens.neteaseApi();
        int request = ++neteasePlaylistGeneration;
        if (!append) {
            neteaseCreated.clear();
            neteaseCollected.clear();
            neteasePlaylistOffset = 0;
            neteasePlaylistUser = 0;
            neteasePlaylistMore = false;
        }
        neteasePlaylistNotice = "";
        neteasePlaylistLoading = target == Page.NETEASE_SQUARE || account.signedIn();
        ui.render();
        if (!neteasePlaylistLoading) return;
        int offset = neteasePlaylistOffset;
        long user = neteasePlaylistUser;
        String category = squareCategory;
        ui.worker.submit(() -> {
            try {
                NeteaseClient.PlaylistPage result = target == Page.NETEASE_SQUARE
                        ? account.playlistSquare(category, offset) : account.myPlaylists(user, offset);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || neteasePlaylistGeneration != request) return;
                    neteaseCreated.addAll(result.created);
                    neteaseCollected.addAll(result.collected);
                    neteasePlaylistOffset = result.nextOffset;
                    neteasePlaylistUser = result.user;
                    neteasePlaylistMore = result.more;
                    neteasePlaylistLoading = false;
                    if (ui.page == target) ui.render();
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || neteasePlaylistGeneration != request) return;
                    neteasePlaylistNotice = "歌单加载失败 · " + UiKit.readable(error);
                    neteasePlaylistLoading = false;
                    if (ui.page == target) ui.render();
                });
            }
        });
    }

    void addShortcut(LinearLayout parent, String title, String subtitle, String icon, Runnable choose) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(13), ui.dp(14), ui.dp(10), ui.dp(13));
        card.setBackground(ui.shape(SURFACE, 15));
        TextView name = ui.text(title, 16, INK, true);
        ImageView symbol = new ImageView(ui);
        symbol.setImageDrawable(new PlayerIcon(icon, ACCENT, ui.dp(23)));
        card.addView(symbol, new LinearLayout.LayoutParams(ui.dp(23), ui.dp(23)));
        name.setPadding(0, ui.dp(9), 0, ui.dp(2));
        card.addView(name);
        card.addView(ui.text(subtitle, 13, MUTED, false));
        card.setOnClickListener(view -> choose.run());
        card.setContentDescription(title + "，" + subtitle);
        LinearLayout.LayoutParams style = new LinearLayout.LayoutParams(0, -2, 1);
        if (parent.getChildCount() > 0) style.leftMargin = ui.dp(10);
        parent.addView(card, style);
    }

    boolean hasPlayerAccount() {
        return !ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).getString(ServerProfiles.key("player_account"), "").isEmpty();
    }

    void sources() {
        ui.section("在线音乐");
        tidalSource();
        qobuzSource();
        neteaseSource();

        ui.section("本地与网络存储");
        boolean cloudMode = !PureLocal.on(ui) && !ui.remoteScreens.remoteMode() && MediaServerClient.isActive(ui);
        String libraryDetail = ui.remoteScreens.remoteMode()
                ? "当前浏览「" + ui.devices.targetName() + "」的音乐库。扫描目录在本机管理。"
                : cloudMode
                ? "当前全局已切换至云端曲库（" + MediaServerClient.hostLabel(ui) + "），可随时在右上角一键切回本机。"
                : "浏览本机音乐，或点击右上角「📱 本机 / ☁️ 云端」一键全局切换云端无损曲库。";
        LinearLayout local = ui.panel(cloudMode ? "音乐库（云端模式）" : "设备音乐库（标准源）", libraryDetail);
        if (cloudMode) {
            local.addView(ui.toolbar(ui.withIcon(ui.primary("打开音乐库", () -> ui.open(Page.LOCAL)), "library", BG),
                    ui.secondary("切回本机", () -> MediaServerClient.switchMode(ui, false))));
        } else {
            local.addView(ui.toolbar(ui.withIcon(ui.primary("打开音乐库", () -> ui.open(Page.LOCAL)), "library", BG),
                    ui.secondary("标准目录管理", () -> ui.importExport.chooseFolders(false))));
        }
        LinearLayout classical = ui.panel(cloudMode ? "古典音乐馆（云端模式）" : "古典音乐馆（古典源）",
                "独立的古典音乐馆，按作曲家、作品、指挥/乐团与多录音版本管理，随顶部「本机 / 云端」全局自动切换。");
        if (cloudMode) {
            classical.addView(ui.toolbar(
                    ui.withIcon(ui.primary("进入古典音乐馆", () -> ui.classicalScreens.openClassicalSource()), "note", BG)));
        } else {
            classical.addView(ui.toolbar(
                    ui.withIcon(ui.primary("进入古典音乐馆", () -> ui.classicalScreens.openClassicalSource()), "note", BG),
                    ui.secondary("古典目录管理", () -> ui.importExport.chooseFolders(true))));
        }
        networkSource("WebDAV", WebDavClient.loadServers(ui).size(), "添加 NAS 或网盘的 WebDAV 地址。", "添加服务器",
                () -> ui.webdavScreens.showEditWebDavServer(null), () -> {
                    ui.webdavCurrentServer = null;
                    ui.webdavCurrentPath = "";
                    ui.open(Page.WEBDAV);
                });
        networkSource("SMB 共享", SmbClient.loadServers(ui).size(), "添加局域网内的 Windows 或 NAS 共享。", "添加共享",
                () -> ui.smbScreens.showEditSmbServer(null), () -> {
                    ui.smbCurrentServer = null;
                    ui.smbCurrentPath = "";
                    ui.open(Page.SMB);
                });
        if (!hasPlayerAccount()) {
            ui.section("跨设备");
            LinearLayout account = ui.panel("播放器账号", "登录后可在电脑和手机之间遥控播放。");
            account.addView(ui.toolbar(ui.withIcon(ui.secondary("登录播放器账号", ui.settingsScreens::playerAccountLogin), "user", ACCENT)));
        }
    }

    private void tidalSource() {
        TidalClient api = ui.remoteScreens.tidalApi();
        boolean loggedIn = api != null;
        boolean cloudShared = loggedIn && api.cloudShared();
        String detail = ui.remoteScreens.lendHint();
        if (ui.remoteScreens.borrowsTidal()) {
            detail = "正在使用「" + ui.devices.targetName() + "」的登录。浏览、收藏、播放和下载均由该设备处理。";
        } else if (cloudShared) {
            detail = "已启用" + MediaServerClient.cloudTidalLabel(ui) + "，免登浏览、播放与下载（CDN 直连优先，失败自动回退云端）。";
        } else if (detail == null) {
            detail = loggedIn ? "已登录，可播放音乐并查看收藏和歌单。" : "在 TIDAL 网页上授权后，即可播放音乐并同步收藏。";
        }
        LinearLayout tidal = ui.panel("TIDAL", detail);
        Runnable browse = () -> ui.enterSource(SearchSource.TIDAL);
        Button settings = ui.secondary("账号设置", () -> ui.open(Page.ACCOUNT));
        if (loggedIn) {
            tidal.addView(ui.toolbar(ui.withIcon(ui.primary("进入 TIDAL", browse), "forward", BG), settings));
        } else {
            tidal.addView(ui.toolbar(ui.withIcon(ui.primary("登录 TIDAL", ui.loginFlow::login), "user", BG),
                    ui.secondary("音源主页", browse), settings));
        }
    }

    private void qobuzSource() {
        QobuzClient account = new QobuzClient(ui);
        boolean signedIn = account.signedIn();
        boolean cloudShared = account.cloudShared();
        String detail = "使用 Qobuz 账号登录，浏览收藏的专辑和新碟。";
        if (cloudShared) {
            detail = "已启用" + account.accountLabel() + "，免登浏览、播放与下载（CDN 直连优先，失败自动回退云端）。";
        } else if (signedIn) {
            String label = account.accountLabel();
            detail = label.isEmpty() ? "已登录" : "已登录 · " + label;
        }
        LinearLayout qobuz = ui.panel("Qobuz", detail);
        Runnable browse = () -> ui.enterSource(SearchSource.QOBUZ);
        if (signedIn) {
            if (cloudShared) {
                qobuz.addView(ui.toolbar(ui.withIcon(ui.primary("进入 Qobuz", browse), "forward", BG),
                        ui.secondary("测试连接", ui.qobuzScreens::diagnose),
                        ui.secondary("本机登录", ui.qobuzScreens::login)));
            } else {
                qobuz.addView(ui.toolbar(ui.withIcon(ui.primary("进入 Qobuz", browse), "forward", BG),
                        ui.secondary("测试连接", ui.qobuzScreens::diagnose)));
            }
        } else {
            qobuz.addView(ui.toolbar(ui.withIcon(ui.primary("登录 Qobuz", ui.qobuzScreens::login), "user", BG),
                    ui.secondary("音源主页", browse)));
        }
    }

    private void neteaseSource() {
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        NeteaseClient account = new NeteaseClient(ui);
        boolean borrowed = ui.remoteScreens.borrowsNetease();
        boolean cloudShared = account.cloudShared();
        boolean needsEndpoint = NeteaseClient.defaultBase().isEmpty() && prefs.getString(NeteaseClient.settingKey(), "").isEmpty() && !cloudShared;
        String detail;
        if (account.ownSignedIn()) detail = "已登录，可收听每日推荐并查看个人歌单。";
        else if (cloudShared) detail = "已启用" + MediaServerClient.cloudNeteaseLabel(ui) + "，免登查看歌单、播放和下载（直连网易云 CDN）。";
        else if (borrowed) detail = "正在使用「" + ui.devices.targetName() + "」的登录，可查看该设备账号的每日推荐和歌单。";
        else if (needsEndpoint) detail = "填写网易云接口地址后，即可浏览推荐歌单。";
        else detail = "可浏览推荐歌单，播放权限取决于账号。";
        LinearLayout netease = ui.panel("网易云音乐", detail);
        Runnable browse = () -> ui.enterSource(SearchSource.NETEASE);
        List<Button> actions = new ArrayList<>();
        boolean offerLogin = account.usesDefaultBackend() && !account.ownSignedIn();
        if (needsEndpoint && !borrowed) {
            actions.add(ui.withIcon(ui.primary("设置接口", this::configureNetease), "settings", BG));
            actions.add(ui.secondary("音源主页", browse));
        } else {
            if (offerLogin && !borrowed && !cloudShared) {
                actions.add(ui.withIcon(ui.primary("扫码登录", () -> showNeteaseLogin(account)), "user", BG));
                actions.add(ui.secondary("音源主页", browse));
            } else {
                actions.add(ui.withIcon(ui.primary("进入网易云", browse), "forward", BG));
                if (offerLogin) actions.add(ui.secondary("在本机登录", () -> showNeteaseLogin(account)));
            }
            actions.add(ui.secondary("接口设置", this::configureNetease));
        }
        if (account.ownSignedIn()) {
            actions.add(ui.secondary("退出登录", () -> new AlertDialog.Builder(ui)
                    .setTitle("退出网易云登录？").setNegativeButton("取消", null)
                    .setPositiveButton("退出", (dialog, which) -> {
                        prefs.edit().remove(NeteaseClient.sessionKey()).apply();
                        ui.render();
                    }).show()));
        }
        netease.addView(ui.toolbar(actions.toArray(new Button[0])));
    }

    private void networkSource(String title, int count, String setupHint, String addLabel, Runnable add, Runnable browse) {
        LinearLayout panel = ui.panel(title, count == 0 ? setupHint : "已添加 " + count + " 个连接");
        if (count == 0) {
            panel.addView(ui.toolbar(ui.withIcon(ui.primary(addLabel, add), "plus", BG)));
        } else {
            panel.addView(ui.toolbar(ui.withIcon(ui.primary("浏览文件", browse), "folder", BG), ui.secondary(addLabel, add)));
        }
    }

    void showNeteaseLogin(NeteaseClient api) {
        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8));
        TextView status = new TextView(ui);
        status.setTextColor(MUTED);
        body.addView(status);
        ImageView qr = new ImageView(ui);
        qr.setContentDescription("网易云登录二维码");
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setVisibility(View.GONE);
        body.addView(qr, new LinearLayout.LayoutParams(-1, ui.dp(220)));
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("登录网易云")
                .setView(body).setNegativeButton("关闭", null).setNeutralButton("刷新二维码", null).show();
        Button retry = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);

        final class Login {
            private Future<?> request;
            private int attempt;
            private long deadline;

            void cancel() {
                attempt++;
                if (request != null) request.cancel(true);
            }

            boolean active(int id) {
                return id == attempt && dialog.isShowing() && !ui.isDestroyed();
            }

            void start() {
                cancel();
                int id = attempt;
                status.setText("正在生成二维码…");
                qr.setVisibility(View.GONE);
                request = ui.worker.submit(() -> {
                    try {
                        org.json.JSONObject data = api.startLogin();
                        String image = data.getString("qr");
                        if (!image.startsWith("data:image/png;base64,") || image.length() > 200000) {
                            throw new java.io.IOException("二维码格式无效");
                        }
                        byte[] bytes = android.util.Base64.decode(image.substring(22), android.util.Base64.DEFAULT);
                        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (bitmap == null) throw new java.io.IOException("无法读取二维码");
                        String proof = data.getString("proof");
                        ui.handler.post(() -> {
                            if (!active(id)) return;
                            qr.setImageBitmap(bitmap);
                            qr.setVisibility(View.VISIBLE);
                            status.setText("请用另一台设备上的网易云音乐 App 扫码，并确认登录。");
                            deadline = android.os.SystemClock.elapsedRealtime() + 170000;
                            schedule(id, proof);
                        });
                    } catch (Exception error) {
                        ui.handler.post(() -> { if (active(id)) status.setText("登录失败 · " + UiKit.readable(error)); });
                    }
                });
            }

            void schedule(int id, String proof) {
                ui.handler.postDelayed(() -> {
                    if (!active(id)) return;
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                        expire();
                        return;
                    }
                    request = ui.worker.submit(() -> {
                        try {
                            org.json.JSONObject result = api.pollLogin(proof);
                            ui.handler.post(() -> update(id, proof, result));
                        } catch (Exception error) {
                            ui.handler.post(() -> {
                                if (!active(id)) return;
                                status.setText("正在重新连接网易云…");
                                schedule(id, proof);
                            });
                        }
                    });
                }, 2500);
            }

            void expire() {
                qr.setVisibility(View.GONE);
                status.setText("二维码已过期，请刷新后重新扫码。");
            }

            void update(int id, String proof, org.json.JSONObject result) {
                if (!active(id)) return;
                switch (result.optInt("code")) {
                    case 800:
                        expire();
                        return;
                    case 801:
                        status.setText("请用另一台设备上的网易云音乐 App 扫码，并确认登录。");
                        break;
                    case 802:
                        status.setText("已扫码，请在网易云音乐 App 中确认。");
                        break;
                    case 803:
                        String session = result.optString("session");
                        if (!session.matches("[A-Za-z0-9._~%+-]{16,4096}")) {
                            status.setText("未能取得登录会话，请刷新后再试。");
                            return;
                        }
                        ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).edit()
                                .putString(NeteaseClient.sessionKey(), session).apply();
                        dialog.dismiss();
                        if (ui.page == Page.NETEASE_PLAYLISTS) loadNeteasePlaylists(false);
                        else ui.render();
                        ui.toast("已登录网易云");
                        return;
                    default:
                        status.setText("网易云未能完成授权，请刷新二维码重试。");
                        return;
                }
                schedule(id, proof);
            }
        }

        Login login = new Login();
        retry.setOnClickListener(view -> login.start());
        dialog.setOnDismissListener(ignored -> login.cancel());
        login.start();
    }

    void configureNetease() {
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        EditText address = new EditText(ui);
        address.setSingleLine(true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        boolean hasDefault = !NeteaseClient.defaultBase().isEmpty();
        address.setHint(hasDefault ? NeteaseClient.defaultBase() : "HTTPS 接口地址");
        address.setText(prefs.getString(NeteaseClient.settingKey(), ""));
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("网易云接口")
                .setMessage(hasDefault ? "留空使用播放器默认后台。" : "填写提供网易云服务的 HTTPS 地址。").setView(address)
                .setNegativeButton("取消", null).setPositiveButton("保存", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try {
                String value = address.getText().toString().trim();
                String endpoint = value.isEmpty() ? "" : NeteaseClient.validateBase(value);
                prefs.edit().putString(NeteaseClient.settingKey(), endpoint).apply();
                dialog.dismiss();
                if ((ui.page == Page.SEARCH && ui.searchSource == SearchSource.NETEASE)
                        || (ui.page == Page.COLLECTION && ui.collection.isNetease())) ui.catalogueScreens.load(false);
                else ui.render();
            } catch (java.io.IOException invalid) {
                address.setError(invalid.getMessage());
            }
        });
    }
}
