package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 曲库自然语言搜索：把本地曲库压成专辑清单交给 AI，按意图挑出专辑与曲目，结果都是机内文件。
 * 纯计算，便于测试；调用 AI 与界面在 {@link ForYouScreens}。
 */
@androidx.media3.common.util.UnstableApi
final class LibrarySearch {
    private LibrarySearch() {}

    static final int MAX_ALBUMS = 300;
    static final int MAX_CHARS = 36_000;
    static final int MAX_TRACKS = 80;

    private static final Pattern HINT = Pattern.compile(
            "适合|类似|风格|氛围|感觉|心情|一点|有.{1,6}的|带.{1,6}的|安静|深夜|夜晚|清晨|早上|下雨|雨天|开车|学习|工作时|"
                    + "睡前|放松|伤感|治愈|欢快|激昂|慢歌|快歌|纯音乐|器乐|女声|男声|年代|老歌|想听|来点|听听");

    /** A description ("适合深夜的钢琴") rather than a title or name. */
    static boolean looksNatural(String query) {
        String q = query == null ? "" : query.trim();
        if (q.length() < 4) return false;
        if (HINT.matcher(q).find()) return true;
        return q.matches("[A-Za-z\\s',-]+") && q.split("\\s+").length >= 4;
    }

    static final class Result {
        final String intent;
        final List<Long> ids;

        Result(String intent, List<Long> ids) {
            this.intent = intent;
            this.ids = ids;
        }

        String json() throws JSONException {
            JSONArray list = new JSONArray();
            for (long id : ids) list.put(id);
            return new JSONObject().put("intent", intent).put("ids", list).toString();
        }

        static Result parse(String raw) {
            try {
                JSONObject o = new JSONObject(raw);
                JSONArray list = o.getJSONArray("ids");
                List<Long> ids = new ArrayList<>();
                for (int i = 0; i < list.length(); i++) ids.add(list.getLong(i));
                return new Result(o.optString("intent"), ids);
            } catch (JSONException | RuntimeException broken) {
                return null;
            }
        }
    }

    /** Albums in library order, each sorted by disc and track number; at most {@link #MAX_ALBUMS}. */
    static List<List<TidalClient.Track>> albums(List<TidalClient.Track> library) {
        List<List<TidalClient.Track>> albums = new ArrayList<>();
        for (Map.Entry<String, List<TidalClient.Track>> e : Recommender.albumsOf(library).entrySet()) {
            if (albums.size() >= MAX_ALBUMS) break;
            List<TidalClient.Track> tracks = new ArrayList<>(e.getValue());
            java.util.Collections.sort(tracks, (a, b) -> {
                int disc = Integer.compare(a.payload.optInt("disc_number", 1), b.payload.optInt("disc_number", 1));
                return disc != 0 ? disc : Integer.compare(a.payload.optInt("track_number", 0), b.payload.optInt("track_number", 0));
            });
            albums.add(tracks);
        }
        return albums;
    }

    private static String cut(String value, int max) {
        String clean = value == null ? "" : value.replace('|', ' ').replace('\n', ' ');
        return clean.length() > max ? clean.substring(0, max) : clean;
    }

    static String prompt(String query, List<List<TidalClient.Track>> albums) {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < albums.size(); i++) {
            List<TidalClient.Track> album = albums.get(i);
            TidalClient.Track first = album.get(0);
            StringBuilder sample = new StringBuilder();
            for (int j = 0; j < Math.min(3, album.size()); j++) {
                if (j > 0) sample.append(" / ");
                sample.append(cut(album.get(j).title, 24));
            }
            String line = "a" + (i + 1) + "|" + cut(first.album, 40) + "|" + cut(AutoDj.albumArtist(first), 30) + "|"
                    + cut(AutoDj.genre(first), 16) + "|" + (AutoDj.year(first) > 0 ? AutoDj.year(first) : "") + "|"
                    + album.size() + "首|" + sample + "\n";
            if (lines.length() + line.length() > MAX_CHARS) break;
            lines.append(line);
        }
        return "听众想在自己的本地曲库里找：「" + query + "」\n\n曲库专辑清单（编号|专辑|艺人|流派|年份|曲目数|部分曲目）：\n"
                + lines + "\n请理解听众的意图（场景、情绪、乐器、人声、年代、流派等），结合你对这些专辑的了解，"
                + "挑出最符合的专辑，最多 8 张，按匹配度排序。\n"
                + "如果意图指向专辑中的具体曲目（如某件乐器的独奏、某首歌），在 titles 中写出该专辑里最符合的真实曲名；否则 titles 留空。\n"
                + "只能使用清单中的编号。仅输出 JSON：{\"intent\":\"不超过20字的意图理解\",\"albums\":[{\"id\":\"a3\",\"titles\":[\"曲名\"]}]}";
    }

    /** The AI's picks as track ids (named titles first within an album, else the whole album); null if unusable. */
    static Result parse(String reply, List<List<TidalClient.Track>> albums) {
        JSONObject data = AutoDj.json(reply);
        JSONArray picks = data == null ? null : data.optJSONArray("albums");
        if (picks == null) return null;
        Set<Long> ids = new LinkedHashSet<>();
        for (int i = 0; i < picks.length() && i < 8; i++) {
            JSONObject pick = picks.optJSONObject(i);
            String code = pick == null ? "" : pick.optString("id").trim();
            if (!code.matches("[aA]?\\d{1,4}")) continue;
            int index = Integer.parseInt(code.replaceFirst("^[aA]", "")) - 1;
            if (index < 0 || index >= albums.size()) continue;
            List<TidalClient.Track> album = albums.get(index);
            List<TidalClient.Track> chosen = new ArrayList<>();
            JSONArray titles = pick.optJSONArray("titles");
            for (int j = 0; titles != null && j < titles.length(); j++) {
                int at = AiScreens.matchTrack(album, titles.optString(j));
                if (at >= 0 && !chosen.contains(album.get(at))) chosen.add(album.get(at));
            }
            for (TidalClient.Track t : chosen.isEmpty() ? album : chosen) ids.add(t.id);
        }
        if (ids.isEmpty()) return null;
        String intent = data.optString("intent").trim();
        if (intent.length() > 30) intent = intent.substring(0, 30);
        List<Long> list = new ArrayList<>(ids);
        return new Result(intent, list.size() > MAX_TRACKS ? new ArrayList<>(list.subList(0, MAX_TRACKS)) : list);
    }
}
