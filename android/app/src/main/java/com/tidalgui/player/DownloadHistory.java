package com.tidalgui.player;

import android.app.AlertDialog;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.text.DateFormat;
import java.util.Date;

/** Access under DownloadTasks' monitor. Only controlled labels, codes and counters are stored. */
@UnstableApi
final class DownloadHistory {
    private JSONArray records = new JSONArray();
    private int serial;
    void restore(JSONObject saved) {
        JSONArray old = saved.optJSONArray("history");
        if (old != null) records = old;
        serial = saved.optInt("historySerial");
    }

    JSONObject appendTo(JSONObject out) throws JSONException {
        return out.put("historySerial", serial).put("history", new JSONArray(records.toString()));
    }

    void start() {
        try {
            if (records.length() >= 64) records.remove(0);
            records.put(new JSONObject().put("number", ++serial).put("started", System.currentTimeMillis())
                    .put("events", new JSONArray()));
            note("任务", "开始", 0, 0);
        } catch (JSONException ignored) {}
    }

    void note(String stage, String event, long bytes, long total) {
        JSONObject attempt = records.optJSONObject(records.length()-1);
        if (attempt == null) return;
        JSONArray events = attempt.optJSONArray("events");
        if (events == null) return;
        try {
            JSONObject last = events.optJSONObject(events.length()-1);
            if (last != null && event.startsWith("HTTP 2") && event.equals(last.optString("event"))) {
                last.put("count",last.optInt("count",1)+1).put("bytes",bytes);
                return;
            }
            if (events.length() >= 64) {
                events.remove(1);
                attempt.put("truncated",true);
            }
            events.put(new JSONObject().put("at",System.currentTimeMillis()).put("stage",stage)
                    .put("event",event).put("bytes",bytes).put("total",total));
        } catch (JSONException ignored) {}
    }

    static String format(JSONObject info) {
        JSONArray records = info.optJSONArray("history");
        int count = records == null ? 0 : records.length();
        StringBuilder text = new StringBuilder("累计尝试 ").append(info.optInt("attempts")).append(" 次 · 留存 ").append(count).append(" 条");
        if (count == 0) return text.append("\n旧任务无法追溯。新尝试会记录时间、阶段与结果。").toString();
        DateFormat time = DateFormat.getTimeInstance(DateFormat.MEDIUM);
        for (int i=count-1;i>=0;i--) {
            JSONObject a=records.optJSONObject(i);
            if (a==null) continue;
            text.append("\n\n第 ").append(a.optInt("number")).append(" 次 · ")
                .append(DateFormat.getDateTimeInstance().format(new Date(a.optLong("started"))));
            if (a.optBoolean("truncated")) text.append("\n部分早期事件已省略");
            JSONArray events=a.optJSONArray("events");
            if (events==null) continue;
            for (int k=0;k<events.length();k++) {
                JSONObject e=events.optJSONObject(k);
                if (e==null) continue;
                text.append("\n").append(time.format(new Date(e.optLong("at")))).append("  ")
                    .append(e.optString("stage")).append(" · ").append(e.optString("event"));
                if (e.optInt("count")>1) text.append(" ×").append(e.optInt("count"));
                text.append(" · ").append(e.optLong("bytes"));
                if (e.optLong("total")>0) text.append("/").append(e.optLong("total"));
                text.append(" B");
            }
        }
        return text.toString();
    }

    static void show(MainActivity ui, JSONObject info) {
        if (ui.isDestroyed() || ui.isFinishing()) return;
        if (info==null || !info.has("id")) { ui.toast("未能读取任务日志"); return; }
        new AlertDialog.Builder(ui).setTitle("下载日志 · " + info.optString("title"))
            .setMessage(format(info)).setNegativeButton("关闭",null).show();
    }
}
