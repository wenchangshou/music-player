package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static com.tidalgui.player.DownloadProgress.downloading;
import static com.tidalgui.player.DownloadProgress.writing;
import static com.tidalgui.player.DownloadProgress.downloadPercent;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: DownloadScreens. */
@UnstableApi
final class DownloadScreens {
    final MainActivity ui;

    DownloadScreens(MainActivity ui) {
        this.ui = ui;
    }

    final java.util.Set<String> expandedDownloads = new java.util.HashSet<>();
    LinearLayout downloadRows;
    boolean downloadRefreshPending;
    private int downloadPageGeneration;
    String downloadSignature;
    int downloadFilter;

    void showNeteaseComments(TidalClient.Track track) {
        NeteaseCommentsDialog.open(ui, track);
    }

    // ---- Starting downloads: songs, albums, 网易云 playlists and artists, here or on the controlled device ----

    static final int PLAYLIST_LIMIT = 500;
    /** Retained for backward compatibility; artist album downloads are no longer capped. */
    static final int ARTIST_ALBUM_LIMIT = Integer.MAX_VALUE;

    interface Planner {
        /** Reads the songs to download; runs off the main thread. */
        List<DownloadPreview.Plan> plan() throws Exception;
    }

    void downloadNetease(TidalClient.Track track) {
        downloadTracks(java.util.Collections.singletonList(track));
    }

    void downloadTidal(TidalClient.Track track) {
        downloadTracks(java.util.Collections.singletonList(track));
    }

    /** "下载歌曲", or "已下载（Max）· 重新检查" when it is on the phone; downloading again checks and repairs it. */
    String downloadLabel(TidalClient.Track track) {
        String saved = ui.downloaded == null ? null : ui.downloaded.label(track);
        if (saved == null) return "下载歌曲";
        if (saved.startsWith("已下载 · ")) return "已下载（" + saved.substring("已下载 · ".length()) + "）· 重新检查";
        return saved + " · 重新检查";
    }

    /** Whether a song can be downloaded: a TIDAL or 网易云 song. */
    static boolean downloadable(TidalClient.Track track) {
        return track.isNetease() || track.needsTidal();
    }

    /** Pick songs from a list, TIDAL and 网易云 alike, and download them. */
    void selectDownloads(List<TidalClient.Track> options) {
        String[] labels = new String[options.size()];
        boolean[] selected = new boolean[options.size()];
        for (int i = 0; i < options.size(); i++) {
            TidalClient.Track track = options.get(i);
            labels[i] = track.artist.isEmpty() ? track.title : track.title + " · " + track.artist;
            if (ui.downloaded != null && ui.downloaded.label(track) != null) labels[i] += "（已下载）";
        }
        AlertDialog dialogue = new AlertDialog.Builder(ui).setTitle("选择下载歌曲")
                .setMultiChoiceItems(labels, selected, (dialog, index, checked) -> {
                    selected[index] = checked;
                    boolean any = false;
                    for (boolean item : selected) any |= item;
                    ((AlertDialog) dialog).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(any);
                }).setPositiveButton("继续", (dialog, button) -> {
                    List<TidalClient.Track> chosen = new ArrayList<>();
                    for (int i = 0; i < selected.length; i++) {
                        if (selected[i]) chosen.add(options.get(i));
                    }
                    downloadTracks(chosen);
                }).setNegativeButton("取消", null)
                .setNeutralButton("全选", null).show();
        dialogue.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        dialogue.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            for (int i = 0; i < selected.length; i++) {
                selected[i] = true;
                dialogue.getListView().setItemChecked(i, true);
            }
            dialogue.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(selected.length > 0);
        });
    }

    /** Songs from TIDAL and 网易云, each downloaded from its own source. */
    void downloadTracks(List<TidalClient.Track> selected) {
        List<TidalClient.Track> tidal = new ArrayList<>();
        List<TidalClient.Track> netease = new ArrayList<>();
        List<TidalClient.Track> qobuz = new ArrayList<>();
        for (TidalClient.Track track : selected) {
            if (track.isNetease()) netease.add(track);
            else if (track.isQobuz()) qobuz.add(track);
            else if (track.needsTidal()) tidal.add(track);
        }
        if (ui.remoteScreens.remoteDownloads()) {
            if (tidal.isEmpty() && netease.isEmpty() && qobuz.isEmpty()) {
                ui.toast("没有可下载的歌曲");
                return;
            }
            try {
                JSONObject command = new JSONObject();
                if (!tidal.isEmpty()) command.put("ids", ids(tidal));
                if (!netease.isEmpty()) command.put("netease", payloads(netease));
                if (!qobuz.isEmpty()) command.put("qobuz", payloads(qobuz));
                int count = tidal.size() + netease.size() + qobuz.size();
                remoteSend(count + " 首歌曲", command, count > 1);
            } catch (org.json.JSONException ignored) {}
            return;
        }
        if (!qobuz.isEmpty()) {
            if (tidal.isEmpty() && netease.isEmpty()) chooseQobuzDownload(null, qobuz);
            else ui.toast("Qobuz 歌曲请单独下载");
            if (tidal.isEmpty() && netease.isEmpty()) return;
        }
        if (tidal.isEmpty() && netease.isEmpty()) {
            ui.toast("没有可下载的歌曲");
            return;
        }
        TidalClient api = ui.playback == null ? null : ui.playback.tidal();
        if (!tidal.isEmpty() && api == null) {
            if (netease.isEmpty()) {
                ui.toast("请先登录 TIDAL");
                return;
            }
            ui.toast(tidal.size() + " 首 TIDAL 歌曲需要先登录，这次只下载网易云歌曲");
            tidal.clear();
        }
        int count = tidal.size() + netease.size();
        String title = count == 1 ? "下载 · " + selected.get(0).title : "下载 " + count + " 首";
        startDownload(title, count > 1, () -> {
            List<DownloadPreview.Plan> plans = new ArrayList<>();
            if (!tidal.isEmpty()) plans.add(new DownloadPreview.Plan("TIDAL", DownloadTasks.withAlbums(api, tidal), null));
            if (!netease.isEmpty()) plans.add(new DownloadPreview.Plan("网易云", netease, null));
            return plans;
        });
    }

    private static JSONArray ids(List<TidalClient.Track> tracks) {
        JSONArray ids = new JSONArray();
        for (TidalClient.Track track : tracks) if (track.id > 0 && ids.length() < 100) ids.put(track.id);
        return ids;
    }

    /** 网易云 songs with their details: the controlled device cannot look them up by id. */
    private static JSONArray payloads(List<TidalClient.Track> tracks) {
        JSONArray songs = new JSONArray();
        for (TidalClient.Track track : tracks) if (songs.length() < 100) songs.put(track.payload);
        return songs;
    }

    /** Kept for callers that start TIDAL downloads: a whole album, or the songs given. */
    void chooseTidalDownload(TidalClient.Collection album, List<TidalClient.Track> selected) {
        if (album == null) downloadTracks(selected);
        else downloadAlbum(album);
    }

    /** A whole album, from TIDAL, Qobuz or 网易云; lets the user pick a spec when multiple editions exist. */
    void downloadAlbum(TidalClient.Collection album) {
        if (album.editions.size() > 1) {
            String[] choices = new String[album.editions.size()];
            for (int i = 0; i < album.editions.size(); i++) {
                AlbumEditions.Edition ed = album.editions.get(i);
                String extra = ed.trackCount > 0 ? " · " + ed.trackCount + " 首" : "";
                choices[i] = ed.displayLabel() + extra;
            }
            ActionSheet.choose(ui, "选择下载规格 · " + album.title, choices, 0, idx -> {
                if (idx < 0 || idx >= album.editions.size()) return;
                AlbumEditions.Edition chosen = album.editions.get(idx);
                downloadAlbumEdition(album.selectEdition(chosen), chosen);
            });
            return;
        }
        downloadAlbumEdition(album, album.editions.isEmpty() ? null : album.editions.get(0));
    }

    private void downloadAlbumEdition(TidalClient.Collection album, AlbumEditions.Edition edition) {
        if (ui.remoteScreens.remoteDownloads()) {
            JSONObject cmd = remoteCollection(album);
            try {
                if (edition != null) cmd.put("quality", AlbumEditions.remoteQualityToken(edition));
            } catch (org.json.JSONException ignored) {}
            String specTag = edition != null && !edition.qualityLabel.isEmpty() ? "（" + edition.qualityLabel + "）" : "";
            remoteSend("专辑「" + album.title + "」" + specTag, cmd, true, edition != null);
            return;
        }
        String specTag = edition != null && !edition.qualityLabel.isEmpty() ? "（" + edition.qualityLabel + "）" : "";
        String title = "下载专辑 · " + album.title + specTag;
        int fixedQuality = edition != null && album.editions.size() > 1 ? AlbumEditions.downloadQualityFor(edition) : -1;
        if (album.isQobuz()) {
            if (fixedQuality >= 0) {
                QobuzClient qobuz = ui.playback == null ? null : ui.playback.qobuz();
                DownloadTasks.Resolve resolve = DownloadTasks.qobuz(qobuz);
                if (resolve == null) {
                    ui.toast("请先登录 Qobuz");
                    return;
                }
                startDownloadFixedQuality(title, true, fixedQuality, () -> java.util.Collections.singletonList(
                        qobuzPlan(qobuz, album, resolve)));
            } else {
                chooseQobuzDownload(album, java.util.Collections.emptyList());
            }
            return;
        }
        if (album.isNetease()) {
            NeteaseClient api = ui.playback == null ? null : ui.playback.netease();
            if (api == null) {
                ui.toast("请先配置网易云接口");
                return;
            }
            startDownload(title, true, () -> {
                NeteaseClient.Release release = api.release(album);
                return java.util.Collections.singletonList(new DownloadPreview.Plan("网易云", release.tracks, release.album));
            });
            return;
        }
        TidalClient api = ui.playback == null ? null : ui.playback.tidal();
        if (api == null) {
            ui.toast("请先登录 TIDAL");
            return;
        }
        Planner planner = () -> {
            TidalClient.Collection metadata = DownloadTasks.album(api, album.id, album);
            return java.util.Collections.singletonList(new DownloadPreview.Plan("TIDAL", api.albumTracks(metadata), metadata));
        };
        if (fixedQuality >= 0) startDownloadFixedQuality(title, true, fixedQuality, planner);
        else startDownload(title, true, planner);
    }

    /** A whole 网易云 playlist: each song is saved in its own album's folder. */
    void downloadPlaylist(TidalClient.Collection playlist) {
        if (!playlist.isNetease()) return;
        if (ui.remoteScreens.remoteDownloads()) {
            remoteSend("歌单「" + playlist.title + "」", remoteCollection(playlist), true);
            return;
        }
        NeteaseClient api = ui.playback == null ? null : ui.playback.netease();
        if (api == null) {
            ui.toast("请先配置网易云接口");
            return;
        }
        startDownload("下载歌单 · " + playlist.title, true, () -> java.util.Collections.singletonList(
                new DownloadPreview.Plan("网易云", api.playlistTracks(playlist, PLAYLIST_LIMIT), null)));
    }

    /** Albums of an artist, with no album count limit; multi-spec albums follow a unified strategy. */
    void downloadArtistAlbums(TidalClient.Collection artist, List<TidalClient.Collection> albums) {
        if (albums.isEmpty()) {
            ui.toast("还没有读到专辑，请稍后再试");
            return;
        }
        String[] labels = new String[albums.size()];
        boolean[] selected = new boolean[albums.size()];
        for (int i = 0; i < labels.length; i++) {
            TidalClient.Collection album = albums.get(i);
            String detail = album.displaySubtitle();
            labels[i] = detail.isEmpty() ? album.title : album.title + " · " + detail;
            int saved = ui.downloaded == null ? 0 : ui.downloaded.album(album);
            if (saved > 0) labels[i] += "（已下载 " + saved + " 首）";
            selected[i] = true;
        }
        AlertDialog dialogue = new AlertDialog.Builder(ui)
                .setTitle("下载「" + artist.title + "」的专辑（共 " + albums.size() + " 张，不限数量）")
                .setMultiChoiceItems(labels, selected, (dialog, index, checked) -> {
                    selected[index] = checked;
                    int count = 0;
                    for (boolean item : selected) if (item) count++;
                    Button go = ((AlertDialog) dialog).getButton(AlertDialog.BUTTON_POSITIVE);
                    go.setEnabled(count > 0);
                    go.setText("继续 · " + count + " 张");
                }).setPositiveButton("继续", (dialog, button) -> {
                    List<TidalClient.Collection> chosen = new ArrayList<>();
                    for (int i = 0; i < selected.length; i++) if (selected[i]) chosen.add(albums.get(i));
                    chooseArtistAlbumStrategy(artist, chosen);
                }).setNeutralButton("全选 / 反选", null)
                .setNegativeButton("取消", null).show();
        dialogue.getButton(AlertDialog.BUTTON_POSITIVE).setText("继续 · " + albums.size() + " 张");
        dialogue.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            boolean allSelected = true;
            for (boolean item : selected) if (!item) { allSelected = false; break; }
            boolean next = !allSelected;
            for (int i = 0; i < selected.length; i++) {
                selected[i] = next;
                dialogue.getListView().setItemChecked(i, next);
            }
            int count = next ? selected.length : 0;
            Button go = dialogue.getButton(AlertDialog.BUTTON_POSITIVE);
            go.setEnabled(count > 0);
            go.setText("继续 · " + count + " 张");
        });
    }

    private void chooseArtistAlbumStrategy(TidalClient.Collection artist, List<TidalClient.Collection> albums) {
        if (albums.isEmpty()) return;
        boolean hasMultiSpec = false;
        for (TidalClient.Collection a : albums) {
            if (a.editions.size() > 1) { hasMultiSpec = true; break; }
        }
        if (!hasMultiSpec) {
            downloadAlbums(artist, albums, -1);
            return;
        }
        ActionSheet.choose(ui, "批量下载规格策略（共 " + albums.size() + " 张专辑）",
                AlbumEditions.STRATEGY_LABELS, AlbumEditions.STRATEGY_MAX, strategy -> {
                    if (strategy < 0) return;
                    downloadAlbums(artist, albums, strategy);
                });
    }

    void downloadAlbums(TidalClient.Collection artist, List<TidalClient.Collection> albums) {
        downloadAlbums(artist, albums, -1);
    }

    void downloadAlbums(TidalClient.Collection artist, List<TidalClient.Collection> albums, int strategy) {
        if (albums.isEmpty()) return;
        List<TidalClient.Collection> resolved = new ArrayList<>(albums.size());
        List<AlbumEditions.Edition> pickedEditions = new ArrayList<>(albums.size());
        for (TidalClient.Collection album : albums) {
            AlbumEditions.Edition ed = strategy >= 0
                    ? AlbumEditions.pickForStrategy(album, strategy)
                    : (album.editions.isEmpty() ? null : album.editions.get(0));
            resolved.add(ed == null ? album : album.selectEdition(ed));
            pickedEditions.add(ed);
        }
        if (ui.remoteScreens.remoteDownloads()) {
            try {
                JSONArray items = new JSONArray();
                for (int i = 0; i < resolved.size(); i++) {
                    TidalClient.Collection album = resolved.get(i);
                    AlbumEditions.Edition ed = pickedEditions.get(i);
                    if (ed != null && strategy >= 0) {
                        items.put(new JSONObject().put("id", album.id)
                                .put("quality", AlbumEditions.remoteQualityToken(ed)));
                    } else {
                        items.put(album.id);
                    }
                }
                JSONObject command = new JSONObject().put("albums", items).put("title", artist.title + " · " + resolved.size() + " 张专辑");
                if (artist.isNetease()) command.put("source", "netease");
                else if (artist.isQobuz()) command.put("source", "qobuz");
                if (strategy >= 0) {
                    command.put("quality", strategy == AlbumEditions.STRATEGY_LOW ? "HIGH"
                            : strategy == AlbumEditions.STRATEGY_HIGH ? "LOSSLESS" : "HI_RES_LOSSLESS");
                }
                remoteSend(resolved.size() + " 张专辑", command, true, strategy >= 0);
            } catch (org.json.JSONException ignored) {}
            return;
        }
        TidalClient tidal = ui.playback == null ? null : ui.playback.tidal();
        NeteaseClient netease = ui.playback == null ? null : ui.playback.netease();
        QobuzClient qobuz = ui.playback == null ? null : ui.playback.qobuz();
        if (artist.isQobuz() && (qobuz == null || !qobuz.signedIn())) {
            ui.toast("请先登录 Qobuz");
            return;
        }
        if (!artist.isNetease() && !artist.isQobuz() && tidal == null) {
            ui.toast("请先登录 TIDAL");
            return;
        }
        String title = "下载「" + artist.title + "」的 " + resolved.size() + " 张专辑";
        if (strategy >= 0) {
            int q = strategy == AlbumEditions.STRATEGY_LOW ? 1
                    : strategy == AlbumEditions.STRATEGY_HIGH ? 0 : DownloadTasks.HIGHEST;
            startDownloadFixedQuality(title, true, q, () -> albumPlans(resolved, tidal, netease, qobuz));
        } else {
            startDownload(title, true, () -> albumPlans(resolved, tidal, netease, qobuz));
        }
    }

    /** One plan per album; albums that cannot be read are left out, unless all of them fail. */
    static List<DownloadPreview.Plan> albumPlans(List<TidalClient.Collection> albums, TidalClient tidal,
                                                 NeteaseClient netease, QobuzClient qobuz) throws Exception {
        List<DownloadPreview.Plan> plans = new ArrayList<>();
        Exception last = null;
        DownloadTasks.Resolve qobuzAccess = DownloadTasks.qobuz(qobuz);
        for (TidalClient.Collection album : albums) {
            try {
                if (album.isQobuz()) {
                    if (qobuzAccess == null) throw new IOException("请先登录 Qobuz");
                    plans.add(qobuzPlan(qobuz, album, qobuzAccess));
                } else if (album.isNetease()) {
                    NeteaseClient.Release release = netease.release(album);
                    plans.add(new DownloadPreview.Plan("网易云", release.tracks, release.album));
                } else {
                    TidalClient.Collection metadata = DownloadTasks.album(tidal, album.id, album);
                    plans.add(new DownloadPreview.Plan("TIDAL", tidal.albumTracks(metadata), metadata));
                }
            } catch (Exception error) {
                last = error;
            }
        }
        if (plans.isEmpty() && last != null) throw last;
        return plans;
    }

    /** A Qobuz album's songs, with the album (cover, artist, per-disc counts) for their tags. */
    static DownloadPreview.Plan qobuzPlan(QobuzClient qobuz, TidalClient.Collection album, DownloadTasks.Resolve resolve)
            throws Exception {
        return new DownloadPreview.Plan("Qobuz", qobuz.collectionTracks(album, 0), album.title.isEmpty() ? null : album, resolve);
    }

    /** A Qobuz album (album != null) or songs, on this device with its Qobuz login. */
    void chooseQobuzDownload(TidalClient.Collection album, List<TidalClient.Track> selected) {
        if (ui.remoteScreens.remoteDownloads()) {
            try {
                JSONObject command = new JSONObject().put("source", "qobuz");
                if (album != null) command.put("album", album.id);
                else command.put("ids", ids(selected));
                remoteSend(album != null ? "专辑「" + album.title + "」" : selected.size() + " 首歌曲", command, album != null || selected.size() > 1);
            } catch (org.json.JSONException ignored) {}
            return;
        }
        QobuzClient qobuz = ui.playback == null ? null : ui.playback.qobuz();
        DownloadTasks.Resolve resolve = DownloadTasks.qobuz(qobuz);
        if (resolve == null) {
            ui.toast("请先登录 Qobuz");
            return;
        }
        String title = album != null ? "下载专辑 · " + album.title
                : selected.size() == 1 ? "下载 · " + selected.get(0).title : "下载 " + selected.size() + " 首";
        startDownload(title, album != null || selected.size() > 1, () -> java.util.Collections.singletonList(album != null
                ? qobuzPlan(qobuz, album, resolve) : new DownloadPreview.Plan("Qobuz", selected, null, resolve)));
    }

    /** Start a download with an already-chosen quality (from the edition/strategy picker). */
    void startDownloadFixedQuality(String title, boolean preview, int quality, Planner planner) {
        Uri directory = MusicDownload.directory(ui);
        if (!writableDirectory(directory)) {
            startDownload(title, preview, planner);
            return;
        }
        DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
        DownloadTasks.Resolve netease = downloadResolver("网易云");
        long libraryRevision = ui.playback == null ? 0 : ui.playback.localRevision;
        if (preview) ui.toast("正在读取曲目信息");
        MainActivity.downloads.submit(() -> {
            try {
                List<DownloadPreview.Plan> plans = planner.plan();
                List<TidalClient.Track> all = DownloadPreview.all(plans);
                if (all.isEmpty()) throw new IOException("暂无可下载的曲目");
                DownloadPreview summary = preview
                        ? DownloadPreview.of(all, ui.downloadTasks.downloaded(libraryRevision), quality) : null;
                ui.handler.post(() -> {
                    if (ui.isDestroyed() || !onTarget(null)) return;
                    if (summary == null || !summary.worthShowing()) queuePlans(plans, null, quality, directory, tidal, netease);
                    else showPreview(title, summary, plans, quality, directory, tidal, netease);
                });
            } catch (Exception error) {
                ui.handler.post(() -> {
                    if (!ui.isDestroyed()) ui.toast("下载失败 · " + UiKit.readable(error));
                });
            }
        });
    }

    /** Choose quality and folder, read the songs, show what will happen (when {@code preview}), then queue them. */
    void startDownload(String title, boolean preview, Planner planner) {
        chooseForDownload(title, preview, null, (quality, directory) -> {
            DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
            DownloadTasks.Resolve netease = downloadResolver("网易云");
            long libraryRevision = ui.playback == null ? 0 : ui.playback.localRevision;
            if (preview) ui.toast("正在读取曲目信息");
            MainActivity.downloads.submit(() -> {
                try {
                    List<DownloadPreview.Plan> plans = planner.plan();
                    List<TidalClient.Track> all = DownloadPreview.all(plans);
                    if (all.isEmpty()) throw new IOException("暂无可下载的曲目");
                    DownloadPreview summary = preview
                            ? DownloadPreview.of(all, ui.downloadTasks.downloaded(libraryRevision), quality) : null;
                    ui.handler.post(() -> {
                        if (ui.isDestroyed() || !onTarget(null)) return;
                        if (summary == null || !summary.worthShowing()) queuePlans(plans, null, quality, directory, tidal, netease);
                        else showPreview(title, summary, plans, quality, directory, tidal, netease);
                    });
                } catch (Exception error) {
                    ui.handler.post(() -> {
                        if (!ui.isDestroyed()) ui.toast("下载失败 · " + UiKit.readable(error));
                    });
                }
            });
        });
    }

    void showPreview(String title, DownloadPreview summary, List<DownloadPreview.Plan> plans, int quality, Uri directory,
                     DownloadTasks.Resolve tidal, DownloadTasks.Resolve netease) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(ui).setTitle(title).setMessage(summary.summary())
                .setNegativeButton("取消", null)
                .setPositiveButton(summary.toQueue() > 0 ? "下载 " + summary.toQueue() + " 首" : "检查已下载文件",
                        (box, button) -> queuePlans(plans, null, quality, directory, tidal, netease));
        if (!summary.unavailable.isEmpty() && summary.toQueue() > summary.unavailable.size()) {
            dialog.setNeutralButton("跳过可能失败的", (box, button) -> queuePlans(plans, summary, quality, directory, tidal, netease));
        }
        dialog.show();
    }

    void queuePlans(List<DownloadPreview.Plan> plans, DownloadPreview skip, int quality, Uri directory,
                    DownloadTasks.Resolve tidal, DownloadTasks.Resolve netease) {
        if (!onTarget(null)) return;
        MainActivity.downloads.submit(() -> {
            int[] result = DownloadPreview.queue(ui.downloadTasks, plans, skip, quality, directory, tidal, netease);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                if (ui.page == Page.DOWNLOADS && currentTarget() == null) refreshDownloads();
                showReceipt(null, "本机", result[0], result[1], result[2]);
            });
        });
    }

    /** The download command for an album or a 网易云 playlist on the controlled device. */
    private static JSONObject remoteCollection(TidalClient.Collection item) {
        JSONObject command = new JSONObject();
        try {
            command.put(item.kind == TidalClient.Collection.Kind.PLAYLIST ? "playlist" : "album", item.id);
            if (item.isNetease()) command.put("source", "netease").put("title", item.title);
            else if (item.isQobuz()) command.put("source", "qobuz");
        } catch (org.json.JSONException ignored) {}
        return command;
    }

    /**
     * Download on the controlled device, with its logins and into its download folder. With
     * {@code preview}, it first says what it would skip or likely fail; devices too old for
     * that download straight away.
     */
    void remoteSend(String what, JSONObject command, boolean preview) {
        remoteSend(what, command, preview, false);
    }

    void remoteSend(String what, JSONObject command, boolean preview, boolean qualityAlreadyChosen) {
        String target = ui.devices.target;
        String device = ui.devices.targetName();
        String title = "在「" + device + "」下载" + what;
        DownloadChoice dispatch = (quality, directory) -> {
            if (!onTarget(target)) return;
            try {
                command.put("op", "download");
                if (!qualityAlreadyChosen || !command.has("quality")) {
                    command.put("quality", RemoteTidal.qualityName(quality));
                }
                if (!preview) {
                    remoteQueue(target, device, command);
                    return;
                }
                JSONObject ask = new JSONObject(command.toString()).put("op", "downloads").put("action", "preview");
                ui.toast("正在读取曲目信息");
                ui.devices.query(ask, (result, error) -> {
                    if (ui.isDestroyed() || !onTarget(target)) return;
                    JSONObject summary = result == null ? null : result.optJSONObject("preview");
                    if (!error.isEmpty() || summary == null) {
                        // Older devices cannot preview their download.
                        if (error.contains("无效的下载操作") || error.isEmpty()) remoteQueue(target, device, command);
                        else ui.toast("下载失败 · " + error);
                        return;
                    }
                    AlertDialog.Builder box = new AlertDialog.Builder(ui).setTitle(title)
                            .setMessage(summary.optString("summary")).setNegativeButton("取消", null)
                            .setPositiveButton(summary.optInt("queue") > 0 ? "开始下载" : "检查已下载文件",
                                    (d, b) -> remoteQueue(target, device, command));
                    JSONArray unavailable = summary.optJSONArray("unavailable");
                    int failing = unavailable == null ? 0 : unavailable.length();
                    if (failing > 0 && summary.optInt("queue") > failing) {
                        box.setNeutralButton("跳过可能失败的", (d, b) -> {
                            try { remoteQueue(target, device, new JSONObject(command.toString()).put("skipUnavailable", true)); }
                            catch (org.json.JSONException ignored) {}
                        });
                    }
                    box.show();
                });
            } catch (org.json.JSONException ignored) {}
        };
        if (qualityAlreadyChosen) dispatch.chosen(DownloadTasks.HIGHEST, null);
        else chooseForDownload(title, preview, target, dispatch);
    }

    private String currentTarget() {
        return ui.remoteScreens.remoteDownloads() ? ui.devices.target : null;
    }

    private boolean onTarget(String target) {
        if (java.util.Objects.equals(target, currentTarget())) return true;
        ui.toast("下载设备已切换，请重新选择");
        return false;
    }

    private void remoteQueue(String target, String device, JSONObject command) {
        if (!onTarget(target)) return;
        ui.devices.query(command, (result, error) -> {
            if (ui.isDestroyed()) return;
            if (!error.isEmpty()) {
                ui.toast("下载失败 · " + error);
                return;
            }
            if (target.equals(currentTarget())) remoteDownloadsArrived(result);
            if (result != null && result.optBoolean("expanding")) {
                ui.toast(device + " · 正在后台展开 " + result.optInt("queuedAlbums") + " 张专辑并加入下载队列");
            } else {
                showReceipt(target, device, result.optInt("queued", -1), result.optInt("skipped"), 0);
            }
        });
    }

    private DownloadTasks.Downloaded localMarks;
    boolean localMarksBusy;

    /** Songs this phone finishes downloading get marked on the page shown, without rebuilding it. */
    void refreshLocalMarks() {
        if (localMarksBusy || ui.playback == null || ui.remoteScreens.remoteDownloads()) return;
        PlaybackService playback = ui.playback;
        long localRevision = playback.localRevision;
        localMarksBusy = true;
        ui.worker.submit(() -> {
            ui.downloadTasks.revision();
            DownloadTasks.Downloaded latest = ui.downloadTasks.downloaded(localRevision);
            ui.handler.post(() -> {
                localMarksBusy = false;
                if (ui.isDestroyed() || ui.playback != playback || playback.localRevision != localRevision) return;
                localMarks = latest;
                if (ui.remoteScreens.remoteDownloads() || ui.downloaded == latest) return;
                ui.downloaded = latest;
                for (Runnable update : new ArrayList<>(ui.markUpdates)) update.run();
            });
        });
    }

    void mark(Runnable update) {
        update.run();
        ui.markUpdates.add(update);
    }
    long remoteMarksAt;

    DownloadTasks.Downloaded shownDownloads() {
        if (ui.remoteScreens.remoteDownloads()) return ui.remoteMarks;
        if (localMarks == null) refreshLocalMarks();
        return localMarks;
    }

    /** Fetch the controlled device's saved songs when they may have changed. */
    void syncRemoteMarks() {
        if (!ui.remoteScreens.remoteDownloads() || ui.remoteMarksBusy) return;
        String key = ui.devices.target + ":" + ui.devices.state.filesRevision;
        long now = android.os.SystemClock.elapsedRealtime();
        // Desktop devices report no files revision, so refresh theirs now and then.
        if (key.equals(ui.remoteMarksKey) && (ui.remoteMarks != null && (!ui.devices.state.filesRevision.isEmpty()
                || now - remoteMarksAt < 60_000))) return;
        ui.remoteMarksBusy = true;
        String target = ui.devices.target;
        try {
            ui.devices.query(new JSONObject().put("op", "downloads").put("action", "marks"), (result, error) -> {
                ui.remoteMarksBusy = false;
                remoteMarksAt = android.os.SystemClock.elapsedRealtime();
                ui.remoteMarksKey = key;
                if (!error.isEmpty() || ui.devices == null || !target.equals(ui.devices.target)) return;
                ui.remoteMarks = DownloadTasks.Downloaded.fromJson(result.optJSONObject("marks"));
                ui.downloaded = ui.remoteMarks;
                // Only the marks change, so browsing is not interrupted while the device downloads.
                for (Runnable update : new ArrayList<>(ui.markUpdates)) update.run();
            });
        } catch (org.json.JSONException ignored) {
            ui.remoteMarksBusy = false;
        }
    }

    /** The "group" a remote download list is asked for, by tab (全部, 进行中, 已完成, 失败和取消). */
    private static final String[] REMOTE_GROUPS = {"", "active", "complete", "failed"};

    /** Tab totals the remote device counted over all its downloads, or null from an older device. */
    private int[] remoteCounts() {
        JSONObject list = ui.visibleRemoteDownloads ? ui.remoteDownloadList : null;
        JSONObject c = list == null ? null : list.optJSONObject("groupCounts");
        if (c == null) return null;
        return new int[] {c.optInt("all"), c.optInt("active"), c.optInt("complete"), c.optInt("failed")};
    }

    void remoteDownloadsArrived(JSONObject result) {
        ui.remoteDownloadList = result;
        if (ui.page != Page.DOWNLOADS || ui.isDestroyed() || !ui.visibleRemoteDownloads) return;
        if (result != null && result.has("groupCounts")
                && !REMOTE_GROUPS[downloadFilter].equals(result.optString("group"))) {
            // A reply for another tab (or to an action): fetch this tab's own rows.
            ui.handler.post(this::refreshDownloads);
        }
        if (remoteParallelRow != null) {
            String label = remoteParallelLabel();
            if (!TextUtils.equals(remoteParallelRow.getText(), label)) remoteParallelRow.setText(label);
        }
        if (remoteTargetRow != null) {
            JSONObject settings = result == null ? null : result.optJSONObject("settings");
            JSONArray sources = settings == null ? null : settings.optJSONArray("sources");
            boolean hasSources = sources != null && sources.length() > 0;
            remoteTargetRow.setVisibility(hasSources ? View.VISIBLE : View.GONE);
            if (hasSources) {
                String label = remoteTargetLabel();
                if (!TextUtils.equals(remoteTargetRow.getText(), label)) remoteTargetRow.setText(label);
            }
        }
        showDownloadRows(RemoteTidal.parse(result));
    }

    TextView remoteParallelRow;
    TextView remoteTargetRow;

    String remoteParallelLabel() {
        int parallel = ui.remoteDownloadList == null ? 0 : ui.remoteDownloadList.optInt("parallel");
        return parallel > 0 ? "同时下载 · " + parallel + " 首" : "同时下载";
    }

    String remoteTargetLabel() {
        JSONObject settings = ui.remoteDownloadList == null ? null : ui.remoteDownloadList.optJSONObject("settings");
        if (settings == null) return "远程存储目录";
        String targetId = settings.optString("targetSourceId");
        JSONArray sources = settings.optJSONArray("sources");
        if (sources != null) {
            for (int i = 0; i < sources.length(); i++) {
                JSONObject s = sources.optJSONObject(i);
                if (s != null && targetId.equals(s.optString("id"))) {
                    return "远程存储目录 · " + s.optString("name");
                }
            }
        }
        return "远程存储目录";
    }

    void chooseRemoteTarget() {
        JSONObject settings = ui.remoteDownloadList == null ? null : ui.remoteDownloadList.optJSONObject("settings");
        JSONArray sources = settings == null ? null : settings.optJSONArray("sources");
        if (sources == null || sources.length() == 0) {
            ui.toast("远程设备未提供可选存储源");
            return;
        }
        String currentId = settings.optString("targetSourceId");
        String[] labels = new String[sources.length()];
        String[] ids = new String[sources.length()];
        int current = -1;
        for (int i = 0; i < sources.length(); i++) {
            JSONObject s = sources.optJSONObject(i);
            if (s == null) {
                labels[i] = "";
                ids[i] = "";
                continue;
            }
            ids[i] = s.optString("id");
            String kind = s.optString("kind").toUpperCase(java.util.Locale.ROOT);
            labels[i] = "[" + kind + "] " + s.optString("name");
            if (currentId.equals(ids[i])) current = i;
        }
        ActionSheet.choose(ui, ui.devices.targetName() + " · 切换存储目录", labels, current, choice -> {
            if (choice < 0 || choice >= ids.length || ids[choice].isEmpty()) return;
            try {
                JSONObject save = new JSONObject().put("targetSourceId", ids[choice]);
                ui.devices.query(new JSONObject().put("op", "downloads").put("action", "settings").put("save", save),
                        (result, error) -> {
                            if (!error.isEmpty()) ui.toast(error);
                            else {
                                ui.toast("已切换至 " + labels[choice] + "，排队任务已同步更新");
                                refreshDownloads();
                            }
                        });
            } catch (org.json.JSONException ignored) {}
        });
    }

    private void prioritizeDownload(String id, String batch) {
        if (!ui.visibleRemoteDownloads) {
            int moved = ui.downloadTasks.prioritize(id, batch);
            ui.toast(moved > 0 ? "已置顶 " + moved + " 首" : "没有等待中的下载");
            refreshDownloads();
            return;
        }
        try {
            JSONObject command = new JSONObject().put("op", "downloads").put("action", "prioritize")
                    .put("id", id).put("batch", batch).put("limit", ui.remoteDownloadLimit);
            ui.devices.query(command, (result, error) -> {
                if (!error.isEmpty()) { ui.toast(error); return; }
                int moved = result.optInt("prioritized");
                ui.toast(moved > 0 ? "已置顶 " + moved + " 首" : "没有等待中的下载");
                remoteDownloadsArrived(result);
            });
        } catch (org.json.JSONException ignored) {}
    }

    void remoteDownloadAction(String action, String id) {
        if (!ui.remoteScreens.remoteDownloads()) return;
        try {
            JSONObject command = new JSONObject().put("op", "downloads").put("action", action)
                    .put("limit", ui.remoteDownloadLimit);
            if (id != null) command.put("id", id);
            ui.devices.query(command, (result, error) -> {
                if (!error.isEmpty()) ui.toast(error);
                else remoteDownloadsArrived(result);
            });
        } catch (org.json.JSONException ignored) {}
    }

    /** Selected rows of the controlled device's list, cancelled, retried or removed there at once. */
    void remoteDownloadBatch(DownloadBatch action, List<DownloadTasks.Job> targets) {
        if (!ui.remoteScreens.remoteDownloads()) return;
        String name = action == DownloadBatch.CANCEL ? "cancel" : action == DownloadBatch.RETRY ? "retry" : "remove";
        JSONArray ids = new JSONArray();
        for (DownloadTasks.Job job : targets) {
            ids.put(job.id);
            ui.selectedDownloads.remove(job.id);
        }
        try {
            ui.devices.query(new JSONObject().put("op", "downloads").put("action", name).put("ids", ids)
                    .put("limit", ui.remoteDownloadLimit), (result, error) -> {
                if (!error.isEmpty()) {
                    ui.toast(error);
                    return;
                }
                int skipped = result.optInt("skipped");
                if (skipped > 0) ui.toast(skipped + " 项未处理" + (action == DownloadBatch.RETRY
                        ? "，" + ui.devices.targetName() + " 可能未连接对应音源" : ""));
                remoteDownloadsArrived(result);
            });
        } catch (org.json.JSONException ignored) {}
    }

    void playRemoteDownload(DownloadTasks.Job job) {
        try {
            if (ui.devices.send(new JSONObject().put("op", "tracks").put("ids", new JSONArray().put(job.track))
                    .put("index", 0).put("mode", "play"))) ui.toast("正在 " + ui.devices.targetName() + " 播放：" + job.title);
        } catch (org.json.JSONException ignored) {}
    }

    void chooseRemoteParallel() {
        int max = ui.remoteDownloadList == null ? DownloadTasks.MAX_PARALLEL
                : Math.max(1, ui.remoteDownloadList.optInt("maxParallel", DownloadTasks.MAX_PARALLEL));
        int current = ui.remoteDownloadList == null ? 0 : ui.remoteDownloadList.optInt("parallel");
        String[] choices = new String[max];
        for (int i = 0; i < max; i++) choices[i] = (i + 1) + " 首" + (i == 0 ? "（逐首下载）" : "");
        ActionSheet.choose(ui, ui.devices.targetName() + " · 同时下载", choices, Math.max(-1, current - 1), choice -> {
                    try {
                        ui.devices.query(new JSONObject().put("op", "downloads").put("action", "parallel").put("count", choice + 1),
                                (result, error) -> {
                                    if (!error.isEmpty()) ui.toast(error);
                                    else remoteDownloadsArrived(result);
                                });
                    } catch (org.json.JSONException ignored) {}
                });
    }

    static String qualityKey(String target) {
        return target == null ? "single_download_quality" : "remote_single_download_quality." + target;
    }

    private SharedPreferences preferences() {
        return ui.getSharedPreferences("tidal", Context.MODE_PRIVATE);
    }

    private int savedQuality(String target) {
        int value = preferences().getInt(qualityKey(target), -1);
        return value >= 0 && value < DownloadTasks.QUALITY_NAMES.length ? value : -1;
    }

    private boolean writableDirectory(Uri directory) {
        if (directory == null) return true;
        for (UriPermission grant : ui.getContentResolver().getPersistedUriPermissions()) {
            if (directory.equals(grant.getUri()) && grant.isReadPermission() && grant.isWritePermission()) return true;
        }
        return false;
    }

    private void saveDefault(String target, int quality, Uri directory) {
        SharedPreferences.Editor edit = preferences().edit().putInt(qualityKey(target), quality);
        if (target == null) edit.putString(MusicDownload.DIRECTORY, directory == null ? "" : directory.toString());
        edit.apply();
    }

    static boolean canQuickDownload(boolean batch, int savedQuality, boolean writableDirectory) {
        return !batch && savedQuality >= 0 && savedQuality < DownloadTasks.QUALITY_NAMES.length && writableDirectory;
    }

    private void chooseForDownload(String title, boolean batch, String target, DownloadChoice start) {
        Uri directory = target == null ? MusicDownload.directory(ui) : null;
        int saved = savedQuality(target);
        if (canQuickDownload(batch, saved, writableDirectory(directory))) {
            start.chosen(saved, directory);
            return;
        }
        downloadChoices(title, target, saved < 0 ? DownloadTasks.HIGHEST : saved, directory,
                batch ? "" : "之后下载单曲会沿用此选择，可在下载管理中更改。",
                batch ? "继续" : "保存并下载", (quality, selectedDir) -> {
                    if (!onTarget(target)) return;
                    if (!batch) saveDefault(target, quality, selectedDir);
                    start.chosen(quality, selectedDir);
                });
    }

    private void addDefaults(String target) {
        int saved = savedQuality(target);
        String label = saved < 0 ? "首次下载时选择" : DownloadTasks.QUALITY_NAMES[saved];
        ui.content.addView(ui.menuRow("单曲下载设置 · " + label, target == null ? "更改单曲默认下载音质和目录" : "更改此设备的默认下载音质", () -> {
            if (!onTarget(target)) return;
            downloadChoices("单曲下载设置", target, saved < 0 ? DownloadTasks.HIGHEST : saved,
                    target == null ? MusicDownload.directory(ui) : null, "", "保存", (quality, directory) -> {
                        if (!onTarget(target)) return;
                        saveDefault(target, quality, directory);
                        ui.render();
                    });
        }));
    }

    private java.util.function.Consumer<Uri> directoryPicked;

    void onDirectoryResult(boolean picked, Intent data) {
        java.util.function.Consumer<Uri> resume = directoryPicked;
        directoryPicked = null;
        if (resume == null) return;
        Uri chosen = null;
        if (picked && data != null && data.getData() != null) {
            try {
                int mask = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                if ((data.getFlags() & mask) != mask) throw new SecurityException();
                android.provider.DocumentsContract.getTreeDocumentId(data.getData());
                ui.getContentResolver().takePersistableUriPermission(data.getData(), mask);
                chosen = data.getData();
            } catch (SecurityException | IllegalArgumentException error) {
                ui.toast("无法保存此目录的读写权限");
            }
        }
        resume.accept(chosen);
    }

    private void downloadChoices(String title, String target, int quality, Uri directory, String hint,
                                 String confirm, DownloadChoice callback) {
        boolean local = target == null;
        boolean writable = writableDirectory(directory);
        LinearLayout dialogContent = ui.column();
        dialogContent.setPadding(ui.dp(22), ui.dp(5), ui.dp(22), ui.dp(8));
        dialogContent.addView(ui.text("保存位置", 14, INK, true));
        String location = local ? "系统下载目录" : "「" + ui.devices.targetName() + "」的下载目录";
        if (directory != null) location = writable ? android.provider.DocumentsContract.getTreeDocumentId(directory)
                : "目录读写权限已失效，请重新选择目录或使用系统下载目录。";
        dialogContent.addView(ui.text(location, 14, MUTED, false));
        android.widget.Spinner selector = new android.widget.Spinner(ui);
        android.widget.ArrayAdapter<String> options = new android.widget.ArrayAdapter<>(ui,
                android.R.layout.simple_spinner_dropdown_item, DownloadTasks.QUALITY_NAMES);
        selector.setAdapter(options);
        selector.setSelection(quality);
        dialogContent.addView(ui.text("下载音质", 14, INK, true));
        dialogContent.addView(selector, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        if (!hint.isEmpty()) dialogContent.addView(ui.text(hint, 13, MUTED, false));
        AlertDialog.Builder builder = new AlertDialog.Builder(ui).setTitle(title).setView(dialogContent)
                .setNegativeButton("取消", null)
                .setPositiveButton(confirm, (dialog, button) -> callback.chosen(selector.getSelectedItemPosition(), directory));
        if (local) {
            builder.setNeutralButton("更改目录", (dialog, button) -> {
                int selected = selector.getSelectedItemPosition();
                directoryPicked = picked -> {
                    if (onTarget(target)) downloadChoices(title, target, selected, picked == null ? directory : picked, hint, confirm, callback);
                };
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                if (directory != null && android.os.Build.VERSION.SDK_INT >= 26) {
                    picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, directory);
                }
                ui.startActivityForResult(picker, MainActivity.JOB_DOWNLOAD_DIRECTORY);
            });
        }
        AlertDialog dialog = builder.create();
        if (local && directory != null) {
            dialogContent.addView(ui.secondary("使用系统下载目录", () -> {
                dialog.dismiss();
                downloadChoices(title, target, selector.getSelectedItemPosition(), null, hint, confirm, callback);
            }));
        }
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(writable);
    }

    static String receiptMessage(int queued, int skipped, int missing) {
        List<String> parts = new ArrayList<>();
        if (queued < 0) parts.add("已加入下载");
        if (queued > 0) parts.add("已加入下载 " + queued + " 首");
        if (skipped > 0) parts.add(skipped + " 首已下载或在队列中");
        if (missing > 0) parts.add(missing + " 首未加入，请连接对应音源");
        return parts.isEmpty() ? "没有新下载" : String.join("，", parts);
    }

    private LinearLayout receipt;

    private void showReceipt(String target, String device, int queued, int skipped, int missing) {
        if (ui.isDestroyed()) return;
        if (receipt != null) ui.root.removeView(receipt);
        LinearLayout bar = ui.row();
        receipt = bar;
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(ui.shape(RAISED, 12));
        bar.setPadding(ui.dp(12), 0, ui.dp(4), 0);
        TextView text = ui.text(device + " · " + receiptMessage(queued, skipped, missing), 14, INK, true);
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bar.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(ui.action("查看下载", "查看" + device + "的下载", () -> {
            if (!java.util.Objects.equals(target, currentTarget())) {
                ui.toast("请先切回「" + device + "」查看这次下载");
                return;
            }
            ui.root.removeView(bar);
            receipt = null;
            if (ui.page == Page.DOWNLOADS) refreshDownloads();
            else ui.open(Page.DOWNLOADS);
        }));
        attachReceipt();
        int timeout = 7000;
        android.view.accessibility.AccessibilityManager accessibility =
                (android.view.accessibility.AccessibilityManager) ui.getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (accessibility != null && android.os.Build.VERSION.SDK_INT >= 29) {
            timeout = accessibility.getRecommendedTimeoutMillis(timeout, android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT
                    | android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS);
        }
        ui.handler.postDelayed(() -> {
            if (receipt != bar) return;
            ui.root.removeView(bar);
            receipt = null;
        }, timeout);
    }

    void attachReceipt() {
        if (receipt == null || receipt.getParent() != null) return;
        int stage = ui.listStage == null ? -1 : ui.root.indexOfChild(ui.listStage);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.setMargins(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
        ui.root.addView(receipt, stage < 0 ? -1 : stage + 1, layout);
    }

    void offlinePage() {
        if (ui.offlineAlbum != null) {
            DownloadTasks.OfflineAlbum album = ui.offlineAlbum;
            ui.content.addView(ui.primary("播放全部", () -> {
                if (ui.playback == null) return;
                ui.catalogueScreens.playList(album.tracks, 0, false);
                ui.open(Page.PLAYER);
            }));
            for (int i = 0; i < album.tracks.size(); i++) {
                int index = i;
                TidalClient.Track track = album.tracks.get(i);
                ui.content.addView(ui.entry(track.title, track.artist, "", () -> playOffline(album.tracks, index)));
            }
            return;
        }
        LinearLayout destination = ui.content;
        destination.addView(ui.text("正在读取已下载音乐…", 14, MUTED, false));
        ui.worker.submit(() -> {
            List<DownloadTasks.OfflineAlbum> albums = ui.downloadTasks.offlineAlbums();
            ui.handler.post(() -> {
                if (ui.isDestroyed() || ui.page != Page.OFFLINE || ui.content != destination || ui.offlineAlbum != null) return;
                destination.removeAllViews();
                if (albums.isEmpty()) {
                    ui.panel(destination, "暂无已下载音乐", "完成下载后，可以在这里离线播放。");
                    return;
                }
                for (DownloadTasks.OfflineAlbum album : albums) {
                    destination.addView(ui.entry(album.title, album.source + " · " + album.tracks.size() + " 首", "", () -> {
                        ui.offlineAlbum = album;
                        ui.render();
                    }));
                }
            });
        });
    }

    void playOffline(List<TidalClient.Track> tracks, int index) {
        if (ui.playback == null) return;
        ui.catalogueScreens.playTrackInList(tracks, index);
        ui.open(Page.PLAYER);
    }

    DownloadTasks.Resolve downloadResolver(String source) {
        if (ui.playback == null) return null;
        if ("网易云".equals(source)) return DownloadTasks.netease(ui.playback.netease());
        if ("Qobuz".equals(source)) return DownloadTasks.qobuz(ui.playback.qobuz());
        TidalClient tidal = ui.playback.tidal();
        return tidal == null ? null : DownloadTasks.tidal(tidal);
    }

    void downloadsPage() {
        // A remote controller drops pending callbacks on disconnect. A new page
        // must not wait on such a callback or reuse another target's rate sample.
        downloadPageGeneration++;
        downloadRefreshPending = false;
        lastBytes.clear();
        lastSampleAt = 0;
        speed = 0;
        ui.visibleRemoteDownloads = ui.remoteScreens.remoteDownloads();
        remoteParallelRow = null;
        remoteTargetRow = null;
        if (ui.visibleRemoteDownloads) {
            TextView where = ui.text("正在查看「" + ui.devices.targetName() + "」上的下载，文件保存在该设备", 13, ACCENT, true);
            where.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8));
            ui.content.addView(where);
            addDefaults(ui.devices.target);
            Button row = ui.menuRow(remoteParallelLabel(), "设置该设备同时下载的歌曲数", this::chooseRemoteParallel);
            ui.content.addView(row);
            remoteParallelRow = row;
            Button targetRow = ui.menuRow(remoteTargetLabel(), "切换该服务器的下载落盘存储源", this::chooseRemoteTarget);
            JSONObject initSettings = ui.remoteDownloadList == null ? null : ui.remoteDownloadList.optJSONObject("settings");
            JSONArray initSources = initSettings == null ? null : initSettings.optJSONArray("sources");
            targetRow.setVisibility(initSources != null && initSources.length() > 0 ? View.VISIBLE : View.GONE);
            ui.content.addView(targetRow);
            remoteTargetRow = targetRow;
            downloadRows = ui.column();
            ui.content.addView(downloadRows);
            downloadSignature = null;
            if (ui.remoteDownloadList != null) showDownloadRows(RemoteTidal.parse(ui.remoteDownloadList));
            refreshDownloads();
            return;
        }
        if (ServerDownloadPanel.available(ui)) {
            ui.content.addView(ui.menuRow(ServerProfiles.label(ui) + " 服务器入库", "查看服务器下载、写入和索引进度",
                    () -> new QueuePanel(ui).show(true)));
        }
        if (MediaServerClient.isCloudAuthorized(ui)) {
            ui.content.addView(ui.menuRow("手机离线队列", "查看进度、失败原因和已下载歌曲",
                    () -> MediaServerClient.showOfflineCacheManager(ui)));
        }
        addDefaults(null);
        ui.forYou.downloadRecommendations();
        ui.content.addView(ui.menuRow("同时下载 · " + ui.downloadTasks.parallel() + " 首", "设置同时下载的歌曲数",
                this::chooseParallelDownloads));
        downloadRows = ui.column();
        ui.content.addView(downloadRows);
        downloadSignature = null;
        refreshDownloads();
    }

    /** How many songs download at the same time (1–5). */
    void chooseParallelDownloads() {
        String[] choices = new String[DownloadTasks.MAX_PARALLEL];
        for (int i = 0; i < choices.length; i++) {
            choices[i] = (i + 1) + " 首" + (i == 0 ? "（逐首下载）" : i == 2 ? "（推荐）" : "");
        }
        ActionSheet.choose(ui, "同时下载", choices, ui.downloadTasks.parallel() - 1, choice -> {
                    ui.downloadTasks.setParallel(choice + 1);
                    ui.toast("同时下载 " + (choice + 1) + " 首，正在下载的歌曲不受影响");
                    ui.render();
                });
    }

    void refreshDownloads() {
        if (downloadRefreshPending || ui.page != Page.DOWNLOADS) return;
        int generation = downloadPageGeneration;
        if (ui.visibleRemoteDownloads) {
            if (!ui.remoteScreens.remoteDownloads()) return;
            downloadRefreshPending = true;
            try {
                ui.devices.query(new JSONObject().put("op", "downloads").put("action", "list")
                        .put("limit", ui.remoteDownloadLimit).put("group", REMOTE_GROUPS[downloadFilter]), (result, error) -> {
                    if (generation != downloadPageGeneration) return;
                    downloadRefreshPending = false;
                    if (error.isEmpty()) remoteDownloadsArrived(result);
                });
            } catch (org.json.JSONException ignored) {
                downloadRefreshPending = false;
            }
            return;
        }
        downloadRefreshPending = true;
        ui.worker.submit(() -> {
            List<DownloadTasks.Job> jobs = ui.downloadTasks.snapshot();
            ui.handler.post(() -> {
                if (generation != downloadPageGeneration) return;
                downloadRefreshPending = false;
                if (ui.page == Page.DOWNLOADS && !ui.isDestroyed()) showDownloadRows(jobs);
            });
        });
    }

    /** Views a refresh updates in place, so progress ticks do not rebuild (and jump) the list. */
    private static final class RowViews {
        final DownloadTasks.Job job;
        TextView status;
        android.widget.ProgressBar bar;
        TextView bytes;

        RowViews(DownloadTasks.Job job) { this.job = job; }
    }

    private final java.util.Map<String, RowViews> rowViews = new java.util.HashMap<>();
    private TextView overviewLine;
    /** Network bytes only. The audio file write starts its own byte counter. */
    private final java.util.Map<String, Long> lastBytes = new java.util.HashMap<>();
    private long lastSampleAt;
    private double speed;

    /** Bytes per second over all downloading songs, smoothed over the last refreshes. */
    private void sampleSpeed(List<DownloadTasks.Job> jobs) {
        long now = android.os.SystemClock.elapsedRealtime();
        // Rebuilds from taps (tabs, expand) come between the timed refreshes: too close to measure.
        if (lastSampleAt > 0 && now - lastSampleAt < 500) return;
        long delta = 0;
        boolean transferring = false;
        java.util.Map<String, Long> seen = new java.util.HashMap<>();
        for (DownloadTasks.Job job : jobs) {
            if (!downloading(job)) continue;
            transferring = true;
            Long before = lastBytes.get(job.id);
            if (before != null && job.bytes > before) delta += job.bytes - before;
            seen.put(job.id, job.bytes);
        }
        lastBytes.clear();
        lastBytes.putAll(seen);
        if (!transferring) {
            speed = 0;
        } else if (lastSampleAt > 0 && now > lastSampleAt) {
            double instant = delta * 1000.0 / (now - lastSampleAt);
            speed = speed <= 0 ? instant : speed * 0.7 + instant * 0.3;
        }
        lastSampleAt = now;
    }

    private boolean remoteQueuePaused() {
        return ui.visibleRemoteDownloads && ui.remoteDownloadList != null && ui.remoteDownloadList.optBoolean("paused");
    }

    /** Keep network estimates independent of file writes and database work. */
    String overviewText(List<DownloadTasks.Job> jobs) {
        boolean qPaused = remoteQueuePaused();
        int running = 0, queued = 0, paused = 0, sized = 0;
        long bytes = 0, total = 0;
        for (DownloadTasks.Job job : jobs) {
            if (DownloadTasks.paused(job)) paused++;
            else if (job.state == DownloadTasks.State.TRANSFERRING || job.state == DownloadTasks.State.WAITING) running++;
            else if (job.active()) queued++;
            if (downloading(job) && job.total > 0) {
                bytes += Math.max(0, job.bytes);
                total += job.total;
                sized++;
            }
        }
        int[] remote = remoteCounts();
        if (remote != null) {
            // The list may hold only one tab, or be capped: count from the remote device's totals.
            running = Math.max(running, Math.min(remote[1] - paused, ui.remoteDownloadList.optInt("transferring")));
            queued = Math.max(queued, remote[1] - running - paused);
        }
        DownloadProgress.Rates rates = DownloadProgress.rates(ui.visibleRemoteDownloads ? ui.remoteDownloadList : null, jobs, (long) speed);
        long downloadBps = rates.download, writeBps = rates.write;
        StringBuilder text = new StringBuilder();
        if (qPaused) {
            text.append("⏸ 队列已暂停 · 剩余 ").append(running + queued + paused).append(" 首");
        } else {
            if (running > 0) text.append("正在处理 ").append(running).append(" 首");
            if (queued > 0) text.append(text.length() > 0 ? " · " : "").append("排队 ").append(queued).append(" 首");
            if (paused > 0) text.append(text.length() > 0 ? " · " : "").append("已暂停 ").append(paused).append(" 首");
        }
        if (sized > 0 || downloadBps > 0) {
            text.append("\n下载 ");
            if (sized > 0) text.append(size(bytes)).append(" / ").append(size(total));
            if (downloadBps > 0) text.append(sized > 0 ? " · " : "").append(size(downloadBps)).append("/s");
            if (sized > 0 && downloadBps > 1024 && writeBps == 0) {
                double left = Math.max(0, total - bytes) + (double) total / sized * queued;
                long minutes = Math.round(left / downloadBps / 60);
                text.append(" · 约还需 ").append(minutes < 1 ? "不到 1 分钟" : minutes < 60 ? minutes + " 分钟"
                        : minutes / 60 + " 小时 " + minutes % 60 + " 分钟");
            }
        }
        if (writeBps > 0) text.append(sized > 0 || downloadBps > 0 ? " · " : "\n").append("写入 ").append(size(writeBps)).append("/s");
        return text.toString();
    }

    private String size(long bytes) {
        return android.text.format.Formatter.formatShortFileSize(ui, Math.max(0, bytes));
    }

    /** Running, waiting and paused downloads at the top, with 「全部暂停」 and 「全部继续」. */
    private void overview(List<DownloadTasks.Job> jobs) {
        overviewLine = null;
        boolean qPaused = remoteQueuePaused();
        int active = 0, paused = 0;
        for (DownloadTasks.Job job : jobs) {
            if (DownloadTasks.paused(job)) paused++;
            else if (job.active()) active++;
        }
        if (active == 0 && paused == 0 && !qPaused) return;
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(10));
        box.setBackground(ui.shape(SURFACE, 14));
        overviewLine = ui.text(overviewText(jobs), 14, INK, true);
        overviewLine.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
        box.addView(overviewLine);
        LinearLayout actions = ui.row();
        actions.setPadding(0, ui.dp(6), 0, 0);
        if (!qPaused && active > 0) actions.addView(ui.action("全部暂停", "暂停所有未完成的下载", this::pauseAll));
        if (qPaused || paused > 0) {
            int resumeCount = qPaused ? (active + paused) : paused;
            actions.addView(ui.action("全部继续" + (resumeCount > 0 ? " · " + resumeCount + " 首" : ""), "继续已暂停的下载", this::resumeAll));
        }
        box.addView(actions);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(10);
        downloadRows.addView(box, params);
    }

    void pauseAll() {
        if (ui.visibleRemoteDownloads) {
            remoteAll("pause-all");
            return;
        }
        ui.worker.submit(() -> {
            int paused = ui.downloadTasks.pauseAll();
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                ui.toast("已暂停 " + paused + " 首");
                refreshDownloads();
            });
        });
    }

    void resumeAll() {
        if (ui.visibleRemoteDownloads) {
            remoteAll("resume-all");
            return;
        }
        if (PureLocal.on(ui)) {
            ui.toast("纯本地模式下不下载，关闭后会自动继续");
            return;
        }
        DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
        DownloadTasks.Resolve netease = downloadResolver("网易云");
        ui.worker.submit(() -> {
            int resumed = ui.downloadTasks.resumeAll(source -> "网易云".equals(source) ? netease : "Qobuz".equals(source) ? downloadResolver("Qobuz") : tidal);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                ui.toast(resumed > 0 ? "已继续 " + resumed + " 首" : "没有可以继续的下载，请先连接对应音源");
                refreshDownloads();
            });
        });
    }

    private void remoteAll(String action) {
        if (!ui.remoteScreens.remoteDownloads()) return;
        try {
            ui.devices.query(new JSONObject().put("op", "downloads").put("action", action)
                    .put("limit", ui.remoteDownloadLimit), (result, error) -> {
                if (error.contains("无效的下载操作")) ui.toast("「" + ui.devices.targetName() + "」的版本较旧，请先更新");
                else if (!error.isEmpty()) ui.toast(error);
                else remoteDownloadsArrived(result);
            });
        } catch (org.json.JSONException ignored) {}
    }

    /** Progress of the rows on screen, without rebuilding them. */
    private void updateInPlace(List<DownloadTasks.Job> jobs) {
        if (overviewLine != null) {
            String text = overviewText(jobs);
            if (!TextUtils.equals(overviewLine.getText(), text)) overviewLine.setText(text);
        }
        for (DownloadTasks.Job job : jobs) {
            RowViews views = rowViews.get(job.id);
            if (views == null) continue;
            String status = downloadStatus(job);
            if (views.status != null && !TextUtils.equals(views.status.getText(), status)) views.status.setText(status);
            if (views.bar != null) {
                updateProgressBar(views.bar, job);
            }
            if (views.bytes != null) {
                String bytes = downloadProgress(job);
                if (!TextUtils.equals(views.bytes.getText(), bytes)) views.bytes.setText(bytes);
                views.bytes.setVisibility(bytes.isEmpty() ? View.GONE : View.VISIBLE);
            }
        }
    }

    /** 1 进行中 (and paused), 2 已完成, 3 失败和取消. */
    int downloadGroup(DownloadTasks.Job job) {
        return DownloadTasks.group(job);
    }

    /** An album's downloads, or one song on its own, placed in a section of the list. */
    private static final class Unit {
        final List<DownloadTasks.Job> jobs = new ArrayList<>();
        final boolean album;
        int section;
        boolean running;
        long priority;
        long sortKey;

        Unit(boolean album) { this.album = album; }
    }

    void showDownloadRows(List<DownloadTasks.Job> jobs) {
        sampleSpeed(jobs);
        List<DownloadTasks.Job> visible = new ArrayList<>();
        java.util.Set<String> visibleIds = new java.util.HashSet<>();
        for (DownloadTasks.Job job : jobs) {
            if (downloadFilter == 0 || downloadGroup(job) == downloadFilter) {
                visible.add(job);
                visibleIds.add(job.id);
            }
        }
        ui.selectedDownloads.retainAll(visibleIds);
        // Only what changes the layout: progress and speed are updated in place (updateInPlace).
        StringBuilder signature = new StringBuilder().append(expandedDownloads).append(':').append(downloadFilter)
                .append(':').append(ui.selectingDownloads).append(':').append(ui.selectedDownloads)
                .append(':').append(remoteQueuePaused())
                .append(':').append(ui.visibleRemoteDownloads && ui.remoteDownloadList != null ? ui.remoteDownloadList.optInt("total") : 0)
                .append(':').append(java.util.Arrays.toString(remoteCounts()));
        for (DownloadTasks.Job job : jobs) {
            signature.append('|').append(job.id).append(':').append(job.state).append(':').append(job.stage).append(':').append(job.error)
                    .append(':').append(job.resolution).append(':').append(job.priority).append(':').append(albumChecks.size());
        }
        if (signature.toString().equals(downloadSignature)) {
            updateInPlace(jobs);
            return;
        }
        downloadSignature = signature.toString();
        int scroll = ui.listScroll == null ? 0 : ui.listScroll.getScrollY();
        downloadRows.removeAllViews();
        rowViews.clear();

        overview(jobs);
        int[] counts = new int[4];
        counts[0] = jobs.size();
        for (DownloadTasks.Job job : jobs) counts[downloadGroup(job)]++;
        int[] remote = remoteCounts();
        if (remote != null) counts = remote;
        String[] labels = {"全部", "进行中", "已完成", "失败和取消"};
        LinearLayout filter = ui.row();
        filter.setPadding(0, ui.dp(2), 0, ui.dp(12));
        downloadRows.addView(filter);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            TextView tab = ui.text(labels[i] + "\n" + counts[i], 13, i == downloadFilter ? BG : MUTED, true);
            tab.setGravity(Gravity.CENTER);
            tab.setSelected(i == downloadFilter);
            tab.setBackground(ui.shape(i == downloadFilter ? ACCENT : SURFACE, 10));
            tab.setContentDescription(labels[i] + " " + counts[i] + " 项");
            tab.setFocusable(true);
            tab.setOnClickListener(view -> {
                if (downloadFilter != index) ui.selectedDownloads.clear();
                downloadFilter = index;
                showDownloadRows(jobs);
                refreshDownloads();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(54), 1);
            if (i > 0) params.leftMargin = ui.dp(5);
            filter.addView(tab, params);
        }

        if (!visible.isEmpty() || ui.selectingDownloads) showDownloadSelection(jobs, visible);
        if (counts[downloadFilter] == 0) {
            ui.panel(downloadRows, downloadFilter == 0 ? "暂无下载任务" : "暂无" + labels[downloadFilter] + "任务",
                    downloadFilter == 0 ? "下载歌曲或专辑后，可在这里查看进度。" : "");
        } else if (ui.selectingDownloads) {
            // Multi-select: every song on its own, by section.
            for (int group : new int[] {1, 3, 2}) {
                if (downloadFilter != 0 && downloadFilter != group) continue;
                List<DownloadTasks.Job> rows = new ArrayList<>();
                for (DownloadTasks.Job job : visible) if (downloadGroup(job) == group) rows.add(job);
                if (rows.isEmpty()) continue;
                heading(labels[group]);
                for (DownloadTasks.Job job : rows) downloadRow(job, jobs);
            }
        } else if (downloadFilter == 3) {
            failuresByReason(visible, jobs);
        } else {
            showSections(jobs, labels);
        }
        int total = ui.visibleRemoteDownloads && ui.remoteDownloadList != null
                ? ui.remoteDownloadList.optInt("matched", ui.remoteDownloadList.optInt("total", jobs.size())) : 0;
        if (total > jobs.size() && ui.remoteDownloadLimit < RemoteTidal.MAX_LIST) {
            downloadRows.addView(ui.menuRow("显示更多", "已显示最近 " + jobs.size() + " 项，共 " + total + " 项", () -> {
                ui.remoteDownloadLimit = Math.min(RemoteTidal.MAX_LIST, ui.remoteDownloadLimit + 300);
                ui.downloadNextRefresh = 0;
                refreshDownloads();
            }));
        } else if (total > jobs.size()) {
            downloadRows.addView(ui.text("仅显示最近 " + jobs.size() + " 项，共 " + total + " 项", 13, MUTED, false));
        }
        if (ui.listScroll != null && scroll > 0) {
            ScrollKeeper.keep(ui.listScroll, scroll);
        }
    }

    /** Keeps the list where it was after a rebuild, once the new rows have been laid out. */
    private static final class ScrollKeeper {
        static void keep(android.widget.ScrollView view, int y) {
            view.scrollTo(0, y);
            view.post(() -> view.scrollTo(0, y));
        }
    }

    private void heading(String text) {
        TextView heading = ui.text(text, 15, INK, true);
        heading.setPadding(ui.dp(2), ui.dp(8), 0, ui.dp(8));
        downloadRows.addView(heading);
    }

    /**
     * Albums and single songs in three sections: running (queue order), with failures (latest
     * first), then completed (latest finished first). Tabs 进行中 and 已完成 show their section only.
     */
    private void showSections(List<DownloadTasks.Job> jobs, String[] labels) {
        java.util.Map<String, Unit> units = new java.util.LinkedHashMap<>();
        // The list comes newest first: walk it backwards so units keep the order songs were added.
        for (int i = jobs.size() - 1; i >= 0; i--) {
            DownloadTasks.Job job = jobs.get(i);
            String key = job.batch.isEmpty() ? "j:" + job.id : "b:" + job.batch;
            Unit unit = units.get(key);
            if (unit == null) units.put(key, unit = new Unit(!job.batch.isEmpty()));
            unit.jobs.add(job);
        }
        List<Unit> ordered = new ArrayList<>();
        int position = 0;
        for (Unit unit : units.values()) {
            boolean running = false, failed = false;
            long finished = 0;
            for (DownloadTasks.Job job : unit.jobs) {
                int group = downloadGroup(job);
                running |= group == 1;
                unit.running |= job.running();
                if (job.state == DownloadTasks.State.QUEUED) unit.priority = Math.max(unit.priority, job.priority);
                failed |= group == 3;
                finished = Math.max(finished, job.finished);
            }
            unit.section = running ? 1 : failed ? 3 : 2;
            unit.sortKey = running ? position : -finished;
            position++;
            if (downloadFilter == 0 || unit.section == downloadFilter) ordered.add(unit);
        }
        ordered.sort(java.util.Comparator.<Unit, Boolean>comparing(unit -> unit.running).reversed()
                .thenComparing(java.util.Comparator.comparingLong((Unit unit) -> unit.priority).reversed())
                .thenComparingLong(unit -> unit.sortKey));
        for (int section : new int[] {1, 3, 2}) {
            boolean headed = false;
            for (Unit unit : ordered) {
                if (unit.section != section) continue;
                if (!headed && downloadFilter == 0) heading(labels[section]);
                headed = true;
                if (unit.album) downloadAlbum(unit.jobs, unit.jobs, jobs);
                else downloadRow(unit.jobs.get(0), jobs);
            }
        }
    }

    /** Rows shown per failure reason before 「展开全部」. */
    private static final int REASON_ROWS = 5;

    /**
     * The 「失败和取消」 tab by reason, each with the fix for all its songs at once: lower quality,
     * the other source, or retry; cancelled ones can be retried or cleared.
     */
    private void failuresByReason(List<DownloadTasks.Job> visible, List<DownloadTasks.Job> jobs) {
        java.util.Map<DownloadTasks.Failure, List<DownloadTasks.Job>> failed = new java.util.EnumMap<>(DownloadTasks.Failure.class);
        List<DownloadTasks.Job> cancelled = new ArrayList<>();
        for (DownloadTasks.Job job : visible) {
            if (job.state == DownloadTasks.State.CANCELLED) {
                cancelled.add(job);
                continue;
            }
            DownloadTasks.Failure kind = DownloadTasks.failure(job.error);
            List<DownloadTasks.Job> list = failed.get(kind);
            if (list == null) failed.put(kind, list = new ArrayList<>());
            list.add(job);
        }
        for (java.util.Map.Entry<DownloadTasks.Failure, List<DownloadTasks.Job>> entry : failed.entrySet()) {
            DownloadTasks.Failure kind = entry.getKey();
            List<DownloadTasks.Job> list = entry.getValue();
            LinearLayout box = ui.panel(downloadRows, kind.label + " · " + list.size() + " 首", reasonHint(kind));
            LinearLayout actions = ui.row();
            List<DownloadTasks.Job> lowerable = new ArrayList<>();
            for (DownloadTasks.Job job : list) if (DownloadTasks.lowerQuality(job.quality) >= 0) lowerable.add(job);
            if (kind == DownloadTasks.Failure.QUALITY && !lowerable.isEmpty()) {
                actions.addView(ui.action("全部降低音质重试", "用较低音质重试这 " + lowerable.size() + " 首", () -> retryLower(lowerable)));
            }
            if (kind == DownloadTasks.Failure.MEMBER || kind == DownloadTasks.Failure.UNAVAILABLE) {
                actions.addView(ui.action("全部改用其他音源", "在另一音源查找这 " + list.size() + " 首", () -> fallback(list)));
            }
            actions.addView(ui.action("全部重试", "重试这 " + list.size() + " 首", () -> runDownloadBatch(DownloadBatch.RETRY, list)));
            actions.addView(ui.action("移除记录", "移除这 " + list.size() + " 条下载记录", () -> runDownloadBatch(DownloadBatch.REMOVE, list)));
            box.addView(scrollRow(actions));
            reasonRows("reason:" + kind.name(), list, jobs);
        }
        if (!cancelled.isEmpty()) {
            LinearLayout box = ui.panel(downloadRows, "已取消 · " + cancelled.size() + " 首", "取消会保留下载记录，可稍后点「重新下载」。");
            LinearLayout actions = ui.row();
            actions.addView(ui.action("全部重试", "重新下载这 " + cancelled.size() + " 首",
                    () -> runDownloadBatch(DownloadBatch.RETRY, cancelled)));
            actions.addView(ui.action("移除记录", "移除这 " + cancelled.size() + " 条下载记录",
                    () -> runDownloadBatch(DownloadBatch.REMOVE, cancelled)));
            box.addView(scrollRow(actions));
            reasonRows("reason:CANCELLED", cancelled, jobs);
        }
    }

    private void reasonRows(String key, List<DownloadTasks.Job> list, List<DownloadTasks.Job> jobs) {
        boolean expanded = expandedDownloads.contains(key);
        int shown = expanded ? list.size() : Math.min(REASON_ROWS, list.size());
        for (int i = 0; i < shown; i++) downloadRow(list.get(i), jobs);
        if (list.size() > REASON_ROWS) {
            downloadRows.addView(ui.menuRow(expanded ? "收起" : "展开全部 " + list.size() + " 首",
                    expanded ? "收起列表" : "显示全部歌曲", () -> {
                        if (!expandedDownloads.remove(key)) expandedDownloads.add(key);
                        showDownloadRows(jobs);
                    }));
        }
    }

    /** A row of buttons that scrolls sideways when it does not fit. */
    private View scrollRow(LinearLayout row) {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(ui);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(row);
        return scroll;
    }

    static String reasonHint(DownloadTasks.Failure kind) {
        switch (kind) {
            case QUALITY: return "所选音质没有可用音源，可降低一档音质重试。";
            case MEMBER: return "需要会员、购买或账号权限，可改用另一个音源下载。";
            case UNAVAILABLE: return "无版权、已下架或本地区不可用，可改用另一个音源下载。";
            default: return "多为网络或服务暂时问题，通常重试即可。";
        }
    }

    void downloadAlbum(List<DownloadTasks.Job> album, List<DownloadTasks.Job> matches,
                               List<DownloadTasks.Job> jobs) {
        DownloadTasks.Job first = album.get(0);
        int completed = 0;
        List<DownloadTasks.Job> failed = new ArrayList<>();
        for (DownloadTasks.Job job : album) {
            if (job.state == DownloadTasks.State.COMPLETE) completed++;
            if (job.state == DownloadTasks.State.FAILED) failed.add(job);
        }
        boolean expanded = expandedDownloads.contains(first.batch);
        int active = 0;
        for (DownloadTasks.Job job : album) if (job.active()) active++;
        String detail = "已完成 " + completed + "/" + album.size() + " 首";
        if (active > 0) detail += " · 进行中 " + active;
        if (!failed.isEmpty()) detail += " · " + failureSummary(failed);
        String checked = active == 0 ? albumCheckLine(first.batch, completed, failed.size()) : null;
        if (checked != null) detail += "\n" + checked;
        LinearLayout section = ui.panel(downloadRows, first.albumTitle, detail);
        android.widget.ProgressBar progress = new android.widget.ProgressBar(ui, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(album.size());
        progress.setProgress(completed);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        section.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(6)));
        LinearLayout actions = ui.row();
        actions.addView(ui.action(expanded ? "收起" : "展开", (expanded ? "收起 " : "展开 ") + first.albumTitle, () -> {
            if (!expandedDownloads.remove(first.batch)) expandedDownloads.add(first.batch);
            showDownloadRows(jobs);
        }));
        if (album.stream().anyMatch(job -> job.state == DownloadTasks.State.QUEUED)) {
            actions.addView(ui.action("专辑置顶", "优先下载 " + first.albumTitle, () -> prioritizeDownload("", first.batch)));
        }
        if (!failed.isEmpty()) actions.addView(ui.action("只重试失败项", "重试 " + first.albumTitle + " 的失败下载", () -> {
            if (ui.visibleRemoteDownloads) {
                remoteIds("retry", failed);
                return;
            }
            DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
            DownloadTasks.Resolve netease = downloadResolver("网易云");
            ui.worker.submit(() -> {
                int skipped = 0;
                for (DownloadTasks.Job job : failed) {
                    DownloadTasks.Resolve resolve = "网易云".equals(job.source) ? netease : "Qobuz".equals(job.source) ? downloadResolver("Qobuz") : tidal;
                    if (resolve == null) skipped++;
                    else ui.downloadTasks.retry(job.id, job.directory, resolve);
                }
                int missing = skipped;
                ui.handler.post(() -> {
                    if (ui.isDestroyed()) return;
                    if (missing > 0) ui.toast(missing + " 首未重试：请先连接对应音源");
                    refreshDownloads();
                });
            });
        }));
        List<DownloadTasks.Job> lowerable = new ArrayList<>();
        List<DownloadTasks.Job> elsewhere = new ArrayList<>();
        for (DownloadTasks.Job job : failed) {
            DownloadTasks.Failure kind = DownloadTasks.failure(job.error);
            if (kind == DownloadTasks.Failure.QUALITY && DownloadTasks.lowerQuality(job.quality) >= 0) lowerable.add(job);
            if (kind == DownloadTasks.Failure.MEMBER || kind == DownloadTasks.Failure.UNAVAILABLE) elsewhere.add(job);
        }
        if (!lowerable.isEmpty()) actions.addView(ui.action("降低音质重试 " + lowerable.size() + " 首",
                "用较低音质重试 " + first.albumTitle + " 中音质不满足的歌曲", () -> retryLower(lowerable)));
        if (!elsewhere.isEmpty()) actions.addView(ui.action("改用其他音源 " + elsewhere.size() + " 首",
                "在另一音源查找 " + first.albumTitle + " 中无法下载的歌曲", () -> fallback(elsewhere)));
        if (active == 0) actions.addView(ui.action("检查", "检查 " + first.albumTitle + " 是否完整", () -> checkAlbum(first.batch, first.albumTitle)));
        section.addView(scrollRow(actions));
        List<DownloadTasks.Job> visible = new ArrayList<>(matches);
        visible.sort(java.util.Comparator.<DownloadTasks.Job, Boolean>comparing(DownloadTasks.Job::running).reversed()
                .thenComparing(java.util.Comparator.comparingLong((DownloadTasks.Job job) ->
                        job.state == DownloadTasks.State.QUEUED ? job.priority : 0L).reversed())
                .thenComparingInt(job -> job.order));
        for (DownloadTasks.Job job : visible) {
            if (expanded || job.running()) downloadRow(job, jobs);
        }
    }

    /** e.g. "3 首失败（2 首音质不满足、1 首无版权或不可用）". */
    static String failureSummary(List<DownloadTasks.Job> failed) {
        java.util.Map<DownloadTasks.Failure, Integer> kinds = new java.util.EnumMap<>(DownloadTasks.Failure.class);
        for (DownloadTasks.Job job : failed) {
            if (job.state != DownloadTasks.State.FAILED) continue;
            DownloadTasks.Failure kind = DownloadTasks.failure(job.error);
            Integer count = kinds.get(kind);
            kinds.put(kind, count == null ? 1 : count + 1);
        }
        StringBuilder text = new StringBuilder().append(failed.size()).append(" 首未完成");
        if (kinds.isEmpty()) return text.toString();
        text.append("（");
        boolean firstKind = true;
        for (java.util.Map.Entry<DownloadTasks.Failure, Integer> kind : kinds.entrySet()) {
            if (!firstKind) text.append("、");
            text.append(kind.getValue()).append(" 首").append(kind.getKey().label);
            firstKind = false;
        }
        return text.append("）").toString();
    }

    void remoteFailedOptions(DownloadTasks.Job job) {
        List<String> labels = new ArrayList<>();
        List<Runnable> choices = new ArrayList<>();
        int lower = DownloadTasks.lowerQuality(job.quality);
        if (lower >= 0) {
            labels.add("降低音质重试（" + DownloadTasks.QUALITY_NAMES[lower] + "）");
            choices.add(() -> retryLower(java.util.Collections.singletonList(job)));
        }
        labels.add("改用 " + DownloadTasks.otherSource(job.source) + " 下载");
        choices.add(() -> fallback(java.util.Collections.singletonList(job)));
        labels.add("移除记录");
        choices.add(() -> remoteDownloadAction("remove", job.id));
        new AlertDialog.Builder(ui).setTitle(job.title)
                .setItems(labels.toArray(new String[0]), (dialog, index) -> choices.get(index).run()).show();
    }

    /** Run a downloads action on the controlled device for these rows; {@code done} gets its reply. */
    void remoteIds(String action, List<DownloadTasks.Job> jobs) {
        remoteIds(action, jobs, null);
    }

    void remoteIds(String action, List<DownloadTasks.Job> jobs, RemoteDevices.Reply done) {
        if (!ui.remoteScreens.remoteDownloads()) return;
        JSONArray ids = new JSONArray();
        for (DownloadTasks.Job job : jobs) if (ids.length() < 100) ids.put(job.id);
        try {
            ui.devices.query(new JSONObject().put("op", "downloads").put("action", action).put("ids", ids)
                    .put("limit", ui.remoteDownloadLimit), (result, error) -> {
                if (ui.isDestroyed()) return;
                if (!error.isEmpty()) {
                    ui.toast(error.contains("无效的下载操作") ? ui.devices.targetName() + " 的版本较旧，请先更新" : error);
                    return;
                }
                if (done != null) done.done(result, error);
                else if (result.optInt("skipped") > 0) ui.toast(result.optInt("skipped") + " 项未处理");
                remoteDownloadsArrived(result);
            });
        } catch (org.json.JSONException ignored) {}
    }

    /** Failed songs again one quality lower: Max → High → Low → Low 96k. */
    void retryLower(List<DownloadTasks.Job> jobs) {
        if (ui.visibleRemoteDownloads) {
            remoteIds("lower", jobs);
            return;
        }
        DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
        DownloadTasks.Resolve netease = downloadResolver("网易云");
        ui.worker.submit(() -> {
            int skipped = 0;
            for (DownloadTasks.Job job : jobs) {
                DownloadTasks.Resolve resolve = "网易云".equals(job.source) ? netease : "Qobuz".equals(job.source) ? downloadResolver("Qobuz") : tidal;
                int lower = DownloadTasks.lowerQuality(job.quality);
                if (resolve == null || lower < 0 || !ui.downloadTasks.retryAt(job.id, lower, resolve)) skipped++;
            }
            int missing = skipped;
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                ui.toast(missing > 0 ? missing + " 首无法降低音质重试" : "已用较低音质重新下载 " + jobs.size() + " 首");
                refreshDownloads();
            });
        });
    }

    /** Failed songs looked up and downloaded from the other source. */
    void fallback(List<DownloadTasks.Job> jobs) {
        String target = jobs.isEmpty() ? "另一音源" : DownloadTasks.otherSource(jobs.get(0).source);
        ui.toast("正在 " + target + " 查找 " + jobs.size() + " 首");
        if (ui.visibleRemoteDownloads) {
            remoteIds("fallback", jobs, (result, error) -> {
                JSONObject summary = result.optJSONObject("fallback");
                if (summary != null) ui.toast(summary.optString("summary"));
            });
            return;
        }
        TidalClient tidal = ui.playback == null ? null : ui.playback.tidal();
        NeteaseClient netease = ui.playback == null ? null : ui.playback.netease();
        List<String> ids = new ArrayList<>();
        for (DownloadTasks.Job job : jobs) ids.add(job.id);
        MainActivity.downloads.submit(() -> {
            DownloadFallback.Result result = DownloadFallback.replaceAll(ui.downloadTasks, ids, tidal, netease);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                ui.toast(result.summary(target));
                refreshDownloads();
            });
        });
    }

    /** Album completeness, checked once each time an album's downloads all end. Keyed by batch. */
    final java.util.Map<String, String> albumChecks = new java.util.HashMap<>();
    final java.util.Set<String> albumChecking = new java.util.HashSet<>();
    /** One album at a time, so checks of a long list do not hold up page loads on {@code ui.worker}. */
    static final java.util.concurrent.ExecutorService albumChecker = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** The last check's line for this album, starting one in the background when its state changed. */
    String albumCheckLine(String batch, int completed, int failed) {
        if (ui.visibleRemoteDownloads) return null;
        String key = batch + "#" + completed + "#" + failed;
        String line = albumChecks.get(key);
        if (line != null || !albumChecking.add(key)) return line;
        albumChecker.submit(() -> {
            DownloadTasks.AlbumCheck check = ui.downloadTasks.checkAlbum(batch);
            String text = check.ok() ? "✓ 已检查：完整，标签与封面齐全"
                    : "需要处理 · " + check.summary().replace("\n", " · ") + (check.repairable() ? " · 点「检查」可一键修复" : "");
            ui.handler.post(() -> {
                albumChecking.remove(key);
                albumChecks.put(key, text);
                downloadSignature = null;
                if (!ui.isDestroyed()) refreshDownloads();
            });
        });
        return null;
    }

    /** Check an album now and offer to fix what is missing. */
    void checkAlbum(String batch, String title) {
        if (ui.visibleRemoteDownloads) {
            try {
                ui.devices.query(new JSONObject().put("op", "downloads").put("action", "album-check").put("batch", batch),
                        (result, error) -> {
                            if (ui.isDestroyed()) return;
                            JSONObject check = result == null ? null : result.optJSONObject("check");
                            if (!error.isEmpty() || check == null) {
                                ui.toast(error.contains("无效的下载操作") ? ui.devices.targetName() + " 的版本较旧，请先更新" : error);
                                return;
                            }
                            showAlbumCheck(batch, title, check.optString("summary"), check.optBoolean("repairable"));
                        });
            } catch (org.json.JSONException ignored) {}
            return;
        }
        ui.worker.submit(() -> {
            DownloadTasks.AlbumCheck check = ui.downloadTasks.checkAlbum(batch);
            ui.handler.post(() -> {
                if (!ui.isDestroyed()) showAlbumCheck(batch, title, check.summary(), check.repairable());
            });
        });
    }

    void showAlbumCheck(String batch, String title, String summary, boolean repairable) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(ui).setTitle("检查 · " + title).setMessage(summary)
                .setNegativeButton("关闭", null);
        if (repairable) dialog.setPositiveButton("一键修复", (box, button) -> repairAlbum(batch));
        dialog.show();
    }

    void repairAlbum(String batch) {
        if (ui.visibleRemoteDownloads) {
            try {
                ui.devices.query(new JSONObject().put("op", "downloads").put("action", "album-repair").put("batch", batch)
                        .put("limit", ui.remoteDownloadLimit), (result, error) -> {
                    if (ui.isDestroyed()) return;
                    if (!error.isEmpty()) {
                        ui.toast(error);
                        return;
                    }
                    ui.toast("正在修复 " + result.optInt("repaired") + " 首");
                    remoteDownloadsArrived(result);
                });
            } catch (org.json.JSONException ignored) {}
            return;
        }
        DownloadTasks.Resolve tidal = downloadResolver("TIDAL");
        DownloadTasks.Resolve netease = downloadResolver("网易云");
        ui.worker.submit(() -> {
            int count = ui.downloadTasks.repairAlbum(batch, source -> "网易云".equals(source) ? netease : "Qobuz".equals(source) ? downloadResolver("Qobuz") : tidal);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                ui.toast(count > 0 ? "正在修复 " + count + " 首：重新下载缺失的，补全标签、封面和歌词" : "请先连接对应音源");
                refreshDownloads();
            });
        });
    }

    void downloadRow(DownloadTasks.Job job, List<DownloadTasks.Job> jobs) {
        LinearLayout item = ui.column();
        item.setPadding(ui.dp(12), ui.dp(9), ui.dp(6), ui.dp(9));
        item.setBackground(ui.shape(ui.selectedDownloads.contains(job.id) ? RAISED : SURFACE, 12));
        LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(-1, -2);
        card.bottomMargin = ui.dp(6);
        downloadRows.addView(item, card);

        LinearLayout line = ui.row();
        item.addView(line);
        item.setOnLongClickListener(view -> {
            ui.selectingDownloads = true;
            ui.selectedDownloads.add(job.id);
            showDownloadRows(jobs);
            return true;
        });
        if (ui.selectingDownloads) item.setOnClickListener(view -> toggleDownloadSelection(job, jobs));
        boolean complete = job.state == DownloadTasks.State.COMPLETE;
        boolean failed = job.state == DownloadTasks.State.FAILED;
        boolean paused = DownloadTasks.paused(job);
        RowViews views = new RowViews(job);
        rowViews.put(job.id, views);
        int tone = failed ? ListeningRoomColors.DANGER : job.state == DownloadTasks.State.CANCELLED && !paused ? MUTED : ACCENT;
        TextView icon = ui.text(complete ? "✓" : failed ? "!" : paused ? "‖" : job.active() ? "↓" : "–", 20, tone, true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(ui.shape(RAISED, 10));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (ui.selectingDownloads) {
            android.widget.CheckBox select = new android.widget.CheckBox(ui);
            select.setButtonTintList(ColorStateList.valueOf(ACCENT));
            select.setContentDescription("选择 " + job.title);
            select.setChecked(ui.selectedDownloads.contains(job.id));
            select.setOnClickListener(view -> toggleDownloadSelection(job, jobs));
            line.addView(select, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(48)));
        } else line.addView(icon, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));

        LinearLayout details = ui.column();
        details.setPadding(ui.dp(10), 0, ui.dp(2), 0);
        line.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
        TextView title = ui.text(job.title, 15, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(title);
        TextView metadata = ui.text(job.source + (job.artist.isEmpty() ? "" : " · " + job.artist), 12, MUTED, false);
        metadata.setSingleLine();
        metadata.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(metadata);
        if (!job.resolution.isEmpty()) details.addView(ui.text(job.resolution, 11, MUTED, false));
        TextView status = ui.text(downloadStatus(job), 12, tone, true);
        status.setPadding(0, ui.dp(3), 0, 0);
        details.addView(status);
        views.status = status;

        if (!ui.selectingDownloads && job.state == DownloadTasks.State.QUEUED) {
            line.addView(ui.action("置顶", "优先下载 " + job.title, () -> prioritizeDownload(job.id, "")));
        }
        if (ui.visibleRemoteDownloads) {
            if (job.active()) {
                line.addView(ui.action("暂停", "暂停下载 " + job.title, () -> remoteDownloadAction("pause", job.id)));
                line.addView(ui.action("取消", "取消下载并保留记录 " + job.title, () -> remoteDownloadAction("cancel", job.id)));
            } else {
                if (complete && "TIDAL".equals(job.source) && job.track > 0) {
                    line.addView(ui.action("播放", "在远程设备播放 " + job.title, () -> playRemoteDownload(job)));
                } else if (!complete) line.addView(ui.action(paused ? "继续" : job.state == DownloadTasks.State.CANCELLED ? "重新下载" : "重试", (paused ? "继续下载 " : "重新下载 ") + job.title,
                        () -> remoteDownloadAction("retry", job.id)));
                if (!complete) line.addView(ui.iconButton("more", "下载选项 " + job.title, () -> remoteFailedOptions(job)));
                else line.addView(ui.action("移除", "移除下载记录 " + job.title, () -> remoteDownloadAction("remove", job.id)));
            }
        } else if (!ui.selectingDownloads && job.active()) {
            line.addView(ui.action("暂停", "暂停下载 " + job.title, () -> {
                ui.downloadTasks.pause(job.id);
                refreshDownloads();
            }));
            line.addView(ui.action("取消", "取消下载并保留记录 " + job.title, () -> {
                ui.downloadTasks.cancel(job.id);
                refreshDownloads();
            }));
        } else if (!ui.selectingDownloads) {
            if (complete) line.addView(ui.action("播放", "播放已下载歌曲 " + job.title, () -> openDownload(job)));
            else line.addView(ui.action(paused ? "继续" : job.state == DownloadTasks.State.CANCELLED ? "重新下载" : "重试", (paused ? "继续下载 " : "重新下载 ") + job.title,
                    () -> retryDownload(job)));
            Button more = ui.iconButton("more", "下载选项 " + job.title, () -> downloadOptions(job));
            line.addView(more);
        }

        if (job.state == DownloadTasks.State.TRANSFERRING) {
            LinearLayout transfer = ui.column();
            transfer.setPadding(ui.dp(50), ui.dp(5), ui.dp(8), 0);
            android.widget.ProgressBar progress = new android.widget.ProgressBar(ui, null, android.R.attr.progressBarStyleHorizontal);
            updateProgressBar(progress, job);
            progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
            progress.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
            transfer.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(6)));
            TextView bytes = ui.text(downloadProgress(job), 11, MUTED, false);
            bytes.setVisibility(bytes.length() == 0 ? View.GONE : View.VISIBLE);
            transfer.addView(bytes);
            item.addView(transfer);
            views.bar = progress;
            views.bytes = bytes;
        } else if (failed && !job.error.isEmpty()) {
            TextView reason = ui.text(DownloadTasks.failure(job.error).label + " · " + job.error, 12, MUTED, false);
            reason.setPadding(ui.dp(50), ui.dp(4), ui.dp(8), 0);
            item.addView(reason);
        }
    }

    void toggleDownloadSelection(DownloadTasks.Job job, List<DownloadTasks.Job> jobs) {
        if (!ui.selectedDownloads.remove(job.id)) ui.selectedDownloads.add(job.id);
        showDownloadRows(jobs);
    }

    void showDownloadSelection(List<DownloadTasks.Job> jobs, List<DownloadTasks.Job> visible) {
        LinearLayout bar = ui.row();
        downloadRows.addView(bar);
        if (!ui.selectingDownloads) {
            Button select = ui.secondary("多选", () -> {
                ui.selectingDownloads = true;
                showDownloadRows(jobs);
            });
            LinearLayout.LayoutParams chip = new LinearLayout.LayoutParams(-2, ui.dp(38));
            chip.topMargin = ui.dp(4);
            chip.bottomMargin = ui.dp(4);
            bar.addView(select, chip);
            return;
        }
        TextView summary = ui.text("已选 " + ui.selectedDownloads.size() + " 项", 13, INK, true);
        bar.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
        boolean all = !visible.isEmpty() && ui.selectedDownloads.size() == visible.size();
        Button selectAll = ui.action(all ? "清空" : "全选", all ? "清空选择" : "全选当前列表", () -> {
            ui.selectedDownloads.clear();
            if (!all) for (DownloadTasks.Job job : visible) ui.selectedDownloads.add(job.id);
            showDownloadRows(jobs);
        });
        selectAll.setEnabled(!visible.isEmpty());
        bar.addView(selectAll);
        Button actions = ui.action("管理", "批量管理下载", () -> showDownloadBatch(visible));
        actions.setEnabled(!ui.selectedDownloads.isEmpty());
        bar.addView(actions);
        bar.addView(ui.action("完成", "退出多选", () -> {
            ui.selectingDownloads = false;
            ui.selectedDownloads.clear();
            showDownloadRows(jobs);
        }));
    }

    boolean eligibleDownload(DownloadTasks.Job job, DownloadBatch action) {
        switch (action) {
            case CANCEL: return job.active();
            case RETRY: return job.state == DownloadTasks.State.FAILED || job.state == DownloadTasks.State.CANCELLED;
            case REMOVE: return !job.active();
            case DELETE: return job.state == DownloadTasks.State.COMPLETE;
            default: return false;
        }
    }

    void showDownloadBatch(List<DownloadTasks.Job> visible) {
        List<String> labels = new ArrayList<>();
        List<Runnable> options = new ArrayList<>();
        String[] names = {"取消下载", "重试下载", "移除记录", "删除文件"};
        for (DownloadBatch action : DownloadBatch.values()) {
            // Files on the controlled device are deleted there only one by one, from its own list.
            if (ui.visibleRemoteDownloads && action == DownloadBatch.DELETE) continue;
            List<DownloadTasks.Job> targets = new ArrayList<>();
            for (DownloadTasks.Job job : visible) {
                if (ui.selectedDownloads.contains(job.id) && eligibleDownload(job, action)) targets.add(job);
            }
            if (targets.isEmpty()) continue;
            labels.add(names[action.ordinal()] + " · " + targets.size() + " 项");
            options.add(() -> {
                if (action == DownloadBatch.DELETE) {
                    new AlertDialog.Builder(ui).setTitle("删除 " + targets.size() + " 个下载文件？")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("删除", (dialog, button) -> runDownloadBatch(action, targets)).show();
                } else runDownloadBatch(action, targets);
            });
        }
        if (!labels.isEmpty()) ActionSheet.show(ui, "批量管理下载", labels.toArray(new String[0]), index -> options.get(index).run());
    }

    void runDownloadBatch(DownloadBatch action, List<DownloadTasks.Job> targets) {
        if (ui.visibleRemoteDownloads) {
            remoteDownloadBatch(action, targets);
            return;
        }
        DownloadTasks.Resolve tidal = action == DownloadBatch.RETRY ? downloadResolver("TIDAL") : null;
        DownloadTasks.Resolve netease = action == DownloadBatch.RETRY ? downloadResolver("网易云") : null;
        DownloadTasks.Resolve qobuz = action == DownloadBatch.RETRY ? downloadResolver("Qobuz") : null;
        Uri destination = MusicDownload.directory(ui);
        for (DownloadTasks.Job job : targets) ui.selectedDownloads.remove(job.id);
        ui.worker.submit(() -> {
            int skipped = 0;
            for (DownloadTasks.Job job : targets) {
                switch (action) {
                    case CANCEL: ui.downloadTasks.cancel(job.id); break;
                    case RETRY:
                        DownloadTasks.Resolve resolve = "网易云".equals(job.source) ? netease : "Qobuz".equals(job.source) ? qobuz : tidal;
                        if (resolve == null) skipped++;
                        else ui.downloadTasks.retry(job.id, destination, resolve);
                        break;
                    default:
                        if (!ui.downloadTasks.remove(job.id, action == DownloadBatch.DELETE)) skipped++;
                }
            }
            int remaining = skipped;
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                if (remaining > 0) ui.toast(remaining + " 项未处理" + (action == DownloadBatch.RETRY ? "，请先连接对应音源" : ""));
                refreshDownloads();
            });
        });
    }

    String downloadProgress(DownloadTasks.Job job) {
        if (!downloading(job) && !writing(job)) return "";
        String transferred = android.text.format.Formatter.formatShortFileSize(ui, Math.max(0, job.bytes));
        String bytesText = job.total > 0 ? transferred + " / " + android.text.format.Formatter.formatShortFileSize(ui, job.total) : transferred;
        if (job.speedBps > 1024) {
            bytesText += " · " + size(job.speedBps) + "/s";
        }
        return bytesText;
    }

    static void updateProgressBar(android.widget.ProgressBar bar, DownloadTasks.Job job) {
        int percent = downloadPercent(job);
        bar.setIndeterminate(percent < 0);
        if (percent >= 0) bar.setProgress(percent);
    }

    String downloadStatus(DownloadTasks.Job job) {
        return DownloadProgress.status(job, remoteQueuePaused());
    }

    void retryDownload(DownloadTasks.Job job) {
        DownloadTasks.Resolve resolve = downloadResolver(job.source);
        if (resolve == null) {
            ui.toast("请先连接 " + job.source);
            return;
        }
        ui.downloadTasks.retry(job.id, MusicDownload.directory(ui), resolve);
        refreshDownloads();
    }

    void downloadOptions(DownloadTasks.Job job) {
        List<String> labels = new ArrayList<>();
        List<Runnable> choices = new ArrayList<>();
        labels.add("移除记录");
        choices.add(() -> removeDownload(job, false));
        if (job.state == DownloadTasks.State.COMPLETE) {
            labels.add("删除文件");
            choices.add(() -> new AlertDialog.Builder(ui).setTitle("删除已下载文件？")
                    .setMessage(job.title).setNegativeButton("取消", null)
                    .setPositiveButton("删除", (dialog, button) -> removeDownload(job, true)).show());
        } else {
            int lower = DownloadTasks.lowerQuality(job.quality);
            if (lower >= 0) {
                labels.add("降低音质重试（" + DownloadTasks.QUALITY_NAMES[lower] + "）");
                choices.add(() -> retryLower(java.util.Collections.singletonList(job)));
            }
            labels.add("改用 " + DownloadTasks.otherSource(job.source) + " 下载");
            choices.add(() -> fallback(java.util.Collections.singletonList(job)));
            if (job.state == DownloadTasks.State.FAILED && "TIDAL".equals(job.source)) {
                labels.add("打开 TIDAL");
                choices.add(() -> ui.loginFlow.openTidalBrowser(Uri.parse("https://tidal.com/browse/track/" + job.track)));
            }
        }
        ActionSheet.show(ui, job.title, labels.toArray(new String[0]), index -> choices.get(index).run());
    }

    void openDownload(DownloadTasks.Job job) {
        ui.worker.submit(() -> {
            TidalClient.Track track = ui.downloadTasks.playable(job.id);
            ui.handler.post(() -> {
                if (ui.isDestroyed() || ui.page != Page.DOWNLOADS) return;
                if (track == null) ui.toast("找不到已下载文件");
                else playOffline(java.util.Collections.singletonList(track), 0);
            });
        });
    }

    void removeDownload(DownloadTasks.Job job, boolean deleteFile) {
        ui.worker.submit(() -> {
            boolean removed = ui.downloadTasks.remove(job.id, deleteFile);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                if (!removed) ui.toast("无法移除此项目");
                refreshDownloads();
            });
        });
    }
}
