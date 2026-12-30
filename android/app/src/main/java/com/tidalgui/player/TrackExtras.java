package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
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
    private String displayedLyricKey;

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
        if (track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(null, track.webdavUrl))
            return cloudLyricKey(track.id);
        String kind = track.isLocal() ? "local" : track.isNetease() ? "netease"
                : track.isWebdav() ? "webdav" : track.isSmb() ? "smb" : "tidal";
        return kind + ":" + track.id;
    }

    private static String cloudLyricKey(long id) {
        return "cloud:" + ServerProfiles.origin() + ":" + id;
    }

    static String remoteLyricKey(RemoteDevices.Track track, String target) {
        if (track.cloud) return cloudLyricKey(track.id);
        return "remote:" + ServerProfiles.origin() + ":" + target + ":" + track.source + ":" + track.id;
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
        localTrackMenu(track, "");
    }

    void localTrackMenu(TidalClient.Track track, String reason) {
        if (ui.playback == null) return;
        String playlist = ui.page == Page.LOCAL ? ui.localPlaylist : null;
        String remove = playlist == null ? "从音乐库移除" : "从歌单移除";
        boolean canCloudDownload = track.isWebdav()
                && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl)
                && MediaServerClient.canDownload(ui);
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        opts.add("下一首播放");
        acts.add(() -> {
            ui.playback.enqueue(track, true);
            ui.toast(ui.remoteScreens.remoteMode() ? "已加入本机队列，本地歌曲只能在本机播放" : "已加入播放队列");
        });
        opts.add("追加到队列");
        acts.add(() -> {
            ui.playback.enqueue(track, false);
            ui.toast(ui.remoteScreens.remoteMode() ? "已加入本机队列，本地歌曲只能在本机播放" : "已加入播放队列");
        });
        LocalLibrary owner = track.isLocal() ? ui.playback.localLibrary : ui.playback.mediaServerLibrary;
        if (CloudPersonal.cloudTrack(track) && !CloudPersonal.account(ui).isEmpty()) {
            if (ui.homeScreens.scene() != null) {
                opts.add(reason.isEmpty() ? "调整这首歌的推荐" : "为什么推荐 · 调整偏好");
                acts.add(MusicProfileDialog.feedback(ui, track, reason));
            }
            SoundMatches.addMenu(ui, track, opts, acts);
            ui.versions.addMenu(track, opts, acts);
            boolean liked = owner.liked(track.id);
            boolean archived = MediaServerClient.state().feedback.archived.contains(track.id);
            opts.add(liked ? "取消喜欢" : "加入我喜欢");
            acts.add(() -> MediaServerClient.editPersonal(ui, track, false, !liked));
            opts.add(archived ? "恢复推荐" : "仅收录，不再推荐");
            acts.add(() -> MediaServerClient.editPersonal(ui, track, true, !archived));
            if (MediaServerClient.state().feedback.extended)
                PersonalFeedback.choices(ui, track, opts, acts);
        }
        opts.add(track.isLocal() ? "加入本地歌单" : "加入云端歌单");
        acts.add(() -> {
            if (!track.isLocal()) {
                CloudPlaylists.choose(ui, java.util.Collections.singletonList(track));
                return;
            }
            LocalLibrary activeLib = owner;
            List<String> names = activeLib.playlists();
            names.add("新建歌单…");
            ActionSheet.list(ui, "加入歌单", names.toArray(new String[0]), index -> {
                if (ui.playback == null) return;
                if (index == names.size() - 1) {
                    if (owner == ui.activeLibrary()) ui.localScreens.newLocalPlaylist(track);
                    else ui.toast("请切换到对应曲库新建歌单");
                }
                else {
                    owner.add(names.get(index), track);
                    ui.playback.libraryChanged();
                    ui.toast("已加入歌单");
                }
            });
        });
        if (canCloudDownload) {
            boolean saved = CloudOfflineCache.isCachedRecently(ui, track);
            opts.add(saved ? "移除离线下载" : "离线下载");
            acts.add(() -> {
                if (saved) DownloadCenter.confirmRemove(ui, java.util.Collections.singletonList(track));
                else CloudOfflineCache.cacheTracksAsync(ui, java.util.Collections.singletonList(track), track.title);
            });
            opts.add("导出原文件到下载目录");
            acts.add(() -> CloudOfflineCache.downloadTracksToLocalAsync(
                    ui, java.util.Collections.singletonList(track), track.title));
        }
        opts.add(PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论");
        acts.add(() -> NeteaseCommentsDialog.open(ui, track));
        opts.add(PureLocal.on(ui) ? "下载/匹配歌词（纯本地模式下不可用）" : "下载/匹配歌词");
        acts.add(() -> {
            if (PureLocal.on(ui)) ui.toast("纯本地模式下不联网查找歌词");
            else downloadLyricsDialog(track);
        });
        if (track.isLocal() || playlist != null) {
            opts.add(remove);
            acts.add(() -> {
                if (!track.isLocal()) {
                    MediaServerClient.editPlaylist(ui, playlist, java.util.Collections.singletonList(track), true);
                    return;
                }
                if (playlist == null) {
                    MediaServerClient.confirmDeleteLocalItems(
                            ui, owner, java.util.Collections.singletonList(track), false, track.title, ui::render);
                    return;
                }
                owner.remove(playlist, track.id);
                ui.playback.libraryChanged();
                ui.toast("已从歌单移除");
            });
        }
        boolean isCloudServerTrack = track.isWebdav()
                && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl)
                && track.id < 0
                && MediaServerClient.isAdmin(ui);
        if (isCloudServerTrack) {
            opts.add("删除歌曲（云端曲库）");
            acts.add(() -> MediaServerClient.confirmDeleteCloudItems(
                    ui, java.util.Collections.singletonList(track), false, track.title, ui::render));
        }
        ActionSheet.show(ui, track.title, opts.toArray(new String[0]), choice -> {
            if (ui.playback == null || choice < 0 || choice >= acts.size()) return;
            acts.get(choice).run();
        });
    }

    void downloadLyricsDialog(TidalClient.Track track) {
        if (ui.playback == null || track == null) return;
        String baseTitle = track.origTitle();
        String defaultTitle = DownloadTasks.fileTitle(baseTitle);
        if (defaultTitle.isEmpty()) defaultTitle = baseTitle.trim();
        String defaultArtist = track.origArtist().trim();
        showLyricsSearchDialog(track, defaultTitle, defaultArtist);
    }

    private void showLyricsSearchDialog(TidalClient.Track track, String initialTitle, String initialArtist) {
        if (ui.playback == null || track == null || ui.isDestroyed()) return;
        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(4));

        boolean hasOrig = !track.rawOrigTitle().isEmpty() || !track.rawOrigArtist().isEmpty();
        TextView hint = ui.text(hasOrig
                ? "已默认填充原始歌名与艺人（不受译名影响），可直接搜索或修改后重新匹配："
                : "已默认填充当前歌名与艺人，可直接搜索或修改歌名后重新匹配：", 12, ListeningRoomColors.MUTED, false);
        body.addView(hint);

        TextView lblTitle = ui.text("歌曲名", 12, ListeningRoomColors.GOLD, false);
        lblTitle.setPadding(0, ui.dp(10), 0, ui.dp(2));
        body.addView(lblTitle);

        EditText titleInput = new EditText(ui);
        titleInput.setSingleLine(true);
        titleInput.setInputType(InputType.TYPE_CLASS_TEXT);
        titleInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        titleInput.setHint("输入歌曲名称");
        titleInput.setText(initialTitle == null ? "" : initialTitle);
        titleInput.setSelection(titleInput.getText().length());
        titleInput.setSelectAllOnFocus(true);
        body.addView(titleInput);

        TextView lblArtist = ui.text("艺人（可选，留空可放宽搜索）", 12, ListeningRoomColors.GOLD, false);
        lblArtist.setPadding(0, ui.dp(8), 0, ui.dp(2));
        body.addView(lblArtist);

        EditText artistInput = new EditText(ui);
        artistInput.setSingleLine(true);
        artistInput.setInputType(InputType.TYPE_CLASS_TEXT);
        artistInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        artistInput.setHint("可留空，仅按歌名搜索");
        artistInput.setText(initialArtist == null ? "" : initialArtist);
        artistInput.setSelection(artistInput.getText().length());
        body.addView(artistInput);

        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle("搜索 / 匹配歌词")
                .setView(body)
                .setNegativeButton("取消", null)
                .setNeutralButton("仅搜歌名", null)
                .setPositiveButton("搜索歌词", null)
                .show();

        Runnable submit = () -> {
            String t = titleInput.getText().toString().trim();
            String a = artistInput.getText().toString().trim();
            if (t.isEmpty() && a.isEmpty()) {
                titleInput.setError("请输入歌名");
                return;
            }
            dialog.dismiss();
            runLyricsSearch(track, t, a);
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit.run());
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            String t = titleInput.getText().toString().trim();
            if (t.isEmpty()) {
                titleInput.setError("请输入歌名");
                return;
            }
            dialog.dismiss();
            runLyricsSearch(track, t, "");
        });
        TextView.OnEditorActionListener onSearch = (v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                submit.run();
                return true;
            }
            return false;
        };
        titleInput.setOnEditorActionListener(onSearch);
        artistInput.setOnEditorActionListener(onSearch);
    }

    private void runLyricsSearch(TidalClient.Track track, String titleQuery, String artistQuery) {
        if (ui.playback == null || track == null) return;
        ui.toast("正在检索歌词…");
        final String displayQuery = artistQuery.isEmpty() ? titleQuery : (titleQuery + " - " + artistQuery);
        ui.worker.submit(() -> {
            try {
                LyricsFill fill = LyricsFill.get(ui.playback);
                List<LyricsFill.Candidate> candidates = fill.candidates(track, titleQuery, artistQuery);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    if (candidates.isEmpty()) {
                        new AlertDialog.Builder(ui)
                                .setTitle("未找到歌词")
                                .setMessage("在 TIDAL、LRCLIB 和网易云中未找到「" + displayQuery + "」的歌词。\n\n你可以修改歌名或留空艺人后重新搜索。")
                                .setPositiveButton("修改歌名重搜", (d, w) -> showLyricsSearchDialog(track, titleQuery, artistQuery))
                                .setNegativeButton("关闭", null)
                                .show();
                        return;
                    }
                    List<String> labels = new ArrayList<>();
                    labels.add("✏️ 修改歌名 / 艺人重新搜索…");
                    for (LyricsFill.Candidate c : candidates) {
                        String durStr = "";
                        long dur = DownloadTasks.length(c.track);
                        if (dur > 0) durStr = " · " + UiKit.formatTime(dur * 1000);
                        String matchTag = c.match ? " ★精准匹配" : "";
                        labels.add("[" + c.source + "] " + c.track.title + " - " + c.track.artist + durStr + matchTag);
                    }
                    ActionSheet.list(ui, "选择要下载的歌词 (" + candidates.size() + ")", labels.toArray(new String[0]), which -> {
                                if (which == 0) {
                                    showLyricsSearchDialog(track, titleQuery, artistQuery);
                                    return;
                                }
                                LyricsFill.Candidate picked = candidates.get(which - 1);
                                savePickedLyrics(track, picked);
                            });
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
        final boolean isCloud = track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl);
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
                    ui.toast(isCloud ? "歌词已保存到云端曲库" : "歌词已保存为同名 LRC 文件");
                    dropLyrics(track);
                    ui.screensaver.onLyricsReady();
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

    void syncRemoteLyrics(RemoteDevices.Track playing, long elapsed) {
        if (!ui.lyricsMode) return;
        // Numeric ids alone are ambiguous between a phone's files and the shared catalogue.
        if (playing != null && !remoteLyricKey(playing, ui.devices.target).equals(displayedLyricKey)) {
            showLyrics();
        }
        if (ui.lyrics != null) ui.lyrics.sync(playing == null ? Long.MIN_VALUE : playing.id, elapsed);
    }

    void showLyrics() {
        displayedLyricKey = null;
        ui.lyrics = null;
        if (ui.lyricsPane == null) return;
        if (ui.remoteScreens.remoteMode()) {
            ui.nowPlaying.showRemoteLyrics();
            return;
        }
        if (ui.playback == null || ui.playback.current() == null) return;
        TidalClient.Track track = ui.playback.current();
        if (track.needsTidal() && ui.playback.tidal() == null && !PureLocal.on(ui)) return;
        LyricsDialog view = inlineLyrics(track, millis -> {
            if (ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id
                    && !ui.playback.loading && ui.playback.player.isCurrentMediaItemSeekable()) {
                ui.playback.player.seekTo(millis);
            }
        });
        loadPlayerLyrics(track, view);
    }

    private void loadPlayerLyrics(TidalClient.Track track, LyricsDialog view) {
        TidalClient api = ui.playback.tidal();
        LocalLibrary library = ui.playback.localLibrary;
        NeteaseClient netease = ui.playback.netease();
        String key = lyricKey(track);
        loadOnce(key, view, !track.isLocal(), () -> {
            JSONObject words;
            if (track.isLocal()) words = LocalMusicFiles.lyrics(ui.getContentResolver(), library.latest(track));
            else if (track.isWebdav()) words = WebDavClient.lyrics(ui, track);
            else if (track.isSmb()) words = SmbClient.lyrics(ui, track);
            else if (track.isNetease()) words = netease.lyrics(track.id);
            else if (track.needsTidal() && api != null) words = api.lyrics(track.id);
            else throw new IOException("这首歌暂无歌词");
            return withKeptTranslation(track, words);
        });
    }

    /** Foreign lyrics with the Chinese translation kept from an earlier time, if any. */
    private JSONObject withKeptTranslation(TidalClient.Track track, JSONObject words) throws org.json.JSONException {
        if (words == null || words.isNull("subtitles")) return words;
        String lrc = words.optString("subtitles");
        String bilingual = LyricTranslation.withCached(ui, track, lrc);
        if (!bilingual.equals(lrc)) words.put("subtitles", bilingual);
        return words;
    }

    /**
     * Foreign lyrics not yet translated: find a translation in the background and show it under the
     * lyrics when it arrives, as long as they are still on screen.
     */
    private void translateLater(String key, TidalClient.Track track, LyricPayload payload) {
        if (payload.data == null || ui.playback == null || payload.data.isNull("subtitles")) return;
        String lrc = payload.data.optString("subtitles");
        PlaybackService playback = ui.playback;
        ui.worker.submit(() -> {
            if (!LyricTranslation.wanted(playback, track, lrc)) return;
            String bilingual = LyricTranslation.translate(playback, track, lrc);
            if (bilingual == null) return;
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed()) return;
                try {
                    // The same object the lyrics view and the guide switch hold, so both get the translation.
                    payload.data.put("subtitles", bilingual);
                } catch (org.json.JSONException impossible) {
                    return;
                }
                if (ui.lyrics != null && ui.lyrics.shown == payload.data && lyricsStillFor(key)) ui.lyrics.display(payload.data);
            });
        });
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
                .setMessage("为 " + missing.size() + " 首还没有歌词的歌曲，从 TIDAL、LRCLIB 和网易云查找，并保存到这个目录。")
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
    private void loadOnce(String key, LyricsDialog view, boolean needsNetwork, LyricFetch fetch) {
        if (view != null) displayedLyricKey = key;
        LyricPayload cached = lyricCache.get(key);
        if (cached != null) {
            if (view != null) displayLyrics(view, cached);
            return;
        }
        if (!lyricLoading.add(key)) return;
        int epoch = lyricEpoch.getOrDefault(key, 0);
        ui.worker.submit(() -> {
            if (needsNetwork && PureLocal.on(ui)) {
                ui.runOnUiThread(() -> {
                    if (lyricEpoch(key) != epoch) return;
                    lyricLoading.remove(key);
                    if (ui.lyricsMode && ui.lyrics != null && lyricsStillFor(key)) {
                        ui.lyrics.unavailable("纯本地模式下，这首歌没有缓存歌词");
                    }
                });
                return;
            }
            LyricPayload payload;
            try {
                payload = new LyricPayload(fetch.fetch(), null);
            } catch (Exception error) {
                payload = new LyricPayload(null, UiKit.readable(error));
            }
            LyricPayload ready = payload;
            ui.runOnUiThread(() -> finishLoad(key, epoch, ready));
        });
    }

    /** Store a result that arrived on the main thread, from a worker or a remote query. */
    private void finishLoad(String key, int epoch, LyricPayload payload) {
        if (ui.isDestroyed() || lyricEpoch.getOrDefault(key, 0) != epoch) return;
        lyricLoading.remove(key);
        lyricCache.put(key, payload);
        while (lyricCache.size() > LYRIC_CACHE_LIMIT) {
            Iterator<String> oldest = lyricCache.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        ui.screensaver.onLyricsReady();
        if (!ui.lyricsMode || ui.lyrics == null || !lyricsStillFor(key)) return;
        displayLyrics(ui.lyrics, payload);
    }

    private void displayLyrics(LyricsDialog shown, LyricPayload payload) {
        if (ui.remoteScreens.remoteMode()) {
            if (payload.data != null) shown.display(payload.data);
            else shown.unavailable(payload.error);
            return;
        }
        TidalClient.Track current = ui.playback == null ? null : ui.playback.current();
        if (current == null) return;
        presentLyrics(shown, current, payload);
        translateLater(lyricKey(current), current, payload);
    }

    /** The player and screensaver use the same route, cache and in-flight request. */
    void loadRemoteLyrics(RemoteDevices.Track track, LyricsDialog view) {
        RemoteDevices link = ui.devices;
        String target = link.target;
        String key = remoteLyricKey(track, target);
        if (view != null) displayedLyricKey = key;
        if (track.cloud) {
            loadOnce(key, view, true, () -> {
                if (!MediaServerClient.isCloudAuthorized(ui)) throw new IOException("当前账号没有云端曲库权限");
                TidalClient.Track shared = track.metadata();
                return withKeptTranslation(shared, WebDavClient.lyrics(ui, shared));
            });
            return;
        }
        TidalClient api = track.tidalId > 0 ? ui.remoteScreens.tidalApi() : null;
        if (api != null) {
            loadOnce(key, view, true, () -> api.lyrics(track.tidalId));
            return;
        }
        if (!ui.remoteScreens.remoteHasLibrary() || target == null) {
            if (view != null) view.unavailable(link.targetName() + " 上的这首歌暂时无法读取歌词");
            return;
        }
        loadOnce(key, view, true, () -> {
            JSONObject result = link.call(target, new JSONObject()
                    .put("op", "library").put("action", "lyrics").put("id", track.id));
            String words = result.optString("lyrics");
            return new JSONObject().put("subtitles", words).put("lyrics", words);
        });
    }

    /** Preload for the screensaver, even if the player page isn't on screen. */
    void ensureCurrentLyricsCached() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            if (state != null && state.current() != null) loadRemoteLyrics(state.current(), null);
            return;
        }
        if (ui.playback == null || ui.playback.current() == null) return;
        TidalClient.Track track = ui.playback.current();
        if (track.needsTidal() && ui.playback.tidal() == null && !PureLocal.on(ui)) return;
        loadPlayerLyrics(track, null);
    }

    int lyricEpoch(String key) {
        return lyricEpoch.getOrDefault(key, 0);
    }

    LyricPayload cachedLyrics(String key) {
        return lyricCache.get(key);
    }

    private boolean lyricsStillFor(String key) {
        if (!key.equals(displayedLyricKey)) return false;
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            RemoteDevices.Track playing = state == null ? null : state.current();
            if (playing == null) return false;
            return key.equals(remoteLyricKey(playing, ui.devices.target));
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
                addLyricsToolbar(track, view, payload.data);
            } else if (!offerGuide(track, view, intro)) {
                view.display(payload.data);
                addLyricsToolbar(track, view, payload.data);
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
        return (ui.playback == null ? ListeningGuide.cached(ui, track) : ui.playback.localLibrary.listeningGuide(track)) != null || AiProxy.available(ui);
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

    private static final String LYRICS_TOOLBAR_TAG = "lyrics_overlay_toolbar";

    private android.widget.TextView lyricChip(String label, int color, String desc) {
        android.widget.TextView chip = ui.text(label, 11, color, true);
        chip.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        chip.setBackground(ui.shape(ListeningRoomColors.SURFACE, 13));
        chip.setContentDescription(desc);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginStart(ui.dp(5));
        chip.setLayoutParams(lp);
        return chip;
    }

    /**
     * Compact overlay bar on the lyrics pane:
     * - 「译文: 开/关」: toggle bilingual translation display
     * - 「✨ AI译」: translate lyrics line-by-line via server/local AI
     * - 「换歌词」: search and replace subtitles even when lyrics are already downloaded
     * - 「✨ 导览」: switch to AI listening guide when available
     */
    private void addLyricsToolbar(TidalClient.Track track, LyricsDialog view, org.json.JSONObject lyrics) {
        if (ui.lyricsPane == null || ui.lyrics != view) return;
        View old = ui.lyricsPane.findViewWithTag(LYRICS_TOOLBAR_TAG);
        if (old != null) ui.lyricsPane.removeView(old);

        LinearLayout bar = new LinearLayout(ui);
        bar.setTag(LYRICS_TOOLBAR_TAG);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);

        final org.json.JSONObject[] activeLyrics = {lyrics};
        final boolean[] inGuide = {false};

        // 1. Translation visibility toggle (shown when lyrics have translations)
        android.widget.TextView trChip = lyricChip(
                LyricsDialog.showTranslation(ui) ? "译文:开" : "译文:关",
                LyricsDialog.showTranslation(ui) ? ListeningRoomColors.ACCENT : ListeningRoomColors.MUTED,
                "切换是否显示双语译文");
        trChip.setVisibility(view.hasTranslation() ? View.VISIBLE : View.GONE);
        trChip.setOnClickListener(v -> {
            if (ui.lyrics != view || inGuide[0]) return;
            boolean next = !LyricsDialog.showTranslation(ui);
            LyricsDialog.setShowTranslation(ui, next);
            trChip.setText(next ? "译文:开" : "译文:关");
            trChip.setTextColor(next ? ListeningRoomColors.ACCENT : ListeningRoomColors.MUTED);
            view.refreshDisplay();
            ui.toast(next ? "已开启双语译文显示" : "已隐藏歌词译文");
        });
        bar.addView(trChip);

        // 2. AI Translate button
        if (!PureLocal.on(ui)) {
            android.widget.TextView aiTrChip = lyricChip("✨ AI译", ListeningRoomColors.GOLD, "使用 AI 逐行翻译歌词为中文");
            aiTrChip.setOnClickListener(v -> {
                if (ui.lyrics != view || inGuide[0]) return;
                aiTrChip.setEnabled(false);
                aiTrChip.setText("翻译中…");
                final boolean isCloud = track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl);
                final String rawSub = activeLyrics[0].isNull("subtitles")
                        ? activeLyrics[0].optString("lyrics", "")
                        : activeLyrics[0].optString("subtitles", "");
                ui.worker.submit(() -> {
                    try {
                        String merged = null;
                        if (isCloud && MediaServerClient.isLoggedIn(ui)) {
                            JSONObject req = new JSONObject()
                                    .put("op", "library")
                                    .put("action", "lyrics-translate")
                                    .put("id", track.id)
                                    .put("lyrics", rawSub)
                                    .put("force", view.hasTranslation());
                            JSONObject res = MediaServerClient.postControl(ui.getApplicationContext(), req);
                            merged = res.optString("subtitles", res.optString("lyrics", "")).trim();
                        } else if (ui.playback != null) {
                            merged = LyricTranslation.translate(ui.playback, track, rawSub);
                        }
                        if (merged == null || merged.isEmpty()) {
                            throw new IOException("未能生成中文译文，请确认已配置 AI 大模型且歌词为外文");
                        }
                        JSONObject updated = new JSONObject(activeLyrics[0].toString());
                        updated.put("subtitles", merged);
                        updated.put("lyrics", merged);
                        ui.runOnUiThread(() -> {
                            if (ui.isDestroyed() || ui.lyrics != view) return;
                            activeLyrics[0] = updated;
                            LyricsDialog.setShowTranslation(ui, true);
                            trChip.setText("译文:开");
                            trChip.setTextColor(ListeningRoomColors.ACCENT);
                            lyricCache.put(lyricKey(track), new LyricPayload(updated, null));
                            view.display(updated);
                            trChip.setVisibility(view.hasTranslation() ? View.VISIBLE : View.GONE);
                            aiTrChip.setEnabled(true);
                            aiTrChip.setText("✨ 重译");
                            ui.toast("AI 歌词翻译完成，已开启双语显示");
                        });
                    } catch (Exception err) {
                        ui.runOnUiThread(() -> {
                            if (ui.isDestroyed()) return;
                            aiTrChip.setEnabled(true);
                            aiTrChip.setText("✨ AI译");
                            ui.toast("AI 翻译失败：" + UiKit.readable(err));
                        });
                    }
                });
            });
            bar.addView(aiTrChip);
        }

        // 3. Replace / update subtitles button (always available even when lyrics already exist)
        if (!PureLocal.on(ui) && (track.isLocal() || track.isWebdav() || track.isSmb())) {
            android.widget.TextView repChip = lyricChip("换歌词", ListeningRoomColors.INK, "搜索并更换其他版本的歌词字幕");
            repChip.setOnClickListener(v -> downloadLyricsDialog(track));
            bar.addView(repChip);
        }

        // 4. Listening Guide switch
        if (guideAvailable(track)) {
            android.widget.TextView guideChip = lyricChip("✨ 导览", ListeningRoomColors.GOLD, "切换到 AI 聆听导览");
            guideChip.setOnClickListener(v -> {
                if (ui.lyrics != view) return;
                inGuide[0] = !inGuide[0];
                guideChip.setText(inGuide[0] ? "歌词" : "✨ 导览");
                guideChip.setContentDescription(inGuide[0] ? "切换回歌词" : "切换到 AI 聆听导览");
                trChip.setVisibility(!inGuide[0] && view.hasTranslation() ? View.VISIBLE : View.GONE);
                if (inGuide[0]) {
                    showGuide(track, view, "",
                            activeLyrics[0].isNull("subtitles") ? "" : activeLyrics[0].optString("subtitles"),
                            () -> inGuide[0]);
                } else {
                    view.display(activeLyrics[0]);
                }
            });
            bar.addView(guideChip);
        }

        if (bar.getChildCount() == 0) return;
        android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(-2, -2,
                android.view.Gravity.TOP | android.view.Gravity.END);
        params.setMargins(0, ui.dp(6), ui.dp(6), 0);
        ui.lyricsPane.addView(bar, params);
    }

    private long guideSeconds(TidalClient.Track track) {
        long seconds = DownloadTasks.length(track);
        if (seconds <= 0 && ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id) {
            seconds = Math.max(0, ui.playback.player.getDuration() / 1000);
        }
        return seconds;
    }

    /**
     * Shows the saved guide or offers to generate one. The callback checks whether the guide is still wanted.
     */
    void showGuide(TidalClient.Track track, LyricsDialog view, String intro, java.util.function.BooleanSupplier wanted) {
        showGuide(track, view, intro, "", wanted);
    }

    /** As above; {@code subtitles} are the song's synced lyrics, whose timing the guide follows. */
    void showGuide(TidalClient.Track track, LyricsDialog view, String intro, String subtitles,
                   java.util.function.BooleanSupplier wanted) {
        String cached = (ui.playback == null ? ListeningGuide.cached(ui, track) : ui.playback.localLibrary.listeningGuide(track));
        if (cached != null) {
            displayGuide(track, view, intro, subtitles, wanted, cached);
        } else if (AiProxy.available(ui)) {
            view.unavailable("还没有这首歌的聆听导览。", new String[] {"生成"},
                    new Runnable[] {() -> generateGuide(track, view, intro, subtitles, wanted, null)});
        } else {
            view.unavailable("联网并配置 AI 服务后，可生成聆听导览。");
        }
    }

    private void displayGuide(TidalClient.Track track, LyricsDialog view, String intro, String subtitles,
                              java.util.function.BooleanSupplier wanted, String lrc) {
        view.display(guideData(lrc));
        if (AiProxy.available(ui)) {
            view.guideAction(() -> generateGuide(track, view, intro, subtitles, wanted, lrc));
        }
    }

    private void generateGuide(TidalClient.Track track, LyricsDialog view, String intro, String subtitles,
                               java.util.function.BooleanSupplier wanted, String previous) {
        long total = guideSeconds(track);
        view.unavailable(track.isLocal() ? "✨ 正在分析这条录音的响度变化，再编写聆听导览…" : "✨ AI 正在为这首歌编写聆听导览…");
        ui.worker.submit(() -> {
            String lrc = null;
            try {
                // Measure first (local files only: decoding a stream would cost data and battery).
                float[] loudness = track.isLocal() ? GuideEvidence.measure(ui, track.localUri) : null;
                GuideEvidence evidence = GuideEvidence.of(loudness, subtitles);
                lrc = ListeningGuide.generate(ui, track, total, intro, evidence);
            } catch (Exception error) {
                android.util.Log.i("ListeningGuide", "guide unavailable: " + error.getMessage());
            }
            String result = lrc;
            ui.runOnUiThread(() -> {
                if (ui.lyrics != view || !wanted.getAsBoolean()) return;
                if (result != null) displayGuide(track, view, intro, subtitles, wanted, result);
                else if (previous != null) {
                    displayGuide(track, view, intro, subtitles, wanted, previous);
                    ui.toast("生成失败，已保留原有导览");
                } else {
                    view.unavailable("聆听导览暂时无法生成", new String[] {"重试"},
                            new Runnable[] {() -> generateGuide(track, view, intro, subtitles, wanted, null)});
                }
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
