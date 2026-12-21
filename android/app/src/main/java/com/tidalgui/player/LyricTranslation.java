package com.tidalgui.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chinese under foreign lyrics (English, Japanese, Korean…): each sung line gets its translation on
 * the same timestamp, which the lyric views show as a second, smaller line. Translations come from
 * NetEase's own translated lyrics for the same recording when it has them, otherwise from the AI,
 * and are kept on the phone, so a song is translated once and then shows bilingual offline too.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class LyricTranslation {
    private static final Pattern TIME = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:](\\d{1,3}))?[^\\]\\[]{0,6}]");
    private static final Pattern HAN = Pattern.compile("[\\u3400-\\u9fff]");
    private static final Pattern KANA_HANGUL = Pattern.compile("[\\u3040-\\u30ff\\uac00-\\ud7af\\u1100-\\u11ff]");
    private static final Pattern LETTER = Pattern.compile("[A-Za-z\\u00c0-\\u024f\\u0400-\\u04ff]");
    private static final Pattern CREDIT = Pattern.compile("^[^:：]{1,14}[:：]");
    private static final long RETRY_MS = 3L * 24 * 3600_000;
    private static final int MAX_LINES = 150;
    private static final int MAX_CHARS = 6000;
    private static final Set<String> RUNNING = new HashSet<>();

    private LyricTranslation() {
    }

    static final class Line {
        final String tags;
        final long at;
        final String text;

        Line(String tags, long at, String text) {
            this.tags = tags;
            this.at = at;
            this.text = text;
        }
    }

    static List<Line> parse(String lrc) {
        List<Line> lines = new ArrayList<>();
        if (lrc == null) return lines;
        for (String raw : lrc.split("\\r?\\n")) {
            String row = raw.trim();
            Matcher m = TIME.matcher(row);
            int offset = 0;
            long at = -1;
            while (m.find() && m.start() == offset) {
                if (at < 0) {
                    at = Long.parseLong(m.group(1)) * 60000 + Long.parseLong(m.group(2)) * 1000;
                    if (m.group(3) != null) at += Long.parseLong((m.group(3) + "00").substring(0, 3));
                }
                offset = m.end();
            }
            if (at < 0) continue;
            lines.add(new Line(row.substring(0, offset), at, row.substring(offset).trim()));
        }
        return lines;
    }

    /** Whether a line is in a language other than Chinese. */
    static boolean foreign(String text) {
        if (KANA_HANGUL.matcher(text).find()) return true;
        if (HAN.matcher(text).find()) return false;
        return LETTER.matcher(text).find();
    }

    private static boolean sung(Line line) {
        return !line.text.isEmpty() && !CREDIT.matcher(line.text).find();
    }

    /** Mostly foreign synced lyrics without a translation yet. */
    static boolean needs(String lrc) {
        List<Line> lines = parse(lrc);
        int sung = 0, foreign = 0, paired = 0;
        Set<Long> times = new HashSet<>();
        for (Line line : lines) {
            if (!sung(line)) continue;
            sung++;
            if (foreign(line.text)) foreign++;
            if (!times.add(line.at)) paired++;
        }
        return sung >= 4 && foreign * 2 >= sung && paired * 4 < sung;
    }

    static String key(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。！？、’‘“”…·]", "");
    }

    /** {@code lrc} with each foreign line followed by its translation on the same timestamp. */
    static String apply(String lrc, Map<String, String> translations) {
        if (translations.isEmpty()) return lrc;
        StringBuilder out = new StringBuilder();
        for (String raw : lrc.split("\\r?\\n", -1)) {
            if (out.length() > 0) out.append('\n');
            out.append(raw);
            List<Line> parsed = parse(raw);
            if (parsed.isEmpty()) continue;
            Line line = parsed.get(0);
            if (!sung(line) || !foreign(line.text)) continue;
            String translation = translations.get(key(line.text));
            if (translation == null || translation.isEmpty() || key(translation).equals(key(line.text))) continue;
            out.append('\n').append(line.tags).append(translation.replaceAll("[\\r\\n]", " ").trim());
        }
        return out.toString();
    }

    private static String cacheKey(TidalClient.Track track) {
        return AiNotes.cacheKey("lyric-zh", track.artist, track.album + "|" + track.title);
    }

    private static JSONObject stored(Context context, TidalClient.Track track) {
        String raw = AiNotes.read(context, cacheKey(track));
        if (raw == null) return null;
        try {
            return new JSONObject(raw);
        } catch (Exception broken) {
            return null;
        }
    }

    private static Map<String, String> map(JSONObject stored) {
        Map<String, String> map = new HashMap<>();
        JSONObject lines = stored == null ? null : stored.optJSONObject("lines");
        if (lines == null) return map;
        for (Iterator<String> it = lines.keys(); it.hasNext(); ) {
            String k = it.next();
            map.put(k, lines.optString(k));
        }
        return map;
    }

    /** With the translation kept on the phone, if any; never goes online. */
    static String withCached(Context context, TidalClient.Track track, String lrc) {
        if (track == null || lrc == null || !needs(lrc)) return lrc;
        return apply(lrc, map(stored(context, track)));
    }

    /** Whether {@link #translate} has anything to do for this song now. */
    static boolean wanted(Context context, TidalClient.Track track, String lrc) {
        if (track == null || lrc == null || PureLocal.on() || !needs(lrc)) return false;
        JSONObject stored = stored(context, track);
        if (stored == null) return true;
        // Nothing found last time: look again after a few days (NetEase may have added one).
        return map(stored).isEmpty() && System.currentTimeMillis() - stored.optLong("at") > RETRY_MS;
    }

    /**
     * Finds and keeps the translation (blocking; call off the main thread). Returns the bilingual
     * lyrics, or null when no translation could be found.
     */
    static String translate(PlaybackService playback, TidalClient.Track track, String lrc) {
        String id = cacheKey(track);
        synchronized (RUNNING) {
            if (!RUNNING.add(id)) return null;
        }
        try {
            List<String> wanted = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Line line : parse(lrc)) {
                if (sung(line) && foreign(line.text) && seen.add(key(line.text))) wanted.add(line.text);
            }
            Map<String, String> found = new LinkedHashMap<>();
            String source = "";
            try {
                found.putAll(fromNetease(playback, track, wanted));
                if (!found.isEmpty()) source = "网易云";
            } catch (Exception unavailable) {
                // The AI may still translate.
            }
            if (found.size() * 2 < wanted.size() && AiProxy.available(playback)) {
                try {
                    List<String> missing = new ArrayList<>();
                    for (String text : wanted) if (!found.containsKey(key(text))) missing.add(text);
                    found.putAll(fromAi(playback, missing));
                    source = source.isEmpty() ? "AI" : source + "+AI";
                } catch (Exception unavailable) {
                    // Keep what NetEase gave.
                }
            }
            JSONObject lines = new JSONObject();
            for (Map.Entry<String, String> entry : found.entrySet()) lines.put(entry.getKey(), entry.getValue());
            AiNotes.write(playback, id, new JSONObject().put("at", System.currentTimeMillis())
                    .put("source", source).put("lines", lines).toString());
            return found.isEmpty() ? null : apply(lrc, found);
        } catch (Exception failed) {
            return null;
        } finally {
            synchronized (RUNNING) {
                RUNNING.remove(id);
            }
        }
    }

    /** NetEase's translation of the same recording (same title, artist and length), by line text. */
    private static Map<String, String> fromNetease(PlaybackService playback, TidalClient.Track track,
                                                   List<String> wanted) throws Exception {
        Map<String, String> out = new HashMap<>();
        NeteaseClient netease = playback.netease();
        if (netease == null || wanted.isEmpty()) return out;
        String origTitle = DownloadTasks.fileTitle(track.origTitle());
        String origArtist = track.origArtist();
        List<String> keys = new ArrayList<>();
        String origKey = LyricsFill.simplified(DownloadTasks.nameKey(origTitle, origArtist));
        if (origKey != null) keys.add(origKey);
        String dispKey = LyricsFill.simplified(DownloadTasks.nameKey(DownloadTasks.fileTitle(track.title), track.artist));
        if (dispKey != null && !keys.contains(dispKey)) keys.add(dispKey);
        long length = DownloadTasks.length(track);
        long id = 0;
        if (track.isNetease()) {
            id = track.id;
        } else {
            int checked = 0;
            for (TidalClient.Track result : netease.search((origTitle + " " + origArtist).trim(), 0)) {
                if (checked++ >= 8) break;
                boolean named = false;
                for (String found : DownloadTasks.nameKeys(result)) {
                    String sf = LyricsFill.simplified(found);
                    if (sf != null && keys.contains(sf)) {
                        named = true;
                        break;
                    }
                }
                if (named && DownloadTasks.sameLength(length, DownloadTasks.length(result))) {
                    id = result.id;
                    break;
                }
            }
        }
        if (id == 0) return out;
        String merged = netease.lyrics(id).optString("subtitles");
        // NetEase puts the translation right after its original, on the same timestamp.
        Line previous = null;
        for (Line line : parse(merged)) {
            if (previous != null && previous.at == line.at && !line.text.isEmpty() && !foreign(line.text)) {
                out.put(key(previous.text), line.text);
                previous = null;
            } else {
                previous = line;
            }
        }
        return out;
    }

    private static Map<String, String> fromAi(Context context, List<String> lines) throws Exception {
        Map<String, String> out = new HashMap<>();
        List<String> batch = new ArrayList<>();
        int chars = 0;
        for (String text : lines) {
            if (batch.size() >= MAX_LINES || chars + text.length() > MAX_CHARS) break;
            batch.add(text);
            chars += text.length();
        }
        if (batch.isEmpty()) return out;
        JSONArray input = new JSONArray();
        for (String text : batch) input.put(text);
        String prompt = "把下面这首歌的歌词逐行翻译成简体中文，译文自然、贴合歌意，像中文歌词那样简洁。\n"
                + "要求：保持行数与顺序一一对应；只输出一个 JSON 字符串数组，长度必须是 " + batch.size()
                + "；人名、地名等专有名词可保留原文；不要添加解释或序号。\n" + input;
        JSONObject request = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)))
                .put("temperature", 0.2).put("max_tokens", 4000);
        String reply = AiProxy.chat(context, request).optString("content");
        int start = reply.indexOf('['), end = reply.lastIndexOf(']');
        if (start < 0 || end <= start) return out;
        JSONArray result = new JSONArray(reply.substring(start, end + 1));
        // A different number of lines means they no longer line up: better none than wrong ones.
        if (result.length() != batch.size()) return out;
        for (int i = 0; i < batch.size(); i++) {
            String text = result.optString(i).trim();
            if (!text.isEmpty()) out.put(key(batch.get(i)), text);
        }
        return out;
    }
}
