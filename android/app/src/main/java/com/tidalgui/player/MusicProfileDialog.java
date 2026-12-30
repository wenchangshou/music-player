package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.DANGER;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** A short overview with drill-down for each dimension. Edits always wait for server confirmation. */
@UnstableApi
final class MusicProfileDialog {
    private static final String[] TIMES = {"近 7 天", "近 90 天", "长期"};
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private final String user, token;
    private final AlertDialog dialog;
    private final LinearLayout panel;
    private final ScrollView scroll;
    private int window;
    private boolean pending;
    private enum Tab {
        TASTE("听歌口味"), SCENE("场景与反馈"), SOUND("听感画像"), DNA("私人音乐 DNA");
        final String label;
        Tab(String label) { this.label = label; }
    }
    private Tab tab;
    private int dnaPage;

    private interface Query { JSONObject build() throws Exception; }

    static void show(MainActivity ui) { open(ui, Tab.TASTE); }
    static void showDeep(MainActivity ui) { open(ui, Tab.SCENE); }
    static void showDna(MainActivity ui) { open(ui, Tab.DNA); }

    private static void open(MainActivity ui, Tab initial) {
        String user = CloudPersonal.account(ui);
        String token = MediaServerClient.token(ui);
        if (user.isEmpty() || token.isEmpty()) {
            ui.toast("请登录有曲库权限的听音室账号");
            return;
        }
        new MusicProfileDialog(ui, user, token, initial, null, "", null);
    }

    // Capture the session while the track menu is built. It may close after a sign-out or server switch.
    static Runnable feedback(MainActivity ui, TidalClient.Track track, String reason) {
        return feedback(ui, track, reason, null);
    }

    static Runnable feedback(MainActivity ui, TidalClient.Track track, String reason, SoundProfile.Recording sound) {
        ServerProfiles.Profile owner = ServerProfiles.current();
        String user = CloudPersonal.account(ui);
        String token = MediaServerClient.token(ui);
        return () -> {
            if (ui.isFinishing() || ui.isDestroyed() || !owner.active() || !CloudPersonal.cloudTrack(track)
                    || user.isEmpty() || token.isEmpty() || !user.equals(CloudPersonal.account(ui))
                    || !token.equals(MediaServerClient.token(ui))) return;
            if (sound == null ? ui.homeScreens.scene() == null : sound.id != track.id || ui.homeScreens.sound() == null)
                return;
            new MusicProfileDialog(ui, user, token, sound == null ? Tab.SCENE : Tab.SOUND, track, reason, sound);
        };
    }

    private MusicProfileDialog(MainActivity ui, String user, String token, Tab initial,
                               TidalClient.Track track, String reason, SoundProfile.Recording sound) {
        tab = initial;
        this.ui = ui;
        this.user = user;
        this.token = token;
        scroll = new ScrollView(ui);
        panel = ui.column();
        panel.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12));
        scroll.addView(panel);
        dialog = new AlertDialog.Builder(ui)
                .setTitle(track == null ? "我的音乐画像" : sound == null ? "调整推荐" : "听感反馈")
                .setView(scroll).setNegativeButton("关闭", null)
                .setNeutralButton(track == null ? "刷新" : "查看反馈", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LifecycleEventObserver observer = (source, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss();
        };
        ui.getLifecycle().addObserver(observer);
        dialog.setOnDismissListener(d -> {
            ui.getLifecycle().removeObserver(observer);
            panel.removeAllViews();
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            dialog.setTitle("我的音乐画像");
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setText("刷新");
            load("", "", "");
        });
        if (track == null) load("", "", "");
        else if (sound != null) soundChoices(track, sound);
        else feedbackChoices(track, reason, ui.homeScreens.scene());
    }

    private boolean current() {
        return owner.active() && !owner.media.leaving && !ui.isFinishing() && !ui.isDestroyed()
                && user.equals(CloudPersonal.account(ui)) && token.equals(MediaServerClient.token(ui));
    }

    private void load(String edit, String key, String name) {
        load(edit, () -> MusicProfile.request(edit, key, name));
    }

    private void load(String edit, Query query) {
        if (!current()) { dialog.dismiss(); return; }
        if (!dialog.isShowing() || pending) return;
        pending = true;
        boolean writing = !edit.isEmpty();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
        panel.removeAllViews();
        note(writing ? "正在更新音乐画像…" : "正在读取听歌偏好…", MUTED);
        Context app = ui.getApplicationContext();
        LocalLibrary library = ui.playback == null ? null : ui.playback.mediaServerLibrary;
        ui.worker.execute(owner.wrap(() -> {
            try {
                MusicProfile profile;
                synchronized (owner.media.syncLock) {
                    if (!current()) { ui.handler.post(dialog::dismiss); return; }
                    JSONObject result = CloudPersonal.request(app, user, query.build());
                    profile = new MusicProfile(result, library);
                    if (profile.dna == null && (edit.startsWith("dna") || "undoDna".equals(edit)))
                        throw new java.io.IOException("服务器不支持私人音乐 DNA");
                    if (profile.sound == null && ("transition".equals(edit) || "sound".equals(edit) || "undoSound".equals(edit)))
                        throw new java.io.IOException("服务器不支持听感反馈");
                    if (profile.deep == null && ("scene".equals(edit) || "undoDeep".equals(edit) || "deep".equals(edit)))
                        throw new java.io.IOException("服务器不支持场景反馈");
                }
                ui.handler.post(() -> finish(profile, edit, ""));
            } catch (MediaServerClient.ControlFailure rejected) {
                String reason = (rejected.status == 400 || rejected.status == 409) && rejected.getMessage() != null
                        && rejected.getMessage().length() < 100 ? rejected.getMessage() : "";
                ui.handler.post(() -> finish(null, edit, reason));
            } catch (Exception failure) {
                ui.handler.post(() -> finish(null, edit, ""));
            }
        }));
    }

    private void finish(MusicProfile profile, String edit, String failure) {
        boolean writing = !edit.isEmpty();
        pending = false;
        if (!current()) { dialog.dismiss(); return; }
        if (profile != null && ui.playback != null) {
            if ("clearWeek".equals(edit) || "reset".equals(edit)) ui.playback.radio.clearHints(user);
            ui.playback.radio.tuning(user, profile.tuning);
        }
        if (profile != null && profile.deep != null) ui.homeScreens.updateScene(profile.deep.scene);
        if (writing) {
            ui.homeScreens.invalidatePersonal();
            if (ui.page == Page.HOME) ui.homeScreens.refreshPersonal();
        }
        if (!dialog.isShowing()) return;
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
        if (profile == null) {
            panel.removeAllViews();
            if (!failure.isEmpty()) note(failure, DANGER);
            else note(writing ? "暂时无法确认更改，请重新查看反馈。" : "暂时无法读取画像。请检查网络并确认服务已升级至 0.8.7。", DANGER);
            return;
        }
        if ("deep".equals(edit) || "sound".equals(edit)) {
            dialog.dismiss();
            String section = "sound".equals(edit) ? "听感画像" : "场景与反馈";
            ui.toast("已调整推荐，可在音乐画像的「" + section + "」中撤销");
            return;
        }
        if (writing) ui.toast("undoDeep".equals(edit) || "undoSound".equals(edit) || "undoDna".equals(edit)
                ? "已撤销这条反馈" : "transition".equals(edit) ? "过渡偏好将在下次选曲时生效" : "音乐画像已更新");
        display(profile);
    }

    private void display(MusicProfile profile) {
        panel.removeAllViews();
        scroll.scrollTo(0, 0);
        note(user + " · " + ServerProfiles.label(ui)
                + (profile.period.isEmpty() ? "" : " · " + profile.period), ACCENT);
        if (tab == Tab.DNA && profile.dna != null) {
            dialog.setTitle(Tab.DNA.label);
            dnaProfile(profile);
            return;
        }
        if (tab == Tab.DNA) tab = Tab.TASTE;
        dialog.setTitle("我的音乐画像");
        if (profile.deep != null || profile.sound != null) {
            LinearLayout sections = ui.row();
            for (Tab choice : Tab.values()) {
                if (choice == Tab.DNA || (choice == Tab.SCENE && profile.deep == null) || (choice == Tab.SOUND && profile.sound == null))
                    continue;
                Button button = ui.action(choice.label, choice.label, () -> {
                    if (!current()) { dialog.dismiss(); return; }
                    tab = choice;
                    display(profile);
                });
                button.setSelected(tab == choice);
                button.setTextColor(tab == choice ? ACCENT : MUTED);
                button.setTextSize(profile.sound == null ? 15 : 14);
                button.setPadding(ui.dp(2), 0, ui.dp(2), 0);
                if (tab == choice) button.setTypeface(null, android.graphics.Typeface.BOLD);
                sections.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
            }
            panel.addView(sections);
            if (tab == Tab.SCENE && profile.deep != null) {
                deepProfile(profile.deep);
                return;
            }
            if (tab == Tab.SOUND && profile.sound != null) {
                soundProfile(profile.sound);
                return;
            }
        }
        if (profile.dna != null) panel.addView(ui.secondary(Tab.DNA.label + "  ›", () -> {
            if (!current()) { dialog.dismiss(); return; }
            tab = Tab.DNA;
            display(profile);
        }));
        LinearLayout tabs = ui.row();
        for (int i = 0; i < TIMES.length; i++) {
            int at = i;
            Runnable select = () -> {
                if (!current()) { dialog.dismiss(); return; }
                window = at;
                display(profile);
            };
            Button tab = i == window ? ui.primary(TIMES[i], select) : ui.secondary(TIMES[i], select);
            tab.setTextSize(13);
            tab.setPadding(ui.dp(2), 0, ui.dp(2), 0);
            tab.setSelected(i == window);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            if (i > 0) size.setMarginStart(ui.dp(5));
            tabs.addView(tab, size);
        }
        panel.addView(tabs);
        JSONObject stats = profile.windows.optJSONObject(MusicProfile.WINDOWS[window]);
        if (stats.optInt("plays") == 0) note("这个时段还没有有效收听，试试其他时段。", MUTED);
        else {
            note(stats.optInt("days") + " 天 · 有效收听 " + stats.optInt("plays") + " 次", INK);
            note("点开一项查看排行，选择不想用来推荐的偏好。", MUTED);
            for (int i = 0; i < MusicProfile.DIMENSIONS.length; i++) {
                String dimension = MusicProfile.DIMENSIONS[i];
                JSONArray ranks = stats.optJSONArray(dimension);
                if (ranks == null || ranks.length() == 0) continue;
                JSONObject top = ranks.optJSONObject(0);
                if (top == null || top.optString("name").trim().isEmpty()) continue;
                String label = MusicProfile.NAMES[i];
                LinearLayout row = ui.row();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.addView(ui.text(label, 13, MUTED, false), new LinearLayout.LayoutParams(ui.dp(52), -2));
                row.addView(ui.lines(top.optString("name"), 14, INK, true, 2), new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(ui.text("  " + top.optInt("count") + " 次  ›", 12, ACCENT, false));
                row.setMinimumHeight(ui.dp(44));
                row.setOnClickListener(v -> choosePreference(label, dimension, ranks));
                panel.addView(row);
            }
        }
        if (profile.hours != null && profile.hours.length() > 0) {
            heading("常听时段");
            StringBuilder values = new StringBuilder();
            for (int i = 0; i < profile.hours.length(); i++) {
                JSONObject hour = profile.hours.optJSONObject(i);
                if (hour == null || hour.optInt("count") <= 0) continue;
                if (values.length() > 0) values.append("  ·  ");
                values.append(hour.optString("name")).append(" ").append(hour.optInt("count")).append(" 次");
            }
            note(values.toString(), MUTED);
        }
        outcomes(profile);
        heading("学习与偏好");
        if (profile.tuning != null && ui.playback != null) {
            RecommendationControls controls = new RecommendationControls(ui, owner, user,
                    ui.playback.mediaServerLibrary, profile.tuning, profile.effective, true, () -> load("", "", ""));
            panel.addView(controls.summary());
            panel.addView(controls.adjustButton());
        }
        if (profile.muted != null && profile.muted.length() > 0)
            panel.addView(ui.action("恢复忽略的偏好 · " + profile.muted.length(), "恢复忽略的偏好",
                    () -> choosePreference("恢复忽略的偏好", null, profile.muted)));
        note("更改会同步至已绑定的同名账号。清除学习不会删除播放历史或红心。", MUTED);
        panel.addView(ui.action("清除近 7 天学习", "清除近 7 天学习", () -> clear(false)));
        Button reset = ui.action("重置音乐画像", "重置音乐画像", () -> clear(true));
        reset.setTextColor(DANGER);
        panel.addView(reset);
    }

    private void feedbackChoices(TidalClient.Track track, String reason, DeepProfile.Scene scene) {
        if (scene == null) { dialog.dismiss(); return; }
        heading(UiKit.displayTitle(track));
        note(track.artist, MUTED);
        if (!reason.isEmpty()) note("推荐理由 · " + reason, INK);
        String tags = ui.homeScreens.enhancedTags(track);
        if (!tags.isEmpty()) note(tags, ACCENT);
        SoundProfile.Recording sound = ui.homeScreens.recording(track);
        if (sound != null) {
            note(sound.description, ACCENT);
            panel.addView(ui.secondary("听感反馈", () -> {
                if (!current()) { dialog.dismiss(); return; }
                tab = Tab.SOUND;
                dialog.setTitle("听感反馈");
                panel.removeAllViews();
                scroll.scrollTo(0, 0);
                soundChoices(track, sound);
            }));
        }
        if (scene.enabled) note(scene.label + " · 场景反馈只影响相应时段", ACCENT);
        for (DeepProfile.Signal signal : DeepProfile.Signal.values()) {
            if (!signal.available(scene) || (signal == DeepProfile.Signal.ARTIST && track.artist.trim().isEmpty()))
                continue;
            LinearLayout row = ui.column();
            row.setMinimumHeight(ui.dp(48));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(7), 0, ui.dp(7));
            row.addView(ui.text(signal.label, 15, INK, true));
            if (!signal.detail.isEmpty()) row.addView(ui.text(signal.detail, 12, MUTED, false));
            row.setOnClickListener(v -> load("deep", () -> signal.submit(track.id, scene)));
            panel.addView(row);
        }
        note("可在「场景与反馈」撤销。当前播放队列保持不变。", MUTED);
    }

    private void soundChoices(TidalClient.Track track, SoundProfile.Recording recording) {
        heading(UiKit.displayTitle(track));
        note(track.artist, MUTED);
        note(recording.description, ACCENT);
        note("调整相似听感的推荐，不改变播放队列。可在「听感画像」撤销。", MUTED);
        for (SoundProfile.Signal signal : SoundProfile.Signal.values()) {
            if (signal == SoundProfile.Signal.TEMPO) heading("想多听");
            if (signal == SoundProfile.Signal.NOISY) heading("想少听");
            Button button = ui.action(signal.label, signal.label, () -> load("sound", () -> recording.submit(signal)));
            button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            button.setTextColor(INK);
            button.setTextSize(15);
            panel.addView(button);
        }
    }

    private void dnaProfile(MusicProfile profile) {
        MusicDna dna = profile.dna;
        LinearLayout nav = ui.row();
        String[] labels = {"偏好组合", "口味变化", "学习与效果"};
        for (int i = 0; i < labels.length; i++) {
            int page = i;
            Button choice = ui.pill(labels[i], dnaPage == page, () -> {
                if (!current() || pending) return;
                dnaPage = page;
                display(profile);
            });
            choice.setPadding(ui.dp(2), 0, ui.dp(2), 0);
            choice.setTextSize(13);
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, i == 2 ? 1.2f : 1);
            if (i > 0) cell.setMarginStart(ui.dp(4));
            nav.addView(choice, cell);
        }
        panel.addView(nav);
        if (dnaPage == 0) dnaGroups(dna);
        else if (dnaPage == 1) {
            heading("长期偏爱");
            if (dna.longTerm.isEmpty()) note("多听几天喜欢的歌，再来看看。", MUTED);
            for (String item : dna.longTerm) note(item, INK);
            heading("近期兴趣");
            if (dna.recent.isEmpty()) note("最近还没有足够的收听记录。", MUTED);
            for (String item : dna.recent) note(item, INK);
        } else dnaLearning(dna);
        panel.addView(ui.action("返回音乐画像", "返回音乐画像", () -> {
            if (!current() || pending) return;
            tab = Tab.TASTE;
            display(profile);
        }));
    }

    private void dnaGroups(MusicDna dna) {
        if (dna.feedback.isEmpty()) note("可按组合调整推荐，反馈和撤销会同步到已绑定的同一账号。", MUTED);
        else panel.addView(ui.action("查看与撤销 · " + dna.feedback.size() + " 条", "查看与撤销组合反馈", () -> {
            if (!current()) return;
            String[] labels = new String[dna.feedback.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = dna.feedback.get(i).label;
            ActionSheet.list(ui, "选择要撤销的组合反馈", labels, i -> {
                MusicDna.Feedback item = dna.feedback.get(i);
                confirmUndo(item.label, "undoDna", item::undo);
            });
        }));
        if (dna.groups.isEmpty()) {
            note("暂时没有偏好组合。主动听歌、重听或点红心后，再来看看。", INK);
            if (!dna.status.isEmpty()) note(dna.status, MUTED);
        }
        for (MusicDna.Group group : dna.groups) {
            heading(group.label);
            if (!group.reason.isEmpty()) note(group.reason, MUTED);
            else if (group.days > 0) note("听过 " + group.days + " 天", MUTED);
            if (group.signal >= 0) note("已选择 · " + MusicDna.CHOICES[group.signal], ACCENT);
            LinearLayout row = ui.row();
            if (ui.homeScreens.dnaSupported() && !ui.remoteScreens.remoteMode()) {
                row.addView(ui.action("查看歌曲", "查看歌曲 · " + group.label, () -> groupSongs(group)),
                        new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(ui.action("开台", "开台 · " + group.label, () -> {
                    if (current() && !pending && ui.homeScreens.startDnaRadio(group)) dialog.dismiss();
                }), new LinearLayout.LayoutParams(0, -2, .7f));
            }
            row.addView(ui.action("纠正偏好", "纠正偏好 · " + group.label, () -> {
                if (!current() || pending) return;
                ActionSheet.choose(ui, group.label, MusicDna.CHOICES, group.signal, i -> {
                    if (i != group.signal) load("dna", () -> group.adjust(i));
                });
            }), new LinearLayout.LayoutParams(0, -2, 1));
            panel.addView(row);
        }
    }

    /** Fetch on demand. Opening or cancelling a group must leave both Home and playback intact. */
    private void groupSongs(MusicDna.Group group) {
        PlaybackService player = ui.playback;
        if (pending || !current() || player == null || ui.remoteScreens.remoteMode()) return;
        pending = true;
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
        ui.toast("正在查找组合歌曲…");
        ui.worker.execute(owner.wrap(() -> {
            CloudPersonal.Home result = null;
            try {
                if (current()) {
                    JSONObject data = CloudPersonal.request(ui.getApplicationContext(), user, group.songs());
                    result = new CloudPersonal.Home(data, player.mediaServerLibrary, "dnaGroup");
                }
            } catch (Exception ignored) { }
            CloudPersonal.Home home = result;
            ui.handler.post(() -> {
                pending = false;
                if (!dialog.isShowing()) return;
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
                if (!current() || ui.playback != player || ui.remoteScreens.remoteMode()) { dialog.dismiss(); return; }
                CloudPersonal.Shelf songs = home == null ? null : home.lists.get("dnaGroup");
                if (songs == null) { ui.toast("暂时无法读取组合，请刷新画像后重试"); return; }
                if (songs.tracks.isEmpty()) { ui.toast("这个组合暂无可推荐的歌曲"); return; }
                String[] names = new String[songs.tracks.size() + 1];
                names[0] = "播放全部 · " + songs.tracks.size() + " 首";
                for (int i = 0; i < songs.tracks.size(); i++) {
                    TidalClient.Track song = songs.tracks.get(i);
                    String tags = home.enhancedTags.getOrDefault(song.id, songs.reasons.get(i));
                    names[i + 1] = UiKit.displayTitle(song) + " · " + song.artist + (tags.isEmpty() ? "" : "\n" + tags);
                }
                ActionSheet.list(ui, group.label, names, at -> {
                    if (!current() || !dialog.isShowing() || player != ui.playback || ui.remoteScreens.remoteMode()) return;
                    dialog.dismiss();
                    player.playShelf(user, songs, songs.tracks, Math.max(0, at - 1), at > 0);
                    ui.nowPlaying.updatePlayer();
                });
            });
        }));
    }

    private void dnaLearning(MusicDna dna) {
        if (!dna.status.isEmpty()) note(dna.status, INK);
        panel.addView(ui.secondary("探索偏好 · " + MusicDna.MODES[dna.exploration] + "  ▾", () -> {
            if (!current()) return;
            ActionSheet.choose(ui, "探索偏好", MusicDna.MODES, dna.exploration, i -> {
                if (i != dna.exploration) load("dnaExploration", () -> MusicDna.explore(i));
            });
        }));
        note("选择「按原比例」可关闭智能探索，沿用你设置的推荐比例。", MUTED);
        heading("自动学习权重");
        panel.addView(ui.secondary(dna.adaptive ? "关闭自动学习权重" : "开启自动学习权重",
                () -> load("dnaAdaptive", dna::toggleAdaptive)));
        if (!dna.weights.isEmpty()) {
            trendRow("偏好", "基础 → 当前", "样本数", true);
            for (MusicDna.Weight weight : dna.weights)
                trendRow(weight.label, weight.base + "% → " + weight.percent + "%", String.valueOf(weight.samples), false);
        }
        note("已完成增强分析 " + dna.analyzed + " / " + dna.total + " 首", MUTED);
        heading("推荐效果 · 近 30 天");
        trendRow("指标", "比例", "命中 / 总数", true);
        dnaRate(dna.metrics, "开场快跳", "quickSkips", "starts");
        dnaRate(dna.metrics, "连听 5 首", "fivePlays", "sessions");
        dnaRate(dna.metrics, "新发现红心", "newLikes", "discoveries");
        dnaRate(dna.metrics, "7 天主动复听", "replays", "eligible");
        note("间隔 30 分钟划分场次。连听只计有效收听，复听只计推荐已满 7 天的歌曲。", MUTED);
    }

    private void dnaRate(JSONObject metrics, String label, String part, String total) {
        String rate = DeepProfile.rate(metrics, part, total);
        String count = "待观察".equals(rate) ? "—" : metrics.optInt(part) + " / " + metrics.optInt(total);
        trendRow(label, rate, count, false);
    }

    private void soundProfile(SoundProfile sound) {
        heading("电台过渡");
        String transition = SoundProfile.MODES[sound.transition];
        panel.addView(ui.secondary(transition + "  ▾", () -> {
            if (!current()) { dialog.dismiss(); return; }
            ActionSheet.choose(ui, "电台过渡 · 下次选曲生效", SoundProfile.MODES, sound.transition, i -> {
                if (i != sound.transition) load("transition", () -> SoundProfile.transition(i));
            });
        }));
        note("已分析 " + sound.analyzed + " / " + sound.total + " 首。已绑定的 Home 与云端可共享同一录音的分析结果。", MUTED);
        heading("听感反馈");
        if (sound.feedback.isEmpty()) note("在已分析歌曲的更多菜单中，选择喜欢的节奏、音色或想少听的感觉。", MUTED);
        else panel.addView(ui.action("查看与撤销 · " + sound.feedback.size() + " 条", "查看与撤销听感反馈",
                () -> manageSoundFeedback(sound)));
        heading("你常听的声音");
        if (sound.profiles.isEmpty()) note("多听几天已分析的歌曲，听感偏好会逐渐显示在这里。", MUTED);
        for (String line : sound.profiles) note(line, INK);
    }

    private void manageSoundFeedback(SoundProfile sound) {
        if (!current()) { dialog.dismiss(); return; }
        String[] labels = new String[sound.feedback.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = sound.feedback.get(i).label;
        ActionSheet.list(ui, "选择要撤销的听感反馈", labels, i -> {
            SoundProfile.Correction item = sound.feedback.get(i);
            confirmUndo(item.label, "undoSound", item::undo);
        });
    }

    private void confirmUndo(String label, String edit, Query query) {
        if (!current() || !dialog.isShowing()) return;
        new AlertDialog.Builder(ui).setTitle("撤销这条反馈？").setMessage(label)
                .setNegativeButton("取消", null)
                .setPositiveButton("撤销", (d, w) -> load(edit, query)).show();
    }

    private void deepProfile(DeepProfile deep) {
        DeepProfile.Scene scene = deep.scene;
        heading(scene.label);
        if (!scene.hint.isEmpty()) note(scene.hint, INK);
        String toggle = scene.enabled ? "关闭场景推荐" : "开启场景推荐";
        panel.addView(ui.secondary(toggle, () -> load("scene", scene::toggle)));
        note("结合时段、工作日和周末选歌。关闭后保留已有偏好，其他学习照常进行。", MUTED);

        heading("推荐反馈");
        if (deep.corrections.isEmpty()) note("还没有可撤销的反馈。可以在歌曲的更多菜单调整推荐。", MUTED);
        else {
            panel.addView(ui.action("查看与撤销 · " + deep.corrections.size() + " 条", "查看与撤销推荐反馈",
                    () -> manageFeedback(deep)));
            note("反馈和撤销会同步到已绑定的 Home 与云端。", MUTED);
        }

        heading("推荐效果趋势");
        trendRow("指标", "近 30 天", "前 30 天", true);
        trendRow("听过推荐", count(deep.current), count(deep.previous), false);
        trend(deep, "有效收听率", "accepted", "total");
        trend(deep, "快跳率", "skipped", "total");
        trend(deep, "7 天主动重听率", "replayed", "eligible");
        trend(deep, "新发现红心率", "liked", "fresh");
        note("主动重听率只看推荐已满 7 天的歌。新发现红心率只计入推荐后 30 天内新增的红心。", MUTED);

        heading("经常主动连听");
        if (deep.links.isEmpty()) note("跨天主动连听同一组歌后，会在这里显示。", MUTED);
        for (String link : deep.links) note(link, INK);
    }

    private void manageFeedback(DeepProfile deep) {
        if (!current()) { dialog.dismiss(); return; }
        String[] labels = new String[deep.corrections.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = deep.corrections.get(i).label;
        ActionSheet.list(ui, "选择要撤销的反馈", labels, i -> {
            DeepProfile.Correction item = deep.corrections.get(i);
            confirmUndo(item.label, "undoDeep", item::undo);
        });
    }

    private static String count(JSONObject period) {
        return period == null || period.optInt("total", -1) < 0 ? "待观察" : period.optInt("total") + " 首";
    }

    private void trend(DeepProfile data, String label, String part, String total) {
        trendRow(label, DeepProfile.rate(data.current, part, total), DeepProfile.rate(data.previous, part, total), false);
    }

    private void trendRow(String label, String current, String previous, boolean header) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.dp(6), 0, ui.dp(6));
        row.addView(ui.text(label, 13, header ? MUTED : INK, false), new LinearLayout.LayoutParams(0, -2, 1.65f));
        for (int i = 0; i < 2; i++) {
            TextView value = ui.text(i == 0 ? current : previous, 13, header || i == 1 ? MUTED : ACCENT, !header && i == 0);
            value.setGravity(Gravity.END);
            row.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
        }
        panel.addView(row);
    }

    private void outcomes(MusicProfile profile) {
        JSONObject stats = profile.stats;
        heading("推荐效果 · 近 90 天");
        if (stats == null || stats.optInt("recommended") == 0) {
            note("听过推荐歌曲后，喜爱与主动重听情况会显示在这里。", MUTED);
            return;
        }
        note("看过 " + stats.optInt("seen") + " 首 · 听过 " + stats.optInt("recommended")
                + " 首 · 新增红心 " + stats.optInt("liked") + " 首（" + stats.optInt("likeRate") + "%）", INK);
        int eligible = stats.optInt("eligible");
        if (eligible == 0) note("推荐满 7 天后显示主动重听率。", MUTED);
        else note("7 天内主动重听 " + stats.optInt("replayRate") + "% · 满 7 天的 " + eligible
                + " 首中重听了 " + stats.optInt("replayed") + " 首", ACCENT);
        if (!profile.songs.isEmpty()) panel.addView(ui.action("通过推荐发现的歌 · " + profile.songs.size() + " 首",
                "通过推荐发现的歌", () -> {
                    String[] names = new String[profile.songs.size()];
                    for (int i = 0; i < names.length; i++) {
                        TidalClient.Track track = profile.songs.get(i);
                        names[i] = UiKit.displayTitle(track) + " · " + track.artist;
                    }
                    ActionSheet.show(ui, "通过推荐发现的歌", names, i -> {
                        if (!current() || !dialog.isShowing()) return;
                        dialog.dismiss();
                        ui.catalogueScreens.playTrackInList(profile.songs, i);
                    });
                }));
    }

    private void choosePreference(String title, String key, JSONArray rows) {
        boolean restore = key == null;
        String[] names = new String[rows.length()];
        for (int i = 0; i < names.length; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) return;
            int dim = MusicProfile.dimension(restore ? row.optString("dimension") : key);
            if (dim < 0 || row.optString("name").isEmpty()) return;
            names[i] = restore ? MusicProfile.NAMES[dim] + " · " + row.optString("name")
                    : row.optString("name") + " · " + row.optInt("count") + " 次";
        }
        ActionSheet.show(ui, title, names, i -> {
            if (!current() || !dialog.isShowing()) return;
            JSONObject row = rows.optJSONObject(i);
            String name = row.optString("name");
            String dimension = restore ? row.optString("dimension") : key;
            String question = restore ? "恢复「" + name + "」对推荐的影响？"
                    : "忽略「" + name + "」这项偏好？歌曲仍可正常播放。";
            new AlertDialog.Builder(ui).setMessage(question).setNegativeButton("取消", null)
                    .setPositiveButton(restore ? "恢复" : "忽略", (d, w) -> load(restore ? "unmute" : "mute", dimension, name)).show();
        });
    }

    private void clear(boolean all) {
        String title = all ? "重置音乐画像" : "清除近 7 天学习";
        String scope = all ? "此前全部播放" : "近 7 天的播放";
        new AlertDialog.Builder(ui).setTitle(title)
                .setMessage(scope + "将不再用于偏好学习。" + (all ? "之前忽略的画像偏好也会重置。" : "")
                        + "已绑定的 Home 和云端会同步这一操作。播放历史、红心和推荐比例都将保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认" + (all ? "重置" : "清除"), (d, w) -> load(all ? "reset" : "clearWeek", "", "")).show();
    }

    private void note(String text, int color) {
        TextView label = ui.text(text, 13, color, false);
        label.setPadding(0, ui.dp(5), 0, ui.dp(7));
        panel.addView(label);
    }

    private void heading(String title) {
        TextView label = ui.text(title, 16, INK, true);
        label.setPadding(0, ui.dp(16), 0, ui.dp(3));
        panel.addView(label);
    }
}
