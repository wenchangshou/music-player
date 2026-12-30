package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** A server snapshot for one user. Never merge with this device's local history. */
final class MusicProfile {
    static final String[] WINDOWS = {"week", "quarter", "lifetime"};
    static final String[] DIMENSIONS = {"artists", "albums", "genres", "decades", "languages", "versions",
            "composers", "conductors", "performers", "orchestras"};
    static final String[] NAMES = {"歌手", "专辑", "风格", "年代", "语言", "版本", "作曲家", "指挥", "演奏家", "乐团"};
    final JSONObject windows, stats;
    final JSONArray muted, hours;
    final String period;
    final RecommendationTuning tuning, effective;
    final DeepProfile deep;
    final SoundProfile sound;
    final MusicDna dna;
    final List<TidalClient.Track> songs = new ArrayList<>();

    MusicProfile(JSONObject result, LocalLibrary library) throws Exception {
        JSONObject profile = result.optJSONObject("profile");
        if (profile == null || profile.optJSONObject("windows") == null)
            throw new IOException("服务器未返回音乐画像");
        windows = profile.getJSONObject("windows");
        for (String key : WINDOWS) windows.getJSONObject(key);
        stats = profile.optJSONObject("stats");
        muted = profile.optJSONArray("muted");
        hours = profile.optJSONArray("hours");
        period = profile.optString("period", "").trim();
        tuning = RecommendationTuning.from(result);
        deep = DeepProfile.parse(result);
        sound = SoundProfile.parse(result);
        dna = MusicDna.parse(result);
        effective = tuning == null ? null : tuning.effective(result);
        JSONArray discoveries = profile.optJSONArray("discoveries");
        if (discoveries != null) {
            java.util.Set<Long> seen = new java.util.HashSet<>();
            for (int i = 0; i < discoveries.length(); i++) {
                JSONObject row = discoveries.optJSONObject(i);
                if (row == null) continue;
                long id = row.optLong("id");
                if (id >= 0 || !seen.add(id)) continue;
                TidalClient.Track track = library == null ? null : library.trackOrNull(id);
                if (track == null) track = CloudPersonal.fromServer(row);
                if (CloudPersonal.cloudTrack(track)) songs.add(track);
            }
        }
    }

    static int dimension(String key) { return Arrays.asList(DIMENSIONS).indexOf(key); }

    static JSONObject request(String edit, String key, String name) throws Exception {
        JSONObject body = new JSONObject().put("op", "library").put("action", "personal-profile");
        switch (edit) {
            case "": return body;
            case "clearWeek":
            case "reset": return body.put("edit", edit);
            case "mute":
            case "unmute":
                if (dimension(key) < 0 || name == null || name.trim().isEmpty())
                    throw new IllegalArgumentException("无效的画像维度");
                return body.put("edit", edit).put("dimension", key).put("name", name);
            default: throw new IllegalArgumentException("无效的画像操作");
        }
    }
}
