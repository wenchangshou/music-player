package com.tidalgui.player;

import android.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import com.tidalgui.player.LocalLibrary.LocalGroup;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: RemoteScreens. */
@UnstableApi
final class RemoteScreens {
    final MainActivity ui;

    RemoteScreens(MainActivity ui) {
        this.ui = ui;
    }

    String devicesKey = "";
    private boolean transferring;
    private boolean visibleReconnecting;
    private String remoteHomeSignature = "";
    /** The controlled device's music library, shown in place of this phone's while controlling it. */
    final List<JSONObject> remoteLibTracks = new ArrayList<>();
    final List<String> remoteLibPlaylists = new ArrayList<>();
    String remoteLibKey = "";
    boolean remoteLibLoading;
    String remoteLibError = "";
    int remoteLibNext = -1;
    static final int REMOTE_RECENT = -1;
    private static final int SHARED_LIBRARY = -2;
    final List<JSONObject> remoteLibGroups = new ArrayList<>();
    int remoteLibSort;

    // ───────────── remote control of this account's other devices ─────────────

    /** Create or drop the remote-control client to match the signed-in player account. */
    void syncDevices() {
        android.content.SharedPreferences saved = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        // Pure local mode: no account server, so no remote control of other devices either.
        String key = saved.contains(ServerProfiles.key("player_account")) && !PureLocal.on(ui) ? saved.getString(ServerProfiles.key("relay_key"), "") : "";
        String origin;
        try {
            origin = key.isEmpty() ? "" : CentralRelay.normalizeOrigin(ServerProfiles.origin());
        } catch (IOException invalid) {
            origin = "";
        }
        String wanted = origin.isEmpty() ? "" : origin + "\n" + key;
        if (wanted.equals(devicesKey)) return;
        transferring = false;
        visibleReconnecting = false;
        if (ui.devices != null) ui.devices.close();
        ui.devices = null;
        borrowedTidal = null;
        borrowedTidalDevice = null;
        visibleBorrowsNetease = false;
        remoteLibTracks.clear();
        remoteLibGroups.clear();
        remoteLibPlaylists.clear();
        remoteLibKey = "";
        remoteLibError = "";
        remoteLibNext = -1;
        devicesKey = wanted;
        if (wanted.isEmpty()) return;
        ui.devices = new RemoteDevices(origin, key, this::remoteChanged);
        if (ui.started) ui.devices.resume();
    }

    boolean remoteMode() {
        return ui.devices != null && ui.devices.active();
    }

    TidalClient borrowedTidal;
    String borrowedTidalDevice;

    /**
     * The TIDAL client pages browse with: this phone's login, or while controlling a device that is
     * signed in to TIDAL and this phone is not, that device's login (requests go through it).
     */
    TidalClient tidalApi() {
        if (ui.playback == null) return null;
        TidalClient own = ui.playback.tidal();
        if (own != null) return own;
        if (!borrowsTidal()) return null;
        String device = ui.devices.target;
        if (borrowedTidal == null || !device.equals(borrowedTidalDevice)) {
            RemoteDevices link = ui.devices;
            borrowedTidal = new TidalClient((method, path, form) -> {
                JSONObject command = new JSONObject().put("op", "tidal").put("method", method).put("path", path)
                        .put("accept", "gzip");
                if (form != null) command.put("form", form);
                return RemoteTidal.body(link.call(device, command));
            });
            borrowedTidalDevice = device;
        }
        return borrowedTidal;
    }

    /**
     * Why this phone, signed out of TIDAL, cannot use the controlled device's login although
     * that device is signed in; null otherwise.
     */
    String lendHint() {
        if (ui.playback == null || ui.playback.tidal() != null || !remoteMode() || ui.devices.state == null
                || !ui.devices.state.tidalLoggedIn || ui.devices.state.lendsTidal) return null;
        return "「" + ui.devices.targetName() + "」已登录 TIDAL，但未开放借用。请在该设备上更新到最新版，"
                + "并在 设置 › 播放器账号 中打开“允许我的其他设备使用本机的 TIDAL、网易云登录和下载”";
    }

    /** Browsing uses the controlled device's TIDAL login, since this phone has none. */
    boolean borrowsTidal() {
        return ui.playback != null && ui.playback.tidal() == null && remoteMode() && ui.devices.state != null
                && ui.devices.state.lendsTidal;
    }

    /**
     * The 网易云 client account pages read with: this phone's login (or cloud-shared login), or
     * while controlling a device that is signed in to 网易云 and lends it, that device's login.
     */
    NeteaseClient neteaseApi() {
        NeteaseClient own = new NeteaseClient(ui);
        if (own.signedIn() || !lendsNetease()) return own;
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        RemoteDevices link = ui.devices;
        String device = link.target;
        return new NeteaseClient(prefs, path -> RemoteTidal.body(link.call(device,
                new JSONObject().put("op", "netease").put("path", path).put("accept", "gzip"))), device);
    }

    private boolean sharedLibraryAvailable() {
        return ui.playback != null && ui.playback.mediaServerLibrary != null && MediaServerClient.isActive(ui);
    }

    // Selecting a player changes the destination of playback commands. The synced server
    // catalogue, search, albums and artists stay on the controller unless it opens peer files.
    boolean browsingPeerLibrary() {
        return remoteMode() && (ui.remoteLibTab != SHARED_LIBRARY || !sharedLibraryAvailable());
    }

    private void openLibraryTab(int tab) {
        ui.remoteLibTab = tab;
        ui.remoteLibQuery = "";
        ui.navigate(Page.LOCAL);
    }

    /** The controlled device lends its 网易云 login. */
    private boolean lendsNetease() {
        return ui.playback != null && remoteMode() && ui.devices.state != null && ui.devices.state.lendsNetease;
    }

    /** Account pages use the controlled device's 网易云 login, since this phone has none. */
    boolean borrowsNetease() {
        return neteaseApi().lender().length() > 0;
    }

    boolean visibleBorrowsNetease;

    /** Whether the controlled device accepts download jobs as an additional destination. */
    boolean remoteDownloads() {
        return remoteMode() && ui.devices.state != null && ui.devices.state.downloads;
    }

    void remoteChanged() {
        if (ui.isDestroyed() || ui.devices == null) return;
        if (!ui.devices.notice.isEmpty()) {
            ui.toast(ui.devices.notice);
            ui.devices.notice = "";
        }
        boolean connectionChanged = !java.util.Objects.equals(ui.visibleRemoteTarget, ui.devices.target)
                || visibleReconnecting != ui.devices.reconnecting;
        visibleReconnecting = ui.devices.reconnecting;
        if (connectionChanged) {
            transferring = false;
            ui.nowPlaying.resetSeekHold();
            resetRemoteLibrary();
        }
        boolean borrowing = borrowsNetease();
        boolean rebuild = connectionChanged
                || (ui.page == Page.DEVICES && !ui.visibleDevices.equals(devicesSignature()))
                || (ui.page == Page.HOME && remoteMode() && !remoteHomeSignature.equals(homeSignature()))
                || (ui.page == Page.QUEUE && remoteMode() && !ui.visibleRemoteQueue.equals(remoteQueueSignature()))
                || (ui.page == Page.DOWNLOADS && ui.visibleRemoteDownloads != ui.downloadScreens.viewingRemoteDownloads())
                || visibleBorrowsNetease != borrowing;
        visibleBorrowsNetease = borrowing;
        if (connectionChanged) {
            if (ui.playback != null) ui.playback.clearUpcomingStream();
            ui.remoteDownloadList = null;
            ui.remoteMarks = null;
            ui.remoteDownloadLimit = 300;
            ui.remoteMarksKey = "";
            ui.remoteMarksBusy = false;
        }
        ui.downloadScreens.syncRemoteMarks();
        if (rebuild) ui.render();
        else ui.nowPlaying.updatePlayer();
    }

    String devicesSignature() {
        if (ui.devices == null) return "";
        StringBuilder signature = new StringBuilder(String.valueOf(ui.devices.target))
                .append(ui.devices.devicesLoaded).append(ui.devices.devicesError)
                .append(ui.devices.zoneTransfer).append(canTransfer()).append(willPauseLocal());
        for (RemoteDevices.Device device : ui.devices.devices) {
            signature.append('|').append(device.id).append(device.name).append(device.platform).append(device.online)
                    .append(device.nowPlaying).append(device.nowTitle).append(device.nowArtist).append(device.nowCover)
                    .append(device.version).append(device.queueTotal).append(device.nowId).append(device.loading)
                    .append('|').append(device.index).append('|').append(device.revision)
                    .append(device.supportsPause).append(device.fixedVolume).append(device.volume)
                    .append(device.seekable).append(device.durationMs).append(device.transferable);
        }
        return signature.toString();
    }

    String remoteQueueSignature() {
        if (!remoteMode()) return "";
        RemoteDevices.State state = ui.devices.state;
        return state == null ? "none:" + ui.devices.error : state.revision + ":" + state.index + ":"
                + state.queueOffset + ":" + state.queueTotal + ":" + state.queue.size();
    }

    private String homeSignature() {
        RemoteDevices.State state = ui.devices.state;
        RemoteDevices.Track track = state == null ? null : state.current();
        return ui.devices.targetName() + ":" + ui.devices.error + ":" + remoteHasLibrary() + ":"
                + (state == null ? "connecting" : track == null ? "idle"
                : state.playing + ":" + state.loading + ":" + track.id + ":" + track.title + ":" + track.artist + ":" + track.cover);
    }

    /** Transport controls act on the selected device: this phone or a remote one. */
    void control(String op) {
        if (remoteMode()) {
            if (!ui.devices.send(op)) ui.toast(ui.devices.sendProblem());
            return;
        }
        if (ui.playback == null) return;
        switch (op) {
            case "toggle": ui.playback.toggle(); break;
            case "previous": ui.playback.previous(); break;
            case "next": ui.playback.next(); break;
            case "shuffle": ui.playback.toggleShuffle(); break;
            case "repeat": ui.playback.cycleRepeat(); break;
            default: break;
        }
    }

    boolean isCloudTrack(TidalClient.Track track) {
        return track != null && track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl);
    }

    /** Cloud library, TIDAL, Qobuz, and NetEase tracks can all be played remotely on another device. */
    boolean canPlayRemotely(TidalClient.Track track) {
        if (track == null || track.id == 0) return false;
        if (track.isLocal() || track.isSmb()) return false;
        if (track.isWebdav()) return isCloudTrack(track);
        return true;
    }

    private JSONObject remoteTrackPayload(TidalClient.Track track) throws org.json.JSONException {
        JSONObject payload = PlaybackService.remoteTrack(track);
        if (isCloudTrack(track)) payload.put("kind", "cloud");
        return payload;
    }

    boolean remoteAdd(TidalClient.Track track, boolean next) {
        if (!canPlayRemotely(track)) {
            ui.toast("此本机/自定义源歌曲只能在本机播放");
            return false;
        }
        try {
            return ui.devices.send(new JSONObject()
                    .put("op", "library")
                    .put("action", "song")
                    .put("id", track.id)
                    .put("track", remoteTrackPayload(track))
                    .put("mode", next ? "next" : "add"));
        } catch (org.json.JSONException ignored) {
            return false;
        }
    }

    /**
     * Send a track list to the remote device in one command: "play" replaces its queue and starts
     * at {@code index}; "next" and "end" queue the tracks. Supports Cloud, Classical, TIDAL, Qobuz, and NetEase.
     */
    void remoteTracks(List<TidalClient.Track> list, int index, boolean shuffled, String mode) {
        remoteTracks(list, index, shuffled, mode, 0);
    }

    void remoteTracks(List<TidalClient.Track> list, int index, boolean shuffled, String mode, long position) {
        remoteTracks(list, index, shuffled, mode, position, false, null);
    }

    void remoteOrderedCycle(List<TidalClient.Track> list) {
        remoteTracks(list, 0, false, "play", 0, true, null);
    }

    private void remoteTracks(List<TidalClient.Track> list, int index, boolean shuffled, String mode, long position,
                              boolean orderedCycle, RemoteDevices.Device destination) {
        if (ui.devices == null || (destination == null && !remoteMode())) return;
        List<TidalClient.Track> playable = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < list.size(); i++) {
            TidalClient.Track track = list.get(i);
            if (canPlayRemotely(track)) {
                // Use the occurrence the user picked, even when a track is repeated in the queue.
                if (i == index) at = playable.size();
                playable.add(track);
            } else if (i == index && "play".equals(mode)) {
                ui.toast("所选歌曲只能在本机播放");
                return;
            }
        }
        final int transferLimit = 50;
        if (orderedCycle && (playable.size() != list.size() || playable.size() > transferLimit)) {
            ui.toast("无法向该设备发送完整录音，已保留原队列");
            return;
        }
        if (playable.isEmpty()) {
            ui.toast("此本机/自定义源歌曲只能在本机播放");
            return;
        }
        // Keep the chosen track inside the 50-track transfer window.
        int start = Math.min(at, Math.max(0, playable.size() - transferLimit));
        int end = Math.min(playable.size(), start + transferLimit);
        try {
            JSONObject command;
            if ("play".equals(mode)) {
                org.json.JSONArray sentTracks = new org.json.JSONArray();
                for (int i = start; i < end; i++) sentTracks.put(remoteTrackPayload(playable.get(i)));
                command = new JSONObject()
                        .put("op", "library")
                        .put("action", "play-list")
                        .put("tracks", sentTracks)
                        .put("index", at - start)
                        .put("shuffle", shuffled)
                        .put("position", Math.max(0, position));
                if (orderedCycle) command.put("orderedCycle", true);
            } else if (end - start == 1) {
                if (!remoteAdd(playable.get(start), "next".equals(mode))) {
                    ui.toast(ui.devices.sendProblem());
                }
                return;
            } else {
                org.json.JSONArray ids = new org.json.JSONArray();
                org.json.JSONArray sentTracks = new org.json.JSONArray();
                for (int i = start; i < end; i++) {
                    ids.put(playable.get(i).id);
                    sentTracks.put(remoteTrackPayload(playable.get(i)));
                }
                command = new JSONObject()
                        .put("op", "tracks")
                        .put("ids", ids)
                        .put("tracks", sentTracks)
                        .put("index", at - start)
                        .put("shuffle", shuffled)
                        .put("mode", mode)
                        .put("position", Math.max(0, position));
            }
            if (destination != null) {
                command.put("transfer", true);
                pushQueue(destination, command, playable.get(at).id, end - start < list.size());
                return;
            }
            if (!ui.devices.send(command)) {
                ui.toast(ui.devices.sendProblem());
                return;
            }
        } catch (org.json.JSONException ignored) {
            if (orderedCycle) ui.toast("无法发送完整录音，已保留原队列");
            return;
        }
        if (orderedCycle) ui.toast("已向「" + ui.devices.targetName() + "」发送整套播放请求");
        else if ("play".equals(mode)) ui.toast("正在 " + ui.devices.targetName() + " 播放：" + UiKit.displayTitle(playable.get(at)));
    }

    /** After opening an album or artist from Now Playing, scroll that song into view. */
    void revealPlayingRow() {
        if (ui.revealTrackId == Long.MIN_VALUE) return;
        if (ui.listRecycler != null) {
            ui.revealTrackId = Long.MIN_VALUE;
            return;
        }
        if (ui.listScroll == null) return;
        if (ui.catalogueLoading && ui.tracks.isEmpty() && ui.collections.isEmpty()) return;
        long id = ui.revealTrackId;
        ScrollView scroller = ui.listScroll;
        scroller.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (ui.listScroll != scroller || ui.revealTrackId != id) return;
                android.view.ViewTreeObserver observer = scroller.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
                ui.revealTrackId = Long.MIN_VALUE;
                View row = findTagged(scroller, id);
                if (row == null) return;
                int y = 0;
                View contentRoot = scroller.getChildAt(0);
                for (View view = row; view != null && view != contentRoot; ) {
                    y += view.getTop();
                    view = view.getParent() instanceof View ? (View) view.getParent() : null;
                }
                if (y > ui.dp(8)) scroller.scrollTo(0, y - ui.dp(8));
            }
        });
    }

    /** Scroll a tagged row into view once the queue page has been laid out. */
    void revealTag(Object tag) {
        if (ui.listScroll == null) return;
        ScrollView scroller = ui.listScroll;
        scroller.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (ui.listScroll != scroller) return;
                android.view.ViewTreeObserver observer = scroller.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
                View row = findTag(scroller, tag);
                if (row == null) return;
                int y = 0;
                View contentRoot = scroller.getChildAt(0);
                for (View view = row; view != null && view != contentRoot; ) {
                    y += view.getTop();
                    view = view.getParent() instanceof View ? (View) view.getParent() : null;
                }
                if (y > ui.dp(8)) scroller.scrollTo(0, y - ui.dp(8));
            }
        });
    }

    static View findTag(View root, Object tag) {
        if (tag.equals(root.getTag())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findTag(group.getChildAt(i), tag);
                if (found != null) return found;
            }
        }
        return null;
    }

    static View findTagged(View root, long id) {
        if (root.getTag() instanceof Long && (Long) root.getTag() == id) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findTagged(group.getChildAt(i), id);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** "专辑 · X ›" under the artist on Now Playing, when the track belongs to an album. */
    void showPlayingAlbum(String album, boolean artistLine) {
        if (ui.playerAlbum == null) return;
        boolean shown = !album.isEmpty() && artistLine;
        ui.playerAlbum.setVisibility(shown ? View.VISIBLE : View.GONE);
        if (shown) ui.playerAlbum.setText("专辑 · " + album);
        ui.playerAlbum.setContentDescription(shown ? "查看专辑 " + album : null);
        ui.subtitle.setTextColor(artistLine ? ACCENT : MUTED);
        ui.subtitle.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                artistLine ? new PlayerIcon("forward", ACCENT, ui.dp(12)) : null, null);
        ui.subtitle.setContentDescription(artistLine ? "查看艺人 " + ui.subtitle.getText() : null);
    }

    boolean hasPlayingArtist() {
        if (remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            RemoteDevices.Track current = state == null ? null : state.current();
            return current != null && !current.artist.isEmpty();
        }
        return ui.playback != null && ui.playback.current() != null && !ui.playback.current().artist.isEmpty();
    }

    void openPlayingAlbum() {
        if (remoteMode()) openRemotePlaying(true);
        else if (ui.playback != null && ui.playback.current() != null) {
            ui.revealTrackId = ui.playback.current().id;
            openTrackAlbum(ui.playback.current());
        }
    }

    void openPlayingArtist() {
        if (remoteMode()) openRemotePlaying(false);
        else if (ui.playback != null && ui.playback.current() != null) {
            ui.revealTrackId = ui.playback.current().id;
            openTrackArtist(ui.playback.current());
        }
    }

    /** All songs of the track's album: its album page, or the album group of a local/cloud file. */
    void openTrackAlbum(TidalClient.Track track) {
        if (track.isLocal() || (track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl))) {
            openLocalGroup(LocalLibrary.groupFor(track, 1));
            return;
        }
        if (track.isQobuz()) {
            String qobuzAlbum = track.payload.optString("qobuz_album");
            if (!qobuzAlbum.isEmpty()) {
                try {
                    ui.catalogueScreens.openCollection(new TidalClient.Collection(new JSONObject()
                            .put("id", QobuzClient.PREFIX + qobuzAlbum)
                            .put("title", track.album).put("cover", track.cover)
                            .put("artist", new JSONObject().put("name", track.payload.optString("album_artist", track.artist))),
                            TidalClient.Collection.Kind.ALBUM));
                    return;
                } catch (Exception ignored) {}
            }
        }
        if (track.albumId <= 0) {
            ui.toast("这首歌没有专辑信息");
            return;
        }
        try {
            ui.catalogueScreens.openCollection(new TidalClient.Collection(new JSONObject().put("id", track.albumId)
                    .put("title", track.album).put("cover", track.cover), TidalClient.Collection.Kind.ALBUM));
        } catch (Exception ignored) {}
    }

    /** The track's artist: the artist page, or the artist group of a local/cloud file. */
    void openTrackArtist(TidalClient.Track track) {
        if (track.isLocal() || (track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl))) {
            openLocalGroup(LocalLibrary.groupFor(track, 3));
            return;
        }
        if (track.artistId <= 0) {
            ui.toast("这首歌没有艺人信息");
            return;
        }
        try {
            // NetEase artist ids arrive raw from song data; the catalogue uses its own id range.
            long id = track.isNetease() && !NeteaseClient.owns(track.artistId)
                    ? NeteaseClient.catalogueId(track.artistId) : track.artistId;
            ui.catalogueScreens.openCollection(new TidalClient.Collection(new JSONObject().put("id", id).put("name", track.artist)
                    .put("picture", track.artistPicture), TidalClient.Collection.Kind.ARTIST));
        } catch (Exception ignored) {}
    }

    void openLocalGroup(LocalGroup group) {
        if (group == null) return;
        if (ui.page == Page.LOCAL && ui.localGroup != null
                && ui.localGroup.key.equals(group.key) && ui.localGroup.category == group.category) {
            return;
        }
        ui.pushCurrentForBack();
        ui.localPlaylist = null;
        ui.localSmart = null;
        ui.localGroup = group;
        ui.openLocalDetail();
    }

    /**
     * Album or artist of the controlled device's track. TIDAL tracks are looked up with this
     * phone's TIDAL login; local files of an Android device open its library filtered by name.
     */
    void openRemotePlaying(boolean album) {
        RemoteDevices.State state = ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        if (current == null) return;
        TidalClient api = tidalApi();
        if (current.tidalId > 0 && api != null) {
            long id = current.tidalId;
            ui.worker.submit(() -> {
                try {
                    TidalClient.Track track = api.track(id);
                    ui.runOnUiThread(() -> {
                        if (ui.isDestroyed()) return;
                        ui.revealTrackId = track.id;
                        if (album) openTrackAlbum(track);
                        else openTrackArtist(track);
                    });
                } catch (Exception problem) {
                    ui.runOnUiThread(() -> ui.toast(UiKit.readable(problem)));
                }
            });
            return;
        }
        if (current.cloud && sharedLibraryAvailable()) {
            try {
                TidalClient.Track track = ui.playback.mediaServerLibrary.track(current.id);
                ui.remoteLibTab = SHARED_LIBRARY;
                ui.revealTrackId = track.id;
                if (album) openTrackAlbum(track);
                else openTrackArtist(track);
            } catch (IOException missing) {
                ui.toast("这首歌还未同步到本机曲库，请刷新云端曲库");
            }
            return;
        }
        if ("本地音乐".equals(current.source) && remoteHasLibrary()) {
            String name = album ? current.album : current.artist;
            if (name.isEmpty()) return;
            ui.remoteLibTab = 0;
            ui.remoteLibPlaylist = "";
            ui.remoteLibGroup = "";
            ui.remoteLibGroupTitle = "";
            ui.remoteLibQuery = name;
            if (ui.page == Page.LOCAL) ui.render();
            else ui.open(Page.LOCAL);
            return;
        }
        ui.toast(album ? "无法打开这首歌的专辑" : "无法打开这首歌的艺人");
    }

    /** Shown under the header on every page while another device is controlled. */
    void remoteBanner() {
        LinearLayout banner = ui.row();
        banner.setPadding(ui.dp(14), ui.dp(6), ui.dp(6), ui.dp(6));
        banner.setBackground(ui.shapeWithStroke(ListeningRoomColors.ACCENT_TINT, ListeningRoomColors.ACCENT_BORDER, 1, 10));
        boolean library = remoteHasLibrary();
        boolean shared = ui.page == Page.LOCAL && sharedLibraryAvailable();
        TextView label = ui.text(ui.devices.reconnecting ? ui.devices.targetName() + " 暂时离线 · 等待重连"
                : "正在遥控 " + ui.devices.targetName() + (shared ? "" : library ? " · 播放、队列和曲库" : " · 播放和队列")
                + (borrowsTidal() ? "，TIDAL 浏览使用它的登录" : ""), 13, ACCENT, true);
        String hint = lendHint();
        if (hint != null) label.append("\n" + hint);
        label.setCompoundDrawablesRelativeWithIntrinsicBounds(new PlayerIcon("devices", ACCENT, ui.dp(18)), null, null, null);
        label.setCompoundDrawablePadding(ui.dp(8));
        banner.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        if (shared && library && !remoteLibInside() && ui.localGroup == null && ui.localPlaylist == null
                && ui.localFolder == null && ui.localSmart == null) {
            boolean peer = browsingPeerLibrary();
            Button switchLibrary = ui.secondary(peer ? "看云端曲库" : "看设备曲库",
                    () -> openLibraryTab(peer ? SHARED_LIBRARY : 0));
            switchLibrary.setTextSize(13);
            banner.addView(switchLibrary, new LinearLayout.LayoutParams(-2, ui.dp(34)));
        }
        Button back = ui.secondary("切回本机", () -> selectDevice(null));
        back.setTextSize(13);
        banner.addView(back, new LinearLayout.LayoutParams(-2, ui.dp(34)));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(6));
        ui.root.addView(banner, layout);
    }

    boolean remoteHasLibrary() {
        RemoteDevices.Device device = remoteMode() ? ui.devices.targetDevice() : null;
        return device != null && (device.android() || device.sessionPlayer()
                || (ui.devices.state != null && ui.devices.state.hasLibrary));
    }

    void resetRemoteLibrary() {
        remoteLibTracks.clear();
        remoteLibPlaylists.clear();
        remoteLibKey = "";
        remoteLibLoading = false;
        remoteLibError = "";
        remoteLibNext = -1;
        ui.remoteLibTab = sharedLibraryAvailable() ? SHARED_LIBRARY : 0;
        ui.remoteLibQuery = "";
        ui.remoteLibPlaylist = "";
        remoteLibGroups.clear();
        ui.remoteLibGroup = "";
        ui.remoteLibGroupTitle = "";
    }

    /** Sort names the device understands, in the order of {@link #LIBRARY_SORTS}. */
    static final String[] REMOTE_SORTS = {"title", "artist", "album", "title", "added"};

    void loadRemoteLibrary(boolean append) {
        boolean playlists = ui.remoteLibTab == 2 && ui.remoteLibPlaylist.isEmpty();
        int category = ui.remoteLibTab == 1 || ui.remoteLibTab >= 3 ? ui.remoteLibTab : 0;
        String key = ui.devices.target + "\n" + ui.remoteLibTab + "\n" + ui.remoteLibQuery + "\n" + ui.remoteLibPlaylist
                + "\n" + ui.remoteLibGroup + "\n" + remoteLibSort;
        if (append ? remoteLibLoading || remoteLibNext < 0 || !key.equals(remoteLibKey) : key.equals(remoteLibKey)) return;
        remoteLibLoading = true;
        remoteLibKey = key;
        if (!append) {
            remoteLibError = "";
            remoteLibTracks.clear();
            remoteLibGroups.clear();
            remoteLibNext = -1;
        }
        try {
            JSONObject command = new JSONObject().put("op", "library")
                    .put("action", ui.remoteLibTab == REMOTE_RECENT ? "recent" : "local")
                    .put("query", ui.remoteLibQuery).put("playlist", ui.remoteLibTab == 2 ? ui.remoteLibPlaylist : "")
                    .put("category", playlists ? 0 : category).put("group", ui.remoteLibGroup)
                    .put("sort", REMOTE_SORTS[Math.max(0, Math.min(REMOTE_SORTS.length - 1, remoteLibSort))])
                    .put("offset", append ? remoteLibNext : 0);
            ui.devices.query(command, (result, error) -> {
                if (!key.equals(remoteLibKey)) return;
                remoteLibLoading = false;
                if (!error.isEmpty()) remoteLibError = error;
                else {
                    if (!append) {
                        remoteLibTracks.clear();
                        remoteLibGroups.clear();
                    }
                    org.json.JSONArray items = result.optJSONArray("tracks");
                    for (int i = 0; items != null && i < items.length(); i++) {
                        JSONObject item = items.optJSONObject(i);
                        if (item != null) remoteLibTracks.add(item);
                    }
                    org.json.JSONArray groups = result.optJSONArray("groups");
                    for (int i = 0; groups != null && i < groups.length(); i++) {
                        JSONObject group = groups.optJSONObject(i);
                        if (group != null) remoteLibGroups.add(group);
                    }
                    remoteLibNext = result.optInt("next", -1);
                    org.json.JSONArray names = result.optJSONArray("playlists");
                    if (names != null) {
                        remoteLibPlaylists.clear();
                        for (int i = 0; i < names.length(); i++) remoteLibPlaylists.add(names.optString(i));
                    }
                }
                if (ui.page == Page.LOCAL || ui.page == Page.SEARCH) ui.render();
            });
        } catch (org.json.JSONException ignored) {
            remoteLibLoading = false;
        }
    }

    /** Inside a group or playlist of the controlled device's library (the header shows a back button). */
    boolean remoteLibInside() {
        return browsingPeerLibrary() && (!ui.remoteLibGroup.isEmpty() || (ui.remoteLibTab == 2 && !ui.remoteLibPlaylist.isEmpty()));
    }

    void remoteLibLeave() {
        ui.remoteLibGroup = "";
        ui.remoteLibGroupTitle = "";
        ui.remoteLibPlaylist = "";
        ui.render();
    }

    /** The controlled device's music library, with the same layout as this phone's 音乐库. */
    void remoteLibraryPage(boolean filters) {
        String name = ui.devices.targetName();
        if (ui.devices.reconnecting) {
            ui.empty("正在等待 " + name + " 重新连接", ui.devices.error);
            return;
        }
        if (!remoteHasLibrary()) {
            ui.empty(name + " 没有本地音乐库", "电脑端播放 TIDAL 和网易云。在 TIDAL 或网易云中选歌，就会在 " + name + " 播放。");
            ui.content.addView(ui.menuRow("浏览 TIDAL", "浏览 TIDAL", () -> ui.enterSource(SearchSource.TIDAL)));
            ui.content.addView(ui.menuRow("浏览网易云", "浏览网易云", () -> ui.enterSource(SearchSource.NETEASE)));
            return;
        }
        loadRemoteLibrary(false);
        boolean inside = remoteLibInside();
        if (filters && !inside) {
            TextView info = ui.text(ui.remoteLibTab == REMOTE_RECENT ? name + " 最近播放的歌曲" : name + " 的音乐库",
                    14, MUTED, false);
            info.setPadding(0, 0, 0, ui.dp(8));
            ui.content.addView(info);
            int recent = MainActivity.REMOTE_LIBRARY_TABS;
            String[] labels = java.util.Arrays.copyOf(MainActivity.LIBRARY_TABS, recent + 1);
            labels[recent] = "最近播放";
            ui.localScreens.pinLibraryTabs(labels, ui.remoteLibTab == REMOTE_RECENT ? recent : ui.remoteLibTab, tab -> {
                ui.remoteLibTab = tab == recent ? REMOTE_RECENT : tab;
                ui.remoteLibQuery = "";
                ui.render();
            });
        }
        if (!remoteLibError.isEmpty()) {
            ui.empty("读取 " + name + " 的音乐库失败", remoteLibError);
            ui.content.addView(ui.menuRow("重试", "重试", () -> { remoteLibKey = ""; ui.render(); }));
            return;
        }
        boolean waiting = remoteLibLoading && remoteLibTracks.isEmpty() && remoteLibGroups.isEmpty();
        if (waiting) {
            ui.empty("正在读取 " + name + " 的音乐库…", "");
            return;
        }
        if (ui.remoteLibTab == 2 && !inside) {
            if (remoteLibPlaylists.isEmpty()) ui.empty("暂无歌单", "在 " + name + " 上新建或导入歌单后会显示在这里。");
            for (String playlist : remoteLibPlaylists) {
                ui.content.addView(ui.entry(playlist, "歌单", "", () -> {
                    ui.remoteLibPlaylist = playlist;
                    ui.render();
                }));
            }
            return;
        }
        boolean grouped = (ui.remoteLibTab == 1 || ui.remoteLibTab >= 3) && ui.remoteLibGroup.isEmpty() && filters;
        if (grouped) {
            if (remoteLibGroups.isEmpty()) {
                ui.empty(name + " 还没有导入本地音乐", "");
                return;
            }
            for (JSONObject group : remoteLibGroups) {
                String detail = group.optInt("count") + " 首歌曲";
                if (!group.optString("detail").isEmpty()) detail = group.optString("detail") + " · " + detail;
                ui.content.addView(ui.entry(group.optString("title"), detail, "", () -> {
                    ui.remoteLibGroup = group.optString("id");
                    ui.remoteLibGroupTitle = group.optString("title");
                    ui.render();
                }));
            }
            if (remoteLibNext >= 0) {
                ui.content.addView(ui.menuRow(remoteLibLoading ? "正在加载…" : "加载更多", "加载更多", () -> loadRemoteLibrary(true)));
            }
            return;
        }
        if (remoteLibTracks.isEmpty()) {
            if (ui.remoteLibTab == REMOTE_RECENT) ui.empty("还没有播放记录", "");
            else ui.empty(ui.remoteLibQuery.isEmpty() ? (inside ? "暂无歌曲" : name + " 还没有导入本地音乐") : "没有找到匹配的歌曲", "");
            return;
        }
        if (filters && ui.remoteLibTab == 0 && !inside) {
            ui.content.addView(ui.toolbar(
                    ui.withIcon(ui.secondary("排序 · " + MainActivity.LIBRARY_SORTS[remoteLibSort], this::chooseRemoteSort), "sort", ACCENT),
                    ui.withIcon(ui.secondary("搜索", () -> ui.openSearch(SearchSource.LOCAL)), "search", ACCENT)));
        }
        boolean local = false;
        for (JSONObject track : remoteLibTracks) if (track.optLong("id") < 0) local = true;
        if (local && ui.remoteLibTab != REMOTE_RECENT) {
            ui.content.addView(ui.toolbar(ui.withIcon(ui.primary("播放", () -> remoteLibraryPlayAll(false)), "play", BG),
                    ui.withIcon(ui.secondary("随机", () -> remoteLibraryPlayAll(true)), "shuffle", ACCENT)));
        }
        for (int i = 0; i < remoteLibTracks.size(); i++) {
            int at = i;
            JSONObject track = remoteLibTracks.get(i);
            String detail = track.optString("artist");
            String album = track.optString("album");
            if (!album.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + album;
            if (detail.isEmpty()) detail = track.optLong("id") < 0 ? "本地音频" : "TIDAL";
            String cover = RemoteDevices.remoteCover(track, ui.devices.targetDevice().sessionPlayer());
            LinearLayout entry = ui.entry(track.optString("title"), detail, cover,
                    () -> remoteLibraryPlay(at));
            entry.addView(ui.iconButton("more", "更多 " + track.optString("title"), () -> remoteLibraryMenu(track)));
            ui.content.addView(entry);
        }
        if (remoteLibNext >= 0) {
            ui.content.addView(ui.menuRow(remoteLibLoading ? "正在加载…" : "加载更多", "加载更多", () -> loadRemoteLibrary(true)));
        }
    }

    void chooseRemoteSort() {
        ActionSheet.choose(ui, "排序", MainActivity.LIBRARY_SORTS, remoteLibSort, choice -> {
                    remoteLibSort = choice;
                    ui.render();
                });
    }

    void remoteLibrarySend(JSONObject command, String message) {
        if (ui.devices.send(command)) ui.toast(message);
        else ui.toast(ui.devices.sendProblem());
    }

    /** Local/cloud files play as a list from the chosen song on, like this phone's lists. */
    void remoteLibraryPlay(int at) {
        if (!remoteMode() || at >= remoteLibTracks.size()) return;
        JSONObject track = remoteLibTracks.get(at);
        try {
            JSONObject command;
            if (ui.remoteLibTab != REMOTE_RECENT && track.optLong("id") < 0) {
                org.json.JSONArray ids = new org.json.JSONArray();
                org.json.JSONArray sentTracks = new org.json.JSONArray();
                for (int i = at; i < remoteLibTracks.size() && ids.length() < 50; i++) {
                    JSONObject item = remoteLibTracks.get(i);
                    long id = item.optLong("id");
                    if (id < 0) {
                        ids.put(id);
                        sentTracks.put(item);
                    }
                }
                command = new JSONObject().put("op", "library").put("action", "play-list")
                        .put("ids", ids).put("tracks", sentTracks).put("shuffle", false);
            } else {
                command = new JSONObject().put("op", "library").put("action", "song")
                        .put("id", track.optLong("id")).put("track", track).put("mode", "play");
            }
            remoteLibrarySend(command, "正在 " + ui.devices.targetName() + " 播放：" + track.optString("title"));
        } catch (org.json.JSONException ignored) {}
    }

    void remoteLibraryPlayAll(boolean shuffled) {
        org.json.JSONArray ids = new org.json.JSONArray();
        org.json.JSONArray sentTracks = new org.json.JSONArray();
        for (JSONObject track : remoteLibTracks) {
            long id = track.optLong("id");
            if (id < 0 && ids.length() < 50) {
                ids.put(id);
                sentTracks.put(track);
            }
        }
        if (ids.length() == 0) return;
        try {
            remoteLibrarySend(new JSONObject().put("op", "library").put("action", "play-list")
                    .put("ids", ids).put("tracks", sentTracks).put("shuffle", shuffled),
                    "正在 " + ui.devices.targetName() + " 播放本页歌曲");
        } catch (org.json.JSONException ignored) {}
    }

    void remoteLibraryMenu(JSONObject track) {
        RemoteDevices link = ui.devices;
        int generation = link.generation();
        String name = ui.devices.targetName();
        String commentLabel = PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论";
        ActionSheet.show(ui, track.optString("title"), new String[]{"下一首播放", "追加到队列", commentLabel}, choice -> {
                    if (choice == 2) {
                        NeteaseCommentsDialog.open(ui, NeteaseCommentMatcher.Target.fromRemoteJson(track));
                        return;
                    }
                    if (ui.devices != link || generation != link.generation()) return;
                    try {
                        remoteLibrarySend(new JSONObject().put("op", "library").put("action", "song")
                                .put("id", track.optLong("id")).put("track", track).put("mode", choice == 0 ? "next" : "add"),
                                choice == 0 ? "已加入 " + name + " 的下一首" : "已加入 " + name + " 的队列");
                    } catch (org.json.JSONException ignored) {}
                });
    }

    /** Home while controlling another device: what it plays and where its music is. */
    void remoteHome() {
        remoteHomeSignature = homeSignature();
        String name = ui.devices.targetName();
        RemoteDevices.State state = ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        LinearLayout box = ui.panel(current == null ? "正在遥控 " + name : current.title,
                !ui.devices.error.isEmpty() ? ui.devices.error : current == null ? (state == null ? "正在连接…" : "尚未播放") :
                        (state.loading ? "加载中 · " : state.playing ? "正在播放 · " : "已暂停 · ") + name
                                + (current.artist.isEmpty() ? "" : " · " + current.artist));
        if (current != null && !current.cover.isEmpty()) {
            ImageView image = ui.art(0);
            String covTitle = !current.album.isEmpty() ? current.album : current.title;
            ui.artwork.loadRemote(image, current, 640, covTitle);
            image.setContentDescription("放大封面");
            image.setOnClickListener(v -> ui.zoomCover(image,
                    large -> ui.artwork.loadRemote(large, current, 1280, covTitle),
                    covTitle, null, current.cover));
            box.addView(image, 0, new LinearLayout.LayoutParams(-1, ui.dp(220)));
        }
        box.addView(ui.toolbar(ui.withIcon(ui.primary("打开播放器", () -> ui.open(Page.PLAYER)), "play", BG),
                ui.secondary("播放队列", () -> ui.open(Page.QUEUE))));
        if (sharedLibraryAvailable()) {
            ui.content.addView(ui.menuRow("云端曲库", "浏览共享曲库，在 " + name + " 播放",
                    () -> openLibraryTab(SHARED_LIBRARY)));
        }
        if (remoteHasLibrary()) {
            RemoteDevices.Device target = ui.devices.targetDevice();
            if (!sharedLibraryAvailable() || target == null || !target.sessionPlayer()) {
                ui.content.addView(ui.menuRow(name + " 的音乐库", "浏览并点播设备上的音乐", () -> openLibraryTab(0)));
            }
            ui.content.addView(ui.menuRow(name + " 的最近播放", "这台设备最近播放的歌曲", () -> openLibraryTab(REMOTE_RECENT)));
        } else {
            ui.content.addView(ui.text(name + " 播放 TIDAL 和网易云。在下方音源中选歌，就会在这台设备播放。", 14, MUTED, false));
        }
        ui.content.addView(ui.menuRow("浏览 TIDAL", "浏览 TIDAL", () -> ui.enterSource(SearchSource.TIDAL)));
        ui.content.addView(ui.menuRow("浏览网易云", "浏览网易云", () -> ui.enterSource(SearchSource.NETEASE)));
    }

    private boolean canTransfer() {
        if (!remoteMode()) return ui.playback != null && canPlayRemotely(ui.playback.current());
        RemoteDevices.State state = ui.devices.state;
        return state != null && state.current() != null && state.current().transferable();
    }

    /** null means this phone. A plain selection never overwrites a queue. */
    void transferTo(RemoteDevices.Device destination) {
        transfer(null, destination);
    }

    /** A card can bring another device's queue here without first changing output. */
    private void transfer(RemoteDevices.Device card, RemoteDevices.Device destination) {
        RemoteDevices link = ui.devices;
        PlaybackService player = ui.playback;
        if (link == null || player == null || transferring) return;
        boolean here = destination == null;
        boolean localSource = card == null && !link.active();
        if (here && localSource || !here && destination.id.equals(link.target)) return;
        if (link.pending() > 0) { ui.toast("正在发送遥控命令，请稍后再试"); return; }
        if (card != null && (!link.zoneTransfer || !here || !card.sameCurrent(link.findDevice(card.id)))) {
            ui.toast("设备状态已变化，请重新选择");
            return;
        }
        if (card != null ? !card.transferable : !canTransfer()) { ui.toast("此歌曲仅可在原设备播放"); return; }
        RemoteDevices.Device self = link.selfDevice();
        RemoteDevices.Device target = here ? self : link.findDevice(destination.id);
        if (!here && !link.available(destination.id)) { ui.toast("目标设备已离线"); return; }
        String name = here ? "本机" : target.name;
        RemoteDevices.State state = link.state;
        int generation = link.generation();
        final String from, sourceName;
        final long trackId;
        final int index;
        final Object revision;
        final java.util.function.BooleanSupplier sourceUnchanged;
        if (card != null) {
            from = card.id;
            sourceName = card.name;
            trackId = card.nowId;
            index = card.index;
            revision = card.revision;
            sourceUnchanged = () -> link.zoneTransfer && card.sameCurrent(link.findDevice(from));
        } else if (localSource) {
            from = self == null ? "" : self.id;
            sourceName = "本机";
            trackId = player.current().id;
            index = player.index;
            revision = player.queueRevision;
            sourceUnchanged = () -> player.index == index && revision.equals(player.queueRevision)
                    && player.current() != null && player.current().id == trackId;
        } else {
            from = link.target;
            sourceName = link.targetName();
            trackId = state.current().id;
            index = state.queueOffset + state.index;
            revision = state.revision;
            sourceUnchanged = () -> state.sameCurrent(link.state);
        }
        Runnable start = () -> {
            if (ui.isDestroyed() || ui.devices != link || transferring || generation != link.generation()) return;
            if (ui.playback != player || link.pending() > 0 || !sourceUnchanged.getAsBoolean()) {
                ui.toast("播放状态已变化，请重新选择");
                return;
            }
            if (!here && !link.available(destination.id)) { ui.toast("目标设备已离线"); return; }
            // Older relays have no cross-device transfer endpoint.
            if (!link.zoneTransfer) {
                if (here) pullLegacyQueue();
                else if (localSource) remoteTracks(player.queue, index, false, "play",
                        player.playbackPosition(), false, target);
                else ui.toast("请先更新播放器服务器");
                return;
            }
            if (from.isEmpty() || target == null || (here || localSource) && (self == null || !self.online)) {
                ui.toast("本机尚未连接到播放器服务器，请稍后再试");
                link.refreshSoon();
                return;
            }
            try {
                JSONObject request = RemoteDevices.transferCommand(from, target.id, trackId, index, revision);
                transferring = true;
                ui.toast("正在转到「" + name + "」…");
                link.query(target.id, request, (result, error) -> {
                    transferring = false;
                    if (ui.isDestroyed()) return;
                    link.refreshSoon();
                    if (!error.isEmpty()) { ui.toast(error); return; }
                    // The relay waited for actual playback and paused the source if it was unchanged.
                    link.select(here ? null : target.id);
                    String warning = result.optString("warning");
                    ui.toast("已转到「" + name + "」" + (warning.isEmpty() ? "" : " · " + warning));
                });
            } catch (org.json.JSONException invalid) {
                ui.toast("无法发送转移请求");
            }
        };
        boolean occupied = here ? !player.queue.isEmpty() : target.queueTotal > 0 || target.hasNow;
        if (!occupied) start.run();
        else new AlertDialog.Builder(ui).setTitle("转移播放")
                .setMessage("将「" + sourceName + "」的播放队列和进度转到「"
                        + name + "」，会替换目标设备的当前队列。")
                .setNegativeButton("取消", null)
                .setPositiveButton("转移播放", (dialog, which) -> start.run()).show();
    }

    private void pushQueue(RemoteDevices.Device device, JSONObject command, long trackId, boolean partial) {
        PlaybackService player = ui.playback;
        long revision = player.queueRevision;
        int index = player.index;
        transferring = true;
        ui.toast("正在转到「" + device.name + "」…");
        ui.devices.query(device.id, command, (result, error) -> {
            transferring = false;
            if (ui.isDestroyed()) return;
            RemoteDevices.State accepted = RemoteDevices.State.parse(result);
            if (accepted == null || accepted.current() == null || accepted.current().id != trackId || !accepted.actualPlaying) {
                ui.toast((error.isEmpty() ? "对方未确认播放" : error) + "，已保留本机播放");
                return;
            }
            if (ui.playback != player || player.queueRevision != revision || player.index != index
                    || player.current() == null || player.current().id != trackId) {
                ui.toast("目标设备已接收歌曲，本机队列已变化，未暂停本机");
                return;
            }
            player.pauseForTransfer();
            ui.devices.select(device.id);
            ui.toast("已转到「" + device.name + "」" + (partial ? " · 仅转移部分可播放歌曲" : ""));
        });
    }

    /** Resolve the destination's own tracks before asking the source to pause. */
    private void pullLegacyQueue() {
        if (transferring || !remoteMode() || ui.playback == null) return;
        RemoteDevices link = ui.devices;
        int generation = link.generation();
        RemoteDevices.State state = link.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        if (current == null || !current.transferable()) {
            ui.toast("此歌曲仅可在原设备播放");
            return;
        }
        PlaybackService player = ui.playback;
        boolean tidal = player.tidal() != null;
        boolean cloud = MediaServerClient.isActive(player) && player.mediaServerLibrary != null;
        boolean qobuz = player.qobuz().signedIn();
        if (current.cloud && !cloud) { ui.toast("请先在本机登录云端曲库"); return; }
        if (current.tidalId > 0 && !tidal) { ui.toast("请先在本机登录 TIDAL"); return; }
        if (QobuzClient.owns(current.id) && !qobuz) { ui.toast("请先在本机登录 Qobuz"); return; }
        int start = Math.min(state.index, Math.max(0, state.queue.size() - 50));
        List<RemoteDevices.Track> window = new ArrayList<>(state.queue.subList(start, Math.min(state.queue.size(), start + 50)));
        transferring = true;
        ui.toast("正在读取「" + link.targetName() + "」的播放队列…");
        ui.worker.submit(() -> {
            List<TidalClient.Track> tracks = new ArrayList<>();
            int at = -1;
            for (RemoteDevices.Track track : window) {
                if (!track.transferable() || (track.cloud && !cloud) || (track.tidalId > 0 && !tidal)
                        || (QobuzClient.owns(track.id) && !qobuz)) continue;
                try {
                    // Only the current track may trigger a library sync. Never use URLs from another device.
                    TidalClient.Track local = track.cloud
                            ? (track == current ? RemoteLibrary.cloudTrack(player, track.id) : player.mediaServerLibrary.track(track.id))
                            : RemoteLibrary.summary(track.id, new JSONObject().put("title", track.title).put("artist", track.artist)
                                    .put("album", track.album).put("cover", track.cover));
                    if (track == current) at = tracks.size();
                    tracks.add(local);
                } catch (Exception skipped) {
                    if (track == current) break;
                }
            }
            int index = at;
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || ui.devices != link || generation != link.generation()) return;
                RemoteDevices.State latest = link.state;
                if (ui.playback != player || index < 0 || !state.sameCurrent(latest) || link.pending() > 0) {
                    transferring = false;
                    ui.toast(index < 0 ? "本机无法读取这首歌，已保留原设备播放" : "播放状态已变化，请重新选择");
                    return;
                }
                RemoteDevices.Reply finish = (reply, error) -> {
                    transferring = false;
                    if (ui.isDestroyed() || ui.playback != player) return;
                    RemoteDevices.State stopped = RemoteDevices.State.parse(reply);
                    if (!error.isEmpty() || latest.playing && (!latest.sameCurrent(stopped) || stopped.playing)) {
                        ui.toast(error.isEmpty() ? "未确认原设备暂停，暂未转移" : error);
                        return;
                    }
                    long position = stopped == null ? latest.position() : stopped.position();
                    link.select(null);
                    player.receiveTransfer(tracks, index, position);
                    ui.toast("在本机继续播放 · " + UiKit.displayTitle(tracks.get(index))
                            + (tracks.size() < state.queueTotal ? "（已接收 " + tracks.size() + " 首）" : ""));
                };
                if (!latest.playing) finish.done(null, "");
                else if (!latest.supportsPause) {
                    transferring = false;
                    ui.toast("旧版设备请先暂停播放，再转到本机");
                } else try {
                    link.query(new JSONObject().put("op", "pause").put("expectedTrackId", current.id)
                            .put("expectedIndex", latest.queueOffset + latest.index).put("revision", latest.revision), finish);
                } catch (org.json.JSONException invalid) {
                    transferring = false;
                    ui.toast("无法发送暂停命令");
                }
            });
        });
    }

    void remoteQueueCommand(String op, int index, int to) {
        RemoteDevices.State state = remoteMode() ? ui.devices.state : null;
        if (state == null || index < 0 || index >= state.queue.size()) return;
        try {
            if (!ui.devices.send(state.queueCommand(op, index, to))) ui.toast(ui.devices.sendProblem());
        } catch (org.json.JSONException ignored) {}
    }

    /** Fill the mini player and Now Playing from the remote device, using the same views. */
    void updateRemotePlayer() {
        RemoteDevices.State state = ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        String name = ui.devices.targetName();
        String problem = !ui.devices.error.isEmpty() ? ui.devices.error : state != null ? state.error : "";
        boolean playing = state != null && state.playing;
        String art = current == null ? "" : current.cover;
        String artName = current == null ? name : current.album.isEmpty() ? current.title : current.album;
        if (ui.mini != null) {
            ui.nowPlaying.applyMiniVisibility();
            GradientDrawable outline = ui.shape(RAISED, 15);
            outline.setStroke(ui.dp(1), ACCENT);
            ui.mini.setBackground(outline);
            ui.miniTitle.setText(current != null ? current.title : state == null ? "正在连接 " + name + "…" : "尚未播放");
            ui.miniArtist.setText(!problem.isEmpty() ? problem : "遥控 · " + name
                    + (current == null || current.artist.isEmpty() ? "" : " · " + current.artist));
            ui.miniArtist.setTextColor(problem.isEmpty() ? ACCENT : ListeningRoomColors.DANGER);
            ui.miniArtist.setVisibility(View.VISIBLE);
            ui.artwork.loadRemote(ui.miniArt, current, 160, artName);
            ui.nowPlaying.playIcon(ui.miniPlay, playing);
        }
        if (ui.seek == null) return;
        RemoteDevices.Track next = null;
        if (current != null) {
            int following = state.index + 1;
            if (following < state.queue.size()) next = state.queue.get(following);
            else if (state.repeat == 1 && state.queueOffset == 0 && state.queue.size() == state.queueTotal) next = state.queue.get(0);
        }
        ui.nowPlaying.updateQueueSummary(state == null ? -1 : state.queueTotal,
                next == null ? null : next.title, next == null ? "" : next.artist);
        String coverKey = (current == null ? 0 : current.id) + "\n" + art + "\n" + artName;
        if (!coverKey.equals(ui.visibleRemoteCover)) {
            ui.visibleRemoteCover = coverKey;
            ui.artwork.loadRemote(ui.cover, current, 640, artName);
        }
        ui.playerHeading.setText("遥控 · " + name);
        ui.title.setText(current != null ? current.title : state == null ? "正在连接…" : "尚未播放");
        ui.subtitle.setText(current == null ? "可从歌曲菜单发送到此设备"
                : !current.artist.isEmpty() ? current.artist : current.album);
        showPlayingAlbum(current == null ? "" : current.album, current != null && !current.artist.isEmpty());
        ui.favorite.setVisibility(View.INVISIBLE);
        boolean quality = state != null && (!state.quality.isEmpty() || !state.requested.isEmpty());
        ui.playerQuality.setVisibility(quality ? View.VISIBLE : View.GONE);
        if (quality) {
            int requested = java.util.Arrays.asList(PlaybackService.QUALITIES).indexOf(state.requested);
            String label = !state.quality.isEmpty() ? state.quality
                    : requested >= 0 ? PlaybackService.QUALITY_NAMES[requested] : "";
            ui.playerQuality.setText(label + (state.requested.isEmpty() ? "" : "  ▾"));
            ui.playerQuality.setEnabled(!state.requested.isEmpty());
            ui.playerQuality.setTextColor(label.startsWith("Max") ? 0xffe8c77a : ACCENT);
        }
        ui.playerDetails.setEnabled(current != null);
        ui.playerDetails.setVisibility(View.VISIBLE);
        ui.playerLyrics.setVisibility(current == null ? View.GONE : View.VISIBLE);
        ui.playerComments.setVisibility(View.GONE);
        ui.nowPlaying.playIcon(ui.play, playing);
        boolean shuffled = state != null && state.shuffle;
        int mode = state == null ? 0 : state.repeat;
        ui.shuffle.setImageDrawable(new PlayerIcon("shuffle", shuffled ? ACCENT : MUTED, ui.dp(22)));
        ui.shuffle.setContentDescription(shuffled ? "关闭随机播放" : "打开随机播放");
        ui.repeat.setImageDrawable(new PlayerIcon(mode == 2 ? "repeat-one" : "repeat", mode == 0 ? MUTED : ACCENT, ui.dp(22)));
        ui.repeat.setContentDescription(mode == 2 ? "单曲循环" : mode == 1 ? "队列循环" : "关闭循环");
        ui.message.setText(!problem.isEmpty() ? problem : state == null ? "正在连接 " + name + "…"
                : state.loading ? "设备正在获取音频流…" : ui.devices.pending() > 0 ? "正在发送…" : "");
        ui.nowPlaying.updatePosition();
    }

    /** The remote device's queue, laid out like this phone's. */
    void remoteQueue() {
        String name = ui.devices.targetName();
        ui.content.addView(ui.menuRow("遥控 · " + name, "切换播放设备", this::showDevicePicker));
        RemoteDevices.State state = ui.devices.state;
        if (state == null) {
            ui.empty(ui.devices.error.isEmpty() ? "正在读取队列…" : ui.devices.error, "队列来自 " + name);
            return;
        }
        if (state.queue.isEmpty()) {
            ui.empty("队列是空的", "从歌曲菜单发送歌曲到 " + name);
            return;
        }
        RemoteDevices.Track playing = state.current();
        RemoteDevices link = ui.devices;
        int generation = link.generation();
        if (playing != null && playing.transferable()) {
            ui.content.addView(ui.menuRow("接到本机", "转移当前进度和可播放的歌曲", () -> {
                if (ui.devices == link && link.generation() == generation && state.sameCurrent(link.state)) transferTo(null);
            }));
        }
        if (state.index >= -1 && state.index + 1 < state.queue.size()) {
            ui.content.addView(ui.menuRow("清空待播", "保留当前歌曲与播放进度", () -> {
                if (ui.devices != link || generation != link.generation() || link.state == null
                        || !state.revision.equals(link.state.revision)) return;
                try {
                    link.send(new JSONObject().put("op", state.sessionPlayer ? "clear-upcoming" : "clear")
                            .put("revision", state.revision));
                } catch (org.json.JSONException ignored) {}
            }));
        }
        ui.section(state.queueTotal + " 首歌曲" + (state.queueTotal == state.queue.size() ? ""
                : " · 显示第 " + (state.queueOffset + 1) + "–" + (state.queueOffset + state.queue.size()) + " 首"));
        List<RemoteDevices.Track> snapshot = new ArrayList<>(state.queue);
        RecyclerListKit.QueueAdapter adapter = new RecyclerListKit.QueueAdapter(ui, new RecyclerListKit.QueueData() {
            @Override public int size() { return snapshot.size(); }
            @Override public String titleAt(int index) { return snapshot.get(index).title; }
            @Override public String artistAt(int index) { return snapshot.get(index).artist; }
            @Override public void loadArt(ImageView image, int index) {
                RemoteDevices.Track t = snapshot.get(index);
                ui.artwork.loadRemote(image, t, 160, t.title);
            }
            private boolean valid(int index) {
                return ui.devices == link && generation == link.generation() && link.state != null
                        && state.revision.equals(link.state.revision) && state.queueOffset == link.state.queueOffset
                        && index < link.state.queue.size() && snapshot.get(index).id == link.state.queue.get(index).id;
            }
            @Override public void onPlay(int index) { if (valid(index)) remoteQueueCommand("play", index, 0); }
            @Override public void onMore(int index) { if (valid(index)) editRemoteQueue(index, snapshot.get(index)); }
        }, state.index);
        RecyclerListKit.StageAdapter stage = ui.mountRecycler(adapter);
        adapter.attachStage(stage);
        if (ui.revealQueue && state.index >= 0) {
            ui.revealQueue = false;
            ui.scrollRecyclerToBodyIndex(state.index, 48);
        }
    }

    void editRemoteQueue(int at, RemoteDevices.Track track) {
        RemoteDevices link = ui.devices;
        int generation = link.generation();
        int offset = link.state.queueOffset;
        Object revision = ui.devices.state.revision;
        long durationMs = ui.devices.state == null ? 0 : ui.devices.state.durationMs;
        String commentLabel = PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论";
        ActionSheet.show(ui, track.title, new String[]{"查看评论".equals(commentLabel) ? "查看评论" : commentLabel,
                "移到上一位", "移到下一位", "移除"}, choice -> {
                    if (choice == 0) {
                        NeteaseCommentsDialog.open(ui, NeteaseCommentMatcher.Target.fromRemotePlaying(track, durationMs));
                        return;
                    }
                    RemoteDevices.State state = remoteMode() ? ui.devices.state : null;
                    if (state == null || ui.devices != link || generation != link.generation()
                            || offset != state.queueOffset || !revision.equals(state.revision)
                            || at >= state.queue.size() || state.queue.get(at).id != track.id) {
                        ui.toast("队列已更新，请重新选择歌曲");
                        return;
                    }
                    if (choice == 1 && at > 0) remoteQueueCommand("move", at, at - 1);
                    else if (choice == 2 && at + 1 < state.queue.size()) remoteQueueCommand("move", at, at + 1);
                    else if (choice == 3) {
                        if (at == state.index) ui.toast("正在播放的歌曲不能移除");
                        else remoteQueueCommand("remove", at, 0);
                    }
                });
    }

    static String deviceStatus(RemoteDevices.Device device) {
        if (!device.online) return "离线";
        if (!device.hasNow) return "在线 · 空闲";
        return (device.loading ? "加载中 " : device.nowPlaying ? "正在播放 " : "已暂停 ") + device.nowTitle;
    }

    private boolean willPauseLocal() {
        return !remoteMode() && ui.playback != null && ui.playback.playbackRequested();
    }

    void selectDevice(String id) {
        if (ui.devices == null) return;
        if (id != null && !ui.devices.available(id)) {
            ui.toast("设备已离线，请重新选择");
            ui.devices.refreshSoon();
            return;
        }
        boolean borrowed = borrowsTidal();
        String previous = ui.devices.targetName();
        boolean paused = id != null && willPauseLocal();
        if (paused) ui.playback.pauseForTransfer();
        else if (id != null && ui.playback != null) ui.playback.radio.yieldToQueue();
        ui.devices.select(id);
        if (id == null && borrowed) ui.toast("已切回本机播放 · 本机未登录 TIDAL，不再使用「" + previous + "」的登录");
        else ui.toast(id == null ? "已切回本机播放" : (paused ? "已暂停本机，正在遥控 " : "正在遥控 ") + ui.devices.targetName());
    }

    /** Choose which device the player controls. */
    void showDevicePicker() {
        if (ui.devices == null) {
            ui.toast("请先在 设置 → 设备与连接 登录播放器账号");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        appendDeviceChoices(labels, actions, true);
        ActionSheet.list(ui, "播放设备", labels.toArray(new String[0]), which -> actions.get(which).run());
    }

    /** Shared by the header picker and the Now Playing hardware output sheet. */
    void appendDeviceChoices(List<String> labels, List<Runnable> actions, boolean includeLocal) {
        RemoteDevices link = ui.devices;
        if (link == null) return;
        link.refreshSoon();
        int generation = link.generation();
        boolean transfer = canTransfer();
        if (includeLocal || link.active()) {
            labels.add(link.active() ? "○  切回本机" : "●  本机");
            actions.add(() -> selectDevice(null));
        }
        if (link.active() && transfer) {
            labels.add("⇠  接到本机");
            actions.add(() -> {
                if (ui.devices == link && link.generation() == generation) transferTo(null);
            });
        }
        for (RemoteDevices.Device device : link.devices) {
            if (device.self) continue;
            boolean selected = device.id.equals(link.target);
            String hint = device.online && willPauseLocal() ? "切换后暂停本机 · " : "";
            labels.add((selected ? "●  正在遥控 · " : "○  遥控 · ") + device.name
                    + "\n      " + hint + device.platformLabel() + " · " + deviceStatus(device));
            actions.add(() -> {
                if (ui.devices == link) selectDevice(device.id);
            });
            if (device.online && !selected && transfer && (!link.active() || link.zoneTransfer)) {
                labels.add("⇢  转移播放到「" + device.name + "」");
                actions.add(() -> {
                    if (ui.devices == link && generation == link.generation()) transferTo(device);
                });
            }
        }
        labels.add("管理播放设备…");
        actions.add(() -> ui.open(Page.DEVICES));
    }

    /** Every player signed in to this player account. */
    void devicesPage() {
        if (ui.devices == null) {
            ui.empty("尚未登录播放器账号", "在 设置 → 设备与连接 登录后，可查看并遥控同一账号的浏览器、电脑和安卓设备。");
            return;
        }
        String username = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).getString(ServerProfiles.key("player_account"), "");
        ui.content.addView(ui.text("同一账号「" + username + "」的浏览器、电脑和安卓设备。快捷控制会保留本机播放。选择遥控会暂停本机并显示对方的队列，转移播放会将当前队列和进度带到目标设备。",
                14, MUTED, false));
        if (!ui.devices.devicesError.isEmpty()) {
            ui.content.addView(ui.text(ui.devices.devicesError, 14, ListeningRoomColors.DANGER, false));
            ui.content.addView(ui.secondary("重新连接", ui.devices::refreshSoon));
            if (!ui.devices.devicesLoaded) return;
        }
        if (!ui.devices.devicesLoaded) {
            ui.empty("正在读取设备…", "");
            return;
        }
        List<RemoteDevices.Device> sorted = new ArrayList<>(ui.devices.devices);
        java.util.Collections.sort(sorted, (a, b) -> a.self != b.self ? (a.self ? -1 : 1) : Boolean.compare(b.online, a.online));
        ui.content.addView(new View(ui), new LinearLayout.LayoutParams(-1, ui.dp(12)));
        for (RemoteDevices.Device device : sorted) deviceCard(device);
        if (sorted.size() <= 1) {
            ui.content.addView(ui.text("在其他浏览器、电脑或安卓设备上打开播放器并登录同一账号，即可在这里遥控。", 14, MUTED, false));
        } else {
            ui.content.addView(ui.menuRow("退出其他所有设备", "其他电脑、手机和网页都需要重新登录", () ->
                    new AlertDialog.Builder(ui).setTitle("退出其他所有设备？")
                            .setMessage("其他电脑、手机和网页遥控都需要重新登录播放器账号，本机保持登录。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("退出", (dialog, which) -> {
                                if (ui.devices != null) ui.devices.logoutOthers(ui::render);
                            }).show()));
        }
    }

    void deviceCard(RemoteDevices.Device device) {
        boolean selected = device.id.equals(ui.devices.target);
        String state = device.self ? "本机" : selected ? (ui.devices.reconnecting ? "等待重连" : "正在遥控")
                : device.online ? "在线" : "离线";
        String detail = device.platformLabel() + (device.version.isEmpty() ? "" : " · 版本 " + device.version) + " · " + state
                + (device.online || device.self ? "" : " · " + device.lastSeenLabel());
        LinearLayout box = ui.panel(device.name, detail);
        if (selected) {
            GradientDrawable outline = ui.shape(ListeningRoomColors.SURFACE, 16);
            outline.setStroke(ui.dp(1), ACCENT);
            box.setBackground(outline);
        }
        ((TextView) box.getChildAt(0)).setCompoundDrawablesRelativeWithIntrinsicBounds(
                new PlayerIcon("devices", selected || device.self ? ACCENT : MUTED, ui.dp(20)), null, null, null);
        ((TextView) box.getChildAt(0)).setCompoundDrawablePadding(ui.dp(8));
        if (device.hasNow) {
            LinearLayout now = ui.row();
            ImageView image = ui.art(44);
            ui.artwork.seed(image, device.nowTitle);
            ui.artwork.loadCover(image, device.nowCover, 160, device.nowCloud ? device.nowId : 0);
            now.addView(image);
            LinearLayout info = ui.column();
            info.setPadding(ui.dp(12), 0, 0, 0);
            info.addView(ui.single(device.loading ? "加载中" : device.nowPlaying ? "正在播放" : "已暂停",
                    12, device.nowPlaying ? ACCENT : MUTED, false));
            info.addView(ui.single(device.nowTitle, 15, INK, true));
            if (!device.nowArtist.isEmpty()) info.addView(ui.single(device.nowArtist, 12, MUTED, false));
            now.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
            spacing.bottomMargin = ui.dp(8);
            box.addView(now, spacing);
        }
        if (device.self) return;
        if (ui.devices.available(device.id)) {
            List<Button> quick = new ArrayList<>();
            if (device.hasNow) quick.add(ui.secondary("上一首", () -> quickSkip(device, "previous")));
            if (device.hasNow && device.supportsPause) {
                quick.add(ui.secondary(device.nowPlaying ? "暂停" : "播放", () -> {
                    try {
                        quickControl(device, device.playbackCommand());
                    } catch (org.json.JSONException ignored) {}
                }));
            }
            if (device.hasNow) quick.add(ui.secondary("下一首", () -> quickSkip(device, "next")));
            if (device.hasNow && device.seekable) {
                quick.add(ui.secondary("进度", () -> chooseRemoteLevel(device, true)));
            }
            if (device.volume >= 0) {
                quick.add(ui.secondary("音量 " + device.volume + "%", () -> chooseRemoteLevel(device, false)));
            } else if (device.fixedVolume) {
                box.addView(ui.text("请在播放设备上调节音量", 12, MUTED, false));
            }
            if (!quick.isEmpty()) box.addView(ui.toolbar(quick.toArray(new Button[0])));
        }
        List<Button> buttons = new ArrayList<>();
        if (selected) {
            buttons.add(ui.secondary("切回本机", () -> selectDevice(null)));
            if (canTransfer()) buttons.add(ui.secondary("接到本机", () -> transferTo(null)));
        } else {
            Button control = ui.withIcon(ui.primary("遥控", () -> selectDevice(device.id)), "devices", BG);
            control.setEnabled(device.online);
            control.setAlpha(device.online ? 1f : 0.45f);
            buttons.add(control);
            if (device.online && device.transferable && ui.devices.zoneTransfer) {
                buttons.add(ui.secondary("接到本机", () -> transfer(device, null)));
            }
            if (device.online && canTransfer() && (!remoteMode() || ui.devices.zoneTransfer)) {
                buttons.add(ui.secondary("转移播放", () -> transferTo(device)));
            }
        }
        // A web/desktop receiver is an ephemeral playing tab, not a revocable login id.
        if (device.sessionPlayer()) {
            box.addView(ui.toolbar(buttons.toArray(new Button[0])));
            return;
        }
        Button remove = ui.secondary("移除", () -> new AlertDialog.Builder(ui).setTitle("移除 " + device.name + "？")
                .setMessage("该设备需要重新登录播放器账号。")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除", (dialog, which) -> {
                    if (ui.devices != null) ui.devices.remove(device.id, ui::render);
                }).show());
        remove.setTextColor(ListeningRoomColors.DANGER);
        buttons.add(remove);
        box.addView(ui.toolbar(buttons.toArray(new Button[0])));
    }

    /** Device cards can send a single command without changing the active output. */
    private void quickSkip(RemoteDevices.Device device, String op) {
        try {
            quickControl(device, device.guarded(op));
        } catch (org.json.JSONException ignored) {}
    }

    private void quickControl(RemoteDevices.Device device, JSONObject command) {
        RemoteDevices link = ui.devices;
        if (link == null || command == null) return;
        if (!link.available(device.id)) { ui.toast("设备已离线，请重新选择"); return; }
        if (device.id.equals(link.target)) {
            if (!link.send(command)) ui.toast("暂时无法控制该设备，请稍后再试");
            return;
        }
        link.query(device.id, command, (reply, error) -> {
            link.refreshSoon();
            if (!error.isEmpty()) ui.toast(error);
        });
    }

    private void chooseRemoteLevel(RemoteDevices.Device card, boolean seek) {
        RemoteDevices link = ui.devices;
        RemoteDevices.Device device = link.findDevice(card.id);
        if (!link.available(card.id) || (seek ? !card.sameCurrent(device) || !device.seekable : device.volume < 0)) {
            ui.toast("设备状态已变化，请重新选择");
            return;
        }
        int generation = link.generation();
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(8));
        TextView label = ui.text("", 16, INK, true);
        SeekBar slider = new SeekBar(ui);
        slider.setContentDescription("调节「" + device.name + "」的" + (seek ? "播放进度" : "音量"));
        slider.setMax(seek ? (int) Math.min(Integer.MAX_VALUE, device.durationMs) : 100);
        slider.setProgress(seek ? (int) Math.min(slider.getMax(), device.positionMs) : device.volume);
        java.util.function.IntFunction<String> display = value -> seek
                ? UiKit.formatTime(value) + " / " + UiKit.formatTime(device.durationMs) : "音量 " + value + "%";
        label.setText(display.apply(slider.getProgress()));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                label.setText(display.apply(value));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        body.addView(label);
        body.addView(slider, new LinearLayout.LayoutParams(-1, ui.dp(52)));
        new AlertDialog.Builder(ui).setTitle(device.name).setView(body)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (dialog, which) -> {
                    if (ui.devices != link || link.generation() != generation) return;
                    if (seek && !device.sameCurrent(link.findDevice(device.id))) {
                        ui.toast("播放曲目已变化，请重新调整");
                        return;
                    }
                    try {
                        quickControl(device, seek ? device.seekCommand(slider.getProgress())
                                : new JSONObject().put("op", "volume").put("value", slider.getProgress()));
                    } catch (org.json.JSONException ignored) {}
                }).show();
    }

    void editQueue(int at, TidalClient.Track track) {
        String commentLabel = PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论";
        ActionSheet.show(ui, track.title, new String[]{commentLabel, "移到上一位", "移到下一位", "移除"}, choice -> {
                    if (choice == 0) {
                        NeteaseCommentsDialog.open(ui, track);
                        return;
                    }
                    if (remoteMode() || ui.playback == null || at >= ui.playback.queue.size()
                            || ui.playback.queue.get(at) != track) return;
                    if (choice == 1) ui.playback.move(at, at - 1);
                    else if (choice == 2) ui.playback.move(at, at + 1);
                    else if (at == ui.playback.index) ui.toast("正在播放的歌曲不能移除");
                    else ui.playback.remove(at);
                    ui.render();
                });
    }

    void remoteNowPlayingMenu() {
        RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        if (current == null) {
            showDevicePicker();
            return;
        }
        String commentLabel = PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论";
        ActionSheet.show(ui, current.title, new String[]{commentLabel, "播放信息", "切换播放设备"}, choice -> {
            if (choice == 0) {
                NeteaseCommentsDialog.open(ui, NeteaseCommentMatcher.Target.fromRemotePlaying(
                        current, state.durationMs));
            } else if (choice == 1) {
                ui.nowPlaying.showRemoteDetails();
            } else {
                showDevicePicker();
            }
        });
    }
}
