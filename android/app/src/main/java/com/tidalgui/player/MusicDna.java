package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Private, server-computed preferences. Group identifiers are opaque and local track IDs
 * are resolved on the current server only when the listener opens a group. */
final class MusicDna {
    static final String[] MODES = {"智能探索", "保守探索", "多些探索", "按原比例"};
    private static final String[] EXPLORATION = {"auto", "steady", "curious", "manual"};
    static final String[] CHOICES = {"多推荐这类", "少推荐这类", "忽略这项偏好"};
    private static final String[] SIGNALS = {"more", "less", "mute"};

    static final class Group {
        final String key, label, reason;
        final int days, signal;

        private Group(JSONObject row) {
            key = text(row, "key");
            label = text(row, "label");
            reason = text(row, "reason");
            days = Math.max(0, row.optInt("days"));
            signal = Arrays.asList(SIGNALS).indexOf(text(row, "signal"));
        }

        JSONObject songs() throws Exception {
            return new JSONObject().put("op", "library").put("action", "personal-home")
                    .put("section", "dnaGroup").put("dnaKey", key);
        }

        JSONObject adjust(int index) throws Exception {
            if (index < 0 || index >= SIGNALS.length) throw new IllegalArgumentException("无效的组合反馈");
            return edit("dna").put("dnaKey", key).put("signal", SIGNALS[index]);
        }
    }

    static final class Feedback {
        final String key, label;
        final long version;
        private Feedback(JSONObject row) {
            key = text(row, "key");
            label = text(row, "label");
            version = row.optLong("version");
        }

        JSONObject undo() throws Exception {
            return edit("undoDna").put("key", key).put("version", version);
        }
    }

    static final class Weight {
        final String label;
        final int percent, base, samples;

        private Weight(JSONObject row) {
            label = text(row, "label");
            percent = row.optInt("percent", -1);
            base = row.optInt("base", -1);
            samples = row.optInt("samples", -1);
        }
    }

    final List<Group> groups = new ArrayList<>();
    final List<Feedback> feedback = new ArrayList<>();
    final List<Weight> weights = new ArrayList<>();
    final List<String> longTerm, recent;
    final int exploration, analyzed, total;
    final boolean adaptive;
    final JSONObject metrics;
    final String status;

    static MusicDna parse(JSONObject result) {
        JSONObject data = result.optBoolean("dnaSupported") ? result.optJSONObject("dna") : null;
        if (data == null || !(data.opt("adaptive") instanceof Boolean)) return null;
        int mode = Arrays.asList(EXPLORATION).indexOf(text(data, "exploration"));
        return mode < 0 ? null : new MusicDna(data, mode);
    }

    private MusicDna(JSONObject data, int mode) {
        exploration = mode;
        adaptive = data.optBoolean("adaptive");
        analyzed = Math.max(0, data.optInt("analyzed"));
        total = Math.max(0, data.optInt("total"));
        metrics = data.optJSONObject("metrics");
        status = text(data, "status");
        longTerm = interests(data.optJSONArray("longTerm"));
        recent = interests(data.optJSONArray("recent"));

        Set<String> seen = new LinkedHashSet<>();
        JSONArray rows = data.optJSONArray("groups");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            Group group = new Group(row);
            if (!group.key.isEmpty() && !group.label.isEmpty() && seen.add(group.key)) groups.add(group);
        }
        rows = data.optJSONArray("feedback");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            Feedback item = new Feedback(row);
            if (item.key.startsWith("dna:group:") && item.key.length() > 10 && !item.label.isEmpty()
                    && item.version > 0) feedback.add(item);
        }
        rows = data.optJSONArray("weights");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            Weight weight = new Weight(row);
            if (!weight.label.isEmpty() && weight.percent >= 0 && weight.percent <= 100 && weight.base >= 0
                    && weight.base <= 100 && weight.samples >= 0) weights.add(weight);
        }
    }

    private static List<String> interests(JSONArray rows) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String label = text(row, "label");
            int days = row.optInt("days");
            if (!label.isEmpty()) labels.add(label + (days > 0 ? " · " + days + " 天" : ""));
        }
        return labels;
    }

    JSONObject toggleAdaptive() throws Exception { return edit("dnaAdaptive").put("enabled", !adaptive); }

    static JSONObject explore(int index) throws Exception {
        if (index < 0 || index >= EXPLORATION.length) throw new IllegalArgumentException("无效的探索偏好");
        return edit("dnaExploration").put("mode", EXPLORATION[index]);
    }

    static String tags(JSONObject track) {
        JSONObject enhanced = track.optJSONObject("enhanced");
        JSONArray tags = enhanced == null ? null : enhanced.optJSONArray("tags");
        Set<String> unique = new LinkedHashSet<>();
        for (int i = 0; tags != null && i < tags.length(); i++) {
            if (!(tags.opt(i) instanceof String)) continue;
            String tag = tags.optString(i).trim();
            if (!tag.isEmpty()) unique.add(tag);
        }
        return String.join(" · ", unique);
    }

    private static JSONObject edit(String edit) throws Exception {
        return MusicProfile.request("", "", "").put("edit", edit);
    }

    private static String text(JSONObject data, String key) {
        return data.opt(key) instanceof String ? data.optString(key).trim() : "";
    }
}
