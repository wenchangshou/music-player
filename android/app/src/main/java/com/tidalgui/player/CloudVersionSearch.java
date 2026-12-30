package com.tidalgui.player;

import com.tidalgui.player.TidalClient.Track;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Immutable, account-specific metadata. Matches always come from the active mirror's search index. */
final class CloudVersionSearch {
    private static final class Member {
        final long group;
        final int count, position;

        Member(long group, int count, int position) {
            this.group = group;
            this.count = count;
            this.position = position;
        }
    }

    private final Map<Long, Member> members;
    private final Map<Long, Long> preferred;
    private final Map<Long, Double> weights;

    CloudVersionSearch(JSONObject profile) {
        members = new HashMap<>();
        preferred = new HashMap<>();
        weights = new HashMap<>();
        JSONArray groups = profile.optJSONArray("versionGroups");
        for (int i = 0; groups != null && i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            JSONArray values = group == null ? null : group.optJSONArray("ids");
            if (values == null || values.length() < 2) continue;
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            for (int j = 0; j < values.length(); j++) {
                long id = trackId(values.opt(j));
                // Ambiguous membership must not join unrelated recordings.
                if (members.containsKey(id)) {
                    ids.clear();
                    break;
                }
                if (id < 0) ids.add(id);
            }
            if (ids.size() < 2) continue;
            long key = ids.iterator().next();
            int position = 0;
            for (long id : ids) members.put(id, new Member(key, ids.size(), position++));
            long choice = trackId(group.opt("preferredId"));
            if (ids.contains(choice)) preferred.put(key, choice);
        }
        JSONObject scores = profile.optJSONObject("searchWeights");
        if (scores == null) return;
        for (Iterator<String> it = scores.keys(); it.hasNext();) {
            String key = it.next();
            long id = trackId(key);
            Object value = scores.opt(key);
            if (id >= 0 || !(value instanceof Number)) continue;
            double score = ((Number) value).doubleValue();
            if (score != 0 && !Double.isNaN(score) && !Double.isInfinite(score)) weights.put(id, score);
        }
    }

    private static long trackId(Object value) {
        if (value instanceof Long || value instanceof Integer) return ((Number) value).longValue();
        if (!(value instanceof String)) return 0;
        try { return Long.parseLong((String) value); }
        catch (NumberFormatException malformed) { return 0; }
    }

    int count(long id) {
        Member member = members.get(id);
        return member == null ? 1 : member.count;
    }

    long groupId(long id) {
        Member member = members.get(id);
        return member == null ? id : member.group;
    }

    long preferredId(long id) {
        Member member = members.get(id);
        return member == null ? 0 : preferred.getOrDefault(member.group, 0L);
    }

    boolean isPreferred(long id) {
        return id < 0 && preferredId(id) == id;
    }

    private CloudVersionSearch(CloudVersionSearch source, long group, long choice) {
        members = source.members;
        weights = source.weights;
        preferred = new HashMap<>(source.preferred);
        if (choice == 0) preferred.remove(group);
        else preferred.put(group, choice);
    }

    CloudVersionSearch withPreference(long id, boolean value) {
        Member member = members.get(id);
        if (member == null || isPreferred(id) == value) return this;
        return new CloudVersionSearch(this, member.group, value ? id : 0);
    }

    private double weight(long id) {
        Double score = weights.get(id);
        return score == null ? 0 : score;
    }

    // Called within one text relevance bucket. The stable sort retains the user's
    // selected library order on equal weights, including all unscored tracks.
    void orderByWeight(List<Track> ties) {
        if (!weights.isEmpty()) ties.sort((a, b) -> Double.compare(weight(b.id), weight(a.id)));
    }

    private boolean better(long id, long previous) {
        if (isPreferred(id)) return true;
        if (isPreferred(previous)) return false;
        int byWeight = Double.compare(weight(id), weight(previous));
        if (byWeight != 0) return byWeight > 0;
        return members.get(id).position < members.get(previous).position;
    }

    /** Choose only among hits. Never insert a preferred version outside the requested album or filters. */
    List<Track> representatives(List<Track> matches) {
        if (members.isEmpty() || matches.size() < 2) return matches;
        // Keep the recording's best text match in place, even if another
        // matching release is the listener's preferred one.
        Map<Long, Integer> positions = new HashMap<>();
        List<Track> result = new ArrayList<>(matches.size());
        for (Track track : matches) {
            if (Thread.currentThread().isInterrupted()) return new ArrayList<>();
            Member member = members.get(track.id);
            if (member == null) {
                result.add(track);
                continue;
            }
            Integer position = positions.get(member.group);
            if (position == null) {
                positions.put(member.group, result.size());
                result.add(track);
            } else if (better(track.id, result.get(position).id)) {
                result.set(position, track);
            }
        }
        return result;
    }
}
