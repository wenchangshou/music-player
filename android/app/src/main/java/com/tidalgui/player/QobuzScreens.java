package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import java.util.ArrayList;
import java.util.List;

import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** Part of {@link MainActivity}: Qobuz 首页、登录与连接自检。 */
@UnstableApi
final class QobuzScreens {
    final MainActivity ui;
    private List<TidalClient.Collection> favorites = new ArrayList<>();
    private List<TidalClient.Collection> releases = new ArrayList<>();
    private String shelvesFor;
    private boolean loading;

    QobuzScreens(MainActivity ui) {
        this.ui = ui;
    }

    private QobuzClient client() {
        return new QobuzClient(ui);
    }

    void home() {
        QobuzClient qobuz = client();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, ui.dp(6));
        head.addView(ui.text("Qobuz", 25, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        if (qobuz.signedIn()) head.addView(ui.action("搜索", "搜索 Qobuz", () -> ui.openSearch(SearchSource.QOBUZ)));
        ui.content.addView(head);

        if (!qobuz.signedIn()) {
            ui.content.addView(ui.text("登录 Qobuz 付费账号后，可搜索、播放并下载最高 24bit/192kHz 的 FLAC。登录在 Qobuz 官方页面完成，App 只保存登录令牌。",
                    13, MUTED, false));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ui.dp(40));
            p.topMargin = ui.dp(12);
            ui.content.addView(ui.primary("登录 Qobuz", this::login), p);
            LinearLayout.LayoutParams q = new LinearLayout.LayoutParams(-2, ui.dp(36));
            q.topMargin = ui.dp(8);
            ui.content.addView(ui.secondary("用令牌登录", this::loginWithToken), q);
            ui.content.addView(ui.secondary("测试连接", this::diagnose), q);
            return;
        }
        ui.content.addView(ui.text(qobuz.accountLabel(), 13, MUTED, false));
        LinearLayout tools = ui.row();
        tools.setPadding(0, ui.dp(10), 0, ui.dp(4));
        LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(-2, ui.dp(34));
        b.rightMargin = ui.dp(8);
        tools.addView(ui.secondary("测试连接", this::diagnose), b);
        tools.addView(ui.secondary("退出登录", () -> new AlertDialog.Builder(ui).setTitle("退出 Qobuz？")
                .setPositiveButton("退出", (d, w) -> {
                    qobuz.signOut();
                    favorites = new ArrayList<>();
                    releases = new ArrayList<>();
                    shelvesFor = null;
                    ui.render();
                }).setNegativeButton("取消", null).show()), b);
        ui.content.addView(tools);
        loadShelves(qobuz);
        if (loading && favorites.isEmpty() && releases.isEmpty()) {
            TextView waiting = ui.text("正在读取收藏和新碟…", 13, MUTED, false);
            waiting.setPadding(0, ui.dp(8), 0, 0);
            ui.content.addView(waiting);
        }
        if (!favorites.isEmpty()) ui.homeScreens.shelf("收藏的专辑", favorites);
        if (!releases.isEmpty()) ui.homeScreens.shelf("新碟上架", releases);
    }

    private void loadShelves(QobuzClient qobuz) {
        String key = qobuz.accountLabel();
        if (loading || key.equals(shelvesFor)) return;
        loading = true;
        ui.worker.execute(() -> {
            List<TidalClient.Collection> fav = new ArrayList<>();
            List<TidalClient.Collection> news = new ArrayList<>();
            try { fav = qobuz.favoriteAlbums(); } catch (Exception ignored) {}
            try { news = qobuz.newReleases(); } catch (Exception ignored) {}
            List<TidalClient.Collection> f = fav;
            List<TidalClient.Collection> n = news;
            ui.handler.post(() -> {
                loading = false;
                shelvesFor = key;
                favorites = f;
                releases = n;
                if (!ui.isDestroyed() && ui.page == Page.HOME && ui.homeSource == SearchSource.QOBUZ) ui.render();
            });
        });
    }

    private EditText input(LinearLayout body, String hint, int type) {
        EditText field = new EditText(ui);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setInputType(type);
        body.addView(field);
        return field;
    }

    /** Qobuz's own sign-in page in a WebView; the redirect back to the web player carries the code we exchange. */
    void login() {
        ui.toast("正在打开 Qobuz 登录页…");
        ui.worker.execute(() -> {
            String url;
            try {
                url = client().oauthUrl();
            } catch (Exception e) {
                String message = UiKit.readable(e);
                ui.handler.post(() -> {
                    if (!ui.isDestroyed()) new AlertDialog.Builder(ui).setTitle("无法打开 Qobuz 登录页").setMessage(message)
                            .setPositiveButton("测试连接", (d, w) -> diagnose()).setNegativeButton("关闭", null).show();
                });
                return;
            }
            ui.handler.post(() -> {
                if (!ui.isDestroyed()) showSignIn(url);
            });
        });
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private void showSignIn(String url) {
        android.app.Dialog dialog = new android.app.Dialog(ui, android.R.style.Theme_DeviceDefault_NoActionBar);
        LinearLayout page = ui.column();
        page.setFitsSystemWindows(true);
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(16), ui.dp(8), ui.dp(8), ui.dp(8));
        head.addView(ui.text("登录 Qobuz", 17, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(ui.glyph("back", INK, 20, "关闭", dialog::dismiss), new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        page.addView(head);
        android.webkit.WebView web = new android.webkit.WebView(ui);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        boolean[] done = {false};
        web.setWebViewClient(new android.webkit.WebViewClient() {
            private boolean intercept(String target) {
                String code = QobuzClient.oauthCode(target);
                if (code == null) return false;
                if (!done[0]) {
                    done[0] = true;
                    web.stopLoading();
                    dialog.dismiss();
                    run("正在完成 Qobuz 登录…", () -> client().loginWithCode(code));
                }
                return true;
            }

            @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                return intercept(request.getUrl().toString());
            }

            @Override public void onPageStarted(android.webkit.WebView view, String target, android.graphics.Bitmap icon) {
                if (!intercept(target)) super.onPageStarted(view, target, icon);
            }
        });
        page.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(page);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(-1, -1);
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.setOnDismissListener(d -> web.destroy());
        dialog.show();
        web.loadUrl(url);
    }

    void loginWithToken() {
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
        body.addView(ui.text("在电脑浏览器登录 play.qobuz.com，按 F12 › Application › Local Storage › localuser，复制 id 和 token。",
                12, MUTED, false));
        EditText user = input(body, "用户 id", InputType.TYPE_CLASS_NUMBER);
        EditText token = input(body, "token", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(ui).setTitle("用令牌登录 Qobuz").setView(body)
                .setPositiveButton("登录", (d, w) -> run("正在验证令牌…",
                        () -> client().loginWithToken(user.getText().toString(), token.getText().toString())))
                .setNegativeButton("取消", null).show();
    }

    private interface Job {
        void run() throws Exception;
    }

    private void run(String waiting, Job job) {
        ui.toast(waiting);
        ui.worker.execute(() -> {
            String error = null;
            try {
                job.run();
            } catch (Exception e) {
                error = UiKit.readable(e);
            }
            String message = error;
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                if (message != null) {
                    new AlertDialog.Builder(ui).setTitle("Qobuz 登录失败").setMessage(message)
                            .setPositiveButton("测试连接", (d, w) -> diagnose()).setNegativeButton("关闭", null).show();
                } else {
                    ui.toast("已登录 Qobuz");
                    shelvesFor = null;
                    ui.render();
                }
            });
        });
    }

    /** Runs {@link QobuzClient#diagnose} on this device's network and shows each step. */
    void diagnose() {
        TextView report = ui.text("正在检查：抓取网页播放器 → 账号 → 搜索 → 各音质播放地址…", 13, INK, false);
        report.setTextIsSelectable(true);
        report.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        report.setLineSpacing(ui.dp(4), 1f);
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(report);
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("Qobuz 连接测试").setView(scroll)
                .setPositiveButton("关闭", null).show();
        StringBuilder text = new StringBuilder();
        Thread check = new Thread(() -> {
            QobuzClient.Report report1 = line -> ui.handler.post(() -> {
                if (text.length() == 0) report.setText("");
                text.append(text.length() == 0 ? "" : "\n\n").append(line);
                if (dialog.isShowing()) report.setText(text);
            });
            try {
                client().diagnose(report1);
            } catch (Throwable unexpected) {
                report1.line("✗ 测试中断：" + unexpected);
            }
        }, "qobuz-check");
        check.start();
    }
}
