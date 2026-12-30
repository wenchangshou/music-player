package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Recording identity comes from the media server. Never group phone files by name or ID. */
final class CloudVersions {
    private CloudVersions() {}

    static CloudVersionSearch snapshot(JSONObject data) {
        return data.optJSONArray("versionGroups") == null ? null : new CloudVersionSearch(data);
    }

    static String badge(CloudVersionSearch versions, TidalClient.Track track) {
        if (versions == null || !CloudPersonal.cloudTrack(track)) return "";
        int count = versions.count(track.id);
        if (count < 2) return "";
        return count + " 个版本" + (versions.isPreferred(track.id) ? " · 偏爱" : "");
    }

    /** Queue/history exclusions cover an entire group. Negative feedback is for the actual
     * recording only, so another edition can still be eligible if the preferred one is paused. */
    static List<TidalClient.Track> recommendations(CloudVersionSearch versions, CloudPersonal.Feedback feedback,
            List<TidalClient.Track> tracks, Set<Long> occupied, long now) {
        Set<Long> used = new HashSet<>();
        for (long id : occupied) used.add(versions == null ? id : versions.groupId(id));
        List<TidalClient.Track> eligible = new ArrayList<>();
        for (TidalClient.Track t : tracks) {
            if (!used.contains(versions == null ? t.id : versions.groupId(t.id)) && !feedback.excluded(t.id, now))
                eligible.add(t);
        }
        return versions == null ? eligible : versions.representatives(eligible);
    }

    static JSONObject request(long id, Boolean preferred) throws Exception {
        if (id >= 0) throw new IllegalArgumentException("仅支持云端曲目");
        JSONObject body = new JSONObject().put("op", "library").put("id", id)
                .put("action", preferred == null ? "track-versions" : "preferred-version");
        if (preferred != null) body.put("preferred", preferred);
        return body;
    }

    static final class Choice {
        final TidalClient.Track track;
        final String label;

        @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
        Choice(TidalClient.Track track, JSONObject row) {
            this.track = track;
            String version = row.optString("versionLabel").trim();
            label = version.isEmpty() ? UiKit.displayTitle(track) : version;
        }
    }

    static final class Group {
        final List<Choice> choices = new ArrayList<>();
        final long preferredId;

        Group(JSONObject data, long selected, LocalLibrary library) throws Exception {
            JSONArray rows = data.getJSONArray("tracks");
            preferredId = data.getLong("preferredId");
            Set<Long> seen = new HashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                long id = row.getLong("id");
                if (id >= 0 || !seen.add(id)) continue;
                TidalClient.Track track = library == null ? null : library.trackOrNull(id);
                if (track == null) track = CloudPersonal.fromServer(row);
                if (!CloudPersonal.cloudTrack(track)) throw new IOException("云端曲目已变更");
                choices.add(new Choice(track, row));
            }
            if (!seen.contains(selected) || (preferredId != 0 && !seen.contains(preferredId)))
                throw new IOException("请刷新曲库后再选择版本");
        }
    }
}
