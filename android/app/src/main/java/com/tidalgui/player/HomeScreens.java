package com.tidalgui.player;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.List;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: HomeScreens. */
@UnstableApi
final class HomeScreens {
    final MainActivity ui;

    HomeScreens(MainActivity ui) {
        this.ui = ui;
    }

    // Keep only this Activity's current profile and a bounded number of cover references.
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private LocalLibrary rowLibrary;
    private String rowAccount;
    private final java.util.Map<String, Integer> rowOffsets = new java.util.HashMap<>();
    private HomeCards readyRows, pendingRows;
    private java.lang.ref.WeakReference<LinearLayout> rowsTarget;

    private static final class HomeCards {
        final LocalLibrary library;
        final long revision;
        final List<TidalClient.Track> recent;
        List<LocalLibrary.LocalGroup> albums;
        final List<LocalLibrary.LocalGroup> playlists = new ArrayList<>();

        HomeCards(LocalLibrary library, List<TidalClient.Track> recent) {
            this.library = library;
            this.revision = library.revision();
            this.recent = recent;
        }

        boolean matches(LocalLibrary source, List<TidalClient.Track> history) {
            return library == source && revision == source.revision() && recent.equals(history);
        }
    }

    void home() {
        if (ui.remoteScreens.remoteMode()) {
            ui.remoteScreens.remoteHome();
            return;
        }
        LocalLibrary library = ui.activeLibrary();
        String account = library != null && library == ui.playback.mediaServerLibrary ? MediaServerClient.username(ui) : "";
        if (library != rowLibrary || !account.equals(rowAccount)) {
            rowLibrary = library;
            rowAccount = account;
            readyRows = pendingRows = null;
            rowOffsets.clear();
        }
        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null) {
            for (TidalClient.Track t : ui.playback.history) {
                if (SearchSource.LOCAL.includes(t)) recent.add(t);
            }
        }
        searchLink(SearchSource.LOCAL);
        if (library == null || !library.isReady()) {
            // History is already restored from this profile and can play while
            // SQLite is loading the full catalogue in the background.
            if (!recent.isEmpty()) trackShelf("最近播放", "播放全部",
                    () -> ui.catalogueScreens.playList(recent, 0, false), recent);
            homeNote("正在读取音乐库…");
            if (library != null && library == ui.playback.mediaServerLibrary) {
                previewAlbums(library, ui.content, 0);
            }
            return;
        }
        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        int songs = library.popularSize();
        if (songs == 0) {
            if (cloudMode) {
                sourceIntro("云端曲库", "已获 " + MediaServerClient.hostLabel(ui) + " 云端授权，点击同步加载全库无损专辑。",
                        ui.withIcon(ui.primary("立即同步", () -> MediaServerClient.syncWithUi(ui, true)), "refresh", BG));
            } else if (MediaServerClient.isCloudAuthorized(ui)) {
                sourceIntro("添加音乐或切到云端", "可扫描本机目录，或在设置中一键切换云端无损串流。",
                        ui.withIcon(ui.primary("一键切到云端", () -> MediaServerClient.switchMode(ui, true)), "cloud", BG),
                        ui.withIcon(ui.secondary("扫描本机目录", ui.importExport::pickFolder), "folder", ACCENT));
            } else {
                sourceIntro("添加本机音乐", "扫描本机音乐目录；登录已获云端授权的播放器账号后，将自动开启云端媒体。",
                        ui.withIcon(ui.primary("扫描本机目录", ui.importExport::pickFolder), "folder", BG));
            }
        }

        trackShelf("最近播放", recent.isEmpty() ? null : "播放全部",
                recent.isEmpty() ? null : () -> ui.catalogueScreens.playList(recent, 0, false), recent);
        // Put the cached albums above late recommendations so their tap targets do not move.
        if (songs > 0) showHomeCards(library, recent);
        ui.forYou.homeShelves(library, account);
        if (songs > 0 && !PureLocal.on(ui) && MediaServerClient.isCloudAuthorized(ui)) {
            LinearLayout moodCard = ui.panel("✨ 心情 / 场景生成歌单", "输入此刻心情或生活场景，结合曲库与 AI 即刻编排专属可播歌单。");
            moodCard.addView(ui.toolbar(
                    ui.withIcon(ui.primary("输入心情生成歌单", () -> MoodPlaylistDialog.open(ui)), "sparkles", BG)));
        }
        if (!ui.neteaseScreens.hasPlayerAccount() && !PureLocal.on(ui)) {
            LinearLayout sync = ui.panel("跨设备播放", "登录播放器账号，可在电脑和手机之间同步登录、遥控播放。");
            if (songs > 0 || !recent.isEmpty()) {
                ((LinearLayout.LayoutParams) sync.getLayoutParams()).topMargin = ui.dp(12);
            }
            sync.addView(ui.toolbar(ui.withIcon(ui.secondary("登录播放器账号", ui.settingsScreens::playerAccountLogin),
                    "devices", ACCENT)));
        }
    }

    void searchLink(SearchSource source) {
        boolean cloudLocal = source == SearchSource.LOCAL && !PureLocal.on(ui)
                && !ui.remoteScreens.remoteMode() && MediaServerClient.isActive(ui);
        String label = cloudLocal ? "搜索云端曲库"
                : (source == SearchSource.QOBUZ || source == SearchSource.TIDAL
                ? "搜索 " + source.label : "搜索" + source.label);
        Button search = ui.withIcon(ui.secondary(label, () -> ui.openSearch(source)), "search", MUTED);
        search.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        search.setTextColor(MUTED);
        search.setTextSize(14);
        search.setMinimumHeight(ui.dp(42));
        search.setCompoundDrawablePadding(ui.dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(8);
        ui.content.addView(search, params);
    }

    /** Signed-out sources and an empty local library share a compact introduction and their available actions. */
    void sourceIntro(String title, String detail, Button... actions) {
        FrameLayout card = new FrameLayout(ui);
        card.setBackground(ui.shape(SURFACE, 16));
        card.setClipToOutline(true);
        ImageView photo = new ImageView(ui);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setImageResource(R.drawable.listening_room);
        photo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        photo.setForeground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{ListeningRoomColors.HERO_SCRIM_TOP, ListeningRoomColors.HERO_SCRIM_MID, SURFACE}));
        card.addView(photo, new FrameLayout.LayoutParams(-1, ui.dp(144)));
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(44), ui.dp(16), ui.dp(6));
        body.addView(ui.text(title, 22, INK, true));
        TextView about = ui.text(detail, 14, INK, false);
        about.setPadding(0, ui.dp(4), 0, ui.dp(8));
        body.addView(about);
        body.addView(ui.toolbar(actions));
        card.addView(body, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(12);
        ui.content.addView(card, params);
    }

    private boolean currentHome(LocalLibrary library, LinearLayout page) {
        return !ui.isDestroyed() && !ui.isFinishing() && ui.page == Page.HOME && ui.content == page
                && owner.active() && !owner.media.leaving && ui.activeLibrary() == library;
    }

    // SQLite has checked these individual records but has not validated the complete
    // catalogue. Display a small, non-interactive row until the usual ready event.
    private void previewAlbums(LocalLibrary library, LinearLayout page, int attempt) {
        if (!currentHome(library, page) || library.isReady()) return;
        List<TidalClient.Track> preview = library.popularPreview();
        if (preview.isEmpty()) {
            if (attempt < 25) ui.handler.postDelayed(() -> previewAlbums(library, page, attempt + 1), 80);
            return;
        }
        List<LocalLibrary.LocalGroup> albums = albums(java.util.Collections.emptyList(), preview, 4);
        if (!library.isReady()) groupShelf(page, "专辑", null, albums, "home-album-preview", false);
    }

    private void showHomeCards(LocalLibrary library, List<TidalClient.Track> recent) {
        LinearLayout target = ui.column();
        ui.content.addView(target);
        rowsTarget = new java.lang.ref.WeakReference<>(target);
        if (readyRows != null && readyRows.matches(library, recent)) {
            pendingRows = null;
            drawHomeCards(target, readyRows);
            return;
        }
        if (pendingRows != null && pendingRows.matches(library, recent)) return;
        HomeCards rows = pendingRows = new HomeCards(library, recent);
        ui.worker.execute(() -> {
            if (!owner.active() || Thread.currentThread().isInterrupted()) return;
            rows.albums = albums(recent, library.popularView(), 12);
            for (String name : library.playlists()) {
                if (rows.playlists.size() >= 12 || Thread.currentThread().isInterrupted()) break;
                rows.playlists.add(library.playlistPreview(name));
            }
            ui.handler.post(() -> {
                if (ui.isDestroyed() || pendingRows != rows) return;
                pendingRows = null;
                if (rows.revision != library.revision()) return;
                readyRows = rows;
                LinearLayout current = rowsTarget.get();
                if (current != null && currentHome(library, ui.content) && current.getParent() == ui.content)
                    drawHomeCards(current, rows);
            });
        });
    }

    private void drawHomeCards(LinearLayout target, HomeCards rows) {
        groupShelf(target, "专辑", () -> openLocalLibrary(1), rows.albums, "home-albums", true);
        groupShelf(target, "歌单", () -> openLocalLibrary(2), rows.playlists, "home-playlists", true);
    }

    static List<LocalLibrary.LocalGroup> albums(List<TidalClient.Track> recent, List<TidalClient.Track> popular,
                                                int limit) {
        if (limit <= 0) return java.util.Collections.emptyList();
        java.util.Map<String, LocalLibrary.LocalGroup> grouped = new java.util.LinkedHashMap<>();
        for (TidalClient.Track track : recent) {
            rememberAlbum(grouped, track);
            if (grouped.size() >= limit) return new ArrayList<>(grouped.values());
        }
        for (TidalClient.Track track : popular) {
            rememberAlbum(grouped, track);
            if (grouped.size() >= limit) break;
        }
        return new ArrayList<>(grouped.values());
    }

    private static void rememberAlbum(java.util.Map<String, LocalLibrary.LocalGroup> grouped, TidalClient.Track track) {
        if (track == null || !(track.isLocal() || track.isWebdav() || track.isSmb())) return;
        LocalLibrary.LocalGroup candidate = LocalLibrary.groupFor(track, 1);
        if (grouped.containsKey(candidate.key)) return;
        // Only the representative artwork is needed here. The detail page loads all members by key.
        candidate.members.add(track);
        grouped.put(candidate.key, candidate);
    }

    TextView groupShelf(LinearLayout parent, String heading, Runnable openMore, List<LocalLibrary.LocalGroup> groups,
                        String tag, boolean interactive) {
        if (groups.isEmpty()) return null;
        TextView label = sectionLink(parent, heading, openMore == null ? null : "全部", openMore);
        shelfRow(parent, groups.size(), tag, (card, index) -> {
            LocalLibrary.LocalGroup group = groups.get(index);
            ImageView cover = shelfCover();
            if (group.members.isEmpty()) ui.artwork.load(cover, "", 320, group.label);
            else ui.artwork.load(cover, group.members.get(0), 320);
            // Only playlistPreview provides a verified count. Never infer it from sampled members.
            TextView caption = addShelfCard(card, cover, group.label, group.detail, !interactive ? null : () -> {
                if (group.category == 2) {
                    ui.pushCurrentForBack();
                    ui.localPlaylist = group.label;
                    ui.localGroup = null;
                    ui.localSmart = null;
                    ui.openLocalDetail();
                } else {
                    ui.remoteScreens.openLocalGroup(group);
                }
            });
            if (group.category == 1 && !group.members.isEmpty()) {
                TidalClient.Track first = group.members.get(0);
                if (first.isWebdav() && first.webdavUrl.contains("/api/stream/")) {
                    ui.downloadScreens.mark(() -> {
                        int offline = CloudOfflineCache.albumCacheStats(ui, group.members).cachedCount;
                        int n = Math.max(offline, ui.downloaded == null ? 0 : ui.downloaded.localCount(first));
                        caption.setText(n > 0 ? "本地 " + n + " 首 · " + group.detail : group.detail);
                        caption.setTextColor(n > 0 ? ACCENT : MUTED);
                        caption.setVisibility(n > 0 || !group.detail.isEmpty() ? View.VISIBLE : View.GONE);
                    });
                }
            }
        });
        return label;
    }

    void openLocalLibrary(int tab) {
        ui.localTab = tab;
        ui.localPlaylist = null;
        ui.localGroup = null;
        ui.localSmart = null;
        ui.localFolder = null;
        if (ui.page == Page.LOCAL) ui.render();
        else ui.open(Page.LOCAL);
    }

    List<?> personalKey;
    List<TidalClient.Track> personalTracks = java.util.Collections.emptyList();
    List<TidalClient.Track> personalLiked = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalPlaylists = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalSquare = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalAlbums = java.util.Collections.emptyList();
    List<TidalClient.HomeShelf> personalDiscover = java.util.Collections.emptyList();
    boolean personalPlaylistsForAccount;
    boolean personalLoading;
    /** When the current home rows were requested; they are fetched again after {@link #HOME_FRESH_MS}. */
    long personalLoadedAt;
    static final long HOME_FRESH_MS = 30 * 60_000L;

    /** A finished TIDAL or NetEase home, kept so switching between the two needs no new requests. */
    private static final class HomeSnapshot {
        final List<TidalClient.Track> tracks, liked;
        final List<TidalClient.Collection> playlists, square, albums;
        final List<TidalClient.HomeShelf> discover;
        final boolean playlistsForAccount;
        final long at;

        HomeSnapshot(HomeScreens home) {
            tracks = home.personalTracks;
            liked = home.personalLiked;
            playlists = home.personalPlaylists;
            square = home.personalSquare;
            albums = home.personalAlbums;
            discover = home.personalDiscover;
            playlistsForAccount = home.personalPlaylistsForAccount;
            at = home.personalLoadedAt;
        }

        void restore(HomeScreens home) {
            home.personalTracks = tracks;
            home.personalLiked = liked;
            home.personalPlaylists = playlists;
            home.personalSquare = square;
            home.personalAlbums = albums;
            home.personalDiscover = discover;
            home.personalPlaylistsForAccount = playlistsForAccount;
            home.personalLoadedAt = at;
            home.personalLoading = false;
        }
    }

    private final java.util.Map<List<?>, HomeSnapshot> homeSnapshots = new java.util.HashMap<>();

    void loadPersonalHome(SearchSource source, NeteaseClient netease,
                                  android.content.SharedPreferences prefs) {
        TidalClient tidal = ui.remoteScreens.tidalApi();
        List<?> key = source == SearchSource.TIDAL
                ? java.util.Arrays.asList(source, tidal == null ? "" : tidal.catalogueAccount(ui.devices == null ? "" : ui.devices.target))
                : java.util.Arrays.asList(source, netease.catalogueAccount(), netease.lender());
        long now = System.currentTimeMillis();
        boolean fresh = now - personalLoadedAt < HOME_FRESH_MS;
        if (key.equals(personalKey) && (fresh || personalLoading)) return;
        // Keep the finished home of the source we are leaving; reuse a fresh one for the source we open.
        if (personalKey != null && !personalLoading && !key.equals(personalKey)) {
            homeSnapshots.put(personalKey, new HomeSnapshot(this));
        }
        HomeSnapshot saved = key.equals(personalKey) ? null : homeSnapshots.get(key);
        if (saved != null && now - saved.at < HOME_FRESH_MS) {
            personalKey = key;
            saved.restore(this);
            return;
        }
        boolean refresh = key.equals(personalKey);
        personalKey = key;
        personalLoadedAt = now;
        // A refresh of the same home keeps showing the old rows until the new ones arrive.
        if (!refresh) {
            personalTracks = java.util.Collections.emptyList();
            personalLiked = java.util.Collections.emptyList();
            personalPlaylists = java.util.Collections.emptyList();
            personalSquare = java.util.Collections.emptyList();
            personalAlbums = java.util.Collections.emptyList();
            personalDiscover = java.util.Collections.emptyList();
            personalPlaylistsForAccount = false;
        }
        personalLoading = source == SearchSource.NETEASE || tidal != null;
        if (!personalLoading) return;

        ui.worker.submit(() -> {
            if (source == SearchSource.TIDAL) {
                List<TidalClient.Track> picks = new ArrayList<>();
                List<TidalClient.Collection> playlists = new ArrayList<>();
                List<TidalClient.Collection> albums = new ArrayList<>();
                List<TidalClient.HomeShelf> discover = new ArrayList<>();
                addPersonalItems(picks, () -> tidal.favorites(0));
                addPersonalItems(albums, () -> tidal.collections("", TidalClient.Collection.Kind.ALBUM, 0, false));
                addPersonalItems(playlists, () -> tidal.collections("", TidalClient.Collection.Kind.PLAYLIST, 0, true));
                boolean ownPlaylists = !playlists.isEmpty();
                if (playlists.isEmpty()) {
                    addPersonalItems(playlists, () -> tidal.collections("", TidalClient.Collection.Kind.PLAYLIST, 0, false));
                }
                try {
                    discover.addAll(tidal.home());
                } catch (Exception ignored) {
                    // Favourite rows still render when the editorial home is unavailable.
                }
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || personalKey != key) return;
                    personalTracks = picks;
                    personalPlaylists = playlists;
                    personalAlbums = albums;
                    personalDiscover = discover;
                    personalPlaylistsForAccount = ownPlaylists;
                    personalLoading = false;
                    if (ui.page == Page.HOME && ui.homeSource == source) ui.render();
                });
                return;
            }
            boolean signedIn = netease.signedIn();
        java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger(signedIn ? 4 : 2);
        if (signedIn) {
            ui.worker.submit(() -> {
                List<TidalClient.Track> rows = new ArrayList<>();
                addPersonalItems(rows, netease::dailyTracks);
                deliverHomeSection(key, source, pending, () -> personalTracks = rows);
            });
            ui.worker.submit(() -> {
                List<TidalClient.Track> rows = new ArrayList<>();
                addPersonalItems(rows, netease::likedTracks);
                deliverHomeSection(key, source, pending, () -> personalLiked = rows);
            });
        }
        ui.worker.submit(() -> {
            List<TidalClient.Collection> rows = new ArrayList<>();
            boolean own = false;
            if (signedIn) {
                addPersonalItems(rows, () -> netease.recommendedPlaylists(true));
                own = !rows.isEmpty();
            }
            if (rows.isEmpty()) addPersonalItems(rows, () -> netease.recommendedPlaylists(false));
            boolean account = own;
            deliverHomeSection(key, source, pending, () -> {
                personalPlaylists = rows;
                personalPlaylistsForAccount = account;
            });
        });
        ui.worker.submit(() -> {
            List<TidalClient.Collection> rows = new ArrayList<>();
            addPersonalItems(rows, () -> {
                List<TidalClient.Collection> page = netease.playlistSquare("全部", 0).created;
                return page.size() > 12 ? new ArrayList<>(page.subList(0, 12)) : page;
            });
            deliverHomeSection(key, source, pending, () -> personalSquare = rows);
        });
        });
    }

    /** Show one NetEase home section as soon as it arrives, without waiting for the others. */
    void deliverHomeSection(List<?> key, SearchSource source,
                                    java.util.concurrent.atomic.AtomicInteger pending, Runnable apply) {
        ui.runOnUiThread(() -> {
            if (ui.isDestroyed() || personalKey != key) return;
            apply.run();
            if (pending.decrementAndGet() == 0) personalLoading = false;
            if (ui.page == Page.HOME && ui.homeSource == source) {
                ui.homeScrollRestore = ui.listScroll == null ? 0 : ui.listScroll.getScrollY();
                ui.render();
            }
        });
    }

    static <T> void addPersonalItems(List<T> destination, PersonalItems<T> source) {
        try {
            destination.addAll(source.load());
        } catch (Exception ignored) {
            // Other sections and local listening history remain available.
        }
    }

    void neteaseHome() {
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        NeteaseClient netease = ui.remoteScreens.neteaseApi();
        boolean signedIn = netease.signedIn();
        loadPersonalHome(SearchSource.NETEASE, netease, prefs);

        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null) {
            for (TidalClient.Track track : ui.playback.history) {
                if (SearchSource.NETEASE.includes(track)) recent.add(track);
            }
        }
        searchLink(SearchSource.NETEASE);
        if (!signedIn && netease.usesDefaultBackend()) {
            sourceIntro("查看每日推荐", "登录网易云音乐，收听红心歌曲和专属歌单。",
                    ui.primary("登录网易云", () -> ui.neteaseScreens.showNeteaseLogin(netease)));
        }
        if (personalLoading && personalTracks.isEmpty() && personalLiked.isEmpty()
                && personalPlaylists.isEmpty() && personalSquare.isEmpty()) {
            homeNote(signedIn ? "正在读取每日推荐和歌单…" : "正在读取歌单…");
        }

        List<TidalClient.Track> daily = personalTracks;
        trackShelf("每日推荐", daily.isEmpty() ? null : "播放全部",
                daily.isEmpty() ? null : () -> ui.catalogueScreens.playList(daily, 0, false), daily);
        if (!personalLoading && signedIn && daily.isEmpty()) homeNote("今天的每日推荐还没有返回");

        List<TidalClient.Track> liked = personalLiked;
        trackShelf("喜欢的歌", liked.isEmpty() ? null : "播放全部",
                liked.isEmpty() ? null : () -> ui.catalogueScreens.playList(liked, 0, false), liked);
        if (!personalLoading && signedIn && liked.isEmpty()) homeNote("还没有红心歌曲，或喜欢列表暂时读不到");

        linkedShelf(personalPlaylistsForAccount ? "专属歌单" : "推荐歌单",
                () -> ui.neteaseScreens.openNeteasePlaylists(Page.NETEASE_PLAYLISTS), personalPlaylists);
        linkedShelf("歌单广场", () -> ui.neteaseScreens.openNeteasePlaylists(Page.NETEASE_SQUARE), personalSquare);

        if (!recent.isEmpty()) {
            ui.section("最近聆听");
            for (int i = 0; i < Math.min(6, recent.size()); i++) {
                int at = i;
                ui.content.addView(ui.catalogueScreens.trackEntry(recent.get(at), false, () -> ui.catalogueScreens.playTrackInList(recent, at)));
            }
        }
    }

    void linkedShelf(String heading, Runnable openMore, List<TidalClient.Collection> items) {
        if (items.isEmpty()) {
            if (!personalLoading) sectionLink(heading, "全部", openMore);
            return;
        }
        shelf(heading, "全部", openMore, items);
    }

    void homeNote(String value) {
        TextView line = ui.text(value, 13, MUTED, false);
        line.setPadding(ui.dp(2), 0, 0, ui.dp(8));
        ui.content.addView(line);
    }

    void tidalHome() {
        boolean signedIn = ui.remoteScreens.tidalApi() != null;
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        loadPersonalHome(SearchSource.TIDAL, new NeteaseClient(ui), prefs);

        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null) {
            for (TidalClient.Track track : ui.playback.history) {
                if (SearchSource.TIDAL.includes(track)) recent.add(track);
            }
        }
        searchLink(SearchSource.TIDAL);
        if (!signedIn) {
            sourceIntro("收听 TIDAL", "登录后可播放音乐，并同步收藏的歌曲、专辑与歌单。",
                    ui.primary("登录 TIDAL", ui.loginFlow::login));
        }
        boolean nothing = personalDiscover.isEmpty() && personalTracks.isEmpty()
                && personalAlbums.isEmpty() && personalPlaylists.isEmpty();
        if (personalLoading && nothing) {
            homeNote("正在读取推荐、混音和收藏…");
        }
        for (TidalClient.HomeShelf shelf : personalDiscover) {
            String title = tidalShelfTitle(shelf.title);
            if (!shelf.tracks.isEmpty()) {
                List<TidalClient.Track> tracks = shelf.tracks;
                trackShelf(title, "播放全部", () -> ui.catalogueScreens.playList(tracks, 0, false), tracks);
            } else if (!shelf.collections.isEmpty()) {
                shelf(title, shelf.collections);
            }
        }
        if (signedIn) {
            List<TidalClient.Track> liked = personalTracks;
            trackShelf("收藏的歌", liked.isEmpty() ? null : "播放全部",
                    liked.isEmpty() ? null : () -> ui.catalogueScreens.playList(liked, 0, false), liked);
            linkedShelf("收藏专辑", () -> ui.openLibrary(1), personalAlbums);
            linkedShelf(personalPlaylistsForAccount ? "自建歌单" : "收藏歌单",
                    () -> ui.openLibrary(personalPlaylistsForAccount ? 4 : 2), personalPlaylists);
        }
        if (!personalLoading && signedIn && nothing) homeNote("首页推荐和收藏暂时都没有返回");
        if (!recent.isEmpty()) {
            ui.section("最近聆听");
            for (int i = 0; i < Math.min(6, recent.size()); i++) {
                int at = i;
                ui.content.addView(ui.catalogueScreens.trackEntry(recent.get(at), false, () -> ui.catalogueScreens.playTrackInList(recent, at)));
            }
        }
    }

    /** Common TIDAL home headings. Anything else stays in the language TIDAL returned. */
    static String tidalShelfTitle(String title) {
        String key = title == null ? "" : title.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
        if (key.equals("recently played")) return "最近播放";
        if (key.equals("custom mixes")) return "专属混音";
        if (key.startsWith("radio stations")) return "为你推荐的电台";
        if (key.startsWith("suggested new albums")) return "新专辑推荐";
        return title == null ? "" : title;
    }

    void sourceHome(SearchSource source) {
        switch (source) {
            case LOCAL: home(); break;
            case TIDAL: tidalHome(); break;
            case QOBUZ: ui.qobuzScreens.home(); break;
            case NETEASE: neteaseHome(); break;
        }
    }

    /** Horizontally scrolling row of album / playlist covers. */
    void shelf(String heading, List<TidalClient.Collection> items) {
        shelf(heading, null, null, items);
    }

    void shelf(String heading, String more, Runnable openMore, List<TidalClient.Collection> items) {
        if (items.isEmpty()) return;
        sectionLink(heading, more, openMore);
        shelfRow(ui.content, Math.min(12, items.size()), null, (card, i) -> {
            TidalClient.Collection item = items.get(i);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, item.cover, 320, item.title);
            TextView caption = addShelfCard(card, cover, item.title, item.subtitle,
                    () -> ui.catalogueScreens.openCollection(item));
            ui.downloadScreens.mark(() -> {
                int saved = item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null ? ui.downloaded.displayCount(item) : 0;
                caption.setText(saved > 0 ? "本地 " + saved + " 首 · " + item.subtitle : item.subtitle);
                caption.setTextColor(saved > 0 ? ACCENT : MUTED);
                caption.setVisibility(saved > 0 || !item.subtitle.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    /** Horizontally scrolling row of songs. */
    void trackShelf(String heading, String more, Runnable openMore, List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return;
        sectionLink(heading, more, openMore);
        String tag = "最近播放".equals(heading) && ui.homeSource == SearchSource.LOCAL ? "home-recent" : null;
        shelfRow(ui.content, Math.min(20, tracks.size()), tag, (card, index) -> {
            TidalClient.Track track = tracks.get(index);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, track, 320);
            TextView caption = addShelfCard(card, cover, UiKit.displayTitle(track), track.artist,
                    () -> ui.catalogueScreens.playTrackInList(tracks, index));
            if (!track.isLocal()) ui.downloadScreens.mark(() -> {
                String hint = ui.downloaded == null ? null : ui.downloaded.displayMark(track);
                caption.setText(hint == null ? track.artist : hint + " · " + track.artist);
                caption.setTextColor(hint == null ? MUTED : ACCENT);
                caption.setVisibility(hint != null || !track.artist.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private interface CardBinder { void bind(LinearLayout card, int index); }

    /** Reserve the entire fling range, but inflate covers and text only near the horizontal viewport. */
    private void shelfRow(LinearLayout parent, int count, String tag, CardBinder binder) {
        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setTag(tag);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        row.setBaselineAligned(false);
        row.setGravity(Gravity.TOP);
        int width = ui.dp(coverDp());
        int gap = ui.dp(12);
        int stride = width + gap;
        for (int i = 0; i < count; i++) {
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(width, -2);
            if (i != 0) cell.setMarginStart(gap);
            row.addView(ui.column(), cell);
        }
        scroll.addView(row);
        parent.addView(scroll);
        LinearLayout page = ui.content;
        int screen = ui.dp(ui.getResources().getConfiguration().screenWidthDp);
        Integer saved = tag == null ? null : rowOffsets.get(tag);
        // The final viewport depends on window insets. Let HorizontalScrollView clamp on layout.
        int start = saved == null ? 0 : Math.max(0, Math.min(saved, (count - 1) * stride));
        int initial = HomeShelfWindow.initial(start, screen, stride, count, gap);
        bindCards(row, binder, initial, screen, stride);
        if (start > 0) scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View view, int l, int t, int r, int b,
                                                  int oldL, int oldT, int oldR, int oldB) {
                view.removeOnLayoutChangeListener(this);
                if (page == ui.content) {
                    view.scrollTo(start, 0);
                    rowOffsets.put(tag, view.getScrollX());
                }
            }
        });
        if (tag == null && count == HomeShelfWindow.end(0, screen, stride, count)) return;
        boolean[] scheduled = { false };
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (page != ui.content || !view.isAttachedToWindow()) return;
            if (tag != null) rowOffsets.put(tag, Math.max(0, x));
            if (scheduled[0]) return;
            scheduled[0] = true;
            // HorizontalScrollView also scrolls during draw. Do not attach children in that callback.
            view.postOnAnimation(() -> {
                scheduled[0] = false;
                if (page == ui.content && view.isAttachedToWindow())
                    bindCards(row, binder, view.getScrollX(), view.getWidth(), stride);
            });
        });
    }

    private static void bindCards(LinearLayout row, CardBinder binder, int x, int viewport, int stride) {
        int end = HomeShelfWindow.end(x, viewport, stride, row.getChildCount());
        for (int i = HomeShelfWindow.start(x, stride); i < end; i++) {
            LinearLayout card = (LinearLayout) row.getChildAt(i);
            if (card.getChildCount() == 0) binder.bind(card, i);
        }
    }

    private int coverDp() {
        int width = ui.getResources().getConfiguration().screenWidthDp;
        return Math.max(104, Math.min(160, width / 3));
    }

    private ImageView shelfCover() {
        return ui.art(coverDp());
    }

    private TextView addShelfCard(LinearLayout card, ImageView cover, String title, String detail, Runnable open) {
        if (open != null) {
            card.setOnClickListener(v -> open.run());
            ui.longPressToInspect(card, "完整名称", () -> title, () -> detail);
            card.setFocusable(true);
        }
        card.addView(cover);
        TextView name = ui.lines(title, 13, INK, true, 2);
        name.setPadding(0, ui.dp(6), 0, 0);
        card.addView(name);
        TextView caption = ui.lines(detail, 11, MUTED, false, 2);
        caption.setPadding(0, ui.dp(2), 0, 0);
        caption.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        card.addView(caption);
        card.setContentDescription(detail.isEmpty() ? title : title + "，" + detail);
        return caption;
    }

    void sectionLink(String heading, String more, Runnable openMore) {
        sectionLink(ui.content, heading, more, openMore);
    }

    private TextView sectionLink(LinearLayout parent, String heading, String more, Runnable openMore) {
        TextView title = ui.sectionHeading(heading);
        if (more == null || openMore == null) {
            title.setPadding(0, ui.dp(10), 0, ui.dp(6));
            parent.addView(title);
            return title;
        }
        LinearLayout line = ui.row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(10), 0, ui.dp(6));
        line.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button open = ui.action(more, heading + "，" + more, openMore);
        open.setTextSize(13);
        open.setPadding(ui.dp(8), 0, 0, 0);
        line.addView(open);
        parent.addView(line);
        return title;
    }
}
