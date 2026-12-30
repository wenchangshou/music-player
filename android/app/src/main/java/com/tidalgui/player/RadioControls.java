package com.tidalgui.player;

import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import java.util.Arrays;

import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** The home and full-player views operate the same local session, including while the UI is recreated. */
@UnstableApi
final class RadioControls extends LinearLayout {
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private final String user, token;
    private final PlaybackService player;
    private final RadioSession.Defaults defaults;
    private final long pausedUntil;
    private long revision = -1;
    private int index = -2;

    RadioControls(MainActivity ui, CloudPersonal.Home home) {
        super(ui);
        this.ui = ui;
        player = ui.playback;
        user = CloudPersonal.account(ui);
        token = MediaServerClient.token(ui);
        defaults = home == null ? null : home.radio;
        pausedUntil = home == null || home.tuning == null ? 0 : home.tuning.pauseUntil;
        setOrientation(VERTICAL);
        if (home != null) setPadding(0, 0, 0, ui.dp(6));
        refresh();
    }

    private boolean current() {
        return player != null && player == ui.playback && !ui.isDestroyed() && !ui.isFinishing()
                && owner.active() && !user.isEmpty() && user.equals(CloudPersonal.account(ui))
                && token.equals(MediaServerClient.token(ui)) && !ui.remoteScreens.remoteMode();
    }

    void refresh() {
        if (!current()) { setVisibility(GONE); return; }
        RadioController radio = player.radio;
        boolean on = radio.active() || radio.loading();
        if (!on && defaults == null) { setVisibility(GONE); return; }
        if (revision == radio.revision && index == player.index && getVisibility() == VISIBLE) return;
        setVisibility(VISIBLE);
        revision = radio.revision;
        index = player.index;
        removeAllViews();
        int mode = on ? radio.mode() : defaults.mode;
        String name = radio.dnaStation() ? "DNA 电台" : radio.soundStation() ? "听感电台" : RadioSession.LABELS[mode];
        LinearLayout row = ui.row();
        addView(row);
        if (!on) {
            Button start = ui.primary("播放" + name, () -> start(mode));
            ui.withIcon(start, "play", start.getCurrentTextColor());
            add(row, start, 1.6f);
            add(row, ui.secondary("切换电台 ▾", this::choose), 1);
        } else {
            Button choose = ui.secondary(radio.loading() ? name + " · 加载中" : name + "  ▾", this::choose);
            choose.setEnabled(!radio.loading());
            add(row, choose, 1.45f);
            add(row, ui.action("停止电台", "停止电台并保留手动队列", () -> {
                if (!current()) return;
                radio.stop();
                ui.toast("电台已停止，保留当前播放和手动队列");
            }), 1);
        }
        if (!radio.status.isEmpty()) {
            LinearLayout line = ui.row();
            line.addView(ui.text(radio.status, 13, MUTED, false), new LayoutParams(0, -2, 1));
            line.addView(ui.action("重试", "重试电台", () -> {
                if (current()) radio.retry(user, pausedUntil);
            }));
            addView(line);
        }
        if (!radio.active()) return;
        RadioSession.Song song = radio.song();
        String note = song == null ? "正在播放手动加入的歌曲" : song.reason;
        boolean adjust = song != null && ui.homeScreens.scene() != null;
        if (adjust || !note.isEmpty()) {
            LinearLayout line = ui.row();
            TextView reason = ui.lines(note, 13, MUTED, false, 2);
            reason.setPadding(ui.dp(5), ui.dp(5), ui.dp(5), 0);
            line.addView(reason, new LayoutParams(0, -2, 1));
            if (adjust) {
                Button more = ui.iconButton("more", "为什么推荐 · 调整偏好", () -> {
                    if (current() && radio.song() == song)
                        MusicProfileDialog.feedback(ui, song.track, song.reason).run();
                });
                line.addView(more, new LayoutParams(ui.dp(44), ui.dp(44)));
            }
            addView(line);
        }
        LinearLayout choices = ui.row();
        for (int i = 0; i < RadioSession.ACTIONS.length; i++) {
            String label = RadioSession.ACTIONS[i], steer = RadioSession.STEERS[i];
            Button action = ui.action(label, label, () -> {
                if (current()) radio.steer(steer);
            });
            action.setEnabled(!radio.loading());
            add(choices, action, i == 0 ? .8f : 1.1f);
        }
        addView(choices);
    }

    private void add(LinearLayout row, Button button, float weight) {
        button.setPadding(ui.dp(3), 0, ui.dp(3), 0);
        LayoutParams cell = new LayoutParams(0, -2, weight);
        if (row.getChildCount() > 0) cell.setMarginStart(ui.dp(5));
        row.addView(button, cell);
    }

    private void start(int mode) {
        if (current() && (defaults != null || player.radio.active())) player.radio.start(user, mode, pausedUntil);
    }

    private void choose() {
        if (!current() || player.radio.loading()) return;
        boolean active = player.radio.active();
        int count = RadioSession.MODES.length;
        String[] names = Arrays.copyOf(RadioSession.LABELS, defaults == null ? count : count + 1);
        if (defaults != null) names[count] = "设置默认电台 · " + RadioSession.LABELS[defaults.mode];
        ActionSheet.choose(ui, active ? "切换电台 · 从后续曲目生效" : "私人电台 · 选台播放",
                names, active ? (player.radio.dnaStation() || player.radio.soundStation() ? -1 : player.radio.mode()) : defaults.mode, choice -> {
                    if (!current() || player.radio.active() != active) return;
                    if (choice < count) start(choice);
                    else ActionSheet.choose(ui, "设置默认电台 · 同账号同步", RadioSession.LABELS, defaults.mode,
                            this::saveDefault);
                });
    }

    private void saveDefault(int mode) {
        if (!current() || defaults == null || mode == defaults.mode) return;
        ui.worker.execute(owner.wrap(() -> {
            String response;
            try {
                synchronized (owner.media.syncLock) {
                    if (!owner.active() || !token.equals(MediaServerClient.token(ui))) return;
                    RadioSession.Defaults updated = RadioSession.Defaults.parse(
                            CloudPersonal.request(ui, user, defaults.save(mode)));
                    if (updated == null || updated.version < defaults.version || updated.mode != mode)
                        throw new IllegalStateException();
                }
                response = "默认电台已同步 · " + RadioSession.LABELS[mode];
            } catch (Exception error) {
                boolean conflict = error instanceof MediaServerClient.ControlFailure
                        && ((MediaServerClient.ControlFailure) error).status == 409;
                response = conflict ? "其他设备刚更新了默认电台，已刷新" : "未能确认默认电台，请刷新后重试";
            }
            String message = response;
            ui.handler.post(() -> {
                if (!current()) return;
                ui.toast(message);
                ui.homeScreens.invalidatePersonal();
                if (ui.page == Page.HOME) ui.homeScreens.refreshPersonal();
            });
        }));
    }
}
