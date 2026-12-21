package com.tidalgui.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;

/**
 * 唱片手札与专辑 AI 鉴赏：调用 {@link AiProxy} 生成，按「艺人 + 专辑」缓存在手机私有目录，
 * 同一张专辑只生成一次，App 各处共用。
 */
final class AiNotes {
    private AiNotes() {}

    static String cacheKey(String kind, String artist, String album) {
        String raw = kind + "|" + norm(artist) + "|" + norm(album);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 12; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            return kind + "-" + hex;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String norm(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static File file(Context context, String name) {
        File dir = new File(context.getFilesDir(), "ai");
        if (!dir.isDirectory() && !dir.mkdirs()) return new File(context.getFilesDir(), name);
        return new File(dir, name);
    }

    static boolean hasSaved(Context context, String key) {
        return file(context, key + extension(key)).isFile() || file(context, key + ".txt").isFile();
    }

    static String read(Context context, String key) {
        File f = file(context, key + extension(key));
        if (!f.isFile()) f = file(context, key + ".txt");
        if (!f.isFile()) return null;
        // java.nio.file needs Android 8; plain streams work on every supported version.
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
            return out.toString("UTF-8");
        } catch (IOException error) {
            return null;
        }
    }

    private static String extension(String key) {
        return key.startsWith("guide-") ? ".lrc" : ".txt";
    }

    static void write(Context context, String key, String value) {
        try {
            save(context, key, value);
        } catch (IOException error) {
            android.util.Log.w("AiNotes", "Could not save AI content", error);
        }
    }

    static synchronized void save(Context context, String key, String value) throws IOException {
        File destination = file(context, key + extension(key));
        android.util.AtomicFile document = new android.util.AtomicFile(destination);
        FileOutputStream output = document.startWrite();
        try {
            output.write(value.getBytes(StandardCharsets.UTF_8));
            document.finishWrite(output);
        } catch (IOException error) {
            document.failWrite(output);
            throw error;
        }
    }

    private static String chat(Context context, String prompt, double temperature, int maxTokens)
            throws IOException, JSONException {
        JSONObject request = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)))
                .put("temperature", temperature).put("max_tokens", maxTokens);
        return AiProxy.chat(context, request).optString("content").trim();
    }

    // --- 唱片手札（纯文本，【】小标题 + · 列表，便于在 App 里直接显示）---

    static String notesKey(TidalClient.Track track) {
        return cacheKey("notes", track.artist, track.album.isEmpty() ? track.title : track.album);
    }

    static String cachedNotes(Context context, TidalClient.Track track) {
        String text = read(context, notesKey(track));
        return text == null ? null : plain(text);
    }

    /**
     * Notes as plain text even when the model used Markdown anyway: headings and bold marks go,
     * list marks become 「· 」, and each table row becomes 「· first cell：the rest」.
     */
    static String plain(String text) {
        // Some models put a whole table on one line: split it back into rows first.
        String rows = text.replaceAll("\\|[ \\t]+\\|(?=[ \\t]*[^|\\s])", "|\n|");
        StringBuilder out = new StringBuilder();
        boolean header = true;
        for (String raw : rows.split("\\r?\\n", -1)) {
            String line = raw.trim();
            if (line.startsWith("|") && line.endsWith("|") && line.length() > 1) {
                String[] cells = line.substring(1, line.length() - 1).split("\\|");
                boolean rule = true;
                for (String cell : cells) rule &= cell.trim().matches(":?-{2,}:?");
                if (rule) continue;
                if (header) {
                    header = false;
                    continue;
                }
                StringBuilder rest = new StringBuilder();
                for (int i = 1; i < cells.length; i++) {
                    if (cells[i].trim().isEmpty()) continue;
                    rest.append(rest.length() > 0 ? "；" : "").append(cells[i].trim());
                }
                out.append("· ").append(cells[0].trim()).append(rest.length() > 0 ? "：" + rest : "").append('\n');
                continue;
            }
            header = true;
            line = raw.replaceAll("^\\s*#+\\s*", "").replaceAll("^\\s*[-*•]\\s+", "· ").replace("**", "");
            if (line.trim().matches("-{3,}|\\*{3,}|_{3,}")) line = "";
            out.append(line).append('\n');
        }
        return out.toString().replaceAll("\n{3,}", "\n\n").trim();
    }

    static String notesPrompt(TidalClient.Track track) {
        String album = track.album.isEmpty()
                ? TidalClient.Track.withOrigLabel(track.title, track.rawOrigTitle())
                : TidalClient.Track.withOrigLabel(track.album, track.rawOrigAlbum());
        String artist = TidalClient.Track.withOrigLabel(track.artist, track.rawOrigArtist());
        String title = TidalClient.Track.withOrigLabel(track.title, track.rawOrigTitle());
        return "你是一位精通高保真音响工程、母带制作与唱片艺术的音乐鉴赏家。\n"
                + "请为专辑《" + album + "》（艺人：" + (artist.isEmpty() ? "群星" : artist)
                + "，当前在听：" + title + "）写一份唱片手札，分三部分：\n"
                + "【唱片档案】时代与流派渊源、录音与母带制作看点\n"
                + "【听音指南】声场、三频结像、动态与器乐分离度\n"
                + "【亮点曲目】2-3 首值得细听的曲目与聆听要点\n"
                + "用纯文本输出：每部分以【】小标题开头，要点以「· 」开头，不要使用 Markdown 符号（# * 等），不要使用表格。"
                + "行文沉稳专业，总长度 400-600 字。若对这张专辑不了解，请如实说明并只写能确定的内容。"
                + factsBlock(track);
    }

    /** What the file tags and the source say about the album: facts the model may cite. */
    static String facts(TidalClient.Track track) {
        StringBuilder facts = new StringBuilder();
        String[][] fields = {{"year", "年份"}, {"releaseDate", "发行日期"}, {"date", "发行日期"}, {"genre", "流派"},
                {"album_artist", "专辑艺人"}, {"composer", "作曲"}, {"label", "厂牌"}, {"copyright", "版权"}};
        for (String[] field : fields) {
            String value = track.payload.isNull(field[0]) ? "" : track.payload.optString(field[0]).trim();
            if (value.isEmpty() || "0".equals(value) || facts.indexOf(field[1] + "：") >= 0) continue;
            if (value.length() > 80) value = value.substring(0, 80);
            facts.append(facts.length() > 0 ? "；" : "").append(field[1]).append("：").append(value);
        }
        return facts.toString();
    }

    private static String factsBlock(TidalClient.Track track) {
        String facts = facts(track);
        return "\n\n" + (facts.isEmpty() ? "" : "已知资料（来自音乐文件标签或音源，可信）：" + facts + "\n")
                + "年份、厂牌、录音师、制作人等具体事实，只能写已知资料里有的或你非常确定的；"
                + "拿不准的一律不写，改为描述可以听到的声音特点。不要编造获奖、销量或轶事。";
    }

    /** A last line saying what the notes stand on, so readers can tell checked facts from AI prose. */
    static String sourceLine(TidalClient.Track track) {
        return facts(track).isEmpty() ? "— 未查到资料，本文由 AI 根据常识撰写，仅供参考"
                : "— 资料依据：音乐文件标签 / 音源信息；其余内容由 AI 撰写，仅供参考";
    }

    /** Generates (blocking) and caches; call off the main thread. */
    static String notes(Context context, TidalClient.Track track) throws IOException, JSONException {
        String text = plain(chat(context, notesPrompt(track), 0.4, 1500));
        if (text.isEmpty()) throw new IOException("AI 返回内容为空");
        text = text + "\n\n" + sourceLine(track);
        save(context, notesKey(track), text);
        return text;
    }

    // --- 专辑 AI 鉴赏（JSON：流派、声学亮点、点评、器材建议、必听曲目）---

    static String insightKey(String artist, String album) {
        return cacheKey("insight", artist, album);
    }

    static JSONObject cachedInsight(Context context, String artist, String album) {
        String raw = read(context, insightKey(artist, album));
        if (raw == null) return null;
        try {
            return new JSONObject(raw);
        } catch (JSONException error) {
            return null;
        }
    }

    static String insightPrompt(String artist, String album, List<String> titles) {
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < titles.size() && i < 12; i++) {
            if (i > 0) names.append("、");
            names.append(titles.get(i));
        }
        return "你是一位资深发烧唱片策展人与母带声学工程师。请为专辑《" + album + "》（艺人："
                + (artist.isEmpty() ? "未知" : artist) + (names.length() > 0 ? "，收录曲目：" + names : "")
                + "）写一段精炼的鉴赏导读。仅输出 JSON：\n"
                + "{\"genre\":\"细分流派\",\"acoustic_highlight\":\"声学亮点标签（10 字内）\","
                + "\"review\":\"80-140 字点评：录音质感、声场、器乐层次与情感\","
                + "\"gear_tip\":\"20-35 字回放器材建议\","
                + "\"key_tracks\":[\"必须是上面收录曲目中的真实曲名\"]}\n"
                + "若对这张专辑不了解，review 中如实说明，不要编造。";
    }

    static JSONObject parseInsight(String reply) {
        JSONObject data = AutoDj.json(reply);
        if (data == null || data.optString("review").trim().isEmpty()) return null;
        return data;
    }

    /** Generates (blocking) and caches; call off the main thread. */
    static JSONObject insight(Context context, String artist, String album, List<String> titles)
            throws IOException, JSONException {
        return insight(context, artist, album, artist, album, titles);
    }

    static JSONObject insight(Context context, String cacheArtist, String cacheAlbum,
                              String promptArtist, String promptAlbum, List<String> titles)
            throws IOException, JSONException {
        JSONObject data = parseInsight(chat(context, insightPrompt(promptArtist, promptAlbum, titles), 0.4, 900));
        if (data == null) throw new IOException("AI 返回格式无效");
        write(context, insightKey(cacheArtist, cacheAlbum), data.toString());
        return data;
    }
}
