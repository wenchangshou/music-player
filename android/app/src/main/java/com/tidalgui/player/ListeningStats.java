package com.tidalgui.player;

import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/** 从聆听记录得出的个人信号：某时段常听的专辑、常被跳过的歌、专辑上次播放时间。纯计算，便于测试。 */
final class ListeningStats {
    private ListeningStats() {}

    static final class TrackStat {
        int plays;
        int skips;
    }

    static int hourOf(long at, TimeZone zone) {
        Calendar calendar = Calendar.getInstance(zone);
        calendar.setTimeInMillis(at);
        return calendar.get(Calendar.HOUR_OF_DAY);
    }

    /** Distance between two hours on a 24-hour clock (23 and 1 are 2 apart). */
    static int hourDistance(int a, int b) {
        int d = Math.abs(a - b) % 24;
        return Math.min(d, 24 - d);
    }

    /** Minutes listened per album within {@code window} hours of {@code hour}, over the last {@code days}. */
    static Map<String, Double> albumMinutesAt(List<ListeningLog.Entry> entries, long now, int hour, int window,
                                              int days, TimeZone zone) {
        long since = now - days * 86_400_000L;
        Map<String, Double> minutes = new HashMap<>();
        for (ListeningLog.Entry e : entries) {
            if (e.at < since || e.at > now || e.skipped || e.album.isEmpty()) continue;
            if (hourDistance(hourOf(e.at, zone), hour) > window) continue;
            minutes.merge(e.albumKey(), e.played / 60.0, Double::sum);
        }
        return minutes;
    }

    static Map<Long, TrackStat> trackStats(List<ListeningLog.Entry> entries, long now, int days) {
        long since = now - days * 86_400_000L;
        Map<Long, TrackStat> stats = new HashMap<>();
        for (ListeningLog.Entry e : entries) {
            if (e.at < since) continue;
            TrackStat s = stats.computeIfAbsent(e.id, id -> new TrackStat());
            s.plays++;
            if (e.skipped) s.skips++;
        }
        return stats;
    }

    /** Skipped at least twice, and in at least half of its plays. */
    static boolean oftenSkipped(TrackStat s) {
        return s != null && s.skips >= 2 && s.skips * 2 >= s.plays;
    }

    /** Last time each album was really listened to (skips do not count). */
    static Map<String, Long> albumLastPlayed(List<ListeningLog.Entry> entries) {
        Map<String, Long> last = new HashMap<>();
        for (ListeningLog.Entry e : entries) if (!e.skipped && !e.album.isEmpty()) last.merge(e.albumKey(), e.at, Math::max);
        return last;
    }

    static Map<String, Integer> albumPlays(List<ListeningLog.Entry> entries) {
        Map<String, Integer> plays = new HashMap<>();
        for (ListeningLog.Entry e : entries) if (!e.skipped && !e.album.isEmpty()) plays.merge(e.albumKey(), 1, Integer::sum);
        return plays;
    }

    static String albumKey(TidalClient.Track track) {
        String by = track.payload.optString("album_artist");
        return AutoDj.norm(track.album) + "|" + AutoDj.norm(by.isEmpty() ? track.artist : by);
    }

    /**
     * Score adjustments for picking songs: often-skipped songs sink; albums usually played at this hour
     * rise a little (up to +1.5 after about 30 minutes of listening).
     */
    static AutoDj.Signals signals(List<ListeningLog.Entry> entries, long now, TimeZone zone) {
        if (entries.isEmpty()) return AutoDj.Signals.NONE;
        Map<Long, TrackStat> tracks = trackStats(entries, now, 120);
        Map<String, Double> minutes = albumMinutesAt(entries, now, hourOf(now, zone), 2, 60, zone);
        return track -> {
            double adjust = 0;
            if (oftenSkipped(tracks.get(track.id))) adjust -= 3;
            Double m = minutes.get(albumKey(track));
            if (m != null) adjust += Math.min(1.5, m / 20);
            return adjust;
        };
    }
}
