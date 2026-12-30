package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.media3.common.util.UnstableApi;

import java.util.Date;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.DANGER;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.PersonalSync.Action;

/** Temporary pairing UI. Long-lived server credentials stay on Home and the cloud server. */
@UnstableApi
final class PersonalSyncDialog {
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private final String user, token;
    private final LinearLayout panel;
    private final AlertDialog dialog;
    private final Runnable expire = () -> expired();

    static void show(MainActivity ui) {
        String token = MediaServerClient.token(ui);
        String user = CloudPersonal.account(ui);
        if (user.isEmpty() || token.isEmpty()) {
            ui.toast("请登录有曲库权限的听音室账号");
            return;
        }
        new PersonalSyncDialog(ui, user, token);
    }

    private PersonalSyncDialog(MainActivity ui, String user, String token) {
        this.ui = ui;
        this.user = user;
        this.token = token;
        panel = ui.column();
        panel.setPadding(ui.dp(22), ui.dp(8), ui.dp(22), ui.dp(12));
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(panel);
        dialog = new AlertDialog.Builder(ui).setTitle("跨服同步").setView(scroll)
                .setNegativeButton("关闭", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LifecycleEventObserver lifecycle = (source, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss();
        };
        ui.getLifecycle().addObserver(lifecycle);
        dialog.setOnDismissListener(d -> {
            ui.getLifecycle().removeObserver(lifecycle);
            ui.handler.removeCallbacks(expire);
            panel.removeAllViews();
        });
        dialog.show();
        // The form arrives after the status request. AlertDialog initially sees no editor.
        dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        refresh();
    }

    private boolean current() {
        return owner.active() && !owner.media.leaving && !ui.isDestroyed() && !ui.isFinishing()
                && user.equals(CloudPersonal.account(ui)) && token.equals(MediaServerClient.token(ui));
    }

    private void reset() {
        ui.handler.removeCallbacks(expire);
        panel.removeAllViews();
        panel.addView(ui.text(user + " · " + owner.origin, 13, ACCENT, true));
    }

    private void note(String text, int color) {
        TextView label = ui.text(text, 14, color, false);
        label.setPadding(0, ui.dp(8), 0, ui.dp(10));
        panel.addView(label);
    }

    private void refresh() { send(Action.STATUS, ""); }

    private void send(Action action, String code) {
        if (!current()) { dialog.dismiss(); return; }
        reset();
        note(action == Action.SYNC ? "正在同步两端的听歌数据…" : "正在连接服务器…", MUTED);
        ui.worker.execute(() -> {
            try {
                if (!current()) {
                    ui.handler.post(dialog::dismiss);
                    return;
                }
                PersonalSync result = PersonalSync.execute(
                        PersonalSync.request(owner.origin, user, token, action, code), user, action);
                ui.handler.post(() -> {
                    if (!current()) { dialog.dismiss(); return; }
                    if (result.linked || action == Action.UNLINK) {
                        ui.homeScreens.invalidatePersonal();
                        ui.versions.onForeground();
                        if (ui.page == Page.HOME) ui.homeScreens.refreshPersonal();
                    }
                    if (dialog.isShowing()) display(result);
                });
            } catch (Exception failure) {
                int status = failure instanceof MediaServerClient.ControlFailure
                        ? ((MediaServerClient.ControlFailure) failure).status : 0;
                ui.handler.post(() -> {
                    if (!current()) { dialog.dismiss(); return; }
                    if (!dialog.isShowing()) return;
                    reset();
                    note(PersonalSync.problem(action, status), DANGER);
                    panel.addView(ui.action("刷新状态", "刷新状态", this::refresh));
                });
            }
        });
    }

    private void display(PersonalSync state) {
        reset();
        if (state.linked) {
            note(state.home ? "Home 已绑定云端 " + state.cloudOrigin : "云端已绑定 Home", INK);
            String last = state.lastSync > 0 ? android.text.format.DateFormat
                    .format("yyyy-MM-dd HH:mm", new Date(state.lastSync * 1000L)).toString() : "等待首次同步";
            note("上次同步  " + last + "\n待匹配记录  " + state.pending + " 项", MUTED);
            if (!state.error.isEmpty()) note(state.error, DANGER);
            if (state.pending > 0) note("暂未匹配的记录会保留，曲库更新后再尝试匹配。", MUTED);
            if (state.home) panel.addView(ui.primary("立即同步", () -> send(Action.SYNC, "")));
            else note("Home 会主动同步。需要立即更新时，请在 Home 端操作。", MUTED);
            panel.addView(ui.toolbar(ui.action("刷新状态", "刷新状态", this::refresh),
                    ui.action("解除绑定", "解除绑定", () -> confirmUnlink(state))));
            return;
        }
        if (!state.code.isEmpty()) { showCode(state); return; }
        note("双向同步听歌记录、喜欢、偏爱版本和推荐偏好。双方升级到 0.8.7 后也会同步画像与学习记录。音乐文件和队列各自保留。", INK);
        if (state.canIssue) {
            note("第一步 · 在云端登录，生成一次性配对码。", MUTED);
            panel.addView(ui.secondary("生成配对码", () -> send(Action.ISSUE, "")));
        }
        if (state.canLink) {
            note("第二步 · 切到 Home，用同名账号输入来自 " + state.cloudOrigin + " 的配对码。", MUTED);
            if (owner.origin.startsWith("http://")) note("当前连接未加密，请仅在可信局域网内绑定。", DANGER);
            EditText input = new EditText(ui);
            input.setSingleLine(true);
            input.setHint("12 位配对码");
            input.setContentDescription("输入云端配对码");
            input.setTextColor(INK);
            input.setHintTextColor(MUTED);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setSaveEnabled(false);
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(32)});
            input.setImeOptions(EditorInfo.IME_ACTION_DONE);
            if (Build.VERSION.SDK_INT >= 26) {
                input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
                input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            }
            panel.addView(input);
            Button link = ui.primary("绑定并同步", () -> {
                String code = PersonalSync.normalize(input.getText().toString());
                if (code.isEmpty()) {
                    input.setError("请输入 12 位英文字母或数字");
                    return;
                }
                ui.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(), 0);
                input.setText("");
                send(Action.LINK, code);
            });
            panel.addView(link);
            input.setOnEditorActionListener((v, action, event) -> {
                if (action != EditorInfo.IME_ACTION_DONE) return false;
                return link.performClick();
            });
        }
        panel.addView(ui.action("刷新状态", "刷新状态", this::refresh));
    }

    private void confirmUnlink(PersonalSync state) {
        reset();
        note("解除 Home 与云端的绑定？两端会停止同步，已经同步的记录和偏好仍会保留。", INK);
        panel.addView(ui.toolbar(ui.secondary("取消", () -> display(state)),
                ui.action("确认解绑", "确认解绑", () -> send(Action.UNLINK, ""))));
    }

    private void showCode(PersonalSync state) {
        long remaining = Math.min(600_000L, state.expiresAt * 1000L - System.currentTimeMillis());
        if (remaining <= 0) { expired(); return; }
        String code = state.code;
        TextView shown = ui.text(code.substring(0, 4) + " " + code.substring(4, 8) + " " + code.substring(8),
                22, INK, true);
        shown.setGravity(Gravity.CENTER);
        shown.setPadding(0, ui.dp(18), 0, ui.dp(8));
        shown.setSaveEnabled(false);
        panel.addView(shown);
        note("有效至 " + android.text.format.DateFormat.getTimeFormat(ui).format(new Date(state.expiresAt * 1000L))
                + "，限用一次。请勿转发。", MUTED);
        note("切换到 Home，用同名账号在「跨服同步」中输入配对码。", INK);
        panel.addView(ui.primary("复制配对码", () -> {
            if (!current()) { dialog.dismiss(); return; }
            if (System.currentTimeMillis() >= state.expiresAt * 1000L) { expired(); return; }
            ClipboardManager clipboard = (ClipboardManager) ui.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = ClipData.newPlainText("听音室一次性配对码", code);
            if (Build.VERSION.SDK_INT >= 24) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            clipboard.setPrimaryClip(clip);
            if (Build.VERSION.SDK_INT < 33) ui.toast("已复制配对码");
        }));
        panel.addView(ui.action("切换服务器", "切换服务器", () -> {
            dialog.dismiss();
            if (current()) new ServerPicker(ui).show();
        }));
        ui.handler.postDelayed(expire, remaining);
    }

    private void expired() {
        if (!current()) { dialog.dismiss(); return; }
        if (!dialog.isShowing()) return;
        reset();
        note("配对码已过期。刷新状态后可重新生成。", MUTED);
        panel.addView(ui.action("刷新状态", "刷新状态", this::refresh));
    }
}
