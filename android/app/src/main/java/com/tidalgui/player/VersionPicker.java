package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONObject;

import java.util.Collections;
import java.util.List;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** Cloud version choices belong to an account. Only an explicit play tap changes the queue. */
@UnstableApi
final class VersionPicker {
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private CloudVersionSearch lastSnapshot;
    private String revision = "";
    private long nextCheck;
    private int serial;

    VersionPicker(MainActivity ui) { this.ui = ui; }

    private boolean current(LocalLibrary library, String user) {
        return owner.active() && !ui.isDestroyed() && !ui.isFinishing() && ui.playback != null
                && library == ui.playback.mediaServerLibrary && !user.isEmpty() && user.equals(CloudPersonal.account(ui));
    }

    private boolean searching() {
        return ui.started && ui.page == Page.SEARCH && ui.searchSource == SearchSource.LOCAL
                && !ui.remoteScreens.browsingPeerLibrary() && ui.playback != null
                && ui.activeLibrary() == ui.playback.mediaServerLibrary;
    }

    void accept(LocalLibrary library, CloudVersionSearch versions, String revision) {
        ++serial;
        library.setVersionSearch(versions);
        lastSnapshot = versions;
        this.revision = revision;
        nextCheck = SystemClock.uptimeMillis() + 25_000;
    }

    void onForeground() { nextCheck = 0; }

    /** While a search stays open, use the same cheap change check as the personal home. */
    void checkSearch(long now) {
        if (now < nextCheck || !ui.hasWindowFocus() || ui.screensaver.isShowing() || !searching()) return;
        LocalLibrary library = ui.activeLibrary();
        String user = CloudPersonal.account(ui);
        if (library == null || user.isEmpty()) return;
        nextCheck = now + 25_000;
        CloudVersionSearch before = library.versionSearch();
        String since = before != null && before == lastSnapshot ? revision : "";
        int request = ++serial;
        Context app = ui.getApplicationContext();
        ui.worker.execute(() -> {
            try {
                JSONObject query = new JSONObject().put("op", "library").put("action", "personal-home");
                if (!since.isEmpty()) query.put("ifRevision", since);
                JSONObject data = CloudPersonal.request(app, user, query);
                if (!since.isEmpty() && data.optBoolean("unchanged")) return;
                CloudVersionSearch versions = CloudVersions.snapshot(data);
                if (versions == null) return;
                CloudPersonal.Feedback feedback = data.has("archiveIds") ? new CloudPersonal.Feedback(data) : null;
                ui.handler.post(() -> {
                    if (serial != request || !current(library, user) || !searching() || before != library.versionSearch()) return;
                    accept(library, versions, data.optString("personalRevision"));
                    if (feedback != null) owner.media.acceptFeedback(feedback);
                    if (!ui.term.isEmpty()) ui.refreshLocalResults();
                });
            } catch (Exception ignored) { /* Keep the current offline results. */ }
        });
    }

    private String label(TidalClient.Track track) {
        if (ui.playback == null || !CloudPersonal.cloudTrack(track) || PureLocal.on(ui)) return "";
        LocalLibrary library = ui.playback.mediaServerLibrary;
        return library == null ? "" : CloudVersions.badge(library.versionSearch(), track);
    }

    void addMenu(TidalClient.Track track, List<String> labels, List<Runnable> actions) {
        String label = label(track);
        if (label.isEmpty()) return;
        String user = CloudPersonal.account(ui);
        labels.add("选择版本 · " + label);
        actions.add(() -> open(track, user, null, null));
    }

    void addBadge(LinearLayout parent, TidalClient.Track track) {
        addBadge(parent, track, null, null, null);
    }

    void addBadge(LinearLayout parent, TidalClient.Track track, JSONObject hit,
                  Runnable onChange, Runnable onPlay) {
        String label = hit != null && hit.optInt("versionCount") > 1 && CloudPersonal.cloudTrack(track)
                ? hit.optInt("versionCount") + " 个版本" + (hit.optBoolean("isPreferredVersion") ? " · 偏爱" : "")
                : label(track);
        if (label.isEmpty()) return;
        TextView badge = newBadge();
        bind(badge, track, label, onChange, onPlay);
        parent.addView(badge, new LinearLayout.LayoutParams(-2, -2));
    }

    TextView newBadge() {
        TextView badge = ui.single("", 11, ACCENT, true);
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setPadding(0, 0, ui.dp(4), 0);
        badge.setMinHeight(ui.dp(32));
        badge.setVisibility(View.GONE);
        return badge;
    }

    void bind(TextView badge, TidalClient.Track track) {
        bind(badge, track, label(track), null, null);
    }

    private void bind(TextView badge, TidalClient.Track track, String label, Runnable onChange, Runnable onPlay) {
        if (label.isEmpty()) {
            badge.setVisibility(View.GONE);
            badge.setOnClickListener(null);
            return;
        }
        String user = CloudPersonal.account(ui);
        badge.setVisibility(View.VISIBLE);
        badge.setText(badge.getResources().getString(R.string.track_version_badge, label));
        badge.setContentDescription("选择版本 · " + track.title + " · " + label);
        badge.setOnClickListener(v -> open(track, user, onChange, onPlay));
    }

    private void open(TidalClient.Track track, String user, Runnable onChange, Runnable onPlay) {
        if (ui.playback == null || !CloudPersonal.cloudTrack(track)) return;
        LocalLibrary library = ui.playback.mediaServerLibrary;
        if (current(library, user)) new Picker(library, user, onChange, onPlay).load(track.id, null);
    }

    private final class Picker extends BaseAdapter {
        final LocalLibrary library;
        final String user;
        final AlertDialog dialog;
        final TextView status;
        final ListView list;
        final Runnable onChange, onPlay;
        CloudVersions.Group group;

        Picker(LocalLibrary library, String user, Runnable onChange, Runnable onPlay) {
            this.library = library;
            this.user = user;
            this.onChange = onChange;
            this.onPlay = onPlay;
            dialog = new AlertDialog.Builder(ui).setTitle("选择版本").setNegativeButton("关闭", null).create();
            LinearLayout panel = ui.column();
            panel.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), 0);
            status = ui.text("正在查找版本…", 12, MUTED, false);
            status.setPadding(0, 0, 0, ui.dp(6));
            panel.addView(status);
            list = new ListView(ui);
            list.setAdapter(this);
            panel.addView(list, new LinearLayout.LayoutParams(-1, -2));
            dialog.setView(panel);
            dialog.show();
        }

        void load(long id, Boolean preferred) {
            if (!current(library, user) || !dialog.isShowing()) return;
            if (preferred != null) {
                status.setText("正在同步偏爱版本…");
                list.setVisibility(View.GONE);
            }
            Context app = ui.getApplicationContext();
            ui.worker.execute(() -> {
                try {
                    JSONObject data;
                    synchronized (owner.media.syncLock) {
                        data = CloudPersonal.request(app, user, CloudVersions.request(id, preferred));
                    }
                    CloudVersions.Group result = new CloudVersions.Group(data, id, library);
                    ui.handler.post(() -> apply(id, preferred != null, result));
                } catch (Exception failure) {
                    ui.handler.post(() -> {
                        if (!current(library, user) || !dialog.isShowing()) return;
                        nextCheck = 0;
                        if (preferred != null && failure instanceof MediaServerClient.ControlFailure
                                && ((MediaServerClient.ControlFailure) failure).status == 409) {
                            ui.toast("版本信息已变更，正在刷新");
                            load(id, null);
                            return;
                        }
                        status.setText(preferred == null ? "暂时无法读取版本，请检查网络后重试。" : "偏爱版本未同步，请重新打开版本列表。");
                    });
                }
            });
        }

        private void apply(long id, boolean edited, CloudVersions.Group result) {
            if (!current(library, user)) { dialog.dismiss(); return; }
            CloudVersionSearch before = library.versionSearch();
            if (edited || (before != null && before.preferredId(id) != result.preferredId)) {
                ++serial;
                if (before != null) library.setVersionSearch(before.withPreference(
                        result.preferredId == 0 ? before.preferredId(id) : result.preferredId, result.preferredId != 0));
                nextCheck = 0;
                ui.homeScreens.invalidatePersonal();
                if (ui.page == Page.HOME) ui.homeScreens.refreshPersonal();
                else if (searching() && !ui.term.isEmpty()) ui.refreshLocalResults();
                else if (ui.page == Page.LOCAL) ui.render();
                if (onChange != null) onChange.run();
                if (edited) ui.toast(result.preferredId == 0 ? "已取消偏爱版本" : "已设为偏爱版本");
            }
            if (!dialog.isShowing()) return;
            group = result;
            dialog.setTitle("选择版本 · " + getCount() + " 个");
            status.setText(getCount() < 2 ? "当前只有一个版本" : "可单独播放任一版本。搜索和推荐会优先展示你偏爱的版本。");
            list.setVisibility(View.VISIBLE);
            notifyDataSetChanged();
        }

        @Override public int getCount() { return group == null ? 0 : group.choices.size(); }
        @Override public CloudVersions.Choice getItem(int at) { return group.choices.get(at); }
        @Override public long getItemId(int at) { return getItem(at).track.id; }

        @Override public View getView(int at, View recycled, ViewGroup parent) {
            CloudVersions.Choice choice = getItem(at);
            TidalClient.Track t = choice.track;
            boolean selected = t.id == group.preferredId;
            LinearLayout row = ui.column();
            row.setPadding(0, ui.dp(8), 0, 0);
            row.addView(ui.lines((selected ? "偏爱 · " : "") + choice.label, 14, selected ? GOLD : INK, true, 3));
            String detail = t.artist + (t.album.isEmpty() ? "" : " · " + t.album);
            if (!choice.label.contains(t.title)) detail = t.title + " · " + detail;
            long duration = DownloadTasks.length(t);
            if (duration > 0) detail += " · " + UiKit.formatTime(duration * 1000);
            row.addView(ui.lines(detail, 12, MUTED, false, 3));
            Runnable play = () -> {
                if (!current(library, user)) return;
                dialog.dismiss();
                if (onPlay != null) onPlay.run();
                ui.catalogueScreens.playTrackInList(Collections.singletonList(t), 0);
            };
            LinearLayout actions = ui.row();
            Button listen = ui.withIcon(ui.action("播放此版", "播放 · " + choice.label, play), "play", ACCENT);
            actions.addView(listen, new LinearLayout.LayoutParams(0, -2, 1));
            if (getCount() > 1) {
                String label = selected ? "取消偏爱" : "设为偏爱";
                Button change = ui.action(label, label + " · " + choice.label, () -> load(t.id, !selected));
                actions.addView(change, new LinearLayout.LayoutParams(0, -2, 1));
            }
            row.addView(actions);
            return row;
        }
    }
}
