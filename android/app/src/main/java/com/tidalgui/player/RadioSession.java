package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** In-memory for a single listener. Only the explicitly chosen default is a saved preference. */
final class RadioSession {
    static final String[] MODES = {"smart", "favorites", "gems", "nostalgia", "night", "classical", "hifi"};
    static final String[] LABELS = {"懂我电台", "偏爱电台", "宝藏电台", "怀旧电台", "深夜电台", "古典电台", "发烧电台"};
    static final String[] STEERS = {"switch", "more", "explore"};
    static final String[] ACTIONS = {"换个口味", "继续这种感觉", "多点新发现"};
    static final int REMAINING = 3;

    static int index(String mode) { return java.util.Arrays.asList(MODES).indexOf(mode); }

    static final class Defaults {
        final int mode;
        final long version;
        private Defaults(int mode, long version) { this.mode = mode; this.version = version; }

        static Defaults parse(JSONObject data) {
            JSONObject value = data.optJSONObject("radio");
            if (value == null) return null;
            int mode = index(value.optString("mode"));
            Object revision = value.opt("version");
            if (mode < 0 || !(revision instanceof Long || revision instanceof Integer) || value.optLong("version") < 0)
                return null;
            return new Defaults(mode, value.optLong("version"));
        }

        JSONObject save(int choice) throws Exception {
            return command(choice).put("edit", "default").put("expectedVersion", version);
        }
    }

    private static JSONObject command(int mode) throws Exception {
        return new JSONObject().put("op", "library").put("action", "personal-radio").put("mode", MODES[mode]);
    }

    static final class Song {
        final TidalClient.Track track;
        final String reason, work, enhanced;
        final CloudPersonal.Origin origin;
        final SoundProfile.Recording recording;

        private Song(JSONObject row, String batch) throws Exception {
            // A separate object distinguishes an automatic row from a manual addition of the same song.
            track = CloudPersonal.fromServer(row);
            enhanced = MusicDna.tags(row);
            recording = SoundProfile.Recording.parse(track.id, row.optJSONObject("sound"));
            reason = row.optString("reason", "").trim();
            work = row.optString("radioWork", "").trim();
            origin = CloudPersonal.Origin.parse(row, batch);
        }
    }

    /** Reject a whole multi-movement work if it overlaps the queue or a track has since been excluded. */
    static List<Song> batch(JSONObject data, int mode, List<TidalClient.Track> queue,
                            CloudPersonal.Feedback feedback, long now) throws Exception {
        if (!MODES[mode].equals(data.optString("mode"))) throw new IllegalArgumentException("电台已更换");
        JSONArray rows = data.getJSONArray("tracks");
        String batch = data.optString("batchId");
        Set<Long> used = new HashSet<>();
        for (TidalClient.Track track : queue) if (track.id < 0) used.add(track.id);
        List<Song> accepted = new ArrayList<>();
        for (int i = 0; i < rows.length();) {
            JSONObject row = rows.getJSONObject(i);
            String work = row.optString("radioWork", "").trim();
            List<Song> group = new ArrayList<>();
            boolean valid = true;
            do {
                Song song = new Song(rows.getJSONObject(i++), batch);
                long id = song.track.id;
                if (id >= 0 || !used.add(id) || feedback.excluded(id, now)
                        || song.origin == null || !"radio".equals(song.origin.section)) valid = false;
                group.add(song);
            } while (!work.isEmpty() && i < rows.length()
                    && work.equals(rows.getJSONObject(i).optString("radioWork", "").trim()));
            if (valid) accepted.addAll(group);
        }
        return accepted;
    }

    private final IdentityHashMap<TidalClient.Track, Song> rows = new IdentityHashMap<>();
    private final LinkedHashSet<Long> recent = new LinkedHashSet<>(), skipped = new LinkedHashSet<>(),
            boosted = new LinkedHashSet<>(), heard = new LinkedHashSet<>();
    final String user;
    int mode;
    long pauseUntil, soundSeedId;
    String dnaKey = "";
    boolean exhausted;
    int consecutiveSkips;

    RadioSession(String user, int mode, long pauseUntil) {
        this.user = user;
        this.mode = mode;
        this.pauseUntil = pauseUntil;
    }

    boolean paused(long now) { return pauseUntil > now; }
    boolean hasHeard(long id) { return heard.contains(id); }

    void clearHints() {
        recent.clear();
        heard.clear();
        skipped.clear();
        boosted.clear();
        consecutiveSkips = 0;
    }

    Song lookup(TidalClient.Track track) { return rows.get(track); }

    static void remember(LinkedHashSet<Long> values, long id, int limit) {
        if (id >= 0) return;
        values.remove(id);
        values.add(id);
        if (values.size() > limit) values.remove(values.iterator().next());
    }

    void played(long id, boolean replay, long at) {
        remember(heard, id, 512);
        if (paused(at)) return;
        remember(recent, id, 12);
        if (replay) boost(id, true, at);
    }

    void boost(long id, boolean positive, long now) {
        if (paused(now)) return;
        if (positive) {
            skipped.remove(id);
            remember(boosted, id, 12);
            consecutiveSkips = 0;
        } else boosted.remove(id);
    }

    void left(long id, boolean quick, long at) {
        if (paused(at)) return;
        consecutiveSkips = quick ? consecutiveSkips + 1 : 0;
        if (quick) {
            boosted.remove(id);
            remember(skipped, id, 12);
        }
    }

    JSONObject request(int mode, String steer, long seed, boolean hiFi, List<TidalClient.Track> queue,
                       int index, long now) throws Exception {
        return request(mode, steer, seed, hiFi, queue, index, now, soundSeedId, 0, dnaKey);
    }

    /** Choosing a station is tentative until a playable batch arrives. Keep the old seed on failure. */
    JSONObject request(int mode, String steer, long seed, boolean hiFi, List<TidalClient.Track> queue,
                       int index, long now, long soundSeed, long transition) throws Exception {
        return request(mode, steer, seed, hiFi, queue, index, now, soundSeed, transition, dnaKey);
    }

    JSONObject request(int mode, String steer, long seed, boolean hiFi, List<TidalClient.Track> queue,
                       int index, long now, long soundSeed, long transition, String group) throws Exception {
        JSONObject body = command(mode).put("hiFi", hiFi);
        if (mode == 0 && !group.isEmpty()) body.put("dnaKey", group);
        else if (mode == 0 && soundSeed < 0) body.put("soundSeedId", soundSeed);
        if (transition < 0) body.put("transitionId", transition);
        if (!steer.isEmpty()) body.put("steer", steer);
        if (seed < 0) body.put("seedId", seed);
        LinkedHashSet<Long> excluded = new LinkedHashSet<>(heard);
        // Prefer current and upcoming tracks if the existing library queue spans thousands of items.
        for (int i = Math.max(0, index - 128); i < Math.min(queue.size(), index + 384); i++)
            remember(excluded, queue.get(i).id, 512);
        for (int i = 0; i < queue.size() && excluded.size() < 512; i++)
            remember(excluded, queue.get(i).id, 512);
        body.put("excludeIds", new JSONArray(excluded));
        if (!paused(now)) {
            body.put("recentIds", new JSONArray(recent)).put("skipIds", new JSONArray(skipped))
                    .put("boostIds", new JSONArray(boosted));
        }
        return body;
    }

    /** During steering only the unfinished work and manual choices will survive pruning. */
    long transitionId(List<TidalClient.Track> queue, int index, boolean replace) {
        if (index < 0 || index >= queue.size()) return 0;
        int keep = replace ? afterWork(queue, index) : queue.size();
        for (int i = queue.size() - 1; i >= index; i--) {
            TidalClient.Track track = queue.get(i);
            if (i >= keep && rows.containsKey(track)) continue;
            if (CloudPersonal.cloudTrack(track)) return track.id;
        }
        return 0;
    }

    /** Insert manual 'play next' requests after the current group, including all remaining movements. */
    int afterWork(List<TidalClient.Track> queue, int index) {
        if (index < 0 || index >= queue.size()) return 0;
        Song current = rows.get(queue.get(index));
        int at = index + 1;
        if (current == null || current.work.isEmpty()) return at;
        while (at < queue.size()) {
            Song next = rows.get(queue.get(at));
            if (next == null || !current.work.equals(next.work)) break;
            at++;
        }
        return at;
    }

    /** Carry forward manual rows and an unfinished work. Replaced automatic tracks lose attribution. */
    void prune(List<TidalClient.Track> queue, int index) {
        int start = afterWork(queue, index);
        for (int i = queue.size() - 1; i >= start; i--) {
            if (rows.remove(queue.get(i)) != null) queue.remove(i);
        }
    }

    void append(List<TidalClient.Track> queue, List<Song> next, boolean start) {
        int firstGroup = 0;
        if (start && !next.isEmpty()) {
            String work = next.get(0).work;
            firstGroup = 1;
            if (!work.isEmpty()) while (firstGroup < next.size() && work.equals(next.get(firstGroup).work)) firstGroup++;
        }
        for (int i = 0; i < next.size(); i++) {
            Song entry = next.get(i);
            rows.put(entry.track, entry);
            if (i < firstGroup) queue.add(i, entry.track);
            else queue.add(entry.track);
        }
    }

    /** Queue actions can reuse the current object. A duplicate inserted by hand is never an automatic row. */
    List<TidalClient.Track> manual(List<TidalClient.Track> additions) {
        List<TidalClient.Track> fresh = new ArrayList<>(additions.size());
        for (TidalClient.Track t : additions) {
            if (rows.containsKey(t)) {
                try { t = new TidalClient.Track(t.payload); }
                catch (Exception invalid) { throw new IllegalArgumentException("曲目已失效", invalid); }
            }
            fresh.add(t);
        }
        return fresh;
    }
}
