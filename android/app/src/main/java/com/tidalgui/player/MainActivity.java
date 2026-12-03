package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.media3.common.util.UnstableApi;
import com.tidalgui.player.LocalLibrary.LocalGroup;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

@UnstableApi
public final class MainActivity extends UiKit {
    final HomeScreens homeScreens = new HomeScreens(this);
    final NeteaseScreens neteaseScreens = new NeteaseScreens(this);
    final WebDavScreens webdavScreens = new WebDavScreens(this);
    final SmbScreens smbScreens = new SmbScreens(this);
    final LocalLibraryScreens localScreens = new LocalLibraryScreens(this);
    final AlbumViews albumViews = new AlbumViews(this);
    final LibraryScreens libraryScreens = new LibraryScreens(this);
    final CatalogueScreens catalogueScreens = new CatalogueScreens(this);
    final DownloadScreens downloadScreens = new DownloadScreens(this);
    final TrackExtras trackExtras = new TrackExtras(this);
    final RemoteScreens remoteScreens = new RemoteScreens(this);
    final SettingsScreens settingsScreens = new SettingsScreens(this);
    final LoginFlow loginFlow = new LoginFlow(this);
    final ImportExport importExport = new ImportExport(this);
    final NowPlayingScreen nowPlaying = new NowPlayingScreen(this);
    final AiScreens aiScreens = new AiScreens(this);
    final AiChatScreens aiChat = new AiChatScreens(this);
    final QobuzScreens qobuzScreens = new QobuzScreens(this);
    final ForYouScreens forYou = new ForYouScreens(this);
    final ClassicalScreens classicalScreens = new ClassicalScreens(this);
    final Screensaver screensaver = new Screensaver(this);

    static final int IMPORT_SESSION = 1;
    static final int IMPORT_AUDIO = 2;
    static final int IMPORT_FOLDER = 3;
    static final int INSTALL_PERMISSION = 4;
    static final int IMPORT_M3U = 5;
    static final int EXPORT_M3U = 6;
    static final int DOWNLOAD_DIRECTORY = 7;
    static final int JOB_DOWNLOAD_DIRECTORY = 8;
    static final String OPEN_PLAYER = "com.tidalgui.player.OPEN_PLAYER";
    static final String OPEN_SCREENSAVER = "com.tidalgui.player.OPEN_SCREENSAVER";
    static final int LOCAL_PAGE_SIZE = 20;

    WebDavClient.Server webdavCurrentServer;
    String webdavCurrentPath = "";
    final List<WebDavClient.Item> webdavItems = new ArrayList<>();

    SmbClient.Server smbCurrentServer;
    String smbCurrentPath = "";
    final List<SmbClient.Item> smbItems = new ArrayList<>();

    final Handler handler = new Handler(Looper.getMainLooper());
    static final ExecutorService downloads = Executors.newSingleThreadExecutor();
    final ExecutorService worker = Executors.newFixedThreadPool(3);
    final List<TidalClient.Track> tracks = new ArrayList<>();
    final List<TidalClient.Collection> collections = new ArrayList<>();
    final java.util.ArrayDeque<TidalClient.Collection> collectionTrail = new java.util.ArrayDeque<>();
    PlaybackService playback;
    boolean bound;
    final OnBackPressedCallback back = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() { goBack(); }
    };
    final PageHistory navigation = new PageHistory();
    Page page = Page.HOME;
    DownloadTasks.OfflineAlbum offlineAlbum;
    DownloadTasks downloadTasks;
    boolean selectingDownloads;
    final java.util.Set<String> selectedDownloads = new java.util.LinkedHashSet<>();
    long downloadNextRefresh;
    static final String[] SQUARE_CATEGORIES = {"全部", "华语", "欧美", "流行", "摇滚", "民谣", "电子", "轻音乐"};
    TidalClient.Collection collection;
    String term = "";
    String input = "";
    String notice = "";
    int filter;
    int libraryFilter;

    static final String HOME_SOURCE = "home_source";
    SearchSource homeSource = SearchSource.LOCAL;
    SearchSource searchSource = SearchSource.LOCAL;
    final java.util.EnumMap<SearchSource, SearchState> searches = new java.util.EnumMap<>(SearchSource.class);
    boolean localBusy;
    String localScanProgress = "";
    String localScanSummary = "";
    String localPlaylist;
    LocalGroup localGroup;
    /** The folder open in the 「文件夹」 tab; null for the list of scanned folders. */
    String localFolder;
    /** The smart playlist open in the 「歌单」 tab. */
    LibraryInsights.Smart localSmart;
    String exportPlaylist;
    int localSort;
    static final String[] LIBRARY_TABS = {"歌曲", "专辑", "歌单", "艺人", "专辑艺人", "流派", "年份", "文件夹"};
    /** Tabs another device's library has: all but the folders, which only this device can browse. */
    static final int REMOTE_LIBRARY_TABS = 7;
    static final String[] LIBRARY_SORTS = {"标题", "艺人", "专辑", "年份（新到旧）", "导入顺序"};
    int localTab;
    /** Items already built for the list that grows as the user scrolls. */
    Runnable loadMore;
    boolean loadingMore;
    int[] grown;
    RangeDrawer growDrawer;
    final android.util.SparseArray<View> indexAnchors = new android.util.SparseArray<>();
    ScrollView listScroll;
    android.widget.FrameLayout listStage;
    android.widget.FrameLayout miniTrack;
    View miniProgress;
    long visibleLocalRevision;
    int generation;
    int importGeneration;
    TextView relayStatus;
    Button checkUpdateButton;
    TextView updateStatus;
    org.json.JSONObject installManifest;
    Future<?> catalogue;
    boolean catalogueLoading;
    boolean dragging;
    boolean favoriteBusy;
    boolean keyboardHidden = true;
    LyricsDialog lyrics;
    final java.util.Set<Long> favoriteIds = new java.util.HashSet<>();
    /** Messages from the playback service (such as smart continuation), shown while the app is in front. */
    final java.util.function.Consumer<String> showNotice = message -> {
        if (this.started) toast(message);
    };
    final Runnable renderPlayer = nowPlaying::updatePlayer;

    LinearLayout root;
    private long pageDrawnAt = Long.MAX_VALUE;
    private long lastTouchUpAt = -1;
    private float lastTouchX, lastTouchY;
    private long repeatTapUntil = -1;
    private float repeatTapX, repeatTapY;
    private int repeatTapSlop;
    private boolean discardTouch;
    LinearLayout mini;
    TextView miniTitle;
    TextView miniArtist;
    ImageView miniArt;
    android.widget.ImageButton miniPlay;
    TextView title;
    TextView subtitle;
    /** Now Playing: the album, which opens the album's songs; the artist line opens the artist. */
    TextView playerAlbum;
    TextView total;
    TextView message;
    ImageView cover;
    android.widget.ImageButton play;
    android.widget.ImageButton shuffle;
    android.widget.ImageButton repeat;
    android.widget.ImageButton favorite;
    Button playerDetails;
    Button playerQuality;
    Button playerLyrics;
    Button playerComments;
    TextView playerSubHeading;
    TextView playerNextTrack;
    TextView playerSpecTag;
    TextView playerSpecFormat;
    TextView playerSpecEngine;
    Button playerQueueBtn;
    SeekBar seek;
    long visibleTrack = Long.MIN_VALUE;
    int visibleQueueIndex = -2;
    long visibleQueueRevision = -1;
    String visibleRemoteLink = "";
    TidalClient visibleAccount;
    /** Downloaded songs and albums, read once per page so lists can mark them. */
    DownloadTasks.Downloaded downloaded;
    /** Remote control of this player account's other devices; null when signed out. */
    RemoteDevices devices;
    boolean started;
    String visibleRemoteTarget;
    String visibleDevices = "";
    String visibleRemoteQueue = "";
    String visibleRemoteCover;
    TextView playerHeading;
    /** Now Playing: lyrics shown in place of the cover, and whether lyrics mode is on. */
    android.widget.FrameLayout lyricsPane;
    boolean lyricsMode;
    /** Now Playing stage shows the spectrum instead of the cover. */
    boolean spectrumMode;
    /** Same tab numbers as {@link #LIBRARY_TABS}; {@link #REMOTE_RECENT} for recently played. */
    int remoteLibTab;
    String remoteLibQuery = "";
    String remoteLibPlaylist = "";
    String remoteLibGroup = "";
    String remoteLibGroupTitle = "";

    final ServiceConnection playbackConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            playback = ((PlaybackService.LocalBinder) binder).service();
            playback.listener = renderPlayer;
            playback.notice = showNotice;
            if (getIntent().getBooleanExtra(OPEN_PLAYER, false) && playback.current() != null) {
                open(Page.PLAYER);
            } else {
                render();
            }
            settingsScreens.offerPureLocal();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            playback = null;
            render();
        }
    };

    final Runnable tick = new Runnable() {
        @Override public void run() {
            nowPlaying.updatePosition();
            screensaver.tick();
            if (page == Page.CONNECTIONS && relayStatus != null && playback != null && playback.relay != null) {
                String status = playback.relay.status;
                if (!TextUtils.equals(relayStatus.getText(), status)) relayStatus.setText(status);
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (page == Page.DOWNLOADS && now >= downloadNextRefresh) {
                downloadNextRefresh = now + (visibleRemoteDownloads ? 2000 : 1000);
                downloadScreens.refreshDownloads();
            }
            if (now >= marksNextCheck) {
                marksNextCheck = now + 2000;
                downloadScreens.refreshLocalMarks();
            }
            handler.postDelayed(this, 300);
        }
    };

    @Override protected void onCreate(Bundle state) {
        boolean lightTheme = ListeningRoomColors.load(this);
        setTheme(lightTheme ? R.style.ListeningRoomLight : R.style.ListeningRoom);
        super.onCreate(state);
        applySystemBarAppearance(lightTheme);
        artwork = new ArtworkLoader(this);
        downloadTasks = DownloadTasks.get(this);
        localSort = Math.max(0, Math.min(LIBRARY_SORTS.length - 1,
                getPreferences(MODE_PRIVATE).getInt("local_sort", 0)));
        String source = getPreferences(MODE_PRIVATE).getString(HOME_SOURCE, SearchSource.LOCAL.name());
        try {
            homeSource = SearchSource.valueOf(source);
        } catch (IllegalArgumentException ignored) {
            homeSource = SearchSource.LOCAL;
        }
        if (PureLocal.on(this)) homeSource = SearchSource.LOCAL;
        searchSource = homeSource;
        for (SearchSource entry : SearchSource.values()) searches.put(entry, new SearchState());
        if (state != null) {
            exportPlaylist = state.getString("export_playlist");
            String savedPage = state.getString("page");
            if (savedPage != null) {
                try {
                    page = Page.valueOf(savedPage);
                } catch (IllegalArgumentException ignored) {}
            }
        }
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        repeatTapSlop = 2 * ViewConfiguration.get(this).getScaledTouchSlop();
        root = column();
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                keyboardHidden = ime == 0;
                nowPlaying.applyMiniVisibility();
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(screensaver.wrapContentView(root));
        root.getViewTreeObserver().addOnDrawListener(() -> {
            if (pageDrawnAt == Long.MAX_VALUE) pageDrawnAt = SystemClock.uptimeMillis();
        });
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            addTouchFeedback(root);
            // Keep a growing list scrollable when its first batch fits within a tall viewport.
            if (loadMore != null && pendingScroll < 0 && listScroll != null && listScroll.getHeight() > 0
                    && content.getHeight() <= listScroll.getHeight()) loadMore.run();
        });
        getOnBackPressedDispatcher().addCallback(this, back);
        getOnBackPressedDispatcher().addCallback(this, screensaver.backCallback);
        bound = bindService(new Intent(this, PlaybackService.class).setAction(PlaybackService.LOCAL_BIND),
                playbackConnection, BIND_AUTO_CREATE);
        render();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (screensaver.interceptTouch(event)) return true;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            float dx = event.getX() - repeatTapX;
            float dy = event.getY() - repeatTapY;
            // Input queued during a slow render belongs to the old screen. Also ignore a quick
            // repeat at the navigation tap's position, even if the new screen drew in time.
            discardTouch = event.getDownTime() < pageDrawnAt
                    || (event.getDownTime() <= repeatTapUntil && dx * dx + dy * dy <= repeatTapSlop * repeatTapSlop);
        }
        if (discardTouch) return true;
        if (action == MotionEvent.ACTION_UP) {
            lastTouchUpAt = event.getEventTime();
            lastTouchX = event.getX();
            lastTouchY = event.getY();
        }
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra(OPEN_PLAYER, false) && playback != null && playback.current() != null) {
            open(Page.PLAYER);
        }
        if (intent.getBooleanExtra(OPEN_SCREENSAVER, false)) {
            screensaver.enter();
        }
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        render();
        screensaver.onConfigurationChanged();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        screensaver.onWindowFocusChanged(hasFocus);
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        screensaver.onStart();
        remoteScreens.syncDevices();
        MediaServerClient.backgroundRefreshIfStale(this);
        if (devices != null) devices.resume();
        handler.post(tick);
        if (page == Page.PLAYER && spectrumMode && !screensaver.isShowing()) nowPlaying.spectrum.start();
    }

    @Override protected void onStop() {
        nowPlaying.spectrum.park();
        started = false;
        screensaver.onStop();
        if (devices != null) devices.pause();
        handler.removeCallbacks(tick);
        if (playback != null) playback.saveProgress();
        super.onStop();
    }

    @Override protected void onDestroy() {
        nowPlaying.spectrum.park();
        loginFlow.cancelLogin();
        if (lyrics != null) lyrics.dismiss();
        if (devices != null) devices.close();
        if (playback != null && playback.listener == renderPlayer) playback.listener = null;
        if (playback != null && playback.notice == showNotice) playback.notice = null;
        if (bound) unbindService(playbackConnection);
        localScreens.close();
        worker.shutdownNow();
        artwork.close();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    void goBack() {
        backNavigation = true;
        switch (page) {
            case COLLECTION:
                if (collectionTrail.isEmpty()) showPage(navigation.back());
                else {
                    collection = collectionTrail.pop();
                    catalogueScreens.load(false);
                }
                break;
            case OFFLINE:
                if (offlineAlbum != null) {
                    offlineAlbum = null;
                    render();
                } else showPage(navigation.back());
                break;
            case DOWNLOADS:
                if (selectingDownloads) {
                    selectingDownloads = false;
                    selectedDownloads.clear();
                    downloadScreens.refreshDownloads();
                } else showPage(navigation.back());
                break;
            case LOCAL:
                if (remoteScreens.remoteLibInside()) remoteScreens.remoteLibLeave();
                else if (!remoteScreens.remoteMode() && localSmart != null) {
                    localSmart = null;
                    render();
                } else if (!remoteScreens.remoteMode() && (localPlaylist != null || localGroup != null)) {
                    localPlaylist = null;
                    localGroup = null;
                    showPage(navigation.backTo(Page.LOCAL));
                } else if (remoteScreens.remoteMode() || playback == null || MediaServerClient.isActive(this)
                        || !libraryScreens.folderBack(playback.localLibrary)) showPage(navigation.back());
                break;
            case CLASSICAL:
                if (!classicalScreens.stepBack()) showPage(navigation.back());
                break;
            case WEBDAV:
                if (webdavCurrentServer != null) {
                    if (webdavCurrentPath != null && !webdavCurrentPath.isEmpty() && !"/".equals(webdavCurrentPath)) {
                        String p = webdavCurrentPath.endsWith("/")
                                ? webdavCurrentPath.substring(0, webdavCurrentPath.length() - 1) : webdavCurrentPath;
                        int lastSlash = p.lastIndexOf('/');
                        webdavCurrentPath = lastSlash > 0 ? p.substring(0, lastSlash + 1) : "/";
                        webdavScreens.loadWebDavDirectory();
                    } else {
                        webdavCurrentServer = null;
                        webdavCurrentPath = "";
                        webdavItems.clear();
                        render();
                    }
                } else {
                    showPage(navigation.back());
                }
                break;
            case SMB:
                if (smbCurrentServer != null) {
                    String root = smbCurrentServer.rootUrl();
                    if (!root.endsWith("/")) root += "/";
                    String cur = smbCurrentPath != null ? smbCurrentPath : "";
                    if (!cur.endsWith("/")) cur += "/";

                    if (!cur.isEmpty() && !cur.equalsIgnoreCase(root) && !"/".equals(cur)) {
                        String p = cur.endsWith("/") ? cur.substring(0, cur.length() - 1) : cur;
                        int lastSlash = p.lastIndexOf('/');
                        smbCurrentPath = lastSlash > 0 ? p.substring(0, lastSlash + 1) : root;
                        smbScreens.loadSmbDirectory();
                    } else {
                        smbCurrentServer = null;
                        smbCurrentPath = "";
                        smbItems.clear();
                        render();
                    }
                } else {
                    showPage(navigation.back());
                }
                break;
            case HOME: getOnBackPressedDispatcher().onBackPressed(); break;
            default: showPage(navigation.back());
        }
    }

    void open(Page next) {
        if (page == next) return;
        if (next == Page.LIBRARY) libraryFilter = 0;
        if (next == Page.DOWNLOADS) {
            selectingDownloads = false;
            selectedDownloads.clear();
        }
        if (next == Page.QUEUE) revealQueue = true;
        navigate(next);
    }

    void openLibrary(int filter) {
        libraryFilter = filter;
        navigate(Page.LIBRARY);
    }

    void navigate(Page next) {
        navigation.visit(page, next, PureLocal.on(this));
        showPage(next);
    }

    /** A library album, artist or playlist can be opened from any tab or from the player. */
    void openLocalDetail() {
        navigation.visitDetail(page, Page.LOCAL);
        showPage(Page.LOCAL);
    }

    private void showPage(Page next) {
        boolean refresh = (next == Page.SEARCH && searchSource != SearchSource.LOCAL) || next == Page.LIBRARY || next == Page.COLLECTION;
        if (next == Page.HOME) {
            generation++;
            if (catalogue != null) catalogue.cancel(true);
        }
        page = next;
        notice = "";
        if (refresh) catalogueScreens.load(false);
        else render();
    }

    /** Scroll offset of each page the user has left, so going back lands where they were. */
    final java.util.LinkedHashMap<String, Integer> scrollMemory = new java.util.LinkedHashMap<String, Integer>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Integer> eldest) { return size() > 40; }
    };
    String renderedKey;
    boolean backNavigation;
    /** Offset still to be reached once the page's content has loaded or grown; -1 when none. */
    int pendingScroll = -1;

    /** Identifies what a render shows, so a refresh of the same view can be told from a new one. */
    String pageKey() {
        StringBuilder key = new StringBuilder(page.name());
        switch (page) {
            case HOME: key.append('|').append(homeSource); break;
            case SEARCH: key.append('|').append(searchSource).append('|').append(filter).append('|').append(term); break;
            case LOCAL:
                key.append('|').append(localTab).append('|').append(localPlaylist)
                        .append('|').append(localGroup == null ? null : localGroup.key).append('|').append(localSmart).append('|').append(localFolder)
                        .append('|').append(remoteLibTab).append('|').append(remoteLibPlaylist).append('|').append(remoteLibGroup);
                break;
            case CLASSICAL:
                key.append('|').append(classicalScreens.stateKey());
                break;
            case LIBRARY: key.append('|').append(libraryFilter); break;
            case COLLECTION: key.append('|').append(collection == null ? null : collection.kind).append('|').append(collection == null ? null : collection.id); break;
            case OFFLINE: key.append('|').append(offlineAlbum == null ? null : offlineAlbum.title); break;
            case WEBDAV: key.append('|').append(webdavCurrentPath); break;
            case SMB: key.append('|').append(smbCurrentPath); break;
            default: break;
        }
        return key.toString();
    }

    private Integer beginPageRender() {
        String key = pageKey();
        if (listScroll != null && renderedKey != null) {
            scrollMemory.put(renderedKey, pendingScroll >= 0 ? pendingScroll : listScroll.getScrollY());
        }
        boolean samePage = key.equals(renderedKey);
        if (!samePage) {
            pageDrawnAt = Long.MAX_VALUE;
            discardTouch = true;
            int timeout = ViewConfiguration.getDoubleTapTimeout();
            repeatTapUntil = lastTouchUpAt >= 0 && SystemClock.uptimeMillis() - lastTouchUpAt <= timeout
                    ? lastTouchUpAt + timeout : -1;
            repeatTapX = lastTouchX;
            repeatTapY = lastTouchY;
        }
        boolean returning = backNavigation;
        backNavigation = false;
        pendingScroll = -1;
        Integer remembered = samePage || returning ? scrollMemory.get(key) : null;
        if (!samePage && !returning) scrollMemory.remove(key);
        renderedKey = key;
        return remembered;
    }

    void render() {
        nowPlaying.spectrum.park();
        Integer remembered = beginPageRender();
        remoteScreens.syncDevices();
        downloaded = downloadScreens.shownDownloads();
        markUpdates.clear();
        visibleRemoteTarget = devices == null ? null : devices.target;
        visibleDevices = remoteScreens.devicesSignature();
        visibleRemoteQueue = remoteScreens.remoteQueueSignature();
        visibleRemoteCover = null;
        back.setEnabled(page != Page.HOME);
        root.removeAllViews();
        checkUpdateButton = null;
        updateStatus = null;
        mini = null;
        miniProgress = null;
        miniTrack = null;
        localScreens.localTabs = null;
        clearList();
        seek = null;
        dragging = false;
        visibleTrack = Long.MIN_VALUE;
        visibleLocalRevision = playback == null ? -1 : playback.localRevision;
        visibleQueueIndex = playback == null ? -1 : playback.index;
        visibleQueueRevision = playback == null ? -1 : playback.queueRevision;
        visibleRemoteLink = playback == null ? "" : playback.remoteLink();
        visibleAccount = remoteScreens.tidalApi();
        lyrics = null;
        lyricsPane = null;
        playerSubHeading = null;
        nowPlaying.composerLabel = null;
        nowPlaying.movementLabel = null;
        playerNextTrack = null;
        playerSpecTag = null;
        playerSpecFormat = null;
        playerSpecEngine = null;
        playerQueueBtn = null;
        queueRows.clear();
        if (page == Page.PLAYER) {
            nowPlaying.buildNowPlaying();
            downloadScreens.attachReceipt();
            nowPlaying.updatePlayer();
            if (lyricsMode) trackExtras.showLyrics();
            else if (spectrumMode && !screensaver.isShowing()) nowPlaying.spectrum.start();
            return;
        }

        buildHeader();
        if (page == Page.SEARCH) buildSearch();
        if (remoteScreens.remoteMode()) remoteScreens.remoteBanner();

        buildListStage(-1);
        switch (page) {
            case HOME:
                if (PureLocal.on(this)) {
                    homeScreens.home();
                    break;
                }
                buildHomeSources();
                if (homeSource == SearchSource.LOCAL) homeScreens.home();
                else homeScreens.sourceHome(homeSource);
                break;
            case LOCAL: localScreens.localMusic(); break;
            case CLASSICAL: classicalScreens.page(); break;
            case SOURCES: neteaseScreens.sources(); break;
            case WEBDAV: webdavScreens.webdavPage(); break;
            case SMB: smbScreens.smbPage(); break;
            case NETEASE_PLAYLISTS:
            case NETEASE_SQUARE: neteaseScreens.neteasePlaylistPage(); break;
            case SEARCH:
                if (searchSource != SearchSource.LOCAL && !PureLocal.on(this)) catalogueScreens.catalogue();
                else {
                    localScreens.localResults(term);
                    // A new local query may select the first category with matches.
                    renderedKey = pageKey();
                }
                break;
            case LIBRARY:
            case COLLECTION: catalogueScreens.catalogue(); break;
            case QUEUE: queue(); break;
            case DEVICES: remoteScreens.devicesPage(); break;
            case SETTINGS: settingsScreens.settings(); break;
            case DOWNLOADS: downloadScreens.downloadsPage(); break;
            case OFFLINE: downloadScreens.offlinePage(); break;
            case STATS: libraryScreens.statsPage(); break;
            case DUPLICATES: libraryScreens.duplicatesPage(); break;
            case CONNECTIONS: settingsScreens.connections(); break;
            case ACCOUNT: settingsScreens.tidalSettings(); break;
            default: break;
        }
        aiChat.addFab(listStage);
        nowPlaying.buildMini();
        buildNav();
        downloadScreens.attachReceipt();
        root.requestApplyInsets();
        nowPlaying.updatePlayer();
        if (homeScrollRestore >= 0 && listScroll != null) {
            int y = homeScrollRestore;
            homeScrollRestore = -1;
            if (y > 0) listScroll.post(() -> listScroll.scrollTo(0, y));
        } else if (remembered != null && remembered > 0 && revealTrackId == Long.MIN_VALUE && !revealQueue) {
            restoreScroll(remembered);
        }
        if (!localScreens.waitingForContent()) remoteScreens.revealPlayingRow();
        if (revealQueue) {
            revealQueue = false;
            remoteScreens.revealTag(QUEUE_PLAYING);
        }
    }

    void switchLocalLibraryTab(int tab) {
        int previous = localTab;
        localTab = tab;
        classicalScreens.resetDetail();
        int stageIndex = root.indexOfChild(listStage);
        boolean folderDetail = localFolder != null && (previous == LibraryScreens.FOLDER_TAB || tab == LibraryScreens.FOLDER_TAB);
        if (stageIndex < 0 || page != Page.LOCAL || playback == null || remoteScreens.remoteMode() || folderDetail
                || localScreens.localTabs == null || localScreens.localTabs.getParent() != root) {
            render();
            return;
        }
        Integer remembered = beginPageRender();
        selectTab(localScreens.localTabs, LocalLibraryScreens.displayIndexForTab(tab));
        root.removeView(listStage);
        clearList();
        markUpdates.clear();
        buildListStage(stageIndex);
        localScreens.browseLibrary(activeLibrary());
        aiChat.addFab(listStage);
        if (remembered != null && remembered > 0 && revealTrackId == Long.MIN_VALUE) restoreScroll(remembered);
        if (!localScreens.waitingForContent()) remoteScreens.revealPlayingRow();
    }

    LocalLibrary activeLibrary() {
        return playback == null ? null : playback.activeLibrary();
    }

    private void clearList() {
        localScreens.clearContent();
        loadMore = null;
        loadingMore = false;
        grown = null;
        growDrawer = null;
        indexAnchors.clear();
        listScroll = null;
        listStage = null;
    }

    private void buildListStage(int index) {
        listScroll = new ScrollView(this);
        listScroll.setFillViewport(true);
        listScroll.setOnTouchListener((view, event) -> {
            // The user took over: stop steering the scroll position.
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pendingScroll = -1;
            return false;
        });
        listScroll.setOnScrollChangeListener((view, scrollX, scrollY, oldX, oldY) -> {
            if (view != listScroll || loadMore == null) return;
            View child = ((ScrollView) view).getChildAt(0);
            if (child != null && scrollY + view.getHeight() >= child.getHeight() - dp(240)) loadMore.run();
        });
        listStage = new android.widget.FrameLayout(this);
        listStage.addView(listScroll, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.addView(listStage, index, new LinearLayout.LayoutParams(-1, 0, 1));
        content = column();
        content.setPadding(dp(16), dp(6), dp(16), dp(18));
        listScroll.addView(content);
    }

    /**
     * Returns the list to {@code y} once the necessary rows have been built and laid out.
     */
    void restoreScroll(int y) {
        ScrollView scroller = listScroll;
        if (scroller == null) return;
        pendingScroll = y;
        scroller.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (listScroll != scroller || pendingScroll < 0) {
                    remove();
                    return;
                }
                View child = scroller.getChildAt(0);
                if (child == null || scroller.getHeight() == 0) return;
                int max = Math.max(0, child.getHeight() - scroller.getHeight());
                int target = pendingScroll;
                if (max < target && loadMore != null) {
                    // The last batch needs another layout even when no more rows remain to build.
                    loadMore.run();
                    return;
                }
                scroller.scrollTo(0, Math.min(target, max));
                if (max >= target || (!catalogueLoading && !localScreens.waitingForContent())) {
                    pendingScroll = -1;
                    remove();
                }
            }

            private void remove() {
                android.view.ViewTreeObserver observer = scroller.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
            }
        });
    }

    private void buildHeader() {
        boolean pure = PureLocal.on(this);
        boolean localDetail = page == Page.LOCAL && (remoteScreens.remoteMode() ? remoteScreens.remoteLibInside()
                : localPlaylist != null || localGroup != null || localSmart != null
                || (localTab == LibraryScreens.FOLDER_TAB && localFolder != null));
        boolean classicalDetail = page == Page.CLASSICAL && classicalScreens.insideDetail();
        boolean detail = localDetail || classicalDetail || !PageHistory.isDestination(page, pure);
        android.content.res.Configuration config = getResources().getConfiguration();
        boolean compact = config.screenWidthDp < 400 || config.fontScale > 1.2f;

        LinearLayout header = row();
        header.setMinimumHeight(dp(56));
        header.setPadding(dp(detail ? 4 : 16), dp(2), dp(8), dp(2));
        root.addView(header);
        if (detail) headerButton(header, "back", INK, "返回", this::goBack);
        TextView title = single(pageTitle(), detail ? 18 : 22, INK, true);
        androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        if (!detail && !remoteScreens.remoteMode() && !pure && page != Page.SETTINGS
                && MediaServerClient.isCloudAuthorized(this)) {
            Button cloudToggle = MediaServerClient.globalSwitchPill(this);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-2, dp(32));
            tp.setMarginEnd(dp(4));
            header.addView(cloudToggle, tp);
        }
        if (!detail && devices != null && page != Page.SETTINGS) {
            boolean remote = remoteScreens.remoteMode();
            String label = remote ? devices.targetName() : "本机";
            String description = "当前播放设备：" + label + "，切换播放设备";
            if (compact || !remote) {
                headerButton(header, "devices", remote ? ACCENT : MUTED, description, remoteScreens::showDevicePicker);
            } else {
                Button device = withIcon(secondary(label, remoteScreens::showDevicePicker), "devices", ACCENT);
                device.setTextColor(ACCENT);
                device.setSingleLine();
                device.setMaxWidth(dp(136));
                device.setEllipsize(TextUtils.TruncateAt.END);
                device.setContentDescription(description);
                device.setMinimumHeight(dp(48));
                header.addView(device, new LinearLayout.LayoutParams(-2, -2));
            }
        }
        if (page == Page.HOME) {
            headerButton(header, "offline", pure ? GOLD : MUTED, pure ? "关闭纯本地模式" : "切换到纯本地模式",
                    () -> settingsScreens.togglePureLocal(!pure));
        }
        if (page == Page.HOME || page == Page.SOURCES) {
            boolean allowDl = MediaServerClient.canDownload(this);
            if (compact && !pure) {
                if (allowDl) {
                    headerButton(header, "more", INK, "更多选项", () -> ActionSheet.show(this, "更多选项",
                            new String[]{"下载管理", "设置"}, index -> open(index == 0 ? Page.DOWNLOADS : Page.SETTINGS)));
                } else {
                    headerButton(header, "settings", INK, "设置", () -> open(Page.SETTINGS));
                }
            } else {
                if (allowDl) headerButton(header, "download", INK, "下载管理", () -> open(Page.DOWNLOADS));
                if (!pure) headerButton(header, "settings", INK, "设置", () -> open(Page.SETTINGS));
            }
        }
        if (page == Page.LOCAL && !detail && !remoteScreens.remoteMode() && !MediaServerClient.isActive(this)) {
            headerButton(header, "plus", INK, "导入本地音乐", localScreens::importMenu);
            headerButton(header, "more", INK, "音乐库工具", localScreens::libraryTools);
        }
        if (page == Page.CLASSICAL && !classicalScreens.insideDetail() && !MediaServerClient.isActive(this)) {
            headerButton(header, "plus", INK, "管理古典音乐目录", () -> importExport.chooseFolders(true));
            headerButton(header, "refresh", INK, "更新古典曲库", () -> {
                if (playback != null && playback.localLibrary.hasClassicalFolders()) {
                    importExport.scanDirectories(playback.localLibrary.classicalFolders());
                } else {
                    importExport.pickFolder(true);
                }
            });
        }
        if (!detail && !remoteScreens.remoteMode() && !pure && MediaServerClient.isActive(this)
                && (page == Page.HOME || page == Page.LOCAL || page == Page.CLASSICAL
                || page == Page.SEARCH || page == Page.SOURCES)) {
            LinearLayout cloudStrip = MediaServerClient.globalCloudStrip(this);
            if (cloudStrip != null) root.addView(cloudStrip);
        }
    }

    private void headerButton(LinearLayout header, String icon, int color, String description, Runnable choose) {
        header.addView(glyph(icon, color, 20, description, choose), new LinearLayout.LayoutParams(dp(48), dp(48)));
    }

    String pageTitle() {
        switch (page) {
            case HOME: return homeSource.homeTitle();
            case SEARCH: return "搜索";
            case LOCAL: if (remoteScreens.remoteMode()) return remoteScreens.remoteLibInside()
                    ? (remoteLibGroup.isEmpty() ? remoteLibPlaylist : remoteLibGroupTitle)
                    : devices.targetName() + " 的音乐库";
                return localSmart != null ? localSmart.title : localPlaylist != null ? localPlaylist
                        : localGroup != null ? localGroup.label : "音乐库";
            case CLASSICAL: return classicalScreens.insideDetail()
                    ? classicalScreens.detailTitle(activeLibrary()) : "古典音乐馆";
            case SOURCES: return "音源";
            case WEBDAV: return webdavScreens.webdavTitle();
            case SMB: return smbScreens.smbTitle();
            case NETEASE_PLAYLISTS: return "我的歌单";
            case NETEASE_SQUARE: return "歌单广场";
            case LIBRARY: return "TIDAL 收藏";
            case COLLECTION: return collection.title;
            case QUEUE: return "播放队列";
            case SETTINGS: return "设置";
            case STATS: return "聆听统计";
            case DUPLICATES: return "重复歌曲";
            case DOWNLOADS: return "下载管理";
            case OFFLINE: return offlineAlbum == null ? "已下载" : offlineAlbum.title;
            case CONNECTIONS: return "设备与连接";
            case DEVICES: return "我的设备";
            case ACCOUNT: return "TIDAL 账号";
            default: return "听音室";
        }
    }

    void buildSearch() {
        LinearLayout bar = row();
        bar.setPadding(dp(16), 0, dp(16), dp(8));
        boolean cloudMode = !PureLocal.on(this) && !remoteScreens.remoteMode() && MediaServerClient.isActive(this);
        String hint = searchSource == SearchSource.LOCAL
                ? (remoteScreens.remoteMode() ? "搜索 " + devices.targetName() + " 的音乐"
                : (cloudMode ? "搜索云端歌曲、专辑、流派或国家" : "搜索本地歌曲、专辑、流派或国家"))
                : "搜索 " + searchSource.label + " 的歌曲、专辑或艺人";
        LinearLayout box = searchField(hint, input, text -> input = text, () -> submitSearch(input), () -> {
            input = "";
            if (!term.isEmpty()) submitSearch("");
        });
        EditText search = (EditText) box.getTag();
        bar.addView(box, new LinearLayout.LayoutParams(-1, -2));
        root.addView(bar);
        if (focusSearch) {
            focusSearch = false;
            search.setSelection(search.getText().length());
            search.requestFocus();
            search.post(() -> {
                InputMethodManager keyboard = getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            });
        }
        if (PureLocal.on(this)) return; // pure local mode searches this device's music only
        List<SearchSource> allowed = allowedSearchSources();
        if (!allowed.contains(searchSource)) searchSource = SearchSource.LOCAL;
        if (allowed.size() <= 1) return;
        String[] names = new String[allowed.size()];
        int current = 0;
        for (int i = 0; i < allowed.size(); i++) {
            SearchSource src = allowed.get(i);
            names[i] = (src == SearchSource.LOCAL && cloudMode) ? "云端曲库" : src.label;
            if (src == searchSource) current = i;
        }
        android.widget.HorizontalScrollView scopes = pills(names, current, index -> openSearch(allowed.get(index)));
        scopes.setPadding(dp(16), 0, dp(16), dp(2));
        scopes.setClipToPadding(false);
        root.addView(scopes);
    }

    static final String[] SEARCH_KINDS = {"歌曲", "专辑", "歌单", "艺人"};

    /** Runs a search with the same steps for every source, and remembers it. */
    void submitSearch(String query) {
        input = query;
        term = query.trim();
        rememberSearch(term);
        if (searchSource != SearchSource.LOCAL) catalogueScreens.load(false);
        else render();
    }

    /** Song / album / playlist / artist tabs above results, the same for local and online search. */
    void searchKinds(int[] counts) {
        String[] labels = SEARCH_KINDS.clone();
        if (counts != null) {
            for (int i = 0; i < labels.length; i++) if (counts[i] > 0) labels[i] += " " + counts[i];
        }
        android.widget.HorizontalScrollView kinds = tabs(labels, filter, index -> {
            filter = index;
            if (searchSource != SearchSource.LOCAL) catalogueScreens.load(false);
            else render();
        });
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(8);
        content.addView(kinds, layout);
    }

    static final String RECENT_SEARCHES = "recent_searches";

    List<String> recentSearches() {
        String saved = getPreferences(MODE_PRIVATE).getString(RECENT_SEARCHES, "");
        List<String> recent = new ArrayList<>();
        for (String entry : saved.split("\n")) if (!entry.isEmpty()) recent.add(entry);
        return recent;
    }

    void rememberSearch(String query) {
        if (query.isEmpty()) return;
        List<String> recent = recentSearches();
        recent.remove(query);
        recent.add(0, query);
        while (recent.size() > 12) recent.remove(recent.size() - 1);
        getPreferences(MODE_PRIVATE).edit().putString(RECENT_SEARCHES, TextUtils.join("\n", recent)).apply();
    }

    /** Before anything is searched: recent searches, shared by every source, one tap to repeat. */
    void searchStart(String heading, String detail) {
        List<String> recent = recentSearches();
        if (recent.isEmpty()) {
            empty(heading, detail);
            return;
        }
        LinearLayout head = row();
        TextView title = sectionHeading("最近搜索");
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(action("清除", "清除最近搜索", () -> {
            getPreferences(MODE_PRIVATE).edit().remove(RECENT_SEARCHES).apply();
            render();
        }));
        head.setPadding(0, dp(4), 0, dp(4));
        content.addView(head);
        LinearLayout lines = column();
        LinearLayout line = null;
        int used = 0;
        int screen = root.getWidth() > 0 ? root.getWidth() : dp(getResources().getConfiguration().screenWidthDp);
        int width = Math.max(dp(48), screen - root.getPaddingLeft() - root.getPaddingRight()
                - content.getPaddingLeft() - content.getPaddingRight());
        for (String query : recent) {
            Button chip = pill(query, false, () -> submitSearch(query));
            chip.setTextSize(13);
            chip.setTextColor(INK);
            chip.setSingleLine();
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setMaxWidth(width);
            chip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int gap = dp(8);
            int chipWidth = chip.getMeasuredWidth();
            if (line == null || used + gap + chipWidth > width) {
                line = row();
                lines.addView(line);
                used = 0;
            }
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(-2, -2);
            if (used > 0) cell.setMarginStart(gap);
            cell.bottomMargin = dp(8);
            line.addView(chip, cell);
            used += cell.getMarginStart() + chipWidth;
        }
        content.addView(lines);
    }

    void switchSearchSource(SearchSource source) {
        if (searchSource == source) return;
        SearchState previous = searches.get(searchSource);
        previous.input = input;
        previous.term = term;
        previous.filter = filter;
        searchSource = source;
        SearchState next = searches.get(source);
        // One query across sources: switching source searches the same words there.
        if (!input.trim().isEmpty()) {
            next.input = input;
            next.term = input.trim();
        }
        next.filter = filter;
        input = next.input;
        term = next.term;
        filter = next.filter;
    }

    boolean focusSearch;

    void openSearch(SearchSource source) {
        boolean changed = searchSource != source;
        switchSearchSource(source);
        if (page != Page.SEARCH) {
            focusSearch = true;
            open(Page.SEARCH);
        } else if (changed) {
            focusSearch = true;
            if (source != SearchSource.LOCAL) catalogueScreens.load(false);
            else {
                generation++;
                if (catalogue != null) catalogue.cancel(true);
                render();
            }
        }
    }

    List<SearchSource> allowedSearchSources() {
        List<SearchSource> out = new ArrayList<>();
        for (SearchSource s : SearchSource.values()) {
            if (MediaServerClient.isSourceAllowed(this, s)) out.add(s);
        }
        if (out.isEmpty()) out.add(SearchSource.LOCAL);
        return out;
    }

    void enterSource(SearchSource source) {
        if (PureLocal.on(this) && source != SearchSource.LOCAL) {
            toast("纯本地模式下只使用本机音乐，可在首页右上角或设置中关闭");
            return;
        }
        if (!MediaServerClient.isSourceAllowed(this, source)) {
            toast("当前账号未获授权访问 " + source.label);
            source = SearchSource.LOCAL;
        }
        homeSource = source;
        getPreferences(MODE_PRIVATE).edit().putString(HOME_SOURCE, source.name()).apply();
        switchSearchSource(source);
        navigate(Page.HOME);
    }

    /** The music sources, as the same chips the search page uses to pick one. */
    void buildHomeSources() {
        List<SearchSource> allowed = allowedSearchSources();
        if (!allowed.contains(homeSource)) homeSource = SearchSource.LOCAL;
        if (allowed.size() <= 1) return;
        boolean cloudMode = !PureLocal.on(this) && !remoteScreens.remoteMode() && MediaServerClient.isActive(this);
        String[] names = new String[allowed.size()];
        int current = 0;
        for (int i = 0; i < allowed.size(); i++) {
            SearchSource s = allowed.get(i);
            names[i] = (s == SearchSource.LOCAL && cloudMode) ? "云端曲库" : s.label;
            if (s == homeSource) current = i;
        }
        android.widget.HorizontalScrollView selector = pills(names, current, index -> enterSource(allowed.get(index)));
        LinearLayout chips = (LinearLayout) selector.getChildAt(0);
        for (int i = 0; i < chips.getChildCount(); i++) {
            chips.getChildAt(i).setContentDescription("切换到" + allowed.get(i).homeTitle() + "首页");
        }
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(12);
        content.addView(selector, layout);
    }

    void buildNav() {
        if (ListeningRoomColors.isLight()) {
            View divider = new View(this);
            divider.setBackgroundColor(ListeningRoomColors.BORDER);
            root.addView(divider, new LinearLayout.LayoutParams(-1, 1));
        }
        LinearLayout nav = row();
        nav.setPadding(dp(8), dp(4), dp(8), dp(4));
        nav.setBackgroundColor(SURFACE);
        boolean pure = PureLocal.on(this);
        Page[] pages = {Page.HOME, Page.LOCAL, Page.CLASSICAL, Page.SEARCH, pure ? Page.SETTINGS : Page.SOURCES};
        String[] labels = {"首页", "音乐库", "古典馆", "搜索", pure ? "设置" : "音源"};
        String[] icons = {"home", "library", "note", "search", pure ? "settings" : "sources"};
        Page active = navigation.destination(page, pure);
        for (int i = 0; i < pages.length; i++) {
            Page target = pages[i];
            boolean selected = target == active;
            Button tab = action(labels[i], labels[i], () -> {
                if (target == Page.SEARCH) {
                    if (page == Page.LOCAL && navigation.hasParent(Page.SEARCH)) {
                        goBack();
                        return;
                    }
                    focusSearch = true;
                    if (page == Page.SEARCH) render();
                    else openSearch(pure ? SearchSource.LOCAL : homeSource);
                    return;
                }
                if (target == Page.CLASSICAL) {
                    classicalScreens.resetDetail();
                    classicalScreens.filterQuery = "";
                }
                if (target == Page.LOCAL) {
                    localPlaylist = null;
                    localGroup = null;
                    localSmart = null;
                    localFolder = null;
                    remoteLibQuery = "";
                    remoteLibGroup = "";
                    remoteLibGroupTitle = "";
                    remoteLibPlaylist = "";
                }
                if (target == page) {
                    navigation.clear();
                    if ((target == Page.LOCAL || target == Page.CLASSICAL) && !pageKey().equals(renderedKey)) render();
                } else open(target);
            });
            int color = selected ? GOLD : MUTED;
            tab.setTextColor(color);
            tab.setTextSize(12);
            tab.setSelected(selected);
            tab.setSingleLine();
            tab.setCompoundDrawablesWithIntrinsicBounds(null, new PlayerIcon(icons[i], color, dp(20)), null, null);
            tab.setCompoundDrawablePadding(dp(2));
            tab.setPadding(0, dp(4), 0, dp(4));
            tab.setMinimumHeight(dp(48));
            if (selected) tab.setBackground(shape(ListeningRoomColors.SELECTED_SURFACE, 12));
            nav.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(nav);
    }
    /** Scroll position to keep when a home section arrives and the page is rebuilt. */
    int homeScrollRestore = -1;
    /** Track to bring into view after opening its album or artist from Now Playing. */
    long revealTrackId = Long.MIN_VALUE;
    /** Set when the queue page opens, so that render lands on the playing row. */
    boolean revealQueue;
    static final Object QUEUE_PLAYING = new Object();

    /** What the controlled device has saved, so lists here mark its downloads rather than this phone's. */
    DownloadTasks.Downloaded remoteMarks;

    /** Views showing download marks on this page, updated in place when the marks change. */
    final List<Runnable> markUpdates = new ArrayList<>();

    long marksNextCheck;
    String remoteMarksKey = "";
    boolean remoteMarksBusy;

    /** The controlled device's latest download list, while the downloads page shows it. */
    JSONObject remoteDownloadList;
    /** Rows asked of the controlled device; "显示更多" raises it. */
    int remoteDownloadLimit = 300;
    boolean visibleRemoteDownloads;

    void share(TidalClient.Track track) {
        Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, track.title + " · " + track.artist
                        + "\n" + (track.isNetease() ? NeteaseClient.songLink(track.id) : track.isQobuz() ? QobuzClient.trackLink(track.id) : "https://tidal.com/browse/track/" + track.id));
        startActivity(Intent.createChooser(share, "分享歌曲"));
    }

    void changeFavorite(TidalClient.Track track, boolean add) {
        TidalClient api = remoteScreens.tidalApi();
        if (playback == null || !track.needsTidal() || api == null || favoriteBusy) return;
        favoriteBusy = true;
        nowPlaying.updatePlayer();
        worker.submit(() -> {
            try {
                api.favorite(track.id, add);
                runOnUiThread(() -> {
                    if (isDestroyed() || playback == null || remoteScreens.tidalApi() != api) return;
                    favoriteBusy = false;
                    if (add) favoriteIds.add(track.id); else favoriteIds.remove(track.id);
                    toast(add ? "已收藏" : "已取消收藏");
                    if (page == Page.LIBRARY && libraryFilter == 0) catalogueScreens.load(false);
                    else nowPlaying.updatePlayer();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isDestroyed() || playback == null || remoteScreens.tidalApi() != api) return;
                    favoriteBusy = false;
                    toast("收藏更新失败 · " + readable(e));
                    nowPlaying.updatePlayer();
                });
            }
        });
    }

    void queue() {
        if (remoteScreens.remoteMode()) {
            remoteScreens.remoteQueue();
            return;
        }
        if (devices != null) content.addView(menuRow("本机 · 切换播放设备", "切换播放设备", remoteScreens::showDevicePicker));
        if (playback == null || playback.queue.isEmpty()) {
            empty("队列是空的", "从歌曲菜单加入歌曲，或直接播放一张专辑");
            return;
        }
        if (playback.index + 1 < playback.queue.size()) {
            content.addView(menuRow("清空待播", "保留当前歌曲与播放进度", playback::clearUpcoming));
        }
        section(playback.queue.size() + " 首歌曲");
        catalogueScreens.showGrowing(playback.queue.size(), (from, to) -> {
            for (int i = from; i < to; i++) {
                int at = i;
                TidalClient.Track track = playback.queue.get(at);
                LinearLayout entry = entry(displayTitle(track), track.artist,
                        track.cover, () -> playback.playAt(at, 0, true));
                artwork.load((ImageView) entry.getChildAt(0), track, 160);
                styleQueueRow(entry, track, i == playback.index);
                queueRows.put(at, entry);
                entry.addView(iconButton("more", "调整队列 " + track.title, () -> remoteScreens.editQueue(at, track)));
                content.addView(entry);
            }
        });
        if (revealQueue && playback.index >= LOCAL_PAGE_SIZE) catalogueScreens.fillTo(playback.index);
    }

    /** Queue rows built so far, by queue position, so a track change can restyle them in place. */
    final android.util.SparseArray<LinearLayout> queueRows = new android.util.SparseArray<>();

    void styleQueueRow(LinearLayout entry, TidalClient.Track track, boolean playingNow) {
        entry.setTag(playingNow ? QUEUE_PLAYING : null);
        entry.setBackground(playingNow ? shape(RAISED, 12) : shape(SURFACE, 10));
        LinearLayout info = (LinearLayout) entry.getChildAt(1);
        TextView heading = (TextView) info.getChildAt(0);
        TextView detail = (TextView) info.getChildAt(1);
        heading.setTextColor(playingNow ? ACCENT : INK);
        detail.setTextColor(playingNow ? ACCENT : MUTED);
        detail.setText(playingNow ? "正在播放" + (track.artist.isEmpty() ? "" : " · " + track.artist) : track.artist);
    }

    /**
     * When only the playing position moved, moves the highlight instead of rebuilding the queue,
     * which kept throwing the list back while it was being read. Returns false when a rebuild is needed.
     */
    boolean moveQueueHighlight() {
        if (page != Page.QUEUE || playback == null || remoteScreens.remoteMode()
                || visibleQueueRevision != playback.queueRevision) return false;
        int next = playback.index;
        int last = playback.queue.size() - 1;
        if (next < 0 || next > last) return false;
        // Crossing the end changes whether the clear-upcoming action belongs on this page.
        if ((visibleQueueIndex < last) != (next < last)) return false;
        LinearLayout old = queueRows.get(visibleQueueIndex);
        if (old != null && visibleQueueIndex < playback.queue.size()) {
            styleQueueRow(old, playback.queue.get(visibleQueueIndex), false);
        }
        LinearLayout now = queueRows.get(next);
        if (now != null) styleQueueRow(now, playback.queue.get(next), true);
        visibleQueueIndex = next;
        return true;
    }

    /** While controlling another device, the volume keys change that device's media volume. */
    @android.annotation.SuppressLint("RestrictedApi")
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (screensaver.interceptKey(event)) return true;
        int code = event.getKeyCode();
        boolean volumeKey = code == android.view.KeyEvent.KEYCODE_VOLUME_UP || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN;
        RemoteDevices.State state = remoteScreens.remoteMode() ? devices.state : null;
        if (!volumeKey || state == null || state.volume < 0) return super.dispatchKeyEvent(event);
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
            int step = code == android.view.KeyEvent.KEYCODE_VOLUME_UP ? 7 : -7;
            int volume = Math.max(0, Math.min(100, state.volume + step));
            try {
                devices.send(new JSONObject().put("op", "volume").put("value", volume));
            } catch (org.json.JSONException ignored) {}
            if (message != null && seek != null) message.setText(devices.targetName() + " 音量 " + volume);
            else toast(devices.targetName() + " 音量 " + volume);
        }
        return true;
    }

    void applySystemBarAppearance(boolean lightTheme) {
        android.view.Window window = getWindow();
        if (window == null) return;
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(BG);
        View decor = window.getDecorView();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightTheme ? mask : 0, mask);
            }
        } else {
            int flags = decor.getSystemUiVisibility();
            if (lightTheme) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (android.os.Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (android.os.Build.VERSION.SDK_INT >= 26) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (exportPlaylist != null) state.putString("export_playlist", exportPlaylist);
        if (page != null) state.putString("page", page.name());
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == INSTALL_PERMISSION) {
            org.json.JSONObject offer = installManifest;
            installManifest = null;
            if (offer == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) {
                settingsScreens.downloadUpdate(offer);
            } else {
                settingsScreens.updateState(false, "安装权限尚未开启，可以稍后再更新。");
            }
            return;
        }
        if (request == EXPORT_M3U) {
            String playlist = exportPlaylist;
            exportPlaylist = null;
            if (result == RESULT_OK && data != null && data.getData() != null) importExport.exportM3u(data.getData(), playlist);
            return;
        }
        if (request == JOB_DOWNLOAD_DIRECTORY) {
            downloadScreens.onDirectoryResult(result == RESULT_OK, data);
            return;
        }
        if (result != RESULT_OK || data == null) return;
        if (request == DOWNLOAD_DIRECTORY && data.getData() != null) {
            Uri directory = data.getData();
            try {
                android.provider.DocumentsContract.getTreeDocumentId(directory);
                int permission = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                if ((data.getFlags() & permission) != permission) throw new SecurityException();
                getContentResolver().takePersistableUriPermission(directory, permission);
                getSharedPreferences("tidal", MODE_PRIVATE).edit()
                        .putString(MusicDownload.DIRECTORY, directory.toString()).apply();
                render();
            } catch (SecurityException | IllegalArgumentException error) {
                toast("无法保存此目录的写入权限，请重新选择");
            }
            return;
        }
        if (request == IMPORT_M3U && data.getData() != null) {
            importExport.importM3u(data.getData());
            return;
        }
        if (request == IMPORT_AUDIO) {
            importExport.importAudio(data);
            return;
        }
        if (request == IMPORT_FOLDER && data.getData() != null) {
            Uri tree = data.getData();
            int granted = Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if ((data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                granted |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            }
            try {
                getContentResolver().takePersistableUriPermission(tree, granted);
                importExport.onFolderPicked(tree);
            } catch (SecurityException problem) {
                toast("无法保存此目录的读取权限");
            }
            return;
        }
        if (request != IMPORT_SESSION || data.getData() == null) return;
        Uri uri = data.getData();
        int version = ++importGeneration;
        worker.submit(() -> {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("无法打开会话文件");
                TidalClient.Session session = new TidalClient.Session(TidalClient.readText(input, 65536));
                String saved = session.toJson();
                runOnUiThread(() -> {
                    if (isDestroyed() || version != importGeneration || playback == null) return;
                    loginFlow.finishSignIn(session, saved, "已导入 TIDAL 会话");
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && version == importGeneration) {
                        new AlertDialog.Builder(this).setTitle("导入失败").setMessage(readable(error))
                                .setPositiveButton("确定", null).show();
                    }
                });
            }
        });
    }
}
