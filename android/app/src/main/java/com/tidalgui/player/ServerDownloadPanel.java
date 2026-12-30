package com.tidalgui.player;

import android.content.res.ColorStateList;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.util.Collections;
import java.util.List;
import static com.tidalgui.player.ListeningRoomColors.*;

/** The selected server's ingestion queue. It is independent of phone storage and relay targets. */
@UnstableApi
final class ServerDownloadPanel {
    private static final String[] GROUPS = {"", "active", "complete", "failed"};
    private static final String[] TITLES = {"全部", "进行中", "已完成", "失败和取消"};
    private final MainActivity ui;
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private final String label;
    private final LinearLayout root;
    private final TextView summary, empty;
    private final ListView list;
    private final Button[] tabs = new Button[GROUPS.length];
    private final Button more;
    private final Rows rows = new Rows();
    private List<DownloadTasks.Job> jobs = Collections.emptyList();
    private boolean visible, paused, loading;
    private int tab, generation, failures;
    private int limit = 80;
    private long nextCheck;

    static boolean available(MainActivity ui) {
        return !PureLocal.on(ui) && MediaServerClient.isLoggedIn(ui) && MediaServerClient.canDownload(ui);
    }

    ServerDownloadPanel(MainActivity ui) {
        this.ui = ui;
        label = ServerProfiles.label(ui);
        root = ui.column();
        summary = ui.text("正在读取 " + label + " 下载队列…", 14, INK, true);
        summary.setBackground(ui.shape(SURFACE, 14));
        summary.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        root.addView(summary);
        root.addView(ui.action("专辑完整性与缺失曲目", "按曲库索引核对整张专辑", () -> audit(0)));
        LinearLayout filters = ui.row();
        for (int i = 0; i < tabs.length; i++) {
            int choice = i;
            tabs[i] = ui.action(TITLES[i], TITLES[i], () -> select(choice));
            filters.addView(tabs[i], new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(filters);
        list = new ListView(ui);
        list.setDivider(null);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent,row,pos,id) -> {
            DownloadTasks.Job j = rows.getItem(pos);
            if (j.state != DownloadTasks.State.FAILED) {history(j.id); return;}
            android.app.AlertDialog.Builder box = new android.app.AlertDialog.Builder(ui)
                .setTitle("曲目诊断").setMessage(j.title+"\n"+j.error).setNegativeButton("关闭",null);
            box.setNeutralButton("下载日志",(d,w)->history(j.id));
            if (j.batch != null && !j.batch.isEmpty()) box.setPositiveButton("逐曲对比",(d,w)->{
                try { compare(new JSONObject().put("batch",j.batch).put("album",j.albumTitle).put("summary",j.error)); }
                catch (org.json.JSONException ignored) { ui.toast("无法读取专辑"); }
            });
            box.show();
        });
        empty = ui.text("", 14, MUTED, false);
        empty.setGravity(Gravity.CENTER);
        root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setEmptyView(empty);
        more = ui.action("显示更多", "查看更多服务器下载任务", () -> {
            limit = Math.min(RemoteTidal.MAX_LIST, limit + 150);
            invalidateRequest();
            poll();
        });
        root.addView(more);
        select(0);
    }

    private void history(String id) {
        if (!visible || !owner.active() || !available(ui)) return;
        ui.worker.submit(owner.wrap(() -> {
            try {
                owner.media.checkActive();
                JSONObject response=MediaServerClient.postControl(ui,new JSONObject().put("op","downloads")
                    .put("action","info").put("ids",new org.json.JSONArray().put(id)));
                ui.handler.post(()->{
                    if (visible && owner.active() && available(ui)) DownloadHistory.show(ui,response.optJSONObject("info"));
                });
            } catch (Exception ex) {
                ui.handler.post(()->{if (visible && owner.active() && !ui.isDestroyed()) ui.toast("未能读取下载日志");});
            }
        }));
    }

    private void compare(JSONObject album) {
        if (!visible || !owner.active() || !available(ui)) return;
        ui.worker.submit(owner.wrap(() -> {
            try {
                owner.media.checkActive();
                JSONObject response = MediaServerClient.postControl(ui, new JSONObject()
                    .put("op","downloads").put("action","album-check").put("batch",album.getString("batch")));
                JSONObject check = response.getJSONObject("check");
                ui.handler.post(() -> {
                    if (!visible || !owner.active() || !available(ui) || ui.isDestroyed()) return;
                    if (check.has("comparison")) AlbumInventory.detail(ui,check);
                    else AlbumInventory.detail(ui,album);
                });
            } catch (Exception ex) {
                ui.handler.post(() -> {
                    if (visible && owner.active() && !ui.isDestroyed()) ui.toast("逐曲对比失败，请稍后重试");
                });
            }
        }));
    }

    private boolean auditing;
    private void audit(int attempt) {
        if (auditing || !visible || !owner.active() || !available(ui)) return;
        auditing = true;
        if (attempt == 0) ui.toast("正在核对媒体库索引…");
        ui.worker.submit(owner.wrap(() -> {
            try {
                owner.media.checkActive();
                JSONObject result=MediaServerClient.postControl(ui,new JSONObject()
                    .put("op","downloads").put("action","album-check").put("all",true));
                ui.handler.post(() -> {
                    auditing=false;
                    if (visible && owner.active() && available(ui)) AlbumInventory.show(ui,result.optJSONArray("albums"),this::compare);
                });
            } catch(Exception ex) {
                String message=CentralRelay.readable(ex);
                ui.handler.post(() -> {
                    auditing=false;
                    if (!visible || !owner.active() || ui.isDestroyed()) return;
                    if (attempt<2 && (ex instanceof java.net.SocketException || ex instanceof java.net.SocketTimeoutException
                        || message.matches(".*(超时|索引读取失败|HTTP 50[234]).*"))) {
                        ui.handler.postDelayed(() -> audit(attempt+1),1000L*(attempt+1));
                    } else ui.toast(message);
                });
            }
        }));
    }

    LinearLayout view() { return root; }

    private void select(int selected) {
        tab = selected;
        limit = 80;
        invalidateRequest();
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setTextColor(i == tab ? ACCENT : MUTED);
            tabs[i].setSelected(i == tab);
            tabs[i].setBackground(ui.shape(i == tab ? SELECTED_SURFACE : BG, 10));
        }
        clear("正在读取…");
        list.setSelection(0);
        poll();
    }

    private void clear(String hint) {
        jobs = Collections.emptyList();
        rows.notifyDataSetChanged();
        empty.setText(hint);
        more.setVisibility(View.GONE);
    }

    private void invalidateRequest() {
        generation++;
        failures = 0;
        nextCheck = 0;
    }

    void setVisible(boolean show) {
        visible = show;
        invalidateRequest();
        root.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) poll();
    }

    // The parent dialog ticks only while open. Never poll an old profile or overlap requests.
    void poll() {
        if (!visible || loading || !ui.started || ui.isFinishing() || ui.isDestroyed()
                || SystemClock.uptimeMillis() < nextCheck) return;
        if (!owner.active() || !available(ui)) {
            summary.setText("当前服务器下载队列不可用");
            clear("请检查登录状态和下载权限");
            nextCheck = SystemClock.uptimeMillis() + 5000;
            return;
        }
        int expected = generation, count = limit;
        String group = GROUPS[tab];
        loading = true;
        ui.worker.submit(owner.wrap(() -> {
            try {
                owner.media.checkActive();
                JSONObject reply = MediaServerClient.postControl(ui, new JSONObject()
                        .put("op", "downloads").put("action", "list").put("group", group).put("limit", count));
                if (!reply.has("jobs")) throw new java.io.IOException("服务器未返回下载队列");
                ui.handler.post(() -> received(expected, reply, null));
            } catch (Exception ex) {
                String error = CentralRelay.readable(ex);
                ui.handler.post(() -> received(expected, null, error));
            }
        }));
    }

    private void received(int expected, JSONObject reply, String error) {
        loading = false;
        if (!visible || !ui.started || ui.isDestroyed() || ui.isFinishing() || !owner.active() || !available(ui)) return;
        if (expected != generation) {
            poll();
            return;
        }
        if (error != null) {
            summary.setText(label + " · 暂时无法更新");
            clear(error + "\n稍后自动重试");
            nextCheck = SystemClock.uptimeMillis() + CentralRelay.retryDelay(++failures);
            return;
        }
        failures = 0;
        showJobs(reply);
        int active = reply.optInt("transferring", -1);
        nextCheck = SystemClock.uptimeMillis() + (active == 0 && expansionStatus(reply).isEmpty() ? 3000 : 650);
    }

    static String expansionStatus(JSONObject reply) {
        JSONObject progress = reply.optJSONObject("expanding");
        if (progress == null || !progress.optBoolean("active")) return "";
        String text = "正在读取专辑 " + progress.optInt("done") + "/" + progress.optInt("total")
                + " 张 · 已加入 " + progress.optInt("queued") + " 首";
        if (progress.optInt("skipped") > 0) text += " · 跳过 " + progress.optInt("skipped") + " 首";
        if (progress.optInt("failed") > 0) text += " · 失败 " + progress.optInt("failed") + " 张";
        return text;
    }

    void showJobs(JSONObject reply) {
        paused = reply.optBoolean("paused");
        List<DownloadTasks.Job> parsed = RemoteTidal.parse(reply);
        int[] counts = {parsed.size(), 0, 0, 0};
        for (DownloadTasks.Job j : parsed) counts[DownloadTasks.group(j)]++;
        JSONObject totals = reply.optJSONObject("groupCounts");
        if (totals != null) {
            for (int i = 0; i < counts.length; i++)
                counts[i] = totals.optInt(i == 0 ? "all" : GROUPS[i], counts[i]);
        }
        DownloadProgress.Rates rates = DownloadProgress.rates(reply, parsed, 0);
        String text = label + (paused ? " · 队列已暂停" : "") + " · 进行中 " + counts[1] + " 首 · 已完成 " + counts[2] + " 首";
        String expansion = expansionStatus(reply);
        if (!expansion.isEmpty()) text += "\n" + expansion;
        if (rates.download > 0) text += "\n下载 " + Formatter.formatShortFileSize(ui, rates.download) + "/s";
        if (rates.write > 0) text += (rates.download > 0 ? " · " : "\n") + "写入 " + Formatter.formatShortFileSize(ui, rates.write) + "/s";
        summary.setText(text);
        if (tab > 0) parsed.removeIf(job -> DownloadTasks.group(job) != tab);
        jobs = parsed;
        rows.notifyDataSetChanged();
        empty.setText(tab == 0 ? (expansion.isEmpty() ? "服务器暂无下载任务" : "正在等待第一批曲目")
                : "暂无" + TITLES[tab] + "的任务");
        more.setVisibility(counts[tab] > jobs.size() && limit < RemoteTidal.MAX_LIST ? View.VISIBLE : View.GONE);
    }

    private final class Rows extends BaseAdapter {
        public int getCount() { return jobs.size(); }
        public DownloadTasks.Job getItem(int position) { return jobs.get(position); }
        public long getItemId(int position) { return position; }

        public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = ui.column();
                row.setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(8));
                row.addView(ui.lines("", 15, INK, true, 2));
                row.addView(ui.single("", 12, MUTED, false));
                row.addView(ui.text("", 14, ACCENT, true));
                ProgressBar bar = new ProgressBar(ui, null, android.R.attr.progressBarStyleHorizontal);
                bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
                bar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
                row.addView(bar, new LinearLayout.LayoutParams(-1, ui.dp(12)));
                row.addView(ui.text("", 12, MUTED, false));
            }
            DownloadTasks.Job job = getItem(position);
            ((TextView) row.getChildAt(0)).setText(job.title);
            TextView meta = (TextView) row.getChildAt(1);
            String credit = job.artist;
            if (!job.albumTitle.isEmpty()) credit += (credit.isEmpty() ? "" : " · ") + job.albumTitle;
            if (!job.targetLabel.isEmpty()) credit += (credit.isEmpty() ? "" : " · ") + job.targetLabel;
            meta.setText(credit);
            meta.setVisibility(credit.isEmpty() ? View.GONE : View.VISIBLE);
            TextView status = (TextView) row.getChildAt(2);
            status.setText(DownloadProgress.status(job, paused));
            boolean failed = job.state == DownloadTasks.State.FAILED;
            status.setTextColor(failed ? DANGER : ACCENT);
            ProgressBar bar = (ProgressBar) row.getChildAt(3);
            boolean working = job.state == DownloadTasks.State.TRANSFERRING || job.state == DownloadTasks.State.PREPARING;
            bar.setVisibility(working ? View.VISIBLE : View.GONE);
            if (working) DownloadScreens.updateProgressBar(bar, job);
            TextView detail = (TextView) row.getChildAt(4);
            String message = failed ? job.error : ui.downloadScreens.downloadProgress(job);
            detail.setText(message);
            detail.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            return row;
        }
    }
}
