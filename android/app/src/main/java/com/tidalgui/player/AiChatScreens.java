package com.tidalgui.player;

import android.app.Dialog;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: AI 对话找歌（悬浮按钮 + 全屏对话），执行 {@link AiChat} 的工具。 */
@UnstableApi
final class AiChatScreens {
    private static final String[] SUGGESTIONS = {
            "帮我找卡拉扬 1963 年的贝多芬交响曲全集",
            "本地有哪些 Keith Jarrett 的专辑？",
            "推荐几张录音特别好的后摇专辑",
            "下载 Radiohead 的 OK Computer",
    };
    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");

    final MainActivity ui;
    /** The conversation lives as long as the app process, across page renders and dialog closes. */
    private static final AiChat chat = new AiChat();
    private Dialog dialog;
    private LinearLayout log;
    private ScrollView scroll;
    private Button send;
    private boolean busy;

    AiChatScreens(MainActivity ui) {
        this.ui = ui;
    }

    // --- 悬浮按钮 ---

    /** Adds the floating button to the list area; not on the player page or while controlling another device. */
    void addFab(FrameLayout stage) {
        if (stage == null || ui.page == Page.PLAYER || PureLocal.on(ui) || ui.remoteScreens.remoteMode()) return;
        TextView fab = ui.text("✦", 22, ACCENT, true);
        fab.setGravity(Gravity.CENTER);
        fab.setBackground(ui.shapeWithStroke(ListeningRoomColors.CONTROL_SURFACE, ListeningRoomColors.ACCENT_BORDER, 1, 28));
        fab.setElevation(ui.dp(6));
        fab.setContentDescription("AI 音乐助理");
        fab.setOnClickListener(v -> open());
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ui.dp(52), ui.dp(52), Gravity.END | Gravity.BOTTOM);
        params.setMargins(0, 0, ui.dp(18), ui.dp(18));
        stage.addView(fab, params);
        if (ui.page == Page.SEARCH && ui.searchSource == SearchSource.LOCAL && !ui.remoteScreens.remoteMode()) {
            ui.searchAssistant = fab;
            ui.updateSearchControls();
        }
        // The last row must scroll above the floating action so its own controls stay reachable.
        ui.addListBottomPadding(params.height + params.bottomMargin);
    }

    // --- 对话框 ---

    void open() {
        if (dialog != null && dialog.isShowing()) return;
        dialog = new Dialog(ui, ListeningRoomColors.isLight() ? R.style.ListeningRoomLight : R.style.ListeningRoom);
        Window window = dialog.getWindow();
        LinearLayout page = ui.column();
        page.setBackgroundColor(BG);
        page.setFitsSystemWindows(true);

        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(16), ui.dp(10), ui.dp(8), ui.dp(10));
        TextView title = ui.text("✦ AI 音乐助理", 17, INK, true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(ui.secondary("清空", () -> {
            if (busy) return;
            chat.clear();
            renderLog();
        }), new LinearLayout.LayoutParams(-2, ui.dp(34)));
        head.addView(ui.glyph("back", INK, 20, "关闭", () -> dialog.dismiss()), new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        page.addView(head);

        scroll = new ScrollView(ui);
        scroll.setFillViewport(true);
        log = ui.column();
        log.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16));
        scroll.addView(log);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(10));
        EditText input = new EditText(ui);
        input.setHint("找歌、找专辑、让我下载…");
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setTextSize(15);
        input.setMaxLines(4);
        input.setBackground(ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 14));
        input.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setHorizontallyScrolling(false);
        Runnable submit = () -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty() || busy) return;
            input.setText("");
            sendMessage(text);
        };
        input.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_SEND) {
                submit.run();
                return true;
            }
            return false;
        });
        bar.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        send = ui.primary("发送", submit);
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(-2, ui.dp(44));
        sendParams.leftMargin = ui.dp(8);
        bar.addView(send, sendParams);
        page.addView(bar);

        dialog.setContentView(page);
        if (window != null) {
            window.setLayout(-1, -1);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.setOnDismissListener(d -> {
            if (dialog == d) dialog = null;
        });
        dialog.show();
        renderLog();
    }

    private void renderLog() {
        if (log == null || dialog == null) return;
        log.removeAllViews();
        if (chat.messages.isEmpty()) {
            log.addView(paragraph("想听什么？可以用自然语言找专辑、单曲，问问作品背景，或者选好位置再下载。"));
            for (String s : SUGGESTIONS) {
                Button chip = ui.secondary(s, () -> sendMessage(s));
                chip.setAllCaps(false);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ui.dp(36));
                p.topMargin = ui.dp(8);
                log.addView(chip, p);
            }
        }
        for (AiChat.Message m : chat.messages) log.addView(message(m));
        if (send != null) send.setEnabled(!busy);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View message(AiChat.Message m) {
        LinearLayout box = ui.column();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = ui.dp(12);
        box.setLayoutParams(params);
        if (m.user) {
            TextView bubble = ui.text(m.text, 14, ListeningRoomColors.ON_ACCENT, false);
            bubble.setBackground(ui.shape(ACCENT, 14));
            bubble.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
            box.setGravity(Gravity.END);
            box.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
            return box;
        }
        if (m.text != null && !m.text.isEmpty()) box.addView(paragraph(m.text));
        for (String note : m.notes) {
            TextView n = ui.text(note, 12, MUTED, false);
            n.setBackground(ui.shape(SURFACE, 8));
            n.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = ui.dp(6);
            box.addView(n, p);
        }
        for (AiChat.Card c : m.cards) {
            AiChat.Item item = chat.items.get(c.ref);
            if (item != null) box.addView(card(item, c.note));
        }
        if (m.status != null) box.addView(ui.text("● " + m.status, 13, MUTED, false));
        return box;
    }

    private TextView paragraph(String text) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        Matcher bold = BOLD.matcher(text);
        int last = 0;
        while (bold.find()) {
            out.append(text, last, bold.start());
            int start = out.length();
            out.append(bold.group(1));
            out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            last = bold.end();
        }
        out.append(text.substring(last));
        TextView view = ui.text("", 14, INK, false);
        view.setText(out);
        view.setLineSpacing(ui.dp(3), 1f);
        return view;
    }

    private View card(AiChat.Item item, String note) {
        LinearLayout card = ui.row();
        card.setBackground(ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 12));
        card.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        ImageView art = new ImageView(ui);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setBackground(ui.shape(RAISED, 8));
        art.setClipToOutline(true);
        if (item.track != null) ui.artwork.load(art, item.track, 240);
        else if (item.tracks != null && !item.tracks.isEmpty()) ui.artwork.load(art, item.tracks.get(0), 240);
        else ui.artwork.load(art, item.cover, 240, item.title);
        card.addView(art, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)));

        LinearLayout text = ui.column();
        text.setPadding(ui.dp(12), 0, 0, 0);
        int badge = "local".equals(item.source) ? GOLD : "netease".equals(item.source) ? 0xffff6b7a
                : "qobuz".equals(item.source) ? 0xff7fb2ff : ACCENT;
        TextView src = ui.text(AiChat.sourceName(item.source) + " · " + AiChat.kindName(item.type), 10, badge, true);
        text.addView(src);
        TextView name = ui.text(item.title, 14, INK, true);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(name);
        List<String> parts = new ArrayList<>();
        if (!"artist".equals(item.type) && !item.artist.isEmpty()) parts.add(item.artist);
        if ("track".equals(item.type) && !item.album.isEmpty()) parts.add(item.album);
        if (!item.year.isEmpty()) parts.add(item.year);
        if (item.count > 0) parts.add(item.count + " 首");
        if (!parts.isEmpty()) {
            TextView sub = ui.text(TextUtils.join(" · ", parts), 12, MUTED, false);
            sub.setSingleLine();
            sub.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(sub);
        }
        if (note != null && !note.isEmpty()) text.addView(ui.text(note, 12, INK, false));
        LinearLayout acts = ui.row();
        acts.setPadding(0, ui.dp(6), 0, 0);
        if (!"artist".equals(item.type)) acts.addView(action("播放", () -> runTool("play", obj("ref", item.ref))));
        if ("track".equals(item.type)) acts.addView(action("下一首", () -> runTool("play", obj("ref", item.ref).put2("queue", true))));
        if (!"local".equals(item.source) && MediaServerClient.canDownload(ui)) {
            acts.addView(action("artist".equals(item.type) ? "多选下载" : "下载", () -> runTool("download", obj("refs", new JSONArray().put(item.ref)))));
        }
        if ("artist".equals(item.type) || ("album".equals(item.type) && !"local".equals(item.source))) {
            acts.addView(action("artist".equals(item.type) ? "专辑" : "曲目", () -> sendMessage(
                    ("artist".equals(item.type) ? "列出这位艺人的专辑：" : "看看这张专辑的曲目：") + item.title + "（" + item.ref + "）")));
        }
        text.addView(acts);
        card.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = ui.dp(8);
        card.setLayoutParams(p);
        return card;
    }

    private Button action(String label, Runnable run) {
        Button b = ui.secondary(label, run);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ui.dp(30));
        p.rightMargin = ui.dp(6);
        b.setLayoutParams(p);
        return b;
    }

    /** A JSONObject builder that never throws (keys are constants). */
    private static final class Args extends JSONObject {
        Args put2(String k, Object v) {
            try { put(k, v); } catch (org.json.JSONException ignored) {}
            return this;
        }
    }

    private static Args obj(String k, Object v) {
        return new Args().put2(k, v);
    }

    /** A card button: runs one tool off the main thread and reports with a toast. */
    private void runTool(String tool, JSONObject args) {
        ui.worker.execute(() -> {
            String out;
            try {
                out = execute(tool, args);
            } catch (Exception error) {
                out = UiKit.readable(error);
            }
            String message = out;
            ui.handler.post(() -> {
                if (!ui.isDestroyed()) ui.toast(message);
            });
        });
    }

    // --- 对话循环 ---

    private void sendMessage(String text) {
        if (busy) return;
        busy = true;
        chat.messages.add(new AiChat.Message(true, text));
        AiChat.Message live = new AiChat.Message(false, "");
        live.status = "思考中…";
        chat.messages.add(live);
        renderLog();
        String playing = "";
        TidalClient.Track now = ui.playback == null ? null : ui.playback.current();
        if (now != null) playing = now.title + " — " + now.artist + (now.album.isEmpty() ? "" : "《" + now.album + "》");
        String nowPlaying = playing;
        ui.worker.execute(() -> {
            try {
                if (!AiProxy.available(ui)) offline(text, live);
                else converse(live, nowPlaying);
            } catch (Exception error) {
                if (live.cards.isEmpty() && error instanceof java.io.IOException && AiProxy.isNetworkFailure((java.io.IOException) error)) {
                    try { offline(text, live); } catch (Exception ignored) { live.text = UiKit.readable(error); }
                } else {
                    live.text = "出错了：" + UiKit.readable(error);
                }
            }
            ui.handler.post(() -> {
                live.status = null;
                busy = false;
                renderLog();
            });
        });
    }

    private void status(AiChat.Message live, String text) {
        ui.handler.post(() -> {
            live.status = text;
            renderLog();
        });
    }

    private void converse(AiChat.Message live, String playing) throws Exception {
        JSONArray convo = new JSONArray().put(new JSONObject().put("role", "system").put("content", AiChat.systemPrompt(playing)));
        JSONArray history = chat.history();
        for (int i = 0; i < history.length(); i++) convo.put(history.get(i));
        List<AiChat.Card> shown = new ArrayList<>();
        String say = "";
        boolean downloadRequested = false;
        for (int step = 0; step < AiChat.MAX_STEPS; step++) {
            JSONObject request = new JSONObject().put("messages", convo).put("temperature", 0.4).put("max_tokens", 1600);
            AiChat.Reply reply = AiChat.parse(AiProxy.chat(ui, request).optString("content"));
            convo.put(new JSONObject().put("role", "assistant").put("content", reply.json()));
            for (AiChat.Card c : reply.show) {
                boolean dup = false;
                for (AiChat.Card s : shown) dup |= s.ref.equals(c.ref);
                if (!dup && chat.items.containsKey(c.ref) && shown.size() < AiChat.MAX_CARDS) shown.add(c);
            }
            if (reply.actions.isEmpty()) {
                say = reply.say;
                break;
            }
            if (!reply.say.isEmpty()) status(live, reply.say);
            StringBuilder results = new StringBuilder("[工具结果]");
            for (AiChat.Action a : reply.actions) {
                status(live, label(a));
                String out;
                try {
                    if ("download".equals(a.tool) && downloadRequested) {
                        out = "已有待确认的下载，请先在下载窗口选择位置。";
                    } else {
                        out = execute(a.tool, a.args);
                        if ("download".equals(a.tool) && out.equals(PENDING_DOWNLOAD)) downloadRequested = true;
                    }
                } catch (Exception error) {
                    out = "出错：" + UiKit.readable(error);
                }
                results.append("\n\n").append(a.tool).append(' ').append(a.args).append('\n').append(out);
                if ("download".equals(a.tool) || "play".equals(a.tool)) {
                    String note = out;
                    ui.handler.post(() -> live.notes.add(note));
                }
            }
            convo.put(new JSONObject().put("role", "user").put("content", results.toString()));
            if (step == AiChat.MAX_STEPS - 2) {
                convo.put(new JSONObject().put("role", "user").put("content", "请根据已有结果给出最终回复（actions 为空）。"));
            }
        }
        String finalSay = say.isEmpty() && shown.isEmpty() ? "这次没有找到合适的结果，换个说法试试？" : say;
        ui.handler.post(() -> {
            live.text = finalSay;
            live.cards.addAll(shown);
        });
    }

    /** Without AI: search the library with the listener's words. */
    private void offline(String text, AiChat.Message live) {
        List<AiChat.Card> cards = new ArrayList<>();
        for (AiChat.Item item : localItems(text)) {
            if (cards.size() < AiChat.MAX_CARDS) cards.add(new AiChat.Card(item.ref, ""));
        }
        String say = cards.isEmpty() ? "AI 暂不可用（未联网或未配置），本地曲库里也没有找到匹配。"
                : "AI 暂不可用（未联网或未配置），先给你本地曲库里的匹配：";
        ui.handler.post(() -> {
            live.text = say;
            live.cards.addAll(cards);
        });
    }

    private static String label(AiChat.Action a) {
        switch (a.tool) {
            case "search_local": return "正在搜本地曲库：" + a.args.optString("query");
            case "search_online": return "正在 " + ("netease".equals(a.args.optString("source")) ? "网易云" : "TIDAL") + " 搜索：" + a.args.optString("query");
            case "album_tracks": return "正在查看曲目…";
            case "play": return "正在播放…";
            case "download": return "正在准备下载选项…";
            default: return "处理中…";
        }
    }

    // --- 工具（在后台线程执行；chat.items 只在这里和主线程渲染时读，登记发生在渲染前） ---

    private String execute(String tool, JSONObject args) throws Exception {
        switch (tool) {
            case "search_local": return searchLocal(args.optString("query"));
            case "search_online": return searchOnline(args.optString("query"), args.optString("kind", "album"), args.optString("source", "tidal"));
            case "album_tracks": return albumTracks(args.optString("ref"));
            case "play": return play(args.optString("ref"), args.optBoolean("queue"));
            case "download": return download(args.opt("refs"));
            default: return "未知工具";
        }
    }

    private String searchLocal(String query) {
        if (ui.activeLibrary() == null) return "本地曲库不可用";
        return AiChat.describeAll(localItems(query), "本地曲库无结果");
    }

    private List<AiChat.Item> localItems(String query) {
        List<AiChat.Item> out = new ArrayList<>();
        LocalLibrary lib = ui.activeLibrary();
        if (lib == null) return out;
        List<TidalClient.Track> tracks = lib.search(query == null ? "" : query.trim(), null);
        for (List<TidalClient.Track> album : AiChat.albums(tracks, 8)) {
            TidalClient.Track first = album.get(0);
            AiChat.Item item = chat.register("album", "local");
            item.title = first.album;
            item.artist = AutoDj.albumArtist(first);
            int year = AutoDj.year(first);
            item.year = year > 0 ? String.valueOf(year) : "";
            item.count = album.size();
            item.tracks = new ArrayList<>(album);
            out.add(item);
        }
        for (TidalClient.Track t : tracks.subList(0, Math.min(12, tracks.size()))) out.add(trackItem(t, "local"));
        return out;
    }

    private AiChat.Item trackItem(TidalClient.Track t, String source) {
        AiChat.Item item = chat.register("track", source);
        item.id = String.valueOf(t.id);
        item.title = UiKit.displayTitle(t);
        item.artist = t.artist;
        item.album = t.album;
        item.cover = t.cover;
        item.duration = DownloadTasks.length(t);
        item.year = t.payload.optString("year");
        item.track = t;
        return item;
    }

    private AiChat.Item collectionItem(TidalClient.Collection c, String source) {
        AiChat.Item item = chat.register(c.kind == TidalClient.Collection.Kind.ARTIST ? "artist" : "album", source);
        item.id = c.id;
        item.title = c.title;
        item.artist = c.albumArtist;
        Matcher year = Pattern.compile("(?:^|· )(\\d{4})$").matcher(c.subtitle == null ? "" : c.subtitle);
        if (year.find()) item.year = year.group(1);
        if (item.artist.isEmpty() && item.year.isEmpty() && c.subtitle != null) item.artist = c.subtitle;
        item.cover = c.cover;
        item.collection = c;
        return item;
    }

    private TidalClient tidal() throws java.io.IOException {
        TidalClient api = ui.playback == null ? null : ui.playback.tidal();
        if (api == null) throw new java.io.IOException("尚未登录 TIDAL");
        return api;
    }

    private String searchOnline(String query, String kind, String source) throws Exception {
        if (query == null || query.trim().isEmpty()) return "缺少 query";
        if (ui.playback == null) return "播放服务未就绪";
        boolean netease = "netease".equals(source);
        boolean qobuz = "qobuz".equals(source);
        String src = netease ? "netease" : qobuz ? "qobuz" : "tidal";
        if (qobuz && !ui.playback.qobuz().signedIn()) return "尚未登录 Qobuz";
        List<AiChat.Item> out = new ArrayList<>();
        if ("track".equals(kind)) {
            List<TidalClient.Track> tracks = netease ? ui.playback.netease().search(query, 0)
                    : qobuz ? ui.playback.qobuz().search(query, 0) : tidal().search(query, 0);
            for (TidalClient.Track t : tracks.subList(0, Math.min(12, tracks.size()))) out.add(trackItem(t, src));
        } else {
            TidalClient.Collection.Kind k = "artist".equals(kind) ? TidalClient.Collection.Kind.ARTIST : TidalClient.Collection.Kind.ALBUM;
            List<TidalClient.Collection> list = netease ? ui.playback.netease().collections(query, k, 0)
                    : qobuz ? ui.playback.qobuz().collections(query, k, 0) : tidal().collections(query, k, 0, false);
            for (TidalClient.Collection c : list.subList(0, Math.min(10, list.size()))) out.add(collectionItem(c, src));
        }
        return AiChat.describeAll(out, "无结果");
    }

    private List<TidalClient.Track> tracksOf(AiChat.Item item) throws Exception {
        if (item.track != null) return java.util.Collections.singletonList(item.track);
        if (item.tracks != null) return item.tracks;
        if (item.collection == null) return new ArrayList<>();
        List<TidalClient.Track> tracks = "netease".equals(item.source)
                ? ui.playback.netease().collectionTracks(item.collection, 0)
                : "qobuz".equals(item.source) ? ui.playback.qobuz().collectionTracks(item.collection, 0)
                : tidal().collectionTracks(item.collection, 0);
        item.tracks = tracks;
        item.count = tracks.size();
        return tracks;
    }

    private String albumTracks(String ref) throws Exception {
        AiChat.Item item = chat.items.get(ref);
        if (item == null) return "未知编号 " + ref;
        if ("artist".equals(item.type)) {
            List<TidalClient.Collection> albums = "netease".equals(item.source) ? ui.playback.netease().artistAlbums(item.id)
                    : "qobuz".equals(item.source) ? ui.playback.qobuz().artistAlbums(item.id) : tidal().artistAlbums(item.id);
            List<AiChat.Item> out = new ArrayList<>();
            for (TidalClient.Collection c : albums.subList(0, Math.min(20, albums.size()))) out.add(collectionItem(c, item.source));
            return AiChat.describeAll(out, "该艺人暂无专辑");
        }
        List<TidalClient.Track> tracks = tracksOf(item);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(30, tracks.size()); i++) {
            TidalClient.Track t = tracks.get(i);
            if (out.length() > 0) out.append('\n');
            out.append(i + 1).append(". ").append(UiKit.displayTitle(t));
            long d = DownloadTasks.length(t);
            if (d > 0) out.append(' ').append(AiChat.duration(d));
        }
        return out.length() == 0 ? "没有曲目" : out.toString();
    }

    private String play(String ref, boolean queue) throws Exception {
        AiChat.Item item = chat.items.get(ref);
        if (item == null) return "未知编号 " + ref;
        List<TidalClient.Track> tracks = tracksOf(item);
        if (tracks.isEmpty()) return "没有可播放的曲目";
        List<TidalClient.Track> list = new ArrayList<>(tracks);
        ui.handler.post(() -> {
            if (ui.playback == null) return;
            if (queue && list.size() == 1) ui.playback.enqueue(list.get(0), true);
            else ui.catalogueScreens.playList(list, 0, false);
            ui.nowPlaying.updatePlayer();
        });
        return queue && list.size() == 1 ? "已把「" + item.title + "」排到下一首" : "开始播放「" + item.title + "」";
    }

    private String download(Object refs) throws Exception {
        List<AiChat.Item> list = new ArrayList<>();
        if (refs instanceof JSONArray) {
            JSONArray a = (JSONArray) refs;
            for (int i = 0; i < a.length() && list.size() < 10; i++) {
                AiChat.Item item = chat.items.get(a.optString(i));
                if (item != null) list.add(item);
            }
        } else if (refs instanceof String) {
            AiChat.Item item = chat.items.get(refs);
            if (item != null) list.add(item);
        }
        if (list.isEmpty()) return "没有有效编号";
        if (!MediaServerClient.canDownload(ui)) return "当前账号没有下载权限";
        list.removeIf(item -> "local".equals(item.source));
        if (list.isEmpty()) return "已在本机，无需下载";
        AiChat.Item first = list.get(0);
        if (list.size() == 1 && "artist".equals(first.type)) {
            List<TidalClient.Collection> albums = "netease".equals(first.source) ? ui.playback.netease().artistAlbums(first.id)
                    : "qobuz".equals(first.source) ? ui.playback.qobuz().artistAlbums(first.id) : tidal().artistAlbums(first.id);
            if (albums.isEmpty()) return "没有找到可下载的专辑";
            return confirmDownload(() -> ui.downloadScreens.downloadArtistAlbums(first.collection, albums));
        }
        List<TidalClient.Collection> albums = new ArrayList<>();
        for (AiChat.Item item : list) {
            if ("artist".equals(item.type)) return "请单独选择一位艺人，再勾选要下载的专辑";
            if (first.source.equals(item.source) && "album".equals(item.type)) albums.add(item.collection);
        }
        if (albums.size() == list.size()) {
            if (albums.size() == 1) return confirmDownload(() -> ui.downloadScreens.downloadAlbum(first.collection));
            return confirmDownload(() -> ui.downloadScreens.downloadArtistAlbums(first.collection, albums));
        }
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (AiChat.Item item : list) tracks.addAll(tracksOf(item));
        if (tracks.isEmpty()) return "暂无可下载的曲目";
        return confirmDownload(() -> ui.downloadScreens.downloadTracks(tracks));
    }

    private static final String PENDING_DOWNLOAD = "等待用户在下载窗口选择保存位置，尚未提交任务。请勿重复调用下载工具。";

    private String confirmDownload(Runnable show) {
        ui.handler.post(() -> {
            if (!ui.isDestroyed() && !ui.isFinishing() && dialog != null && dialog.isShowing()) show.run();
        });
        return PENDING_DOWNLOAD;
    }
}
