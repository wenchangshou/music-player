package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;

/**
 * 「接下来听」与首页「为你推荐」的选曲逻辑：只用本地曲库与聆听记录，离线可用；AI 只在有网时
 * 负责挑选排序与起标题。纯计算，便于测试。
 */
final class Recommender {
    private Recommender() {}

    // --- 时段 ---

    static final class Bucket {
        final String name;
        /** Genre families (the part before "·") that suit this time of day. */
        final List<String> families;

        Bucket(String name, String... families) {
            this.name = name;
            this.families = java.util.Arrays.asList(families);
        }
    }

    static final Bucket DAWN = new Bucket("清晨", "古典", "新世纪", "民谣", "世界音乐", "原声");
    static final Bucket DAY = new Bucket("白天", "流行", "摇滚", "民谣", "原声", "电子");
    static final Bucket EVENING = new Bucket("傍晚", "民谣", "爵士", "原声", "流行", "世界音乐");
    static final Bucket NIGHT = new Bucket("深夜", "后摇", "古典", "爵士", "电子", "新世纪");

    static Bucket bucket(int hour) {
        if (hour >= 5 && hour < 9) return DAWN;
        if (hour >= 9 && hour < 17) return DAY;
        if (hour >= 17 && hour < 21) return EVENING;
        return NIGHT;
    }

    // --- 「接下来听」 ---

    static final class Suggestion {
        final TidalClient.Track track;
        String reason;

        Suggestion(TidalClient.Track track, String reason) {
            this.track = track;
            this.reason = reason;
        }
    }

    /**
     * Candidates to play next, best first: related to what is playing, at most one per album and two
     * per artist, never the current album, never already queued or in {@code exclude}.
     */
    static List<AutoDj.Candidate> nextPool(List<TidalClient.Track> seeds, Collection<Long> exclude,
                                           List<TidalClient.Track> library, AutoDj.Signals signals, Random random) {
        List<AutoDj.Candidate> pool = AutoDj.pool(seeds, exclude, library, random, signals);
        pool.sort((a, b) -> Double.compare(b.score, a.score));
        return pool;
    }

    static List<Suggestion> pickNext(List<AutoDj.Candidate> pool, TidalClient.Track current, int count) {
        String currentAlbum = current == null ? "" : AutoDj.norm(current.album);
        Set<String> albums = new HashSet<>();
        Map<String, Integer> artists = new HashMap<>();
        List<Suggestion> picks = new ArrayList<>();
        for (AutoDj.Candidate c : pool) {
            if (picks.size() >= count) break;
            String album = AutoDj.norm(c.track.album);
            String artist = AutoDj.norm(c.track.artist);
            if ((!album.isEmpty() && (album.equals(currentAlbum) || albums.contains(album)))
                    || artists.getOrDefault(artist, 0) >= 2) continue;
            albums.add(album);
            artists.merge(artist, 1, Integer::sum);
            picks.add(new Suggestion(c.track, reason(c.track, current)));
        }
        return picks;
    }

    /** A plain reason without AI. */
    static String reason(TidalClient.Track track, TidalClient.Track current) {
        if (current != null && AutoDj.norm(track.artist).equals(AutoDj.norm(current.artist))) return "同一位艺人";
        String g = AutoDj.genre(track);
        if (current != null && !g.isEmpty() && AutoDj.primaryGenre(track).equals(AutoDj.primaryGenre(current))) {
            return "同为" + g;
        }
        return g.isEmpty() ? "来自你的曲库" : g;
    }

    static String nextPrompt(TidalClient.Track current, List<AutoDj.Candidate> pool, int count) {
        StringBuilder text = new StringBuilder("听众正在听：《").append(current.title).append("》— ").append(current.artist)
                .append("（").append(current.album).append(AutoDj.genre(current).isEmpty() ? "" : "，" + AutoDj.genre(current))
                .append("）\n本地曲库候选（编号|曲名|艺人|专辑|流派）：\n");
        for (int i = 0; i < pool.size(); i++) {
            TidalClient.Track t = pool.get(i).track;
            text.append('c').append(i + 1).append('|').append(t.title).append('|').append(t.artist).append('|')
                    .append(t.album).append('|').append(AutoDj.genre(t)).append('\n');
        }
        text.append("\n请挑选 ").append(count).append(" 首最适合接在后面听的曲目，彼此风格可略有不同，给听众几个方向。\n")
                .append("每首写一句不超过 16 字的推荐理由（衔接感、情绪或音色）。只能使用候选编号。\n")
                .append("仅输出 JSON：{\"picks\":[{\"id\":\"c3\",\"reason\":\"……\"}]}");
        return text.toString();
    }

    /** AI picks in order, with reasons; invalid codes and same-album repeats are dropped. */
    static List<Suggestion> parseNext(String reply, List<AutoDj.Candidate> pool, TidalClient.Track current, int count) {
        JSONObject data = AutoDj.json(reply);
        JSONArray picks = data == null ? null : data.optJSONArray("picks");
        List<Suggestion> result = new ArrayList<>();
        if (picks == null) return result;
        Set<String> albums = new HashSet<>();
        if (current != null) albums.add(AutoDj.norm(current.album));
        for (int i = 0; i < picks.length() && result.size() < count; i++) {
            JSONObject p = picks.optJSONObject(i);
            String code = p == null ? "" : p.optString("id").trim();
            if (!code.matches("[cC]?\\d{1,4}")) continue;
            int index = Integer.parseInt(code.replaceFirst("^[cC]", "")) - 1;
            if (index < 0 || index >= pool.size()) continue;
            TidalClient.Track t = pool.get(index).track;
            if (!albums.add(AutoDj.norm(t.album)) && !t.album.isEmpty()) continue;
            String why = p.optString("reason").trim();
            if (why.length() > 20) why = why.substring(0, 20);
            result.add(new Suggestion(t, why.isEmpty() ? reason(t, current) : why));
        }
        return result;
    }

    // --- 首页「为你推荐」 ---

    static final class Shelf {
        final String title;
        final boolean personal;
        /** Each album's tracks, in album order. */
        final List<List<TidalClient.Track>> albums;

        Shelf(String title, boolean personal, List<List<TidalClient.Track>> albums) {
            this.title = title;
            this.personal = personal;
            this.albums = albums;
        }
    }

    static Map<String, List<TidalClient.Track>> albumsOf(List<TidalClient.Track> library) {
        Map<String, List<TidalClient.Track>> albums = new LinkedHashMap<>();
        for (TidalClient.Track t : library) {
            if (t.album.isEmpty()) continue;
            albums.computeIfAbsent(ListeningStats.albumKey(t), k -> new ArrayList<>()).add(t);
        }
        return albums;
    }

    /**
     * 「此刻常听」 from the albums you play around this hour (needs at least three), otherwise
     * 「适合此刻」: albums whose genre suits the time of day, reshuffled each day.
     */
    static Shelf forNow(List<TidalClient.Track> library, List<ListeningLog.Entry> entries, long now, TimeZone zone,
                        int limit) {
        int hour = ListeningStats.hourOf(now, zone);
        Bucket bucket = bucket(hour);
        Map<String, List<TidalClient.Track>> albums = albumsOf(library);
        Map<String, Double> minutes = ListeningStats.albumMinutesAt(entries, now, hour, 2, 60, zone);
        List<Map.Entry<String, Double>> ranked = new ArrayList<>(minutes.entrySet());
        ranked.removeIf(e -> e.getValue() < 5 || !albums.containsKey(e.getKey()));
        ranked.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        if (ranked.size() >= 3) {
            List<List<TidalClient.Track>> picked = new ArrayList<>();
            for (Map.Entry<String, Double> e : ranked) {
                if (picked.size() >= limit) break;
                picked.add(albums.get(e.getKey()));
            }
            return new Shelf("此刻常听 · " + bucket.name, true, picked);
        }
        List<List<TidalClient.Track>> fitting = new ArrayList<>();
        for (List<TidalClient.Track> tracks : albums.values()) {
            if (bucket.families.contains(AutoDj.primaryGenre(tracks.get(0)))) fitting.add(tracks);
        }
        Calendar day = Calendar.getInstance(zone);
        day.setTimeInMillis(now);
        long seed = day.get(Calendar.YEAR) * 1000L + day.get(Calendar.DAY_OF_YEAR) * 10L + bucket.name.hashCode();
        Collections.shuffle(fitting, new Random(seed));
        if (fitting.size() > limit) fitting = new ArrayList<>(fitting.subList(0, limit));
        return new Shelf("适合此刻 · " + bucket.name, false, fitting);
    }

    /** Albums you have listened to at least twice but not in the last {@code days} days. */
    static Shelf longUnplayed(List<TidalClient.Track> library, List<ListeningLog.Entry> entries, long now, int days,
                              int limit) {
        Map<String, List<TidalClient.Track>> albums = albumsOf(library);
        Map<String, Long> last = ListeningStats.albumLastPlayed(entries);
        Map<String, Integer> plays = ListeningStats.albumPlays(entries);
        long cutoff = now - days * 86_400_000L;
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, Long> e : last.entrySet()) {
            if (e.getValue() < cutoff && plays.getOrDefault(e.getKey(), 0) >= 2 && albums.containsKey(e.getKey())) {
                keys.add(e.getKey());
            }
        }
        keys.sort((a, b) -> Integer.compare(plays.get(b), plays.get(a)));
        List<List<TidalClient.Track>> picked = new ArrayList<>();
        for (String key : keys) {
            if (picked.size() >= limit) break;
            picked.add(albums.get(key));
        }
        return new Shelf("好久没听", true, picked);
    }

    static String shelfTitlePrompt(Shelf shelf, Bucket bucket) {
        StringBuilder names = new StringBuilder();
        for (List<TidalClient.Track> album : shelf.albums) {
            TidalClient.Track t = album.get(0);
            names.append("《").append(t.album).append("》").append(t.artist)
                    .append(AutoDj.genre(t).isEmpty() ? "" : "（" + AutoDj.genre(t) + "）").append('\n');
        }
        return "现在是" + bucket.name + "。下面是为听众挑出的一组专辑：\n" + names
                + "请为这组推荐起一个温暖、有画面感的中文标题，不超过 12 个字，不要引号和标点结尾。"
                + "仅输出 JSON：{\"title\":\"……\"}";
    }

    static String parseShelfTitle(String reply) {
        JSONObject data = AutoDj.json(reply);
        String title = data == null ? "" : data.optString("title").trim().replaceAll("[《》\"“”。！!]", "");
        return title.isEmpty() || title.length() > 16 ? null : title;
    }
}
