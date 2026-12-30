package com.tidalgui.player;

import android.app.Dialog;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.*;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.*;

@UnstableApi
final class QueuePanel {
    private final MainActivity ui;
    private final CloudQueue queue = CloudOfflineCache.state().QUEUE;
    private final Dialog dialog;
    private final List<CloudQueue.Job> shown = new ArrayList<>();
    private final Button[] tabs = new Button[3];
    private final String[] names = {"队列", "失败", "已完成"};
    private final Rows rows = new Rows();
    private List<CloudQueue.Job> all;
    private TextView current, status, empty;
    private Button control;
    private ProgressBar progress;
    private ListView list;
    private long revision = -1;
    private int tab;
    private CloudMusicKind kind;
    private final Button[] filters = new Button[3];
    private String query = "";
    private boolean selecting;
    private final java.util.Set<CloudQueue.Job> selected = new java.util.HashSet<>();
    private Button select, selectAll;
    private ServerDownloadPanel server;
    private LinearLayout phone;
    private Button phoneTab, serverTab;
    private boolean showingServer;

    QueuePanel(MainActivity ui) {
        this.ui = ui;
        dialog = new Dialog(ui);
    }

    private LinearLayout.LayoutParams stretch() { return new LinearLayout.LayoutParams(0, -2, 1); }

    void dismiss() { dialog.dismiss(); }

    void show() { show(false); }

    void show(boolean openServer) {
        if (ui.queuePanel != null || ui.isDestroyed() || ui.isFinishing()) return;
        ui.queuePanel = this;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout body = ui.column();
        body.setBackgroundColor(BG);
        int pad = ui.dp(14);
        body.setPadding(pad, ui.dp(6), pad, ui.dp(6));
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(ui.iconButton("back", "返回", dialog::dismiss));
        header.addView(ui.single("下载管理", 19, INK, true), stretch());
        header.addView(ui.action("已下载", "管理已下载的离线音乐", () -> new DownloadCenter(ui).savedLibrary(kind)));
        header.addView(ui.iconButton("settings", "下载设置", () -> new DownloadCenter(ui).settings()));
        body.addView(header);
        phone = ui.column();
        Button online = ui.action("本机下载", "查看在线音源下载到本机的任务", () -> {
            dismiss();
            ui.downloadScreens.showDownloadList(false);
        });
        if (ServerDownloadPanel.available(ui)) {
            LinearLayout switcher = ui.row();
            phoneTab = ui.action("手机离线", "查看手机离线下载", () -> selectSource(false));
            String name = "云端入库";
            serverTab = ui.action(name, "查看 " + name + "进度", () -> selectSource(true));
            switcher.addView(phoneTab, stretch());
            switcher.addView(online, stretch());
            switcher.addView(serverTab, stretch());
            body.addView(switcher);
            server = new ServerDownloadPanel(ui);
            body.addView(server.view(), new LinearLayout.LayoutParams(-1, 0, 1));
        } else if (MediaServerClient.canDownload(ui)) body.addView(online);
        body.addView(phone, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout card = ui.column();
        card.setBackground(ui.shape(SURFACE, 14));
        card.setPadding(pad, ui.dp(12), pad, ui.dp(10));
        current = ui.single("", 15, INK, true);
        status = ui.text("", 12, MUTED, false);
        progress = new ProgressBar(ui, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        progress.setMax(100);
        card.addView(current);
        card.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(18)));
        card.addView(status);
        phone.addView(card);

        LinearLayout filterBar = ui.row();
        for (int i = 0; i < filters.length; i++) {
            CloudMusicKind choice = i == 0 ? null : CloudMusicKind.values()[i - 1];
            String name = choice == null ? "全部" : choice.label;
            filters[i] = ui.action(name, name, () -> {
                kind = choice;
                switchTab(tab);
            });
            filterBar.addView(filters[i], stretch());
        }
        phone.addView(filterBar);
        LinearLayout strip = ui.row();
        for (int i = 0; i < tabs.length; i++) {
            int choice = i;
            tabs[i] = ui.action(names[i], names[i], () -> switchTab(choice));
            strip.addView(tabs[i], stretch());
        }
        phone.addView(strip);
        EditText search = new EditText(ui);
        search.setSingleLine();
        search.setHint("搜索歌曲、专辑或艺人");
        search.setTextSize(14);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setBackground(ui.shape(SURFACE, 10));
        search.setPadding(pad, 0, pad, 0);
        phone.addView(search, new LinearLayout.LayoutParams(-1, ui.dp(42)));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable value) {
                query = value.toString().trim().toLowerCase(Locale.ROOT);
                selected.clear();
                rebuild();
                list.setSelection(0);
            }
        });

        list = new ListView(ui);
        list.setDivider(null);
        list.setAdapter(rows);
        empty = ui.text("", 14, MUTED, false);
        empty.setGravity(Gravity.CENTER);
        phone.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        phone.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setEmptyView(empty);
        list.setOnItemClickListener((parent, view, position, id) -> {
            CloudQueue.Job job = shown.get(position);
            if (tab == CloudQueue.FAILED && !selecting) retry(Collections.singletonList(job));
            else if (selecting) {
                if (!selected.add(job)) selected.remove(job);
                rebuild();
            }
        });
        LinearLayout footer = ui.row();
        select = ui.action("多选", "多选失败任务", () -> {
            selecting = !selecting;
            selected.clear();
            rebuild();
        });
        selectAll = ui.action("全选", "全选搜索结果", () -> {
            if (selected.size() == shown.size()) selected.clear();
            else selected.addAll(shown);
            rebuild();
        });
        control = ui.secondary("", () -> {
            if (tab == CloudQueue.PENDING) CloudOfflineCache.togglePause();
            else if (tab == CloudQueue.FAILED) retry(selecting ? new ArrayList<>(selected) : shown);
            else queue.clearCompleted(new ArrayList<>(shown));
            refresh();
        });
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.addView(select);
        footer.addView(selectAll);
        footer.addView(control, stretch());
        phone.addView(footer);
        dialog.setContentView(body);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(BG));
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
        window.setLayout(-1, -1);
        dialog.setOnDismissListener(d -> {
            ui.handler.removeCallbacks(tick);
            if (server != null) server.setVisible(false);
            ui.queuePanel = null;
        });
        if (server != null) selectSource(openServer);
        tick.run();
    }

    private void selectSource(boolean remote) {
        showingServer = remote;
        phone.setVisibility(remote ? View.GONE : View.VISIBLE);
        phoneTab.setSelected(!remote);
        serverTab.setSelected(remote);
        phoneTab.setTextColor(remote ? MUTED : ACCENT);
        serverTab.setTextColor(remote ? ACCENT : MUTED);
        phoneTab.setBackground(ui.shape(remote ? BG : SELECTED_SURFACE, 10));
        serverTab.setBackground(ui.shape(remote ? SELECTED_SURFACE : BG, 10));
        server.setVisible(remote);
        if (!remote) refresh();
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (!dialog.isShowing() || ui.isDestroyed()) return;
            if (showingServer) server.poll();
            else refresh();
            ui.handler.postDelayed(this, 500);
        }
    };

    private void switchTab(int choice) {
        tab = choice;
        selected.clear();
        selecting = false;
        rebuild();
        list.setSelection(0);
    }

    private void retry(List<CloudQueue.Job> jobs) {
        List<TidalClient.Track> offline = new ArrayList<>(), exports = new ArrayList<>();
        for (CloudQueue.Job job : jobs) {
            if (job.state == CloudQueue.FAILED) (job.export ? exports : offline).add(job.track);
        }
        if (!offline.isEmpty()) CloudOfflineCache.enqueue(ui, offline, false);
        if (!exports.isEmpty()) CloudOfflineCache.enqueue(ui, exports, true);
        refresh();
        if (queue.busy()) switchTab(CloudQueue.PENDING);
    }

    private String size(long n) { return Formatter.formatShortFileSize(ui, n); }

    private void refresh() {
        if (revision != queue.revision) {
            boolean first = revision < 0;
            revision = queue.revision;
            all = queue.snapshot();
            if (!queue.busy() && (first || tab == CloudQueue.PENDING)) {
                tab = CloudQueue.DONE;
                for (CloudQueue.Job j : all) {
                    if ((kind == null || kind == j.kind) && j.state == CloudQueue.FAILED) {
                        tab = CloudQueue.FAILED;
                        break;
                    }
                }
                if (all.isEmpty()) tab = CloudQueue.PENDING;
            }
            rebuild();
        }
        CloudQueue.Job job = queue.active;
        if (job == null) {
            current.setText(queue.busy() ? "正在准备下载" : "当前没有下载任务");
            status.setText(queue.busy() ? "等待 " + queue.count() + " 首" : "点右上角「已下载」查看手机里的离线音乐");
            progress.setVisibility(View.GONE);
        } else {
            current.setText(job.kind.label + " · " + job.destination() + " · " + job.track.title);
            int percent = job.percent();
            progress.setVisibility(View.VISIBLE);
            progress.setIndeterminate(percent < 0 && !queue.paused);
            progress.setProgress(Math.max(0, percent));
            status.setText((queue.paused ? "已暂停" : job.detail) + " · " + size(job.bytes)
                    + (percent < 0 ? "" : " / " + size(job.total) + "  " + percent + "%")
                    + " · 后续 " + Math.max(0, queue.count() - 1) + " 首");
        }
        if (tab == CloudQueue.PENDING) {
            control.setText(queue.paused ? "继续下载" : "暂停全部");
            rows.notifyDataSetChanged();
        }
    }

    private void rebuild() {
        if (all == null) return;
        int[] counts = new int[3];
        shown.clear();
        for (CloudQueue.Job j : all) {
            if (kind != null && j.kind != kind) continue;
            int state = j.state;
            counts[state]++;
            if (state != tab) continue;
            TidalClient.Track t = j.track;
            if (query.isEmpty() || (t.title + " " + t.artist + " " + t.album).toLowerCase(Locale.ROOT).contains(query)) shown.add(j);
        }
        if (tab == CloudQueue.DONE) Collections.reverse(shown);
        selected.retainAll(shown);
        for (int i = 0; i < filters.length; i++) {
            filters[i].setTextColor(i == (kind == null ? 0 : kind.ordinal() + 1) ? GOLD : MUTED);
        }
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setText(names[i] + " " + counts[i]);
            tabs[i].setTextColor(i == tab ? ACCENT : MUTED);
            tabs[i].setBackground(ui.shape(i == tab ? SELECTED_SURFACE : BG, 10));
        }
        empty.setText(!query.isEmpty() ? "没有匹配的歌曲" : tab == 0 ? "从歌曲、专辑或歌单选择离线下载"
                : tab == 1 ? "暂无失败任务" : "本次运行暂无完成记录");
        select.setVisibility(tab == 1 && !shown.isEmpty() ? View.VISIBLE : View.GONE);
        select.setText(selecting ? "取消" : "多选");
        selectAll.setVisibility(selecting ? View.VISIBLE : View.GONE);
        selectAll.setText(selected.size() == shown.size() ? "取消全选" : "全选");
        control.setVisibility((tab == 0 ? queue.busy() : !shown.isEmpty()) ? View.VISIBLE : View.GONE);
        control.setEnabled(!selecting || !selected.isEmpty());
        if (tab == 1) control.setText(selecting ? "重试所选 " + selected.size() : "重试列表中 " + shown.size() + " 首");
        if (tab == 2) control.setText("清除列表记录（保留文件）");
        if (tab == 0) control.setText(queue.paused ? "继续下载" : "暂停全部");
        rows.notifyDataSetChanged();
    }

    private final class Rows extends BaseAdapter {
        public int getCount() { return shown.size(); }
        public CloudQueue.Job getItem(int position) { return shown.get(position); }
        public long getItemId(int position) { return position; }
        public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = ui.row();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, ui.dp(10), 0, ui.dp(10));
                row.addView(ui.art(44), ui.dp(44), ui.dp(44));
                LinearLayout text = ui.column();
                text.setPadding(ui.dp(10), 0, ui.dp(6), 0);
                text.addView(ui.lines("", 14, INK, true, 2));
                text.addView(ui.lines("", 12, MUTED, false, 2));
                text.addView(ui.text("", 12, DANGER, false));
                row.addView(text, stretch());
                row.addView(ui.text("", 13, ACCENT, true));
            }
            CloudQueue.Job j = getItem(position);
            ui.artwork.load((ImageView) row.getChildAt(0), j.track, 160);
            LinearLayout text = (LinearLayout) row.getChildAt(1);
            ((TextView) text.getChildAt(0)).setText(j.track.title);
            ((TextView) text.getChildAt(1)).setText(j.kind.label + " · " + j.destination() + " · " + j.track.artist + " · " + j.track.album);
            TextView error = (TextView) text.getChildAt(2);
            error.setVisibility(tab == CloudQueue.FAILED ? View.VISIBLE : View.GONE);
            error.setText(j.detail);
            String label = j == queue.active ? (queue.paused ? "暂停" : j.percent() < 0 ? "连接中" : j.percent() + "%") : "等待";
            if (tab == 1) label = selecting ? (selected.contains(j) ? "☑" : "☐") : "重试";
            if (tab == 2) label = "完成";
            ((TextView) row.getChildAt(2)).setText(label);
            return row;
        }
    }
}
