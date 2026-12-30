package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One signed-in listener's scene, recommendation outcomes and reversible corrections.
 * No device-wide storage: the server rebuilds these views from the merged play history. */
final class DeepProfile {
    static final class Scene {
        final String label, hint;
        final boolean enabled;
        final int days;

        private Scene(JSONObject value) {
            label = text(value, "label");
            enabled = value.optBoolean("enabled");
            days = Math.max(0, value.optInt("days"));
            hint = enabled ? text(value, "hint") : "场景推荐已关闭，仍按你的收听偏好选歌";
        }

        static Scene parse(JSONObject value) {
            if (value == null || !(value.opt("enabled") instanceof Boolean) || text(value, "label").isEmpty())
                return null;
            return new Scene(value);
        }

        static Scene home(JSONObject result) {
            return result.optBoolean("deepSupported") ? parse(result.optJSONObject("scene")) : null;
        }

        JSONObject toggle() throws Exception {
            return request("scene").put("enabled", !enabled);
        }
    }

    enum Signal {
        MORE("more", "就喜欢这种感觉"),
        LATER("later", "暂时不想听", "接下来 24 小时少推荐这首歌"),
        TIRED("tired", "最近听腻了", "降低推荐频率，14 天内逐渐恢复"),
        ARTIST("lessArtist", "少推荐这位歌手"),
        STYLE("lessStyle", "少推荐这种曲风"),
        SCENE_MORE("sceneMore", "此时多听这类"),
        SCENE_LESS("sceneLess", "此时少听这类"),
        IGNORE("ignorePlay", "最近一次播放不参与学习", "只忽略已上报的最近一次，保留播放记录");

        final String key, label, detail;
        Signal(String key, String label) { this(key, label, ""); }
        Signal(String key, String label, String detail) {
            this.key = key;
            this.label = label;
            this.detail = detail;
        }

        boolean available(Scene scene) {
            return scene != null && (scene.enabled || (this != SCENE_MORE && this != SCENE_LESS));
        }

        JSONObject submit(long id, Scene scene) throws Exception {
            if (id >= 0 || !available(scene)) throw new IllegalArgumentException("无法调整这首歌的推荐");
            return request("deep").put("signal", key).put("id", id);
        }
    }

    static final class Correction {
        private final String key;
        private final long version;
        final String label;

        private Correction(JSONObject row) {
            key = text(row, "key");
            version = row.optLong("version");
            label = text(row, "label");
        }

        JSONObject undo() throws Exception {
            return request("undoDeep").put("key", key).put("version", version);
        }
    }

    final Scene scene;
    final List<Correction> corrections = new ArrayList<>();
    final List<String> links = new ArrayList<>();
    final JSONObject current, previous;

    private DeepProfile(JSONObject deep, Scene scene) {
        this.scene = scene;
        JSONObject trends = deep.optJSONObject("trends");
        current = trends == null ? null : trends.optJSONObject("current");
        previous = trends == null ? null : trends.optJSONObject("previous");
        JSONArray rows = deep.optJSONArray("feedback");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            Correction c = new Correction(row);
            if (c.key.startsWith("deep:") && c.key.length() > 5 && !"deep:scene".equals(c.key) && c.version > 0 && !c.label.isEmpty())
                corrections.add(c);
        }
        rows = deep.optJSONArray("links");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String from = text(row, "from"), to = text(row, "to");
            int days = row.optInt("days");
            if (!from.isEmpty() && !to.isEmpty() && days > 0)
                links.add(from + "  →  " + to + "  ·  " + days + " 天");
        }
    }

    static DeepProfile parse(JSONObject result) {
        JSONObject deep = result.optBoolean("deepSupported") ? result.optJSONObject("deep") : null;
        Scene scene = deep == null ? null : Scene.parse(deep.optJSONObject("scene"));
        return scene == null ? null : new DeepProfile(deep, scene);
    }

    static String rate(JSONObject period, String numerator, String denominator) {
        int total = period == null ? 0 : period.optInt(denominator);
        int hits = period == null ? -1 : period.optInt(numerator, -1);
        if (total <= 0 || hits < 0 || hits > total) return "待观察";
        return Math.round(hits * 100d / total) + "%";
    }

    private static JSONObject request(String edit) throws Exception {
        return MusicProfile.request("", "", "").put("edit", edit);
    }

    private static String text(JSONObject row, String key) {
        return row.opt(key) instanceof String ? row.optString(key).trim() : "";
    }
}
