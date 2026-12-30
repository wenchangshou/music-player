package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI 对话找歌的协议与状态：模型每轮输出一个 JSON（say / actions / show），用文字调用工具，
 * 只能引用工具结果里登记过的编号（r1、r2…）。纯逻辑，便于测试；执行工具与界面在 {@link AiChatScreens}。
 * 与网页遥控的 22-ai-chat.js 保持同一套协议与提示词。
 */
@androidx.media3.common.util.UnstableApi
final class AiChat {
    static final int MAX_STEPS = 5;
    static final int MAX_CARDS = 8;
    static final int HISTORY_CHARS = 9000;
    static final String[] TOOLS = {"search_local", "search_online", "album_tracks", "play", "download"};

    /** A search result the model may refer to by its ref. */
    static final class Item {
        final String ref;
        final String type;   // album | track | artist
        final String source; // local | tidal | netease
        String id = "";
        String title = "";
        String artist = "";
        String album = "";
        String year = "";
        String cover = "";
        int count;
        long duration;
        TidalClient.Collection collection;
        TidalClient.Track track;
        List<TidalClient.Track> tracks;

        Item(String ref, String type, String source) {
            this.ref = ref;
            this.type = type;
            this.source = source;
        }
    }

    static final class Action {
        final String tool;
        final JSONObject args;

        Action(String tool, JSONObject args) {
            this.tool = tool;
            this.args = args;
        }
    }

    static final class Card {
        final String ref;
        final String note;

        Card(String ref, String note) {
            this.ref = ref;
            this.note = note;
        }
    }

    static final class Reply {
        final String say;
        final List<Action> actions;
        final List<Card> show;

        Reply(String say, List<Action> actions, List<Card> show) {
            this.say = say;
            this.actions = actions;
            this.show = show;
        }

        String json() {
            try {
                JSONArray acts = new JSONArray();
                for (Action a : actions) acts.put(new JSONObject().put("tool", a.tool).put("args", a.args));
                JSONArray cards = new JSONArray();
                for (Card c : show) cards.put(new JSONObject().put("ref", c.ref).put("note", c.note));
                return new JSONObject().put("say", say).put("actions", acts).put("show", cards).toString();
            } catch (JSONException impossible) {
                return "{}";
            }
        }
    }

    static final class Message {
        final boolean user;
        String text;
        final List<Card> cards = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> notes = new java.util.concurrent.CopyOnWriteArrayList<>();
        String status; // non-null while the turn runs

        Message(boolean user, String text) {
            this.user = user;
            this.text = text;
        }
    }

    // Written on the main thread (messages) and a worker (items); both safe to read from either.
    final List<Message> messages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Map<String, Item> items = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int seq;

    synchronized Item register(String type, String source) {
        Item item = new Item("r" + (++seq), type, source);
        items.put(item.ref, item);
        // Keep the registry bounded; refs shown in messages are kept.
        if (items.size() > 240) {
            java.util.Set<String> used = new java.util.HashSet<>();
            for (Message m : messages) for (Card c : m.cards) used.add(c.ref);
            for (String ref : new ArrayList<>(items.keySet())) {
                if (items.size() <= 160) break;
                if (!used.contains(ref) && Integer.parseInt(ref.substring(1)) < seq - 60) items.remove(ref);
            }
        }
        return item;
    }

    int seq() {
        return seq;
    }

    void clear() {
        messages.clear();
        items.clear();
    }

    static String kindName(String type) {
        switch (type) {
            case "album": return "专辑";
            case "track": return "单曲";
            case "artist": return "艺人";
            default: return type;
        }
    }

    static String sourceName(String source) {
        switch (source) {
            case "local": return "本地";
            case "tidal": return "TIDAL";
            case "netease": return "网易云";
            case "qobuz": return "Qobuz";
            default: return source;
        }
    }

    static String duration(long seconds) {
        return seconds <= 0 ? "" : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    /** One line the model reads: "r3 专辑|TIDAL | OK Computer | Radiohead | 1997 | 12首". */
    static String describe(Item item) {
        StringBuilder line = new StringBuilder(item.ref).append(' ').append(kindName(item.type)).append('|')
                .append(sourceName(item.source)).append(" | ").append(item.title);
        if (!item.artist.isEmpty() && !"artist".equals(item.type)) line.append(" | ").append(item.artist);
        if ("track".equals(item.type) && !item.album.isEmpty()) line.append(" | 《").append(item.album).append('》');
        if (!item.year.isEmpty()) line.append(" | ").append(item.year);
        if (item.count > 0) line.append(" | ").append(item.count).append("首");
        if (item.duration > 0) line.append(" | ").append(duration(item.duration));
        return line.toString();
    }

    static String describeAll(List<Item> list, String empty) {
        if (list.isEmpty()) return empty;
        StringBuilder out = new StringBuilder();
        for (Item item : list) {
            if (out.length() > 0) out.append('\n');
            out.append(describe(item));
        }
        return out.toString();
    }

    static String systemPrompt(String playing) {
        return "你是「听音室」播放器里的音乐助理，懂古典、爵士、摇滚、流行与发烧录音。用户用中文和你聊天来找歌、找专辑、了解音乐、播放和下载。\n"
                + (playing == null || playing.isEmpty() ? "当前没有播放" : "当前正在播放：" + playing) + "。\n\n"
                + "你每次只输出一个 JSON 对象，不要输出任何其他文字：\n"
                + "{\"say\":\"给用户看的话\",\"actions\":[{\"tool\":\"工具名\",\"args\":{...}}],\"show\":[{\"ref\":\"r3\",\"note\":\"一句话介绍\"}]}\n\n"
                + "工具：\n"
                + "- search_local {\"query\":\"关键词\"}：搜机内本地曲库（离线可用，优先使用）。\n"
                + "- search_online {\"query\":\"艺人 专辑名\",\"kind\":\"album|track|artist\",\"source\":\"tidal|qobuz|netease\"}：在线搜索。TIDAL 与 Qobuz 有 Hi-Res，古典和爵士优先试 Qobuz。\n"
                + "- album_tracks {\"ref\":\"r3\"}：查看专辑曲目；对艺人编号则列出其专辑。\n"
                + "- play {\"ref\":\"r3\",\"queue\":false}：播放专辑或单曲；queue=true 时排到下一首。\n"
                + "- download {\"refs\":[\"r3\",\"r5\"]}：打开下载确认窗口，支持专辑、单曲或一位艺人的专辑多选。用户选择保存位置后才会提交，不得声称已加入下载。\n\n"
                + "规则：\n"
                + "1. 需要信息时先只给 actions（say 可以简短说明在做什么），系统会把结果以「[工具结果]」发回给你，然后你再继续。\n"
                + "2. 只能引用工具结果里出现过的编号，绝不编造编号、专辑或曲目。搜不到就换关键词（英文原名、艺人名）再搜，最多尝试几次后如实告诉用户。\n"
                + "3. 最终回复时 actions 为空，show 列出要展示成封面卡片的编号（最多 8 个），note 写一句有信息量的介绍（年代、厂牌、录音、地位等你确知的内容，不确定就不写）。"
                + "say 里可以做更完整的介绍和推荐理由，用 **粗体** 强调，不要重复罗列卡片里已有的标题。\n"
                + "4. 用户明确要求下载时调用一次 download，提醒用户在窗口选择下载位置。推荐类请求只展示。用户说「本地有没有」就查 search_local。\n"
                + "5. 同一专辑有多个版本时，优先原版/重制版中最权威的一个，并在 note 说明版本区别。";
    }

    /** Earlier turns, newest kept first within {@link #HISTORY_CHARS}; assistant turns re-encoded in the protocol. */
    JSONArray history() throws JSONException {
        List<JSONObject> out = new ArrayList<>();
        int budget = HISTORY_CHARS;
        for (int i = messages.size() - 1; i >= 0 && out.size() < 16; i--) {
            Message m = messages.get(i);
            if (m.status != null) continue;
            String text = m.text == null ? "" : m.text;
            if (!m.user) {
                if (!m.cards.isEmpty()) {
                    StringBuilder shown = new StringBuilder("\n[已展示] ");
                    for (Card c : m.cards) {
                        Item item = items.get(c.ref);
                        shown.append(item == null ? c.ref : describe(item)).append("；");
                    }
                    text += shown;
                }
                text = new Reply(text, new ArrayList<>(), new ArrayList<>()).json();
            }
            budget -= text.length();
            if (budget < 0) break;
            out.add(0, new JSONObject().put("role", m.user ? "user" : "assistant").put("content", text));
        }
        JSONArray list = new JSONArray();
        for (JSONObject o : out) list.put(o);
        return list;
    }

    /** The model's turn; plain text (no JSON) becomes the reply itself. Unknown tools are dropped. */
    static Reply parse(String raw) {
        JSONObject data = AutoDj.json(raw);
        List<Action> actions = new ArrayList<>();
        List<Card> show = new ArrayList<>();
        if (data == null) return new Reply(raw == null ? "" : raw.trim(), actions, show);
        JSONArray acts = data.optJSONArray("actions");
        for (int i = 0; acts != null && i < acts.length() && actions.size() < 4; i++) {
            JSONObject a = acts.optJSONObject(i);
            if (a == null) continue;
            String tool = a.optString("tool");
            if (!java.util.Arrays.asList(TOOLS).contains(tool)) continue;
            JSONObject args = a.optJSONObject("args");
            actions.add(new Action(tool, args == null ? new JSONObject() : args));
        }
        JSONArray cards = data.optJSONArray("show");
        for (int i = 0; cards != null && i < cards.length(); i++) {
            Object entry = cards.opt(i);
            if (entry instanceof String) show.add(new Card((String) entry, ""));
            else if (entry instanceof JSONObject) {
                String ref = ((JSONObject) entry).optString("ref");
                if (!ref.isEmpty()) show.add(new Card(ref, ((JSONObject) entry).optString("note").trim()));
            }
        }
        return new Reply(data.optString("say").trim(), actions, show);
    }

    /** Groups tracks into albums by album title and album artist, in first-seen order. */
    static List<List<TidalClient.Track>> albums(List<TidalClient.Track> tracks, int max) {
        Map<String, List<TidalClient.Track>> groups = new LinkedHashMap<>();
        for (TidalClient.Track t : tracks) {
            if (t.album == null || t.album.isEmpty()) continue;
            String key = t.album.toLowerCase(Locale.ROOT) + "|" + AutoDj.albumArtist(t).toLowerCase(Locale.ROOT);
            List<TidalClient.Track> group = groups.get(key);
            if (group == null) {
                if (groups.size() >= max) continue;
                group = new ArrayList<>();
                groups.put(key, group);
            }
            group.add(t);
        }
        return new ArrayList<>(groups.values());
    }
}
