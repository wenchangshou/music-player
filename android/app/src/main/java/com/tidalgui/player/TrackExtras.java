package com.tidalgui.player;

import android.app.AlertDialog;
import android.view.View;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Part of {@link MainActivity}: TrackExtras. */
@UnstableApi
final class TrackExtras {
    final MainActivity ui;
    /** Lyrics fetched this session, so leaving the player and coming back does not ask again. */
    private final Map<String, LyricPayload> lyricCache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Integer> lyricEpoch = new HashMap<>();
    private final Set<String> lyricLoading = new HashSet<>();
    private static final int LYRIC_CACHE_LIMIT = 40;

    static final class LyricPayload {
        final JSONObject data;
        final String error;

        LyricPayload(JSONObject data, String error) {
            this.data = data;
            this.error = error;
        }
    }

    interface LyricFetch { JSONObject fetch() throws Exception; }

    TrackExtras(MainActivity ui) {
        this.ui = ui;
    }

    static String lyricKey(TidalClient.Track track) {
        String kind = track.isLocal() ? "local" : track.isNetease() ? "netease"
                : track.isWebdav() ? "webdav" : track.isSmb() ? "smb" : "tidal";
        return kind + ":" + track.id;
    }

    /** Drop a saved result so the next open reads the file again, after a lyric download. */
    void dropLyrics(TidalClient.Track track) {
        if (track == null) return;
        String key = lyricKey(track);
        lyricCache.remove(key);
        lyricEpoch.merge(key, 1, Integer::sum);
        lyricLoading.remove(key);
    }


    void localTrackMenu(TidalClient.Track track) {
        if (ui.playback == null) return;
        String playlist = ui.page == Page.LOCAL ? ui.localPlaylist : null;
        String remove = playlist == null ? "从音乐库移除" : "从歌单移除";
        // Pure local mode: no online lyrics search; the item reads as unavailable rather than vanishing,
        // so the positions of the others stay the same.
        String[] options = {"下一首播放", "追加到队列", "加入本地歌单",
                PureLocal.on(ui) ? "下载/匹配歌词（纯本地模式下不可用）" : "下载/匹配歌词", remove};
        new AlertDialog.Builder(ui).setTitle(track.title)
                .setItems(options, (dialog, choice) -> {
                    if (ui.playback == null) return;
                    if (choice == 0) ui.playback.enqueue(track, true);
                    else if (choice == 1) ui.playback.enqueue(track, false);
                    else if (choice == 2) {
                        List<String> names = ui.playback.localLibrary.playlists();
                        names.add("新建歌单…");
                        new AlertDialog.Builder(ui).setTitle("加入歌单").setItems(names.toArray(new String[0]),
                                (picker, index) -> {
                                    if (ui.playback == null) return;
                                    if (index == names.size() - 1) ui.localScreens.newLocalPlaylist(track);
                                    else {
                                        ui.playback.localLibrary.add(names.get(index), track);
                                        ui.playback.libraryChanged();
                                        ui.toast("已加入歌单");
                                    }
                                }).show();
                    } else if (choice == 3) {
                        if (PureLocal.on(ui)) ui.toast("纯本地模式下不联网查找歌词");
                        else downloadLyricsDialog(track);
                    } else {
                        ui.playback.localLibrary.remove(playlist, track.id);
                        if (playlist == null) ui.playback.fileDeleted(track.id);
                        else ui.playback.libraryChanged();
                        ui.toast("已从列表移除，文件仍保留");
                        return;
                    }
                    if (choice < 2) ui.toast(ui.remoteScreens.remoteMode() ? "已加入本机队列，本地歌曲只能在本机播放" : "已加入播放队列");
                }).show();
    }

    void downloadLyricsDialog(TidalClient.Track track) {
        if (ui.playback == null || track == null) return;
        ui.toast("正在检索歌词…");
        ui.worker.submit(() -> {
            try {
                LyricsFill fill = LyricsFill.get(ui.playback);
                List<LyricsFill.Candidate> candidates = fill.candidates(track);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    if (candidates.isEmpty()) {
                        new AlertDialog.Builder(ui)
                                .setTitle("未找到歌词")
                                .setMessage("在 TIDAL 和网易云中未找到「" + track.title + " - " + track.artist + "」的歌词。\n\n请确认歌曲标题与艺人标签是否准确。")
                                .setPositiveButton("确定", null)
                                .show();
                        return;
                    }
                    List<String> labels = new ArrayList<>();
                    for (LyricsFill.Candidate c : candidates) {
                        String durStr = "";
                        long dur = DownloadTasks.length(c.track);
                        if (dur > 0) durStr = " · " + UiKit.formatTime(dur * 1000);
                        String matchTag = c.match ? " ★精准匹配" : "";
                        labels.add("[" + c.source + "] " + c.track.title + " - " + c.track.artist + durStr + matchTag);
                    }
                    new AlertDialog.Builder(ui)
                            .setTitle("选择要下载的歌词 (" + candidates.size() + ")")
                            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                                LyricsFill.Candidate picked = candidates.get(which);
                                savePickedLyrics(track, picked);
                            })
                            .setNegativeButton("取消", null)
                            .show();
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("搜索歌词失败：" + UiKit.readable(error));
                });
            }
        });
    }

    void savePickedLyrics(TidalClient.Track track, LyricsFill.Candidate picked) {
        if (ui.playback == null) return;
        ui.toast("正在下载歌词…");
        ui.worker.submit(() -> {
            try {
                LyricsFill fill = LyricsFill.get(ui.playback);
                JSONObject words = fill.fetch(picked.source, picked.track.id);
                String synced = words.optString("synced");
                String plain = words.optString("plain");
                String lrc = !synced.isEmpty() ? synced : plain;
                if (lrc.trim().isEmpty()) throw new IOException("该候选没有歌词文本");
                fill.save(track, lrc);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    ui.toast("歌词已保存为同名 LRC 文件");
                    dropLyrics(track);
                    if (ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id) {
                        if (ui.lyricsMode) showLyrics();
                    }
                    ui.render();
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("保存歌词失败：" + UiKit.readable(error));
                });
            }
        });
    }

    void showBatchLyricsFill() {
        if (ui.playback == null) return;
        int without = ui.playback.localLibrary.withoutLyrics().size();
        if (without == 0) {
            ui.toast("所有本地歌曲都已有歌词文件");
            return;
        }
        new AlertDialog.Builder(ui)
                .setTitle("批量补全歌词")
                .setMessage("当前共有 " + without + " 首本地歌曲缺少同名 .lrc 歌词文件。\n\n是否从 TIDAL 与网易云自动搜索并下载保存为同名 .lrc？")
                .setPositiveButton("开始补全", (dialog, which) -> {
                    try {
                        LyricsFill.get(ui.playback).start(null, false);
                        ui.toast("已启动后台歌词补全，匹配成功后自动落盘保存");
                    } catch (IOException err) {
                        ui.toast(err.getMessage());
                    }
                })
                .setNeutralButton("重试所有未找到", (dialog, which) -> {
                    try {
                        LyricsFill.get(ui.playback).start(null, true);
                        ui.toast("已重新尝试补全所有无歌词歌曲");
                    } catch (IOException err) {
                        ui.toast(err.getMessage());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    void playRadio(TidalClient.Track track) {
        TidalClient api = ui.remoteScreens.tidalApi();
        if (api == null) return;
        ui.toast("正在加载歌曲电台");
        ui.worker.submit(() -> {
            try {
                List<TidalClient.Track> mix = api.radio(track.id);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || ui.playback == null || ui.remoteScreens.tidalApi() != api) return;
                    if (mix.isEmpty()) ui.toast("暂无电台歌曲");
                    else ui.catalogueScreens.playList(mix, 0, false);
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed() && ui.playback != null && ui.remoteScreens.tidalApi() == api) ui.toast(UiKit.readable(error));
                });
            }
        });
    }

    /** Switch the Now Playing stage between the cover and full-width lyrics. */
    void toggleLyrics() {
        if (ui.lyricsMode) {
            closeLyrics();
            return;
        }
        if (ui.spectrumMode) {
            ui.spectrumMode = false;
            ui.nowPlaying.spectrum.stop(false);
            ui.nowPlaying.paintSpectrumPill();
        }
        ui.lyricsMode = true;
        showLyrics();
        if (ui.lyrics == null) ui.lyricsMode = false;
    }

    void closeLyrics() {
        ui.lyricsMode = false;
        guideMode = false;
        ui.lyrics = null;
        if (ui.lyricsPane != null) {
            ui.lyricsPane.removeAllViews();
            ui.lyricsPane.setVisibility(View.GONE);
        }
        if (ui.spectrumMode) {
            ui.nowPlaying.spectrum.start();
            return;
        }
        if (ui.cover != null) ui.cover.setVisibility(View.VISIBLE);
        ui.nowPlaying.setLyricChrome(false);
    }

    /** Put lyrics for {@code track} in place of the cover; they reload when the track changes. */
    LyricsDialog inlineLyrics(TidalClient.Track track, LyricsDialog.Seek seek) {
        LyricsDialog[] self = new LyricsDialog[1];
        LyricsDialog view = LyricsDialog.inline(ui, track, seek, this::closeLyrics, () -> {
            // The track changed: stop syncing this view, then load the new track's lyrics once.
            if (ui.lyrics != self[0]) return;
            ui.lyrics = null;
            ui.handler.post(() -> {
                if (!ui.lyricsMode || ui.lyrics != null) return;
                showLyrics();
                if (ui.lyrics == null) closeLyrics();
            });
        });
        self[0] = view;
        ui.lyrics = view;
        ui.lyricsPane.removeAllViews();
        ui.lyricsPane.addView(view.view(), new android.widget.FrameLayout.LayoutParams(-1, -1));
        ui.lyricsPane.setVisibility(View.VISIBLE);
        ui.cover.setVisibility(View.INVISIBLE);
        ui.nowPlaying.setLyricChrome(true);
        return view;
    }

    void showLyrics() {
        ui.lyrics = null;
        if (ui.lyricsPane == null) return;
        if (ui.remoteScreens.remoteMode()) {
            ui.nowPlaying.showRemoteLyrics();
            return;
        }
        if (ui.playback == null || ui.playback.current() == null) return;
        TidalClient.Track track = ui.playback.current();
        TidalClient api = ui.playback.client;
        LocalLibrary library = ui.playback.localLibrary;
        if (track.needsTidal() && api == null) return;
        NeteaseClient netease = ui.playback.netease();
        LyricsDialog view = inlineLyrics(track, millis -> {
            if (ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id
                    && !ui.playback.loading && ui.playback.player.isCurrentMediaItemSeekable()) {
                ui.playback.player.seekTo(millis);
            }
        });
        loadOnce(lyricKey(track), view, () -> {
            if (track.isLocal()) return LocalMusicFiles.lyrics(ui.getContentResolver(), library.latest(track));
            if (track.isWebdav()) return WebDavClient.lyrics(track);
            if (track.isSmb()) return SmbClient.lyrics(ui, track);
            return track.isNetease() ? netease.lyrics(track.id) : api.lyrics(track.id);
        }, (shown, payload) -> presentLyrics(shown, track, payload));
    }

    /** Search TIDAL and NetEase, then save a .lrc beside each song in this WebDAV or SMB folder. */
    void fillRemoteLyrics(List<TidalClient.Track> tracks, Runnable refresh) {
        if (ui.playback == null) {
            ui.toast("播放服务正在启动，请重试");
            return;
        }
        List<TidalClient.Track> missing = new ArrayList<>();
        for (TidalClient.Track track : tracks) {
            if (track.payload.optString("lrc_url").isEmpty()) missing.add(track);
        }
        if (missing.isEmpty()) {
            ui.toast("这个目录的歌曲都已有歌词");
            return;
        }
        new AlertDialog.Builder(ui).setTitle("补全歌词")
                .setMessage("为 " + missing.size() + " 首还没有歌词的歌曲，从 TIDAL 和网易云查找，并保存到这个目录。")
                .setPositiveButton("开始", (dialog, which) -> {
                    ui.toast("正在补全这个目录的歌词");
                    ui.worker.submit(() -> {
                        LyricsFill fill = LyricsFill.get(ui.playback);
                        int saved = 0;
                        for (TidalClient.Track track : missing) {
                            try {
                                if (fill.fill(track)) saved++;
                            } catch (Exception ignored) {}
                            dropLyrics(track);
                        }
                        int count = saved;
                        ui.handler.post(() -> {
                            if (ui.isDestroyed()) return;
                            ui.toast("已保存 " + count + " 首歌词到这个目录");
                            if (refresh != null) refresh.run();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * Fetch lyrics for {@code key} at most once this session. A later player screen reuses the
     * stored text, including a failure, until {@link #dropLyrics} after a new file is saved.
     */
    void loadOnce(String key, LyricsDialog view, LyricFetch fetch,
            java.util.function.BiConsumer<LyricsDialog, LyricPayload> apply) {
        LyricPayload cached = lyricCache.get(key);
        if (cached != null) {
            apply.accept(view, cached);
            return;
        }
        if (!lyricLoading.add(key)) return;
        int epoch = lyricEpoch.getOrDefault(key, 0);
        ui.worker.submit(() -> {
            LyricPayload payload;
            try {
                payload = new LyricPayload(fetch.fetch(), null);
            } catch (Exception error) {
                payload = new LyricPayload(null, UiKit.readable(error));
            }
            LyricPayload ready = payload;
            ui.runOnUiThread(() -> finishLoad(key, epoch, ready, apply));
        });
    }

    /** Store a result that arrived on the main thread, from a worker or a remote query. */
    void finishLoad(String key, int epoch, LyricPayload payload,
            java.util.function.BiConsumer<LyricsDialog, LyricPayload> apply) {
        if (ui.isDestroyed() || lyricEpoch.getOrDefault(key, 0) != epoch) return;
        lyricLoading.remove(key);
        lyricCache.put(key, payload);
        while (lyricCache.size() > LYRIC_CACHE_LIMIT) {
            Iterator<String> oldest = lyricCache.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        if (!ui.lyricsMode || ui.lyrics == null || !lyricsStillFor(key)) return;
        apply.accept(ui.lyrics, payload);
    }

    int lyricEpoch(String key) {
        return lyricEpoch.getOrDefault(key, 0);
    }

    boolean beginLyricLoad(String key) {
        return lyricCache.get(key) == null && lyricLoading.add(key);
    }

    LyricPayload cachedLyrics(String key) {
        return lyricCache.get(key);
    }

    private boolean lyricsStillFor(String key) {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            RemoteDevices.Track playing = state == null ? null : state.current();
            if (playing == null) return false;
            String now = playing.tidalId > 0 ? "tidal:" + playing.tidalId : "remote:" + playing.id;
            return key.equals(now);
        }
        TidalClient.Track current = ui.playback == null ? null : ui.playback.current();
        return current != null && key.equals(lyricKey(current));
    }

    private void presentLyrics(LyricsDialog view, TidalClient.Track track, LyricPayload payload) {
        if (payload.data != null) {
            // No sung lyrics: nothing, or only credits / a short introduction (common for NetEase classical).
            String intro = ListeningGuide.placeholderText(
                    payload.data.isNull("subtitles") ? "" : payload.data.optString("subtitles"),
                    payload.data.isNull("lyrics") ? "" : payload.data.optString("lyrics"), guideSeconds(track));
            if (intro == null) {
                view.display(payload.data);
                addGuideSwitch(track, view, payload.data);
            } else if (!offerGuide(track, view, intro)) {
                view.display(payload.data);
            }
            return;
        }
        if (offerGuide(track, view, "")) return;
        if (track.isLocal() || track.isWebdav() || track.isSmb()) {
            view.unavailable(payload.error, () -> downloadLyricsDialog(track));
        } else view.unavailable(payload.error);
    }

    /** Turned on by tapping the guide button; stays on while lyrics are open, so the next songs follow. */
    boolean guideMode;

    /** Whether a guide can be shown now: one is cached (works offline) or AI is reachable. */
    private boolean guideAvailable(TidalClient.Track track) {
        return ListeningGuide.cached(ui, track) != null || AiProxy.available(ui);
    }

    /**
     * Songs without sung lyrics (any genre): offer the AI listening guide with a button (off by
     * default). Once tapped, later lyric-less songs show it directly until the lyrics view closes.
     * Returns false to keep the usual view.
     */
    boolean offerGuide(TidalClient.Track track, LyricsDialog view, String intro) {
        if (!guideAvailable(track)) return false;
        if (guideMode) {
            showGuide(track, view, intro, () -> true);
            return true;
        }
        Runnable open = () -> {
            guideMode = true;
            showGuide(track, view, intro, () -> true);
        };
        // Keep the track's own introduction (NetEase) visible above the buttons.
        String message = intro.isEmpty() ? "此歌曲暂无歌词" : intro;
        if (track.isLocal() || track.isWebdav() || track.isSmb()) {
            view.unavailable(message, new String[] {"✨ AI 聆听导览", "在线搜索 / 下载歌词"},
                    new Runnable[] {open, () -> downloadLyricsDialog(track)});
        } else {
            view.unavailable(message, new String[] {"✨ AI 聆听导览"}, new Runnable[] {open});
        }
        return true;
    }

    /**
     * Songs with lyrics: a 「✨ 导览」 chip over the lyrics switches to the listening guide and back.
     * It sits on the lyrics pane (not among the lyric lines), which is cleared when the song changes.
     */
    private void addGuideSwitch(TidalClient.Track track, LyricsDialog view, org.json.JSONObject lyrics) {
        if (ui.lyricsPane == null || ui.lyrics != view || !guideAvailable(track)) return;
        android.widget.TextView chip = ui.text("✨ 导览", 12, ListeningRoomColors.GOLD, true);
        chip.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
        chip.setBackground(ui.shape(ListeningRoomColors.SURFACE, 14));
        chip.setContentDescription("切换到 AI 聆听导览");
        boolean[] guide = {false};
        chip.setOnClickListener(v -> {
            if (ui.lyrics != view) return;
            guide[0] = !guide[0];
            chip.setText(guide[0] ? "歌词" : "✨ 导览");
            chip.setContentDescription(guide[0] ? "切换回歌词" : "切换到 AI 聆听导览");
            if (guide[0]) showGuide(track, view, "", () -> guide[0]);
            else view.display(lyrics);
        });
        android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(-2, -2,
                android.view.Gravity.TOP | android.view.Gravity.END);
        params.setMargins(0, ui.dp(6), ui.dp(6), 0);
        ui.lyricsPane.addView(chip, params);
    }

    private long guideSeconds(TidalClient.Track track) {
        long seconds = DownloadTasks.length(track);
        if (seconds <= 0 && ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id) {
            seconds = Math.max(0, ui.playback.player.getDuration() / 1000);
        }
        return seconds;
    }

    /**
     * Shows the cached guide at once, or writes one (when AI is reachable) and then shows it, unless
     * {@code wanted} says the listener has switched back to the lyrics meanwhile.
     */
    void showGuide(TidalClient.Track track, LyricsDialog view, String intro, java.util.function.BooleanSupplier wanted) {
        String cached = ListeningGuide.cached(ui, track);
        if (cached != null) {
            view.display(guideData(cached));
            return;
        }
        long total = guideSeconds(track);
        view.unavailable("✨ AI 正在为这首歌编写聆听导览…");
        ui.worker.submit(() -> {
            String lrc = null;
            try {
                lrc = ListeningGuide.generate(ui, track, total, intro);
            } catch (Exception error) {
                android.util.Log.i("ListeningGuide", "guide unavailable: " + error.getMessage());
            }
            String result = lrc;
            ui.runOnUiThread(() -> {
                if (ui.lyrics != view || !wanted.getAsBoolean()) return;
                if (result != null) view.display(guideData(result));
                else view.unavailable("聆听导览暂时无法生成");
            });
        });
    }

    private static org.json.JSONObject guideData(String lrc) {
        try {
            return new org.json.JSONObject().put("subtitles", lrc);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
