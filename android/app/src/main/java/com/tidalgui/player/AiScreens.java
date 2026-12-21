package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: AI 音乐助理的设置、唱片手札与专辑鉴赏。 */
@UnstableApi
final class AiScreens {
    private static final String[][] PRESETS = {
            {"火山方舟", "https://ark.cn-beijing.volces.com/api/v3", "deepseek-v4-1-flash-261017"},
            {"DeepSeek", "https://api.deepseek.com", "deepseek-chat"},
            {"OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"},
    };

    final MainActivity ui;
    /** Album insights and notes being generated now. */
    private final Set<String> inFlight = new HashSet<>();

    AiScreens(MainActivity ui) {
        this.ui = ui;
    }

    // --- 设置 ---

    /** Settings page panel. */
    void settingsPanel() {
        boolean usingLocal = AiProxy.usingLocal(ui);
        boolean usingCloud = AiProxy.usingCloud(ui);
        boolean configured = usingLocal || usingCloud;
        String summary;
        if (usingLocal) {
            String model = "";
            try { model = AiProxy.status(ui).optString("localModel"); } catch (org.json.JSONException ignored) {}
            summary = "已启用 · 本机自定义 · 模型 " + model;
        } else if (usingCloud) {
            String cloudModel = MediaServerClient.cloudAiModel(ui);
            summary = "已启用 · 云端全局 AI" + (cloudModel.isEmpty() ? "" : " · 模型 " + cloudModel);
        } else if (MediaServerClient.isLoggedIn(ui) && !MediaServerClient.isCloudAiAllowed(ui)) {
            summary = "当前账号未获云端 AI 授权，可在此填写自己的大模型配置（密钥仅保存在本机）。";
        } else {
            summary = "已授权账号自动使用云端全局 AI；也可随时填写自己的大模型服务覆盖使用。";
        }
        LinearLayout panel = ui.panel("AI 音乐助理", summary);
        panel.addView(ui.menuRow(configured ? "AI 服务设置（云端 / 自定义）" : "配置自定义 AI 服务", "AI 服务设置", this::editSettings));
        if (ui.playback != null) {
            boolean on = ui.playback.autoDj;
            panel.addView(ui.menuRow("智能续播 · " + (on ? "已开启" : "已关闭"),
                    "队列快播完时自动续上同频曲目", () -> {
                        ui.playback.setAutoDj(!on);
                        ui.toast(!on ? "已开启智能续播" : "已关闭智能续播");
                        ui.render();
                    }));
        }
    }

    private EditText field(LinearLayout body, String label, String hint, String value, int type) {
        TextView title = ui.text(label, 12, MUTED, false);
        title.setPadding(0, ui.dp(8), 0, 0);
        body.addView(title);
        EditText input = new EditText(ui);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setInputType(type);
        input.setText(value);
        body.addView(input);
        return input;
    }

    void editSettings() {
        JSONObject status;
        try {
            status = AiProxy.status(ui);
        } catch (org.json.JSONException impossible) {
            return;
        }
        boolean cloudAllowed = status.optBoolean("cloudAllowed");
        boolean cloudReady = status.optBoolean("cloudConfigured");
        String cloudModel = status.optString("cloudModel");
        boolean localActive = "local".equals(status.optString("source"));
        boolean localConfigured = status.optBoolean("localConfigured");

        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(10));
        String cloudBanner;
        if (cloudReady) {
            cloudBanner = (localActive ? "当前模式：本机自定义（可点击下方切换回云端全局 AI：" : "当前模式：云端全局 AI（已授权 · 模型：")
                    + (cloudModel.isEmpty() ? "默认模型" : cloudModel) + "）";
        } else if (MediaServerClient.isLoggedIn(ui) && !cloudAllowed) {
            cloudBanner = "云端全局 AI：当前账号未授权，请在下方填写自己的大模型配置。";
        } else if (MediaServerClient.isLoggedIn(ui)) {
            cloudBanner = "云端全局 AI：已授权但云端尚未配置模型，可在下方填写自己的配置。";
        } else {
            cloudBanner = "未登录云端账号，可在下方填写自己的 OpenAI 兼容大模型配置。";
        }
        body.addView(ui.text(cloudBanner, 12, cloudReady ? ACCENT : MUTED, true));
        TextView hint = ui.text("下方填写自定义配置后将优先使用本机配置，密钥仅保存在本机。", 12, MUTED, false);
        hint.setPadding(0, ui.dp(4), 0, 0);
        body.addView(hint);
        EditText endpoint = field(body, "自定义接口地址 (Base URL)", "https://…",
                status.optString("endpoint"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText model = field(body, "自定义模型名称", "如 deepseek-chat", status.optString("localModel"), InputType.TYPE_CLASS_TEXT);
        EditText key = field(body, "自定义 API Key", status.optBoolean("hasKey") ? "已保存（留空保持不变）" : "sk-…", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        String[] provider = {status.optString("provider", "custom")};
        LinearLayout presets = ui.row();
        presets.setPadding(0, ui.dp(8), 0, 0);
        for (String[] preset : PRESETS) {
            Button chip = ui.action(preset[0], "使用 " + preset[0] + " 预设", () -> {
                endpoint.setText(preset[1]);
                model.setText(preset[2]);
                provider[0] = preset[0];
            });
            presets.addView(chip);
        }
        body.addView(presets, 2);
        TextView result = ui.text("", 12, MUTED, false);
        result.setPadding(0, ui.dp(8), 0, 0);
        body.addView(result);
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);

        AlertDialog.Builder builder = new AlertDialog.Builder(ui).setTitle("AI 音乐助理")
                .setView(scroll).setNegativeButton("关闭", null).setPositiveButton("保存并测试自定义", null);
        if (cloudReady) {
            builder.setNeutralButton(localActive ? "改用云端 AI" : "测试云端 AI", null);
        } else if (localConfigured) {
            builder.setNeutralButton("清空自定义", null);
        }
        AlertDialog dialog = builder.show();
        Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);

        Runnable testCurrent = () -> {
            save.setEnabled(false);
            if (neutral != null) neutral.setEnabled(false);
            result.setTextColor(MUTED);
            result.setText("正在测试连接…");
            long start = System.currentTimeMillis();
            ui.worker.execute(() -> {
                String outcome;
                boolean ok;
                try {
                    JSONObject request = new JSONObject().put("messages", new JSONArray().put(new JSONObject()
                            .put("role", "user").put("content", "请用不超过10个字回答：连接成功"))).put("max_tokens", 30);
                    String reply = AiProxy.chat(ui, request).optString("content");
                    outcome = "✓ 连接成功（" + (System.currentTimeMillis() - start) + " ms）：" + reply;
                    ok = true;
                } catch (Exception problem) {
                    outcome = "✕ " + problem.getMessage();
                    ok = false;
                }
                String text = outcome;
                boolean success = ok;
                ui.handler.post(() -> {
                    if (ui.isDestroyed()) return;
                    save.setEnabled(true);
                    if (neutral != null) neutral.setEnabled(true);
                    result.setTextColor(success ? ACCENT : ListeningRoomColors.DANGER);
                    result.setText(text);
                    if (ui.page == Page.SETTINGS) ui.render();
                });
            });
        };

        if (neutral != null) {
            neutral.setOnClickListener(view -> {
                if (cloudReady) {
                    AiProxy.useCloudMode(ui);
                    if (ui.page == Page.SETTINGS) ui.render();
                    testCurrent.run();
                } else {
                    AiProxy.clearLocal(ui);
                    endpoint.setText("");
                    model.setText("");
                    key.setText("");
                    result.setTextColor(MUTED);
                    result.setText("已清空本机自定义配置");
                    if (ui.page == Page.SETTINGS) ui.render();
                }
            });
        }

        save.setOnClickListener(view -> {
            String ep = endpoint.getText().toString().trim();
            String md = model.getText().toString().trim();
            if (ep.isEmpty() || md.isEmpty()) {
                result.setTextColor(ListeningRoomColors.DANGER);
                result.setText("请填写自定义接口地址和模型名称");
                return;
            }
            JSONObject input = new JSONObject();
            try {
                input.put("provider", provider[0]).put("endpoint", ep)
                        .put("model", md).put("apiKey", key.getText().toString().trim());
                AiProxy.save(ui, input);
            } catch (Exception problem) {
                result.setTextColor(ListeningRoomColors.DANGER);
                result.setText(problem.getMessage());
                return;
            }
            testCurrent.run();
        });
    }

    // --- 唱片手札 ---

    void showNotes() {
        TidalClient.Track track = ui.playback == null ? null : ui.playback.current();
        if (track == null) {
            ui.toast("先播放一首歌，再打开唱片手札");
            return;
        }
        String cached = savedNotes(track);
        if (cached == null && !AiProxy.configured(ui)) {
            new AlertDialog.Builder(ui).setTitle("唱片手札")
                    .setMessage("唱片手札由 AI 生成，需要先配置 AI 服务。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("去配置", (d, w) -> editSettings()).show();
            return;
        }
        if (cached == null && !AiProxy.reachable(ui)) {
            new AlertDialog.Builder(ui).setTitle("唱片手札 · " + albumOf(track))
                    .setMessage("当前未联网，联网后可生成这张唱片的手札。已生成过的手札离线也能随时查看。")
                    .setPositiveButton("知道了", null).show();
            return;
        }
        TextView body = ui.text(cached != null ? cached : "还没有这张唱片的手札。点击「生成」即可保存。", 14,
                cached != null ? INK : MUTED, false);
        body.setLineSpacing(ui.dp(4), 1f);
        body.setTextIsSelectable(true);
        body.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12));
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle("唱片手札 · " + albumOf(track))
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .setNeutralButton(cached == null ? "生成" : "重新生成", null)
                .show();
        Button regenerate = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        regenerate.setEnabled(AiProxy.available(ui));
        regenerate.setOnClickListener(view -> generateNotes(track, body, regenerate));
    }

    private String savedNotes(TidalClient.Track track) {
        try {
            String sidecar = ui.playback.localLibrary.albumNotes(track);
            if (sidecar != null && !sidecar.isEmpty()) return sidecar;
        } catch (java.io.IOException | RuntimeException unavailable) {
            // Keep saved notes available when the music folder cannot be read.
        }
        return AiNotes.cachedNotes(ui, track);
    }

    private void generateNotes(TidalClient.Track track, TextView body, Button regenerate) {
        String key = AiNotes.notesKey(track);
        if (!inFlight.add(key)) return;
        regenerate.setEnabled(false);
        CharSequence previous = body.getText();
        boolean hasFile = savedNotes(track) != null;
        body.setTextColor(MUTED);
        body.setText("AI 正在研读《" + albumOf(track) + "》的录音与背景…");
        ui.worker.execute(() -> {
            String text;
            boolean ok;
            try {
                text = AiNotes.notes(ui, track);
                ok = true;
            } catch (Exception problem) {
                text = "生成失败：" + problem.getMessage();
                ok = false;
            }
            String shown = text;
            boolean success = ok;
            ui.handler.post(() -> {
                inFlight.remove(key);
                if (ui.isDestroyed() || !body.isAttachedToWindow()) return;
                body.setTextColor(success || hasFile ? INK : ListeningRoomColors.DANGER);
                body.setText(!success && hasFile ? previous : shown);
                if (success) regenerate.setText("重新生成");
                else if (hasFile) ui.toast(shown);
                regenerate.setEnabled(true);
            });
        });
    }

    private static String albumOf(TidalClient.Track track) {
        return track.album.isEmpty() ? track.title : track.album;
    }

    // --- 专辑 AI 鉴赏卡片 ---

    /**
     * Adds the album's AI card to the current page: cached cards appear at once; otherwise, when AI
     * is configured, a placeholder fills in once generated. Nothing is shown when AI is unavailable.
     */
    void albumInsight(String artist, String album, List<TidalClient.Track> tracks) {
        if (album == null || album.trim().isEmpty()) return;
        JSONObject cached = AiNotes.cachedInsight(ui, artist, album);
        String key = AiNotes.insightKey(artist, album);
        // 有缓存直接显示（离线也可以）；否则只在 AI 可用时给出入口，点了才请求。
        if (cached == null && !AiProxy.available(ui)) return;
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        card.setBackground(ui.shape(SURFACE, 12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = ui.dp(8);
        params.bottomMargin = ui.dp(4);
        ui.content.addView(card, params);
        if (cached != null) {
            fillInsight(card, cached, tracks);
            return;
        }
        if (inFlight.contains(key)) {
            card.addView(ui.text("✨ AI 正在研读这张唱片的录音与编曲…", 13, MUTED, false));
            return;
        }
        insightPrompt(card, artist, album, tracks, "✨ AI 鉴赏 · 点一下解读这张唱片");
    }

    /** The one-line entry: nothing is requested until it is tapped. */
    private void insightPrompt(LinearLayout card, String artist, String album, List<TidalClient.Track> tracks, String label) {
        card.removeAllViews();
        card.addView(ui.text(label, 13, GOLD, true));
        card.setContentDescription("让 AI 解读这张唱片");
        card.setOnClickListener(view -> {
            card.setOnClickListener(null);
            generateInsight(card, artist, album, tracks);
        });
    }

    private void generateInsight(LinearLayout card, String artist, String album, List<TidalClient.Track> tracks) {
        String key = AiNotes.insightKey(artist, album);
        card.removeAllViews();
        card.addView(ui.text("✨ AI 正在研读这张唱片的录音与编曲…", 13, MUTED, false));
        if (!inFlight.add(key)) return;
        List<String> titles = new ArrayList<>();
        String origArtist = "";
        String origAlbum = "";
        for (TidalClient.Track track : tracks) {
            titles.add(TidalClient.Track.withOrigLabel(track.title, track.rawOrigTitle()));
            if (origArtist.isEmpty() && !track.rawOrigArtist().isEmpty()) origArtist = track.rawOrigArtist();
            if (origAlbum.isEmpty() && !track.rawOrigAlbum().isEmpty()) origAlbum = track.rawOrigAlbum();
        }
        String promptArtist = TidalClient.Track.withOrigLabel(artist, origArtist);
        String promptAlbum = TidalClient.Track.withOrigLabel(album, origAlbum);
        ui.worker.execute(() -> {
            JSONObject data = null;
            try {
                data = AiNotes.insight(ui, artist, album, promptArtist, promptAlbum, titles);
            } catch (Exception problem) {
                android.util.Log.i("AiScreens", "album insight unavailable: " + problem.getMessage());
            }
            JSONObject result = data;
            ui.handler.post(() -> {
                inFlight.remove(key);
                if (ui.isDestroyed()) return;
                if (!card.isAttachedToWindow()) {
                    // The page was redrawn meanwhile: draw it again so the new card shows the result.
                    if (result != null && (ui.page == Page.LOCAL || ui.page == Page.COLLECTION)) ui.render();
                    return;
                }
                if (result != null) fillInsight(card, result, tracks);
                else insightPrompt(card, artist, album, tracks, "AI 鉴赏暂时无法生成 · 点一下重试");
            });
        });
    }

    private void fillInsight(LinearLayout card, JSONObject data, List<TidalClient.Track> tracks) {
        card.removeAllViews();
        String tag = data.optString("acoustic_highlight", data.optString("genre"));
        TextView heading = ui.text("✨ AI 鉴赏" + (tag.isEmpty() ? "" : " · " + tag), 13, GOLD, true);
        card.addView(heading);
        TextView review = ui.text(data.optString("review"), 13, INK, false);
        review.setLineSpacing(ui.dp(3), 1f);
        review.setPadding(0, ui.dp(6), 0, 0);
        review.setMaxLines(4);
        review.setEllipsize(TextUtils.TruncateAt.END);
        review.setOnClickListener(view -> {
            boolean collapsed = review.getMaxLines() == 4;
            review.setMaxLines(collapsed ? Integer.MAX_VALUE : 4);
        });
        card.addView(review);
        TextView source = ui.text("AI 根据常识撰写，未核对资料，仅供参考", 11, MUTED, false);
        source.setPadding(0, ui.dp(4), 0, 0);
        card.addView(source);
        String gear = data.optString("gear_tip");
        if (!gear.isEmpty()) {
            TextView tip = ui.text("🎧 " + gear, 12, MUTED, false);
            tip.setPadding(0, ui.dp(6), 0, 0);
            card.addView(tip);
        }
        JSONArray keyTracks = data.optJSONArray("key_tracks");
        if (keyTracks == null || keyTracks.length() == 0) return;
        LinearLayout chips = ui.row();
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setPadding(0, ui.dp(6), 0, 0);
        chips.addView(ui.text("必听：", 12, MUTED, false));
        for (int i = 0; i < keyTracks.length() && i < 3; i++) {
            String name = keyTracks.optString(i);
            int index = matchTrack(tracks, name);
            if (index < 0) continue;
            chips.addView(ui.action("▶ " + tracks.get(index).title, "播放 " + name,
                    () -> ui.catalogueScreens.playTrackInList(tracks, index)));
        }
        if (chips.getChildCount() > 1) {
            android.widget.HorizontalScrollView strip = new android.widget.HorizontalScrollView(ui);
            strip.setHorizontalScrollBarEnabled(false);
            strip.addView(chips);
            card.addView(strip);
        }
    }

    static int matchTrack(List<TidalClient.Track> tracks, String name) {
        String wanted = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (wanted.isEmpty()) return -1;
        for (int i = 0; i < tracks.size(); i++) {
            String title = tracks.get(i).title.toLowerCase(Locale.ROOT);
            if (title.equals(wanted)) return i;
        }
        for (int i = 0; i < tracks.size(); i++) {
            String title = tracks.get(i).title.toLowerCase(Locale.ROOT);
            if (title.length() >= 2 && (title.contains(wanted) || wanted.contains(title))) return i;
        }
        return -1;
    }
}
