package com.tidalgui.player;

import android.app.AlertDialog;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONObject;

import java.util.List;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** A song menu can open from anywhere in the catalogue. Browsing must not replace Home's
 * current-song shelf, associated play attribution, or the player's queue. */
@UnstableApi
final class SoundMatches {
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private final String user, token;
    private final PlaybackService player;
    private final TidalClient.Track seed;
    private AlertDialog dialog;
    private LinearLayout panel;
    private ScrollView scroll;
    private int request;

    private SoundMatches(MainActivity ui, TidalClient.Track track) {
        this.ui = ui;
        user = CloudPersonal.account(ui);
        token = MediaServerClient.token(ui);
        player = ui.playback;
        seed = track;
    }

    static void addMenu(MainActivity ui, TidalClient.Track track, List<String> names, List<Runnable> actions) {
        if (ui.homeScreens.sound() == null || ui.remoteScreens.remoteMode()) return;
        SoundMatches matches = new SoundMatches(ui, track);
        names.add("找听感相似");
        actions.add(matches::open);
        names.add("以此歌开台");
        actions.add(matches::startRadio);
        SoundProfile.Recording sound = ui.homeScreens.recording(track);
        if (sound != null) {
            names.add("听感反馈");
            actions.add(MusicProfileDialog.feedback(ui, track, "", sound));
        }
    }

    private boolean current() {
        return !ui.isFinishing() && !ui.isDestroyed() && owner.active() && player != null && player == ui.playback
                && !user.isEmpty() && user.equals(CloudPersonal.account(ui)) && token.equals(MediaServerClient.token(ui))
                && ui.homeScreens.sound() != null && !ui.remoteScreens.remoteMode() && CloudPersonal.cloudTrack(seed);
    }

    private void startRadio() {
        if (current()) ui.homeScreens.startSoundRadio(seed.id);
    }

    private void open() {
        if (!current()) return;
        scroll = new ScrollView(ui);
        panel = ui.column();
        panel.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(8));
        scroll.addView(panel);
        dialog = new AlertDialog.Builder(ui).setTitle("找听感相似").setView(scroll)
                .setNegativeButton("关闭", null).setPositiveButton("以此歌开台", (d, i) -> startRadio()).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        load(0);
    }

    private void load(int filter) {
        if (!current() || !dialog.isShowing()) return;
        int ticket = ++request;
        panel.removeAllViews();
        scroll.scrollTo(0, 0);
        panel.addView(ui.lines(UiKit.displayTitle(seed) + " · " + seed.artist, 16, INK, true, 2));
        Button options = ui.secondary("筛选 · " + SoundProfile.FILTER_NAMES[filter] + "  ▾", () -> {
            if (current()) ActionSheet.choose(ui, "相似歌曲", SoundProfile.FILTER_NAMES, filter, this::load);
        });
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.setMargins(0, ui.dp(10), 0, ui.dp(10));
        panel.addView(options, size);
        TextView status = ui.text("正在查找相似歌曲…", 13, MUTED, false);
        panel.addView(status);
        ui.worker.execute(owner.wrap(() -> {
            try {
                if (!owner.active() || !token.equals(MediaServerClient.token(ui))) return;
                JSONObject result = CloudPersonal.request(ui.getApplicationContext(), user, SoundProfile.similar(seed.id, filter));
                CloudPersonal.Home home = new CloudPersonal.Home(result, player.mediaServerLibrary, "fromTrack");
                if (home.sound == null) throw new IllegalStateException();
                SoundProfile.Recording recording = SoundProfile.Recording.parse(seed.id, result.optJSONObject("seedSound"));
                boolean fallback = result.optBoolean("soundFallback");
                ui.handler.post(() -> {
                    if (ticket != request || !dialog.isShowing()) return;
                    if (!current()) { dialog.dismiss(); return; }
                    display(home, status, recording, fallback);
                });
            } catch (Exception failure) {
                ui.handler.post(() -> {
                    if (ticket != request || !dialog.isShowing()) return;
                    if (!current()) { dialog.dismiss(); return; }
                    status.setText("暂时无法获取相似歌曲，请检查网络或服务版本。");
                    panel.addView(ui.action("重试", "重试查找相似歌曲", () -> load(filter)));
                });
            }
        }));
    }

    private void display(CloudPersonal.Home home, TextView status, SoundProfile.Recording recording, boolean fallback) {
        if (fallback) status.setText("听感分析尚未就绪，先按歌曲信息推荐。");
        else if (recording == null) panel.removeView(status);
        else {
            status.setText(recording.description);
            status.setTextColor(ACCENT);
        }
        if (recording != null) {
            Runnable feedback = MusicProfileDialog.feedback(ui, seed, "", recording);
            panel.addView(ui.action("听感反馈", "听感反馈", () -> {
                if (!current()) return;
                dialog.dismiss();
                feedback.run();
            }));
        }
        CloudPersonal.Shelf shelf = home.lists.get("fromTrack");
        if (shelf == null || shelf.tracks.isEmpty()) {
            panel.addView(ui.text("暂无匹配的歌曲，试试其他筛选条件。", 14, MUTED, false));
            return;
        }
        for (int i = 0; i < shelf.tracks.size(); i++) {
            final int index = i;
            TidalClient.Track track = shelf.tracks.get(i);
            SoundProfile.Recording sound = home.recordings.get(track.id);
            LinearLayout row = ui.column();
            row.setPadding(0, ui.dp(10), 0, ui.dp(10));
            String name = UiKit.displayTitle(track) + " · " + track.artist;
            row.addView(ui.lines(name, 15, INK, true, 2));
            if (sound != null) row.addView(ui.lines(sound.description, 12, ACCENT, false, 2));
            String reason = shelf.reasons.get(i);
            if (!reason.isEmpty()) row.addView(ui.lines(reason, 12, MUTED, false, 2));
            row.setMinimumHeight(ui.dp(48));
            row.setContentDescription("播放 " + name);
            row.setFocusable(true);
            row.setOnClickListener(v -> {
                if (!current()) return;
                dialog.dismiss();
                player.playShelf(user, shelf, shelf.tracks, index, true);
                ui.nowPlaying.updatePlayer();
            });
            panel.addView(row);
        }
    }
}
