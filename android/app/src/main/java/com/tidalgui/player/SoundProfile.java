package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Audio analysis is tied to a recording. Preferences and feedback are private server snapshots. */
final class SoundProfile {
    private static final String[] TRANSITIONS = {"natural", "steady", "rise", "relax"};
    static final String[] MODES = {"自然过渡", "保持感觉", "渐入佳境", "渐渐放松"};
    private static final String[] FILTERS = {"all", "artist", "fresh", "hifi"};
    static final String[] FILTER_NAMES = {"全部", "不同歌手", "未听过", "发烧录音"};

    enum Signal {
        TEMPO("tempo", "喜欢这种节奏"), TONE("tone", "喜欢这种音色"), BASS("bass", "喜欢这种低频"),
        DYNAMICS("dynamics", "喜欢这种动态"), QUIET("quiet", "喜欢这种安静感"), OVERALL("overall", "喜欢整体听感"),
        NOISY("noisy", "太吵"), FAST("fast", "太快"), HEAVY("heavy", "低频太重"),
        FLAT("flat", "太单调"), TODAY("today", "今天不想听这种 · 24 小时");

        final String key, label;
        Signal(String key, String label) { this.key = key; this.label = label; }
    }

    static final class Recording {
        final long id;
        final String description;

        private Recording(long id, String description) {
            this.id = id;
            this.description = description;
        }

        static Recording parse(long id, JSONObject sound) {
            if (id >= 0 || sound == null) return null;
            String description = describe(sound, "");
            return description.isEmpty() ? null : new Recording(id, description);
        }

        JSONObject submit(Signal signal) throws Exception {
            return edit("sound").put("id", id).put("signal", signal.key);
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
            return edit("undoSound").put("key", key).put("version", version);
        }
    }

    final int analyzed, total, transition;
    final List<String> profiles = new ArrayList<>();
    final List<Correction> feedback = new ArrayList<>();

    private SoundProfile(JSONObject data, int transition) {
        this.transition = transition;
        analyzed = data.optInt("analyzed");
        total = data.optInt("total");
        JSONArray rows = data.optJSONArray("profiles");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            int days = row.optInt("days");
            String label = text(row, "label"), tags = describe(row, label);
            if (!label.isEmpty() && !tags.isEmpty())
                profiles.add(label + (days > 0 ? " · " + days + " 天" : "") + "\n" + tags);
        }
        rows = data.optJSONArray("feedback");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            Correction item = new Correction(row);
            if (item.version > 0 && item.key.startsWith("sound:fb:") && item.key.length() > 9 && !item.label.isEmpty()) feedback.add(item);
        }
    }

    static SoundProfile parse(JSONObject result) {
        JSONObject data = result.optBoolean("soundSupported") ? result.optJSONObject("sound") : null;
        if (data == null || data.optInt("analyzed", -1) < 0 || data.optInt("total", -1) < 0) return null;
        int transition = Arrays.asList(TRANSITIONS).indexOf(data.optString("transition"));
        return transition < 0 ? null : new SoundProfile(data, transition);
    }

    static JSONObject transition(int index) throws Exception {
        if (index < 0 || index >= TRANSITIONS.length) throw new IllegalArgumentException("无效的电台过渡");
        return edit("transition").put("mode", TRANSITIONS[index]);
    }

    static JSONObject similar(long id, int filter) throws Exception {
        if (id >= 0 || filter < 0 || filter >= FILTERS.length) throw new IllegalArgumentException("无效的相似歌曲查询");
        return new JSONObject().put("op", "library").put("action", "personal-home")
                .put("section", "fromTrack").put("seedId", id).put("soundFilter", FILTERS[filter]);
    }

    private static JSONObject edit(String edit) throws Exception {
        return MusicProfile.request("", "", "").put("edit", edit);
    }

    private static String describe(JSONObject value, String label) {
        JSONArray tags = value.optJSONArray("tags");
        String line = "";
        for (int i = 0; tags != null && i < tags.length(); i++) {
            String tag = tags.opt(i) instanceof String ? tags.optString(i).trim() : "";
            if (!tag.isEmpty() && !label.endsWith(" · " + tag)) line = join(line, tag);
        }
        int bpm = value.optInt("bpm");
        return bpm > 0 ? join(line, bpm + " BPM") : line;
    }

    private static String join(String first, String next) { return first.isEmpty() ? next : first + " · " + next; }
    private static String text(JSONObject row, String key) {
        return row.opt(key) instanceof String ? row.optString(key).trim() : "";
    }
}
