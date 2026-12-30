package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Switch;

import androidx.media3.common.util.UnstableApi;

import java.io.IOException;
import java.util.Date;
import java.util.Locale;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.DANGER;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** The home response is the source of truth. Each dialog works on its own immutable draft. */
@UnstableApi
final class RecommendationControls {
    private static final String[] GROUPS = {"熟悉歌曲", "久未听", "新发现"};
    private static final String[] TASTES = {"均衡", "偏近期", "偏长期"};
    private static final String[] FATIGUES = {"适中", "轻度", "较强", "关闭"};
    private final MainActivity ui;
    private final ServerProfiles.Profile owner;
    private final String user;
    private final LocalLibrary library;
    private final RecommendationTuning saved, effective;
    private final boolean learning;
    private final Runnable onChange;

    RecommendationControls(MainActivity ui, ServerProfiles.Profile owner, String user, LocalLibrary library,
                           RecommendationTuning saved, RecommendationTuning effective, boolean learning, Runnable onChange) {
        this.ui = ui;
        this.owner = owner;
        this.user = user;
        this.library = library;
        this.saved = saved;
        this.effective = effective;
        this.learning = learning && saved.smartSupported;
        this.onChange = onChange;
    }

    private boolean current() {
        return owner.active() && !ui.isDestroyed() && !ui.isFinishing() && ui.playback != null
                && library == ui.playback.mediaServerLibrary && !user.isEmpty() && user.equals(CloudPersonal.account(ui));
    }

    Button adjustButton() {
        return ui.action("调整推荐", "调整推荐", () -> {
            if (current()) new Editor().show();
        });
    }

    LinearLayout summary() {
        LinearLayout row = ui.row();
        boolean paused = saved.paused(System.currentTimeMillis() / 1000);
        String label = paused ? "暂停计入偏好至 " + android.text.format.DateFormat.getTimeFormat(ui)
                .format(new Date(saved.pauseUntil * 1000))
                : (learning && saved.smartMix ? (effective == saved ? "智能 · 积累样本中\n" : "智能 · 当前比例\n") : "")
                + String.format(Locale.ROOT, "熟悉 %d%% · 久未听 %d%% · 新发现 %d%%",
                effective.share(0), effective.share(1), effective.share(2));
        row.addView(ui.text(label, 12, paused ? ACCENT : MUTED, paused), new LinearLayout.LayoutParams(0, -2, 1));
        String action = paused ? "恢复计入偏好" : "本次不计入偏好";
        Button toggle = ui.action(action, action, () -> {
            if (!current()) return;
            AlertDialog dialog = new AlertDialog.Builder(ui).setTitle(action)
                    .setMessage(paused ? "同账号所有设备接下来开始的播放将重新计入偏好。"
                            : "同账号 2 小时内开始的播放只记入历史，不影响推荐。红心仍生效，可提前恢复。")
                    .setNegativeButton("取消", null).setPositiveButton(paused ? "恢复" : "暂停 2 小时", null).show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> send(dialog, saved, !paused));
        });
        toggle.setTextSize(12);
        row.addView(toggle);
        return row;
    }

    private void send(AlertDialog dialog, RecommendationTuning draft, Boolean pauseLearning) {
        if (!current()) { dialog.dismiss(); return; }
        Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (!save.isEnabled()) return;
        save.setEnabled(false);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setTitle("正在同步…");
        Context app = ui.getApplicationContext();
        ui.worker.execute(() -> {
            try {
                RecommendationTuning result;
                synchronized (owner.media.syncLock) {
                    if (!owner.active()) throw new IOException();
                    result = RecommendationTuning.from(CloudPersonal.request(app, user, draft.request(pauseLearning)));
                }
                if (result == null || result.version < saved.version || (pauseLearning == null && !draft.sameSettings(result)))
                    throw new IOException();
                ui.handler.post(() -> {
                    dialog.dismiss();
                    if (!current()) return;
                    if (ui.playback != null) ui.playback.radio.tuning(user, result);
                    ui.toast(pauseLearning == null ? "推荐设置已同步" : pauseLearning ? "已暂停计入偏好 2 小时" : "已恢复计入偏好");
                    reload();
                });
            } catch (Exception failure) {
                boolean conflict = failure instanceof MediaServerClient.ControlFailure
                        && ((MediaServerClient.ControlFailure) failure).status == 409;
                ui.handler.post(() -> {
                    dialog.dismiss();
                    if (!current()) return;
                    ui.toast(conflict ? "已保留其他设备刚修改的设置" : "暂时无法确认同步，请刷新后重试");
                    reload();
                });
            }
        });
    }

    private void reload() {
        ui.homeScreens.invalidatePersonal();
        if (ui.page == Page.HOME) ui.homeScreens.refreshPersonal();
        if (onChange != null) onChange.run();
    }

    private final class Editor {
        private final LinearLayout form = ui.column();
        private final SeekBar[] sliders = new SeekBar[3];
        private final EditText[] numbers = new EditText[3];
        private final TextView total = ui.text("", 12, MUTED, false);
        private final Button taste = choice("听歌口味", TASTES, true);
        private final Button fatigue = choice("听腻降频", FATIGUES, false);
        private RecommendationTuning draft = saved;
        private Button save;
        private Switch smart;
        private boolean binding;

        void show() {
            ScrollView scroll = new ScrollView(ui);
            scroll.addView(form);
            form.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(6));
            form.setFocusableInTouchMode(true);
            if (learning) {
                smart = new Switch(ui);
                smart.setText("智能调整比例");
                smart.setTextSize(15);
                smart.setTextColor(INK);
                smart.setMinimumHeight(ui.dp(48));
                smart.setOnCheckedChangeListener((v, value) -> {
                    if (!binding) {
                        draft = draft.smart(value);
                        validate();
                    }
                });
                form.addView(smart);
                form.addView(ui.text("根据推荐后的主动重听和红心，在基础比例附近微调。关闭后按基础比例推荐。", 12, MUTED, false));
            }
            LinearLayout header = ui.row();
            header.addView(ui.text(learning ? "随心听基础比例" : "随心听比例", 15, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
            header.addView(ui.action("恢复默认", "恢复默认", () -> {
                draft = saved.defaults();
                display();
            }));
            form.addView(header);
            for (int i = 0; i < sliders.length; i++) addSlider(i);
            form.addView(total);
            form.addView(ui.text("最多 20 首，歌曲不足时会少选。设为 0% 的类别不参与。", 12, MUTED, false));
            addSetting("听歌口味", taste, "选择更看重近期喜好还是长期偏爱。");
            addSetting("听腻降频", fatigue, "近期反复听的歌曲暂时少推荐，过段时间再出现。");
            form.addView(ui.text("同账号同步，当前播放队列保持不变。", 12, MUTED, false));
            AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("调整推荐").setView(scroll)
                    .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            dialog.show();
            save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setOnClickListener(v -> {
                if (save.isEnabled()) {
                    form.setVisibility(android.view.View.GONE);
                    send(dialog, draft, null);
                }
            });
            display();
        }

        private Button choice(String title, String[] values, boolean isTaste) {
            return ui.action("", title, () -> ActionSheet.choose(ui, title, values, isTaste ? draft.taste : draft.fatigue,
                    i -> {
                        draft = isTaste ? draft.choices(i, draft.fatigue) : draft.choices(draft.taste, i);
                        validate();
                    }));
        }

        private void addSetting(String name, Button choice, String hint) {
            LinearLayout row = ui.row();
            row.addView(ui.text(name, 14, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(choice);
            form.addView(row);
            TextView note = ui.text(hint, 12, MUTED, false);
            note.setPadding(0, 0, 0, ui.dp(8));
            form.addView(note);
        }

        private void addSlider(int index) {
            LinearLayout row = ui.row();
            row.addView(ui.text(GROUPS[index], 13, INK, false), new LinearLayout.LayoutParams(ui.dp(62), -2));
            SeekBar bar = sliders[index] = new SeekBar(ui);
            bar.setMax(100);
            bar.setContentDescription(GROUPS[index] + "比例");
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                // Anchor the whole gesture so rounding near 100% cannot erase an earlier share.
                RecommendationTuning anchor;
                @Override public void onStartTrackingTouch(SeekBar v) { anchor = draft; }
                @Override public void onStopTrackingTouch(SeekBar v) { anchor = null; }
                @Override public void onProgressChanged(SeekBar v, int value, boolean userChange) {
                    if (userChange && !binding) {
                        draft = (anchor == null ? draft : anchor).adjust(index, value);
                        display();
                    }
                }
            });
            row.addView(bar, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
            EditText number = numbers[index] = new EditText(ui);
            number.setContentDescription(GROUPS[index] + "百分比");
            number.setSingleLine(true);
            number.setInputType(InputType.TYPE_CLASS_NUMBER);
            number.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
            number.setSelectAllOnFocus(true);
            number.setTextSize(14);
            number.setGravity(Gravity.CENTER);
            number.setTextColor(INK);
            number.addTextChangedListener(new TextWatcher() {
                @Override public void afterTextChanged(Editable s) { if (!binding) validate(); }
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            });
            row.addView(number, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            row.addView(ui.text("%", 13, MUTED, false));
            form.addView(row);
        }

        private void display() {
            binding = true;
            if (smart != null) smart.setChecked(draft.smartMix);
            for (int i = 0; i < numbers.length; i++) {
                numbers[i].setText(String.format(Locale.ROOT, "%d", draft.share(i)));
                sliders[i].setProgress(draft.share(i));
            }
            binding = false;
            validate();
        }

        private void validate() {
            int[] values = new int[3];
            for (int i = 0; i < numbers.length; i++) {
                try { values[i] = Integer.parseInt(numbers[i].getText().toString()); }
                catch (NumberFormatException empty) { values[i] = -1; }
                sliders[i].setProgress(values[i]);
            }
            RecommendationTuning candidate = draft.exact(values);
            if (candidate != null) draft = candidate;
            String tip = candidate != null ? "合计 100% · 拖动自动配平，点数字可精确填写。"
                    : values[0] < 0 || values[1] < 0 || values[2] < 0 ? "请填写三项比例。"
                    : "当前合计 " + (values[0] + values[1] + values[2]) + "%，请调整至 100%。";
            total.setText(tip);
            total.setTextColor(candidate == null ? DANGER : MUTED);
            String tasteLabel = TASTES[draft.taste] + " ▾";
            String fatigueLabel = FATIGUES[draft.fatigue] + " ▾";
            taste.setText(tasteLabel);
            fatigue.setText(fatigueLabel);
            save.setEnabled(candidate != null && !saved.sameSettings(draft));
        }
    }
}
