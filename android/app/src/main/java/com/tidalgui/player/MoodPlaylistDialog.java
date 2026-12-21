package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Native Android Mood & Scene AI Playlist Studio backed by the Listening Room server's
 * {@code library -> mood-playlist} endpoint. Lets users type any mood/scene or tap a quick
 * scene chip, preview curated tracks with AI reasons, play immediately, regenerate, or save
 * local tracks as a cloud playlist.
 */
@UnstableApi
final class MoodPlaylistDialog {
    private static final String[][] QUICK_SCENES = {
            {"🌧️ 雨夜独处", "雨夜独处，温柔治愈的爵士与慢歌"},
            {"💻 专注工作", "专注工作写代码，安静不吵的纯音乐与钢琴"},
            {"🚗 夜间开车", "夜间公路开车，节奏舒展的经典流行与港乐"},
            {"☕ 午后咖啡", "周末午后喝咖啡，慵懒爵士与巴萨诺瓦"},
            {"🌙 深夜助眠", "深夜失眠助眠，轻柔舒缓的大提琴与钢琴夜曲"},
            {"🏃 运动燃脂", "运动跑步健身，高燃有节奏感的摇滚与电子"},
            {"🍷 微醺爵士", "微醺小酌，有质感的蓝调爵士与磁性人声"},
            {"🎻 古典沉浸", "古典音乐厅沉浸，大动态交响与室内乐名演"},
    };

    private static final String[] SCOPE_LABELS = {"曲库+在线", "仅我的曲库", "全网发现"};
    private static final String[] SCOPE_VALUES = {"hybrid", "local", "online"};
    private static final int[] COUNT_OPTIONS = {12, 18, 30};

    private final MainActivity ui;
    private AlertDialog dialog;
    private EditText promptInput;
    private TextView statusView;
    private Button generateBtn;
    private Button scopeBtn;
    private Button countBtn;
    private LinearLayout resultBox;
    private TextView resultTitle;
    private TextView resultAtm;
    private LinearLayout trackListBox;

    private int scopeIndex = 0;
    private int countIndex = 1;
    private boolean generating = false;
    private String lastPlaylistName = "";
    private String lastPrompt = "";
    private final List<TidalClient.Track> currentTracks = new ArrayList<>();
    private final List<String> currentReasons = new ArrayList<>();

    static void open(MainActivity ui) {
        if (ui == null || ui.isDestroyed()) return;
        if (PureLocal.on(ui) || !MediaServerClient.isCloudAuthorized(ui)) {
            ui.toast("请先登录云端媒体服务器账号后再使用心情/场景生成歌单");
            return;
        }
        new MoodPlaylistDialog(ui).show();
    }

    private MoodPlaylistDialog(MainActivity ui) {
        this.ui = ui;
    }

    private void show() {
        ScrollView scroll = new ScrollView(ui);
        scroll.setBackgroundColor(BG);

        LinearLayout root = ui.column();
        root.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16));
        scroll.addView(root, new ScrollView.LayoutParams(-1, -2));

        TextView header = ui.text("✨ 心情 / 场景生成歌单", 18, INK, true);
        root.addView(header);
        TextView lead = ui.text("输入此刻心情、生活场景或想听的风格，结合曲库与 AI 即刻编排专属歌单。", 13, MUTED, false);
        lead.setPadding(0, ui.dp(4), 0, ui.dp(10));
        root.addView(lead);

        promptInput = new EditText(ui);
        promptInput.setHint("例如：雨夜开车听温柔粤语和爵士、加班专注纯音乐…");
        promptInput.setTextColor(INK);
        promptInput.setHintTextColor(MUTED);
        promptInput.setTextSize(14);
        promptInput.setBackground(ui.shape(SURFACE, 10));
        promptInput.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        promptInput.setMinLines(2);
        promptInput.setMaxLines(3);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(-1, -2);
        ip.bottomMargin = ui.dp(8);
        root.addView(promptInput, ip);

        // Quick scene chips row
        HorizontalScrollView chipsScroll = new HorizontalScrollView(ui);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(ui);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        for (String[] pair : QUICK_SCENES) {
            Button chip = ui.secondary(pair[0], () -> {
                promptInput.setText(pair[1]);
                promptInput.setSelection(pair[1].length());
                generate(false);
            });
            chip.setTextSize(12);
            chip.setMinHeight(0);
            chip.setMinimumHeight(ui.dp(32));
            chip.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
            cp.rightMargin = ui.dp(6);
            chipsRow.addView(chip, cp);
        }
        chipsScroll.addView(chipsRow);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.bottomMargin = ui.dp(10);
        root.addView(chipsScroll, sp);

        // Options + Generate button row
        LinearLayout ctrlRow = new LinearLayout(ui);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);

        countBtn = ui.secondary(COUNT_OPTIONS[countIndex] + " 首", () -> {
            countIndex = (countIndex + 1) % COUNT_OPTIONS.length;
            countBtn.setText(COUNT_OPTIONS[countIndex] + " 首");
        });
        countBtn.setTextSize(12);
        LinearLayout.LayoutParams bp1 = new LinearLayout.LayoutParams(-2, -2);
        bp1.rightMargin = ui.dp(6);
        ctrlRow.addView(countBtn, bp1);

        scopeBtn = ui.secondary(SCOPE_LABELS[scopeIndex], () -> {
            scopeIndex = (scopeIndex + 1) % SCOPE_LABELS.length;
            scopeBtn.setText(SCOPE_LABELS[scopeIndex]);
        });
        scopeBtn.setTextSize(12);
        LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(-2, -2);
        bp2.rightMargin = ui.dp(8);
        ctrlRow.addView(scopeBtn, bp2);

        generateBtn = ui.primary("生成歌单", () -> generate(false));
        generateBtn.setTextSize(13);
        LinearLayout.LayoutParams bp3 = new LinearLayout.LayoutParams(0, -2, 1f);
        ctrlRow.addView(generateBtn, bp3);
        root.addView(ctrlRow);

        statusView = ui.text("", 12, MUTED, false);
        statusView.setPadding(0, ui.dp(8), 0, ui.dp(4));
        statusView.setVisibility(View.GONE);
        root.addView(statusView);

        // Result card (initially hidden)
        resultBox = ui.column();
        resultBox.setBackground(ui.shape(SURFACE, 12));
        resultBox.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        resultBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
        rp.topMargin = ui.dp(10);
        root.addView(resultBox, rp);

        resultTitle = ui.text("", 16, INK, true);
        resultBox.addView(resultTitle);
        resultAtm = ui.text("", 13, MUTED, false);
        resultAtm.setPadding(0, ui.dp(4), 0, ui.dp(10));
        resultBox.addView(resultAtm);

        LinearLayout actionRow = new LinearLayout(ui);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        Button playBtn = ui.primary("立即播放", () -> playGenerated(false));
        playBtn.setTextSize(12.5f);
        Button shufBtn = ui.secondary("随机", () -> playGenerated(true));
        shufBtn.setTextSize(12.5f);
        Button saveBtn = ui.secondary("保存歌单", this::saveGeneratedPlaylist);
        saveBtn.setTextSize(12.5f);
        Button regenBtn = ui.secondary("换一批", () -> generate(true));
        regenBtn.setTextSize(12.5f);

        for (Button b : new Button[]{playBtn, shufBtn, saveBtn, regenBtn}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = ui.dp(6);
            actionRow.addView(b, lp);
        }
        HorizontalScrollView actScroll = new HorizontalScrollView(ui);
        actScroll.setHorizontalScrollBarEnabled(false);
        actScroll.addView(actionRow);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-1, -2);
        ap.bottomMargin = ui.dp(10);
        resultBox.addView(actScroll, ap);

        trackListBox = ui.column();
        resultBox.addView(trackListBox, new LinearLayout.LayoutParams(-1, -2));

        dialog = new AlertDialog.Builder(ui)
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        dialog.show();
    }

    private void generate(boolean excludeCurrent) {
        if (generating) return;
        String prompt = promptInput.getText() == null ? "" : promptInput.getText().toString().trim();
        if (prompt.isEmpty()) {
            ui.toast("请先输入心情或场景描述");
            return;
        }
        generating = true;
        lastPrompt = prompt;
        generateBtn.setEnabled(false);
        generateBtn.setText("生成中…");
        statusView.setVisibility(View.VISIBLE);
        statusView.setText("正在结合曲库与 AI 编排专属歌单…");

        int count = COUNT_OPTIONS[countIndex];
        String scope = SCOPE_VALUES[scopeIndex];
        JSONArray excludeIds = new JSONArray();
        if (excludeCurrent) {
            for (TidalClient.Track t : currentTracks) {
                if (t != null && t.id != 0) excludeIds.put(t.id);
            }
        }
        Context appCtx = ui.getApplicationContext();

        ui.worker.submit(() -> {
            try {
                JSONObject req = new JSONObject()
                        .put("op", "library")
                        .put("action", "mood-playlist")
                        .put("prompt", prompt)
                        .put("count", count)
                        .put("scope", scope)
                        .put("excludeIds", excludeIds);
                JSONObject res = MediaServerClient.postControl(appCtx, req);
                JSONArray arr = res.optJSONArray("tracks");
                if (arr == null || arr.length() == 0) {
                    throw new IllegalStateException(res.optString("error", "未匹配到合适曲目"));
                }
                String base = MediaServerClient.origin(appCtx);
                LocalLibrary cloudLib = ui.playback != null ? ui.playback.mediaServerLibrary : null;
                List<TidalClient.Track> parsed = new ArrayList<>(arr.length());
                List<String> reasons = new ArrayList<>(arr.length());
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    TidalClient.Track tr = resolveTrack(cloudLib, base, item);
                    if (tr != null) {
                        parsed.add(tr);
                        reasons.add(item.optString("aiReason", ""));
                    }
                }
                if (parsed.isEmpty()) throw new IllegalStateException("未能解析到可播曲目");

                String plName = res.optString("playlistName", prompt + " · 专属歌单");
                String atm = res.optString("atmosphere", "");
                boolean aiPowered = res.optBoolean("aiPowered", false);

                ui.runOnUiThread(() -> {
                    generating = false;
                    if (ui.isDestroyed()) return;
                    generateBtn.setEnabled(true);
                    generateBtn.setText("生成歌单");
                    statusView.setText((aiPowered ? "✦ AI 定制编排" : "⚡ 智能语义匹配") + " · 共 " + parsed.size() + " 首");
                    lastPlaylistName = plName;
                    currentTracks.clear();
                    currentTracks.addAll(parsed);
                    currentReasons.clear();
                    currentReasons.addAll(reasons);
                    renderResults(plName, atm);
                });
            } catch (Exception e) {
                ui.runOnUiThread(() -> {
                    generating = false;
                    if (ui.isDestroyed()) return;
                    generateBtn.setEnabled(true);
                    generateBtn.setText("生成歌单");
                    statusView.setVisibility(View.VISIBLE);
                    statusView.setText("生成失败：" + (e.getMessage() != null ? e.getMessage() : "网络错误"));
                });
            }
        });
    }

    private static TidalClient.Track resolveTrack(LocalLibrary cloudLib, String base, JSONObject item) {
        long id = item.optLong("id", 0L);
        if (id == 0L) return null;
        if (id < 0 && cloudLib != null && cloudLib.isReady()) {
            try {
                TidalClient.Track existing = cloudLib.track(id);
                if (existing != null) return existing;
            } catch (Exception ignored) {}
        }
        try {
            JSONObject payload = new JSONObject();
            String title = item.optString("title", "未知曲目");
            String artist = item.optString("artist", "未知艺人");
            String album = item.optString("album", "");
            String cover = item.optString("cover", "");
            if (!cover.isEmpty() && !cover.startsWith("http") && !base.isEmpty()) {
                cover = base + (cover.startsWith("/") ? cover : "/" + cover);
            }
            payload.put("id", id);
            payload.put("title", title);
            payload.put("artist", new JSONObject().put("name", artist));
            JSONObject albObj = new JSONObject().put("title", album);
            if (!cover.isEmpty()) albObj.put("cover", cover);
            payload.put("album", albObj);
            payload.put("duration", item.optInt("duration", 0));
            if (id < 0 && !base.isEmpty()) {
                payload.put("webdav_url", base + "/api/stream/" + id);
                payload.put("lossless", item.optBoolean("lossless", true));
                String fmt = item.optString("audioFormat", "flac");
                payload.put("codec", fmt);
                payload.put("file_name", title + "." + fmt.toLowerCase(Locale.ROOT));
                if (item.optBoolean("isCue", false)) payload.put("is_cue", true);
            }
            return new TidalClient.Track(payload);
        } catch (Exception e) {
            return null;
        }
    }

    private void renderResults(String plName, String atm) {
        resultBox.setVisibility(View.VISIBLE);
        resultTitle.setText(plName + " (" + currentTracks.size() + "首)");
        resultAtm.setText(atm);
        resultAtm.setVisibility(atm.isEmpty() ? View.GONE : View.VISIBLE);

        trackListBox.removeAllViews();
        for (int i = 0; i < currentTracks.size(); i++) {
            final int index = i;
            TidalClient.Track tr = currentTracks.get(i);
            String reason = i < currentReasons.size() ? currentReasons.get(i) : "";

            LinearLayout row = ui.column();
            row.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(8));
            row.setOnClickListener(v -> {
                if (ui.playback != null) {
                    ui.catalogueScreens.playList(new ArrayList<>(currentTracks), index, false);
                    ui.toast("开始播放「" + lastPlaylistName + "」");
                    if (dialog != null) dialog.dismiss();
                }
            });

            String srcTag = tr.id < 0 ? "[曲库]" : tr.isNetease() ? "[网易云]" : tr.isQobuz() ? "[Qobuz]" : "[TIDAL]";
            TextView tvTitle = ui.text((i + 1) + ". " + tr.title + " " + srcTag, 14, INK, true);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tvTitle);

            String sub = tr.artist + (tr.album != null && !tr.album.isEmpty() ? " · " + tr.album : "");
            TextView tvSub = ui.text(sub, 12, MUTED, false);
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tvSub);

            if (!reason.isEmpty()) {
                TextView tvReason = ui.text("✦ " + reason, 12, ACCENT, false);
                tvReason.setPadding(0, ui.dp(2), 0, 0);
                row.addView(tvReason);
            }
            trackListBox.addView(row);

            if (i + 1 < currentTracks.size()) {
                View div = new View(ui);
                div.setBackgroundColor(0x22FFFFFF);
                trackListBox.addView(div, new LinearLayout.LayoutParams(-1, 1));
            }
        }
    }

    private void playGenerated(boolean shuffle) {
        if (currentTracks.isEmpty() || ui.playback == null) return;
        ui.catalogueScreens.playList(new ArrayList<>(currentTracks), 0, shuffle);
        ui.toast((shuffle ? "随机播放" : "开始播放") + "「" + lastPlaylistName + "」(" + currentTracks.size() + " 首)");
        if (dialog != null) dialog.dismiss();
    }

    private void saveGeneratedPlaylist() {
        if (currentTracks.isEmpty()) return;
        List<TidalClient.Track> cloudOnly = new ArrayList<>();
        for (TidalClient.Track t : currentTracks) {
            if (t != null && t.id < 0) cloudOnly.add(t);
        }
        if (cloudOnly.isEmpty()) {
            ui.toast("当前歌单仅含在线发现曲目，可直接点击「立即播放」收听");
            return;
        }
        String name = lastPlaylistName.isEmpty() ? (lastPrompt.isEmpty() ? "心境歌单" : lastPrompt) : lastPlaylistName;
        if (name.length() > 40) name = name.substring(0, 40);
        MediaServerClient.editPlaylist(ui, name, cloudOnly, false);
    }
}
