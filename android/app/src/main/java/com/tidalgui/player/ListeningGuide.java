package com.tidalgui.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI「聆听导览」：按时间段解析一首歌——古典按曲式（引子、呈示、发展、再现……），其他按歌曲结构
 * （前奏、主歌、副歌、间奏、桥段、高潮……）——输出为 LRC，交给歌词视图同步高亮、滚动与点按跳转。
 * 本机文件先实测响度变化、有同步歌词的先读人声时间轴（{@link GuideEvidence}），分段只能从这些实测
 * 时间点开始；没有实测依据时才由 AI 按常见演奏估算，并如实标注。生成后缓存，离线可看。
 */
final class ListeningGuide {
    private ListeningGuide() {}

    static final int MIN_SEGMENTS = 2;
    static final int MAX_SEGMENTS = 14;
    private static final int MAX_TEXT = 48;

    private static final Pattern GENRE = Pattern.compile(
            "古典|歌剧|室内乐|协奏曲|交响|奏鸣曲|巴洛克|浪漫主义|印象主义|新古典|classical|baroque|opera|symphon|concerto|chamber",
            Pattern.CASE_INSENSITIVE);
    /** Catalogue numbers: as good as proof on their own. */
    private static final Pattern CATALOGUE = Pattern.compile(
            "\\b(Op\\.?\\s?\\d|BWV\\s?\\d|KV?\\.?\\s?\\d{2,3}|Hob\\.|RV\\s?\\d|D\\.\\s?\\d|S\\.\\s?\\d|WoO\\s?\\d|BB\\s?\\d|Sz\\.\\s?\\d|HWV\\s?\\d|B\\.\\s?\\d)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPOSER = Pattern.compile(
            "\\b(Bach|H[aä]ndel|Handel|Vivaldi|Haydn|Mozart|Beethoven|Schubert|Schumann|Mendelssohn|Chopin|Liszt|Brahms|"
                    + "Tchaikovsky|Tschaikowsky|Dvo[řr][aá]k|Grieg|Mahler|Debussy|Ravel|Rachmanino(?:ff|v)|Prokofiev|Shostakovich|"
                    + "Stravinsky|Sibelius|Elgar|Satie|Faur[ée]|Saint-Sa[eë]ns|Verdi|Puccini|Wagner|Bruckner|Paganini|Telemann|"
                    + "Purcell|Monteverdi|Scarlatti|Pachelbel|Albinoni|Bizet|Mussorgsky|Rimsky-Korsakov|Bart[oó]k|Jan[aá][čc]ek|"
                    + "Smetana|P[äa]rt|G[óo]recki|Messiaen|Corelli|Boccherini|Rossini|Donizetti|Bellini|Massenet|Franck)\\b"
                    + "|巴赫|亨德尔|维瓦尔第|海顿|莫扎特|贝多芬|舒伯特|舒曼|门德尔松|肖邦|李斯特|勃拉姆斯|柴可夫斯基|德沃夏克|格里格|"
                    + "马勒|德彪西|拉威尔|拉赫玛尼诺夫|普罗科菲耶夫|肖斯塔科维奇|斯特拉文斯基|西贝柳斯|埃尔加|萨蒂|福雷|圣桑|威尔第|"
                    + "普契尼|瓦格纳|布鲁克纳|帕格尼尼|帕赫贝尔|比才|穆索尔斯基|何占豪|陈钢",
            Pattern.CASE_INSENSITIVE);
    /** Classical performers (orchestras, quartets, choirs) in the artist or album artist. */
    private static final Pattern PERFORMER = Pattern.compile(
            "Orchestr|Philharmoni|Symphon|Sinfoni|Quartet|Quartett|Ensemble|Chamber|Choir|\\bChor\\b|Consort|Kammer|"
                    + "Staatskapelle|Gewandhaus|交响乐团|爱乐|室内乐团|四重奏|三重奏|合唱团|管弦乐团",
            Pattern.CASE_INSENSITIVE);
    /** Forms in a title; trusted unless the genre clearly says something else. */
    private static final Pattern FORM = Pattern.compile(
            "\\b(Symphon|Concerto|Sonata|Nocturne|Prelude|Fugue|[ÉE]tude|Mazurka|Ballade|Scherzo|Polonaise|Rhapsody|"
                    + "Allegro|Adagio|Andante|Largo|Presto|Requiem|Partita|Suite No|Cantata|Overture|Serenade|Impromptu)"
                    + "|协奏曲|交响曲|奏鸣曲|夜曲|前奏曲|赋格|练习曲|圆舞曲|幻想曲|安魂曲|组曲|序曲|小夜曲|乐章",
            Pattern.CASE_INSENSITIVE);

    static boolean isClassical(TidalClient.Track track) {
        return isClassical(track, "");
    }

    /**
     * Whether a track is likely classical, from all it tells: genre, catalogue numbers, composers,
     * performers, forms, and (for NetEase) the short introduction it carries instead of lyrics.
     */
    static boolean isClassical(TidalClient.Track track, String intro) {
        if (track == null) return false;
        String genre = track.payload.optString("genre");
        if (!genre.isEmpty() && GENRE.matcher(genre).find()) return true;
        String people = track.artist + " " + track.rawOrigArtist() + " " + track.payload.optString("album_artist");
        String names = track.title + " " + track.rawOrigTitle() + " " + track.album + " " + track.rawOrigAlbum()
                + " " + track.payload.optString("orig_names");
        String note = intro == null ? "" : intro;
        if (CATALOGUE.matcher(names).find() || COMPOSER.matcher(names + " " + people).find()
                || PERFORMER.matcher(people + " " + track.album + " " + track.rawOrigAlbum()).find()) return true;
        if (!note.isEmpty() && (COMPOSER.matcher(note).find() || CATALOGUE.matcher(note).find())) return true;
        // A form word alone ("Nocturne") is weaker: only when the genre does not say otherwise.
        return genre.isEmpty() && (FORM.matcher(names).find() || FORM.matcher(note).find());
    }

    /** A time tag; NetEase sometimes adds a suffix inside the brackets, e.g. "[00:00.00-1]". */
    private static final Pattern STAMP = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:]\\d{1,3})?[^\\]\\[]{0,6}]");
    private static final Pattern TAG = Pattern.compile("^\\[[a-zA-Z]+:[^]]*]$");
    private static final Pattern CREDIT = Pattern.compile(
            "^(作词|作曲|编曲|制作人|制作|监制|演奏|演唱|指挥|录音|混音|母带|乐团|钢琴|小提琴|大提琴|出品|发行|和声|吉他|"
                    + "OP|SP|Composer|Composed|Lyricist|Lyrics|Arranger|Producer|Conductor|Performer|Orchestra|Written)\\s*(by)?\\s*[:：]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTRUMENTAL = Pattern.compile("纯音乐|请欣赏|没有填词|暂无歌词|instrumental",
            Pattern.CASE_INSENSITIVE);

    /**
     * Lyrics that are not sung words: only credits, an "instrumental, please enjoy" note, or a short
     * introduction bunched at the start (as NetEase gives many classical pieces). Returns that
     * introduction (credits removed; may be empty), or null when these are real lyrics.
     */
    static String placeholderText(String subtitles, String plain, long durationSeconds) {
        List<long[]> stamps = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int timedLines = 0;
        for (String raw : (subtitles == null ? "" : subtitles).split("\\r?\\n")) {
            String row = raw.trim();
            if (row.isEmpty() || TAG.matcher(row).matches()) continue;
            Matcher m = STAMP.matcher(row);
            long at = -1;
            int offset = 0;
            while (m.find() && m.start() == offset) {
                at = Long.parseLong(m.group(1)) * 60 + Long.parseLong(m.group(2));
                offset = m.end();
            }
            String value = row.substring(offset).trim();
            if (value.isEmpty() || CREDIT.matcher(value).find() || INSTRUMENTAL.matcher(value).find()) continue;
            if (at >= 0) {
                timedLines++;
                stamps.add(new long[] {at});
            }
            if (text.length() < 400) text.append(text.length() > 0 ? "\n" : "").append(value);
        }
        if (timedLines == 0) {
            String body = plain == null ? "" : plain.trim();
            int lines = 0;
            StringBuilder kept = new StringBuilder();
            for (String raw : body.split("\\r?\\n")) {
                String value = raw.trim();
                if (value.isEmpty() || CREDIT.matcher(value).find() || INSTRUMENTAL.matcher(value).find()) continue;
                lines++;
                if (kept.length() < 400) kept.append(kept.length() > 0 ? "\n" : "").append(value);
            }
            if (lines >= 8) return null;
            return kept.length() > 0 ? kept.toString() : text.toString();
        }
        long first = stamps.get(0)[0];
        long last = stamps.get(stamps.size() - 1)[0];
        boolean spread = durationSeconds <= 0 ? last - first >= 60 : last - first >= durationSeconds * 0.3;
        if (timedLines >= 6 && spread) return null;
        return text.toString();
    }

    static String key(TidalClient.Track track) {
        return AiNotes.cacheKey("guide", track.artist, track.album + "|" + track.title);
    }

    static String cached(Context context, TidalClient.Track track) {
        return AiNotes.read(context, key(track));
    }

    static String clock(long seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    static String prompt(TidalClient.Track track, long seconds) {
        return prompt(track, seconds, "");
    }

    /** Classical works are explained by form; everything else by song structure, without quoting lyrics. */
    static String prompt(TidalClient.Track track, long seconds, String intro) {
        return prompt(track, seconds, intro, GuideEvidence.NONE);
    }

    static String prompt(TidalClient.Track track, long seconds, String intro, GuideEvidence evidence) {
        String text = isClassical(track, intro) ? classicalPrompt(track, seconds, intro) : songPrompt(track, seconds, intro);
        if (evidence == null || evidence.isEmpty()) return text;
        // Measured times replace the estimate: sections start where this recording actually changes.
        return text.replace("按本录音的总时长估算每段开始时间", "每段开始时间必须从下面「实测依据」列出的时间点中选取"
                        + "（可以合并相邻时间点，不要自创时间）")
                .replace("\n请按时间顺序", "\n【实测依据：来自这条录音本身，可信】\n" + evidence.facts
                        + "强弱、人声进出的描述必须与实测一致；作者、年代、幕后故事等资料里没有的事实不要写。\n\n请按时间顺序");
    }

    static String songPrompt(TidalClient.Track track, long seconds, String intro) {
        String titleLabel = TidalClient.Track.withOrigLabel(track.title, track.rawOrigTitle());
        String artistLabel = TidalClient.Track.withOrigLabel(track.artist, track.rawOrigArtist());
        String albumLabel = TidalClient.Track.withOrigLabel(track.album, track.rawOrigAlbum());
        return "你是一位懂编曲与录音制作的音乐导赏人，擅长用通俗而专业的语言陪伴听众逐段聆听。\n"
                + "曲目：" + titleLabel + "\n艺人：" + (artistLabel.isEmpty() ? "未知" : artistLabel)
                + "\n专辑：" + albumLabel
                + (track.payload.optString("genre").isEmpty() ? "" : "\n流派：" + track.payload.optString("genre"))
                + "\n这条录音时长：" + clock(seconds) + "（" + seconds + " 秒）\n"
                + (intro == null || intro.isEmpty() ? "" : "曲目附带的介绍（仅供参考）：" + intro + "\n")
                + "\n请按时间顺序把这首歌分成 5-12 段聆听导览：\n"
                + "- 依据歌曲结构（前奏、主歌、预副歌、副歌、间奏、桥段、高潮、尾奏；电子乐可用铺垫、drop；"
                + "纯器乐可用主题、发展、高潮、回落），按本录音的总时长估算每段开始时间\n"
                + "- 每段 text 不超过 40 字：告诉听众此刻该听什么（乐器与音色、人声处理、编曲层次、动态与制作细节）\n"
                + "- 不要引用或改写歌词原文\n"
                + "- 时间必须从 0:00 开始、严格递增，且小于总时长\n"
                + "- 不了解这首歌时，按曲风常见结构概括，不要编造具体细节或幕后轶事\n\n"
                + "仅输出 JSON：{\"work\":\"歌名（艺人）\",\"overview\":\"一句话介绍，不超过40字\","
                + "\"segments\":[{\"t\":\"0:00\",\"title\":\"前奏\",\"text\":\"……\"}]}";
    }

    static String classicalPrompt(TidalClient.Track track, long seconds, String intro) {
        String titleLabel = TidalClient.Track.withOrigLabel(track.title, track.rawOrigTitle());
        String artistLabel = TidalClient.Track.withOrigLabel(track.artist, track.rawOrigArtist());
        String albumLabel = TidalClient.Track.withOrigLabel(track.album, track.rawOrigAlbum());
        return "你是一位古典音乐导赏人，擅长用通俗而专业的语言陪伴听众逐段聆听。\n"
                + "曲目：" + titleLabel + "\n演奏者：" + (artistLabel.isEmpty() ? "未知" : artistLabel)
                + "\n专辑：" + albumLabel
                + (track.payload.optString("genre").isEmpty() ? "" : "\n流派：" + track.payload.optString("genre"))
                + "\n这条录音时长：" + clock(seconds) + "（" + seconds + " 秒）\n"
                + (intro == null || intro.isEmpty() ? "" : "曲目附带的介绍（仅供参考）：" + intro + "\n")
                + "\n"
                + "请按时间顺序把这首作品（若是乐章，则只讲这一乐章）分成 5-12 段聆听导览：\n"
                + "- 依据作品的曲式结构（如引子、呈示部第一/第二主题、发展部、再现部、尾声；或变奏、回旋段落），"
                + "按本录音的总时长估算每段开始时间\n"
                + "- 每段 text 不超过 40 字：告诉听众此刻该听什么（哪件乐器、什么主题、情绪与和声的变化）\n"
                + "- 时间必须从 0:00 开始、严格递增，且小于总时长\n"
                + "- 不确定的细节宁可写得概括，也不要编造具体小节或演奏者轶事\n\n"
                + "仅输出 JSON：{\"work\":\"作品全名（作曲家）\",\"overview\":\"一句话介绍，不超过40字\","
                + "\"segments\":[{\"t\":\"0:00\",\"title\":\"引子\",\"text\":\"……\"}]}";
    }

    /** "1:32", "01:32", "92" or 92 → seconds; -1 if unreadable. */
    static long seconds(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        String raw = String.valueOf(value).trim();
        Matcher m = Pattern.compile("^(\\d{1,3}):(\\d{1,2})(?:[.:]\\d+)?$").matcher(raw);
        if (m.find()) return Long.parseLong(m.group(1)) * 60 + Long.parseLong(m.group(2));
        if (raw.matches("\\d{1,5}")) return Long.parseLong(raw);
        return -1;
    }

    private static String clean(String value, int max) {
        String text = value == null ? "" : value.replaceAll("[\\r\\n\\[\\]]", " ").trim();
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }

    /**
     * The model's JSON as LRC lines; null when unusable. Segments must start in time order inside the
     * recording; out-of-order or out-of-range ones are dropped.
     */
    static String toLrc(String reply, long totalSeconds) {
        return toLrc(reply, totalSeconds, GuideEvidence.NONE);
    }

    static String toLrc(String reply, long totalSeconds, GuideEvidence evidence) {
        boolean measured = evidence != null && !evidence.isEmpty();
        JSONObject data = AutoDj.json(reply);
        JSONArray segments = data == null ? null : data.optJSONArray("segments");
        if (segments == null) return null;
        List<String> lines = new ArrayList<>();
        long last = -1;
        for (int i = 0; i < segments.length() && lines.size() < MAX_SEGMENTS; i++) {
            JSONObject seg = segments.optJSONObject(i);
            if (seg == null) continue;
            long at = seconds(seg.opt("t"));
            if (measured && at >= 0) at = GuideEvidence.snap(at, evidence.anchors);
            if (at < 0 || at <= last || (totalSeconds > 0 && at >= totalSeconds)) continue;
            String title = clean(seg.optString("title"), 16);
            String text = clean(seg.optString("text"), MAX_TEXT);
            if (title.isEmpty() && text.isEmpty()) continue;
            lines.add(String.format(Locale.ROOT, "[%02d:%02d.00]%s%s", at / 60, at % 60,
                    title.isEmpty() ? "" : "【" + title + "】", text));
            last = at;
        }
        if (lines.size() < MIN_SEGMENTS) return null;
        String work = clean(data.optString("work"), 60);
        String overview = clean(data.optString("overview"), 60);
        StringBuilder lrc = new StringBuilder();
        // Header line at 0:00, listed before the first segment; it stays dim as an introduction.
        lrc.append("[00:00.00]✨ AI 聆听导览").append(work.isEmpty() ? "" : " · " + work)
                .append(overview.isEmpty() ? "" : "\n").append(overview.isEmpty() ? "" : "[00:00.00]" + overview)
                .append(measured ? "\n[00:00.00]（分段依据本录音实测的" + evidence.basis + "；解说为 AI 撰写，仅供参考）\n"
                        : "\n[00:00.00]（时间点按常见演奏估算，与本录音可能略有出入）\n");
        for (String line : lines) lrc.append(line).append('\n');
        return lrc.toString();
    }

    /** Generates (blocking) and caches; call off the main thread. */
    static String generate(Context context, TidalClient.Track track, long totalSeconds, String intro,
                           GuideEvidence evidence) throws IOException, JSONException {
        JSONObject request = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                        .put("content", prompt(track, totalSeconds, intro, evidence))))
                .put("temperature", 0.3).put("max_tokens", 1500);
        String reply = AiProxy.chat(context, request).optString("content");
        String lrc = toLrc(reply, totalSeconds, evidence);
        if (lrc == null) throw new IOException("AI 返回的导览格式无效");
        AiNotes.save(context, key(track), lrc);
        return lrc;
    }
}
