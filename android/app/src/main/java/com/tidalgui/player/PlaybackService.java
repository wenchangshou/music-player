package com.tidalgui.player;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Binder;
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.BitmapLoader;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.DashManifestParser;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.session.CommandButton;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@UnstableApi
public final class PlaybackService extends MediaSessionService {
    static volatile PlaybackService activeInstance;
    static final String LOCAL_BIND = "com.tidalgui.player.LOCAL";
    static final String ACTION_WIDGET_CMD = "com.tidalgui.player.WIDGET_CMD";
    static final String EXTRA_WIDGET_CMD = "cmd";
    static final String ACTION_TOGGLE_FAVORITE = "com.tidalgui.player.ACTION_TOGGLE_FAVORITE";
    static final String ACTION_TOGGLE_SHUFFLE = "com.tidalgui.player.ACTION_TOGGLE_SHUFFLE";
    static final String ACTION_CYCLE_REPEAT = "com.tidalgui.player.ACTION_CYCLE_REPEAT";
    static final String[] QUALITIES = {"LOSSLESS", "HIGH", "LOW", "HI_RES_LOSSLESS"};
    /** TIDAL's names for {@link #QUALITIES}, as in the TIDAL apps; the API's 96 kbps level is "Low 96k". */
    static final String[] QUALITY_NAMES = {"High", "Low", "Low 96k", "Max"};
    /** Names with what each level delivers, for quality pickers. */
    static final String[] QUALITY_CHOICES = {"High · FLAC 16bit/44.1kHz", "Low · AAC 最高 320kbps",
            "Low 96k · AAC 96kbps", "Max · HiRes FLAC 最高 24bit/192kHz"};

    final class LocalBinder extends Binder {
        PlaybackService service() { return PlaybackService.this; }
    }

    // A cancelled lookup, AI plan or network callback can still post after onDestroy.
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper()) {
        @Override public void dispatchMessage(android.os.Message message) {
            if (activeInstance == PlaybackService.this) super.dispatchMessage(message);
        }
    };
    private final LocalBinder binder = new LocalBinder();
    private final ExecutorService network = Executors.newFixedThreadPool(2, ServerProfiles.workers());
    /** Dedicated executor for blocking OAuth device-login polling so stream resolution is never starved. */
    private final ExecutorService authWorker = Executors.newSingleThreadExecutor(ServerProfiles.workers());
    private final ExecutorService prefetchWorker = Executors.newSingleThreadExecutor(ServerProfiles.workers());
    private final ListeningExecutorService bitmapExecutor =
            MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2, ServerProfiles.workers()));
    private final UpcomingStream<TidalClient.Stream> upcomingStream = new UpcomingStream<>();
    private final Runnable checkUpcomingStream = this::prepareUpcomingStream;
    private boolean usingUpcomingStream;
    final List<TidalClient.Track> queue = new ArrayList<>();
    /** Snapshot of the unshuffled queue order so toggling shuffle OFF restores original album/movement order. */
    private List<TidalClient.Track> originalQueue;
    final List<TidalClient.Track> history = new ArrayList<>();
    private boolean queueRestored;
    private String pendingWidgetCommand;
    private SharedPreferences settings;
    private MediaSession session;
    private Future<?> request;
    private int generation;
    /** A downloaded file can have a different ID from the song in the persisted queue. */
    private TidalClient.Track copyOf;
    private TidalClient.Track playingCopy;
    private boolean selectingOffline;
    private Future<?> nextLookup;
    private int nextGeneration;
    private int preparedIndex = -1;
    private TidalClient.Track preparedTrack;
    private boolean preparedCached;
    private CloudAudioRoute preparedCloudRoute;
    private TidalClient.Stream preparedStream;
    private long lastWidgetTrackId = Long.MIN_VALUE;
    private boolean lastWidgetPlaying;
    private boolean lastWidgetHadArt;
    private boolean lastLayoutInitialized;
    private boolean lastLayoutLiked;
    private boolean lastLayoutShuffle;
    private int lastLayoutRepeat;
    private long resumePosition;
    /** Quality for the next {@link #playAt} only, when recovering from a stream this phone cannot decode. */
    private String qualityOverride;
    /** Automatic retries left for the current track; reset whenever a track is chosen. */
    private int retriesLeft;
    private boolean retrying;
    /** Reconnects of the current cloud song after the signal dropped; reset once it plays again. */
    private int cloudRetries;
    private CloudAudioRoute cloudRoute;
    private boolean renewCloud;
    private static final int CLOUD_RETRY_LIMIT = 12;
    private static final long PREFETCH_CHECK_MS = 7_000;
    private final AdaptiveAudioLoadControl buffers = new AdaptiveAudioLoadControl();
    private Network activeNetwork;
    private Future<?> checkingQueue;
    private LanRemote remote;
    private android.content.SharedPreferences remoteSettings;
    private boolean remoteRequested;
    private String remoteIssue = "";
    /** Position saves while playing; pausing, stopping and leaving the app save at once. */
    private static final long CHECKPOINT_MS = 15_000;
    /** Wait before retrying LAN remote control without Wi-Fi: doubles up to a minute. */
    private long remoteRetryMs = 5000;
    /** Retries the relay and LAN remote as soon as a network comes up, instead of on a timer. */
    private android.net.ConnectivityManager.NetworkCallback networkUp;
    private final Runnable restoreRemote = () -> {
        try {
            startRemote();
        } catch (IOException ignored) {
            // Retry when Wi-Fi returns or the previous listener releases the port.
        }
    };
    CentralRelay relay;
    long queueRevision;
    private DeviceLogin remoteLoginDevice;
    private DeviceLogin.Challenge remoteChallenge;
    private Future<?> remoteLoginRequest;
    private long loginRevision;
    private boolean remoteLoginPending;
    private String remoteLoginError = "";
    private final Runnable saveCheckpoint = new Runnable() {
        @Override public void run() {
            saveProgress();
            reportListening(true);
            if (player.isPlaying()) main.postDelayed(this, CHECKPOINT_MS);
        }
    };
    ExoPlayer player;
    /** PCM copied out of the renderer, so the spectrum does not depend on the system effect. */
    final SpectrumTap spectrumTap = new SpectrumTap();
    DirectOutput directOutput;
    TidalClient client;
    LocalLibrary localLibrary;
    LocalLibrary mediaServerLibrary;
    volatile boolean remoteFiles;

    LocalLibrary activeLibrary() {
        return !PureLocal.on(this) && MediaServerClient.isActive(this) && mediaServerLibrary != null ? mediaServerLibrary : localLibrary;
    }
    /** Whether devices of the player account may use this device's TIDAL login and downloads. */
    volatile boolean lendTidal;
    volatile boolean remoteRoutedLan;
    long localRevision;
    int index = -1;
    int quality;
    /** 网易云 level for NetEase tracks, one of {@link NeteaseClient#PLAY_LEVELS}. */
    String neteaseLevel = "lossless";
    int repeat;
    boolean shuffle;
    boolean loading;
    boolean intendedPlay;
    String actualQuality = "";
    String resolution = "";
    String sourceFormat = "";
    int sourceBitDepth;
    int sourceSampleRate;
    int sourceBitrate;
    androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig outputConfig;
    String error = "";
    /** Weak-signal state of a cloud song (reconnecting, waiting for a network), shown in the player. */
    String netStatus = "";
    /** The current cloud song plays from the file cached on the phone, without any network. */
    boolean playingCached;
    private Runnable cloudRetryTask;
    private long retryNotBefore;
    private long retryDue;
    private int offlineChecks;
    Runnable listener;
    /** Shows a short message in the app while it is open (set by the activity, null otherwise). */
    java.util.function.Consumer<String> notice;

    /** 智能无尽续播：队列快播完时由手机自己追加同频曲目，不依赖任何打开的遥控页面。 */
    boolean autoDj;
    private boolean autoDjBusy;
    private String autoDjKey = "";
    private final java.util.Set<Long> autoDjAdded = new java.util.HashSet<>();
    private final ExecutorService aiWorker = Executors.newSingleThreadExecutor(ServerProfiles.workers());
    private final ExecutorService ingestWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "library-ingest");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final Runnable notifyIngested = this::libraryIngested;
    /** The current song's play, written to the listening log when another song becomes current. */
    private final ListeningLog.Session listening = new ListeningLog.Session();
    private CloudPersonal.Play cloudPlay;
    private CloudPersonal.RecommendationQueue recommendations;
    final RadioController radio = new RadioController(this, main, network);
    private long nextIntentId, lastSeekAt;
    private String nextIntent = "", listeningIntent = "";

    @Override public void onCreate() {
        super.onCreate();
        activeInstance = this;
        settings = getSharedPreferences("tidal", MODE_PRIVATE);
        localLibrary = new LocalLibrary(this);
        mediaServerLibrary = new LocalLibrary(this, ServerProfiles.key("media_server"), false);
        mediaServerLibrary.whenReady(() -> main.post(() -> {
            if (activeInstance != this) return;
            // Refresh the loading screen immediately, even if the server revision is unchanged.
            if (!PureLocal.on(this) && MediaServerClient.isActive(this)) libraryIngested();
            else changed();
        }));
        DownloadTasks.get(this).attach(localLibrary);
        // A finished download inside an authorized music folder joins the library right away,
        // without waiting for 「更新音乐库」. Offload inspection so downloads and UI stay smooth.
        DownloadTasks.get(this).setSavedListener(document -> ingestWorker.submit(() -> {
            try {
                if (localLibrary.ingest(document)) {
                    main.removeCallbacks(notifyIngested);
                    main.postDelayed(notifyIngested, 400);
                }
            } catch (Exception unreadable) {
                // Picked up by the next full scan instead.
            }
        }));
        remoteSettings = getSharedPreferences("lan_remote", MODE_PRIVATE);
        remoteRequested = remoteSettings.getBoolean("enabled", false);
        remoteFiles = remoteSettings.getBoolean("files", false) && localLibrary.hasFoldersFast();
        localLibrary.whenReady(() -> main.post(() -> {
            if (activeInstance != this) return;
            remoteFiles = remoteSettings.getBoolean("files", false) && localLibrary.hasFolders();
            libraryIngested();
        }));
        lendTidal = remoteSettings.getBoolean("lend_login", true);
        remoteRoutedLan = remoteSettings.getBoolean("routed", false);
        quality = Math.max(0, Math.min(QUALITIES.length - 1, settings.getInt("quality", 0)));
        String level = settings.getString("netease_level", "lossless");
        neteaseLevel = NeteaseClient.knownLevel(level) ? level : "lossless";
        repeat = settings.getInt("repeat", Player.REPEAT_MODE_OFF);
        shuffle = settings.getBoolean("shuffle", false);
        autoDj = settings.getBoolean("auto_dj", true);
        gapless = settings.getBoolean("gapless", true);
        resumeLong = settings.getBoolean("resume_long", true);
        try {
            String saved = settings.getString(ServerProfiles.key("session"), null);
            if (saved != null) {
                TidalClient.Session stored = new TidalClient.Session(saved);
                client = new TidalClient(stored, settings);
                if (stored.hasDirectClient()) remoteLoginDevice = new DeviceLogin(stored.clientId, stored.clientSecret);
            }
        } catch (Exception problem) {
            error = problem.getMessage();
        }
        String deviceId = settings.getString("tidal_device_id", "");
        String deviceSecret = settings.getString("tidal_device_secret", "");
        if (!deviceId.isEmpty() && !deviceSecret.isEmpty()) {
            try {
                remoteLoginDevice = new DeviceLogin(deviceId, deviceSecret);
            } catch (IOException ignored) {}
        }
        restoreStateAsync();
        DsdExtractor.loadSacdGainPlus6Db(this);

        directOutput = new DirectOutput(this, new DirectOutput.Listener() {
            @Override public void onTopologyOrToggleChanged() {
                main.post(PlaybackService.this::onDirectOutputTopologyChanged);
            }

            @Override public void onFormatNegotiated() {
                main.post(PlaybackService.this::onDirectOutputFormatNegotiated);
            }
        });
        final PeqAudioProcessor peqAudioProcessor = new PeqAudioProcessor();
        final BitPackingAudioProcessor bitPackingAudioProcessor = new BitPackingAudioProcessor();
        AudioPeq.registerProcessor(peqAudioProcessor, this);

        player = new ExoPlayer.Builder(this, new DefaultRenderersFactory(this) {
            @Override protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                    boolean enableAudioTrackPlaybackParams) {
                boolean useFloat = enableFloatOutput && !DirectOutput.isEnabled(context);
                DefaultAudioSink delegate = new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(useFloat)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(new AudioProcessor[] {
                                peqAudioProcessor,
                                new TeeAudioProcessor(spectrumTap),
                                bitPackingAudioProcessor
                        })
                        .build();
                return new ForwardingAudioSink(delegate) {
                    @Override public void configure(Format inputFormat, int specifiedBufferSize,
                            int[] outputChannels) throws ConfigurationException {
                        int packingTarget = directOutput != null
                                ? directOutput.prepareForFormat(inputFormat) : C.ENCODING_INVALID;
                        bitPackingAudioProcessor.setTargetEncoding(packingTarget);
                        super.configure(inputFormat, specifiedBufferSize, outputChannels);
                    }
                };
            }
        })
                // DSF/DFF are decoded on the phone (local files, offline cache, cloud links).
                .setMediaSourceFactory(new androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                        this, DsdExtractor.FACTORY))
                .setLoadControl(buffers)
                .build();
        if (directOutput.isEnabled()) {
            player.setPreferredAudioDevice(directOutput.resolvePreferredAudioDevice());
        }
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            @Override public void onAudioTrackInitialized(EventTime time,
                    androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig config) {
                outputConfig = config;
                if (directOutput != null) directOutput.onAudioTrackInitialized(config);
                AudioPeq.attachSession(PlaybackService.this, player.getAudioSessionId());
                changed();
            }

            @Override public void onAudioTrackReleased(EventTime time,
                    androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig config) {
                if (outputConfig == config) outputConfig = null;
                if (directOutput != null) directOutput.onAudioTrackReleased();
            }
        });
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true);
        player.setHandleAudioBecomingNoisy(true);
        player.setWakeMode(C.WAKE_MODE_NETWORK);
        player.addListener(new Player.Listener() {
            private boolean wasReady;

            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) advance();
                if (state == Player.STATE_READY && cloudRoute != null) cloudRoute.markReady();
                if (state == Player.STATE_READY && (cloudRetries > 0 || !netStatus.isEmpty())) {
                    cloudRetries = 0;
                    netStatus = "";
                    changed();
                }
            }

            @Override public void onPlayerError(PlaybackException problem) {
                if (recover(problem)) return;
                error = "播放失败 · " + describe(problem);
                changed();
            }

            @Override public void onIsPlayingChanged(boolean playing) {
                if (playing && listening.playedMs == 0 && listening.playingSince < 0)
                    startCloudListening(listening.track);
                listening.playing(playing, player.getDuration());
                if (!playing) reportListening(false);
                main.removeCallbacks(saveCheckpoint);
                saveProgress();
                main.removeCallbacks(prefetchQueue);
                if (playing) main.postDelayed(prefetchQueue, 3_000);
                else cancelAudioPrefetch();
                if (playing) {
                    TidalClient.Track track = current();
                    MediaItem item = player.getCurrentMediaItem();
                    if (!loading && track != null && item != null
                            && item.mediaId.equals(Long.toString(track.id))) remember(track);
                    savePlayingIfEnabled();
                    main.postDelayed(saveCheckpoint, CHECKPOINT_MS);
                }
            }

            @Override public void onTracksChanged(androidx.media3.common.Tracks tracks) {
                TidalClient.Track current = current();
                if (!hasCurrentAudio(current) || current.needsTidal()) return;
                for (androidx.media3.common.Tracks.Group group : tracks.getGroups()) {
                    if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                    for (int i = 0; i < group.length; i++) {
                        if (!group.isTrackSelected(i)) continue;
                        androidx.media3.common.Format format = group.getTrackFormat(i);
                        resolution = format.sampleRate > 0 ? String.format(java.util.Locale.ROOT, " · %.1f kHz",
                                format.sampleRate / 1000.0) : "";
                        if (format.channelCount > 0) resolution += " · " + format.channelCount + " 声道";
                        changed();
                        return;
                    }
                }
            }

            @Override public void onMediaItemTransition(MediaItem item, int reason) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && item != null) gaplessArrived(item);
            }

            @Override public void onPositionDiscontinuity(
                    Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    lastSeekAt = android.os.SystemClock.elapsedRealtime();
                    if (cloudRetryTask != null) resumePosition = Math.max(0, newPosition.positionMs);
                    saveProgress();
                }
            }

            @Override public void onEvents(Player ignored, Player.Events events) {
                // A user seek also goes through BUFFERING, but says nothing about signal quality.
                int state = player.getPlaybackState();
                if (buffers.cloud && wasReady && state == Player.STATE_BUFFERING && player.getPlayWhenReady()
                        && !events.contains(Player.EVENT_POSITION_DISCONTINUITY)) {
                    buffers.signalStall();
                    cancelAudioPrefetch();
                }
                wasReady = state == Player.STATE_READY;
                prepareUpcomingStream();
                changed();
            }
        });
        Player controls = new ForwardingPlayer(player) {
            @Override public Commands getAvailableCommands() {
                return super.getAvailableCommands().buildUpon()
                        .add(COMMAND_SEEK_TO_NEXT).add(COMMAND_SEEK_TO_PREVIOUS)
                        .remove(COMMAND_SET_MEDIA_ITEM).remove(COMMAND_CHANGE_MEDIA_ITEMS)
                        .remove(COMMAND_SET_REPEAT_MODE).remove(COMMAND_SET_SHUFFLE_MODE).build();
            }

            @Override public boolean isCommandAvailable(int command) {
                return getAvailableCommands().contains(command);
            }

            @Override public void play() { playbackIntent(true); }
            @Override public void pause() { playbackIntent(false); }
            @Override public void setPlayWhenReady(boolean play) { playbackIntent(play); }

            @Override public void seekToNext() { next(); }
            @Override public void seekToPrevious() { previous(); }
            @Override public void seekToNextMediaItem() { next(); }
            @Override public void seekToPreviousMediaItem() { previous(); }
        };
        PendingIntent activity = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(MainActivity.OPEN_PLAYER, true),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        BitmapLoader artworkBitmapLoader = new BitmapLoader() {
            @Override public boolean supportsMimeType(@NonNull String mimeType) {
                return mimeType.isEmpty() || mimeType.startsWith("image/");
            }

            @NonNull @Override public ListenableFuture<Bitmap> decodeBitmap(@NonNull byte[] data) {
                return bitmapExecutor.submit(() -> {
                    Bitmap bmp = ArtworkLoader.decodeScaledBitmap(data, 640);
                    if (bmp == null) throw new IOException("Unable to decode embedded artwork");
                    return bmp;
                });
            }

            @NonNull @Override public ListenableFuture<Bitmap> loadBitmap(@NonNull Uri uri) {
                return bitmapExecutor.submit(() -> {
                    Bitmap bmp = ArtworkLoader.loadMediaSessionBitmap(getApplicationContext(), uri, 640);
                    if (bmp == null) throw new IOException("Artwork unavailable for " + uri);
                    main.post(() -> {
                        TidalClient.Track cur = current();
                        Uri curUri = ArtworkLoader.sessionArtworkUri(cur);
                        if (cur != null && curUri != null && curUri.equals(uri)) {
                            lastWidgetHadArt = true;
                            MusicWidgetProvider.updateAll(PlaybackService.this, cur, isPlaying());
                        }
                    });
                    return bmp;
                });
            }
        };
        final SessionCommand favCmd = new SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY);
        final SessionCommand shufCmd = new SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY);
        final SessionCommand repCmd = new SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY);
        MediaSession.Callback sessionCallback = new MediaSession.Callback() {
            @NonNull @Override public MediaSession.ConnectionResult onConnect(
                    @NonNull MediaSession s, @NonNull MediaSession.ControllerInfo controller) {
                SessionCommands.Builder cmdBuilder =
                        MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon();
                cmdBuilder.add(favCmd).add(shufCmd).add(repCmd);
                return new MediaSession.ConnectionResult.AcceptedResultBuilder(s)
                        .setAvailableSessionCommands(cmdBuilder.build())
                        .setAvailablePlayerCommands(controls.getAvailableCommands())
                        .build();
            }

            @NonNull @Override public ListenableFuture<SessionResult> onCustomCommand(
                    @NonNull MediaSession s,
                    @NonNull MediaSession.ControllerInfo controller,
                    @NonNull SessionCommand customCommand,
                    @NonNull Bundle args) {
                String action = customCommand.customAction;
                if (ACTION_TOGGLE_FAVORITE.equals(action)) {
                    toggleFavoriteCurrent();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (ACTION_TOGGLE_SHUFFLE.equals(action)) {
                    toggleShuffle();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (ACTION_CYCLE_REPEAT.equals(action)) {
                    cycleRepeat();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED));
            }
        };
        session = new MediaSession.Builder(this, controls)
                .setSessionActivity(activity)
                .setBitmapLoader(artworkBitmapLoader)
                .setCallback(sessionCallback)
                .build();
        addSession(session);
        updateSessionCustomLayout();
        startRelay();
        if (remoteRequested) main.post(restoreRemote);
        watchNetwork();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int res = super.onStartCommand(intent, flags, startId);
        if (intent != null && ACTION_WIDGET_CMD.equals(intent.getAction())) {
            String cmd = intent.getStringExtra(EXTRA_WIDGET_CMD);
            if (cmd != null && !cmd.isEmpty()) {
                if (session != null) {
                    try { onUpdateNotification(session, true); } catch (Throwable ignored) {}
                }
                if (queueRestored) {
                    handleWidgetCommand(cmd);
                } else {
                    pendingWidgetCommand = cmd;
                }
            }
        }
        return res;
    }

    private void handleWidgetCommand(String cmd) {
        if (cmd == null) return;
        if (queue.isEmpty()) {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            try { startActivity(open); } catch (Throwable ignored) {}
            return;
        }
        if (MusicWidgetProvider.ACTION_PREV.equals(cmd)) previous();
        else if (MusicWidgetProvider.ACTION_NEXT.equals(cmd)) next();
        else if (MusicWidgetProvider.ACTION_TOGGLE.equals(cmd)) toggle();
    }

    private boolean isCurrentTrackLiked() {
        TidalClient.Track cur = current();
        if (cur == null) return false;
        LocalLibrary owner = cur.isLocal() ? localLibrary
                : (cur.isWebdav() && MediaServerClient.isMediaServerStreamUrl(this, cur.webdavUrl))
                ? mediaServerLibrary : activeLibrary();
        return owner != null && owner.liked(cur.id);
    }

    private void toggleFavoriteCurrent() {
        TidalClient.Track cur = current();
        if (cur == null) return;
        if (cur.isLocal() || cur.isWebdav() || cur.isNetease()) {
            LocalLibrary owner = cur.isLocal() ? localLibrary
                    : (cur.isWebdav() && MediaServerClient.isMediaServerStreamUrl(this, cur.webdavUrl))
                    ? mediaServerLibrary : activeLibrary();
            if (owner != null) {
                owner.toggleLike(cur);
                libraryChanged();
            }
        }
        updateSessionCustomLayout();
    }

    private void updateSessionCustomLayout() {
        if (session == null) return;
        boolean liked = isCurrentTrackLiked();
        if (lastLayoutInitialized && liked == lastLayoutLiked
                && shuffle == lastLayoutShuffle && repeat == lastLayoutRepeat) {
            return;
        }
        lastLayoutInitialized = true;
        lastLayoutLiked = liked;
        lastLayoutShuffle = shuffle;
        lastLayoutRepeat = repeat;
        List<CommandButton> buttons = new ArrayList<>(3);
        buttons.add(new CommandButton.Builder(
                liked ? CommandButton.ICON_HEART_FILLED : CommandButton.ICON_HEART_UNFILLED)
                .setDisplayName(liked ? "取消收藏" : "收藏")
                .setSessionCommand(new SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY))
                .build());
        buttons.add(new CommandButton.Builder(
                shuffle ? CommandButton.ICON_SHUFFLE_ON : CommandButton.ICON_SHUFFLE_OFF)
                .setDisplayName(shuffle ? "关闭随机" : "随机播放")
                .setSessionCommand(new SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .build());
        int repIcon = repeat == Player.REPEAT_MODE_ONE ? CommandButton.ICON_REPEAT_ONE
                : repeat == Player.REPEAT_MODE_ALL ? CommandButton.ICON_REPEAT_ALL
                : CommandButton.ICON_REPEAT_OFF;
        String repLabel = repeat == Player.REPEAT_MODE_ONE ? "单曲循环"
                : repeat == Player.REPEAT_MODE_ALL ? "队列循环" : "关闭循环";
        buttons.add(new CommandButton.Builder(repIcon)
                .setDisplayName(repLabel)
                .setSessionCommand(new SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
                .build());
        session.setCustomLayout(buttons);
    }

    private void updateLink(ConnectivityManager connectivity) {
        Network network;
        PlaybackBufferPolicy.Link link;
        try {
            network = connectivity.getActiveNetwork();
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            if (network == null) link = PlaybackBufferPolicy.Link.OFFLINE;
            else if (caps == null) link = PlaybackBufferPolicy.Link.UNKNOWN;
            else if ((caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                link = PlaybackBufferPolicy.Link.LAN;
            else link = PlaybackBufferPolicy.Link.METERED;
        } catch (RuntimeException unavailable) {
            return;
        }
        boolean switched = !java.util.Objects.equals(network, activeNetwork);
        if (!switched && link == buffers.link) return;
        if (activeNetwork != null) cancelAudioPrefetch();
        activeNetwork = network;
        buffers.link = link;
        if (switched && network != null) networkBack();
    }

    private void watchNetwork() {
        android.net.ConnectivityManager connectivity = getSystemService(android.net.ConnectivityManager.class);
        if (connectivity == null) return;
        updateLink(connectivity);
        networkUp = new ConnectivityManager.NetworkCallback() {
            @Override public void onLost(Network network) {
                main.post(() -> updateLink(connectivity));
            }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                main.post(() -> updateLink(connectivity));
            }
            @Override public void onAvailable(Network network) {
                main.post(() -> {
                    updateLink(connectivity);
                    CloudPersonal.retry(PlaybackService.this);
                    if (relay != null) relay.networkAvailable();
                    if (remoteRequested && remote == null) {
                        remoteRetryMs = 5000;
                        main.removeCallbacks(restoreRemote);
                        main.post(restoreRemote);
                    }
                });
            }
        };
        try {
            connectivity.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), networkUp);
        } catch (RuntimeException ignored) {
            networkUp = null;
        }
    }

    /** Connect to the player account's server, unless signed out or in pure local mode. */
    private void startRelay() {
        String origin = ServerProfiles.origin();
        if (relay != null || PureLocal.on(this) || origin.isEmpty() || !settings.contains(ServerProfiles.key("player_account"))) return;
        try {
            relay = new CentralRelay(this, origin, settings.getString(ServerProfiles.key("relay_id"), ""), settings.getString(ServerProfiles.key("relay_key"), ""));
            MediaServerClient.refreshPermissionsAsync(this, null);
        } catch (Exception problem) {
            error = "后台配置无效";
        }
    }

    /** LAN remote control runs in pure local mode only when the user keeps it on. */
    private boolean remoteAllowed() {
        return !PureLocal.on(this) || PureLocal.lan(this);
    }

    /**
     * Turn pure local mode on or off: no account server, no AI, no streaming, downloads paused,
     * LAN remote off unless kept on. Turning it off restores everything and continues downloads.
     */
    void setPureLocal(boolean enabled) {
        PureLocal.set(this, enabled);
        if (enabled) {
            cancelAudioPrefetch();
            ServerProfiles.current().audioCache.clear();
        }
        DownloadTasks tasks = DownloadTasks.get(this);
        if (enabled) {
            TidalClient.Track track = current();
            if ((track != null && !track.isLocal())
                    || (player.getMediaItemCount() > 0 && !localMediaLoaded())) {
                boolean play = loading ? intendedPlay : player.getPlayWhenReady();
                discardStream();
                if (track != null) playAt(index, resumePosition, play);
            }
            clearRemoteAuthorization();
            if (relay != null) relay.close();
            relay = null;
            if (!remoteAllowed()) closeRemote();
            tasks.hold();
        } else {
            if (selectingOffline) {
                cancelResolve();
                loading = false;
                intendedPlay = player.getMediaItemCount() > 0 && player.getPlayWhenReady();
            }
            if (player.getMediaItemCount() == 0) error = "";
            startRelay();
            if (remoteRequested) main.post(restoreRemote);
            TidalClient api = tidal();
            NeteaseClient netease = netease();
            tasks.release(source -> "网易云".equals(source) ? DownloadTasks.netease(netease)
                    : "Qobuz".equals(source) ? DownloadTasks.qobuz(qobuz())
                    : api == null ? null : DownloadTasks.tidal(api));
        }
        prepareNext();
        changed();
    }

    /** Keep LAN remote control running in pure local mode, or not. */
    void setPureLocalLan(boolean keep) {
        PureLocal.prefs(this).edit().putBoolean(PureLocal.LAN, keep).apply();
        if (!PureLocal.on(this)) return;
        if (keep) {
            if (remoteRequested) main.post(restoreRemote);
        } else {
            closeRemote();
        }
        changed();
    }

    @Override public IBinder onBind(Intent intent) {
        return LOCAL_BIND.equals(intent.getAction()) ? binder : super.onBind(intent);
    }

    @Override public MediaSession onGetSession(MediaSession.ControllerInfo controller) {
        return session;
    }

    boolean canSyncDesktopSession() {
        return settings.getBoolean(ServerProfiles.key("sync_desktop_session"), true);
    }

    void enableDesktopSessionSync() {
        settings.edit().putBoolean(ServerProfiles.key("sync_desktop_session"), true).apply();
    }

    void syncDesktopSession(JSONObject data) throws Exception {
        if (!canSyncDesktopSession()) return;
        TidalClient.Session account = new TidalClient.Session(data.toString());
        TidalClient currentClient = client;
        if (currentClient == null) {
            changeAccount(account, account.toJson(), true);
            return;
        }
        boolean hadHiRes = currentClient.hasHiResSession();
        if (settings.getBoolean(ServerProfiles.key("session_from_desktop"), false)) {
            if (!currentClient.updateDesktopSession(account)) {
                changeAccount(account, account.toJson(), true);
                return;
            }
        } else currentClient.syncHiResOnly(account);
        TidalClient.Track track = current();
        if (!hadHiRes && currentClient.hasHiResSession() && track != null && track.needsTidal()
                && quality == 3 && !"HI_RES_LOSSLESS".equals(actualQuality)
                && (loading || player.getMediaItemCount() > 0)) {
            playAt(index, loading ? resumePosition : player.getCurrentPosition(),
                    loading ? intendedPlay : player.getPlayWhenReady());
        }
        if (hadHiRes != currentClient.hasHiResSession()) {
            prepareUpcomingStream();
            changed();
        }
    }

    void changeAccount(TidalClient.Session account, String saved) {
        changeAccount(account, saved, false);
    }

    private void changeAccount(TidalClient.Session account, String saved, boolean fromDesktop) {
        try {
            String previous = settings.getString(ServerProfiles.key("session"), "{}");
            if (!account.userId.equals(new JSONObject(previous).optString("user_id"))) {
                signOut();
            }
        } catch (org.json.JSONException ignored) {
            signOut();
        }
        synchronized (settings) {
            settings.edit().putString(ServerProfiles.key("session"), saved).putBoolean(ServerProfiles.key("session_from_desktop"), fromDesktop).apply();
        }
        client = new TidalClient(account, settings);
        clearUpcomingStream();
        prepareUpcomingStream();
        if (account.hasDirectClient()) {
            try {
                remoteLoginDevice = new DeviceLogin(account.clientId, account.clientSecret);
                settings.edit().putString("tidal_device_id", remoteLoginDevice.clientId)
                        .putString("tidal_device_secret", remoteLoginDevice.clientSecret).apply();
            } catch (IOException ignored) {}
        }
        error = "";
        changed();
    }

    void signOutFromUi() {
        settings.edit().putBoolean(ServerProfiles.key("sync_desktop_session"), false).apply();
        signOut();
    }

    private void signOut() {
        clearRemoteAuthorization();
        boolean playingTidal = index >= 0 && index < queue.size() && queue.get(index).needsTidal();
        if (playingTidal) {
            cancelResolve();
            loading = false;
            player.stop();
            player.clearMediaItems();
            error = "";
            clearSourceInfo();
        }
        client = null;
        retainNonTidalState();
        queueRevision++;
        synchronized (settings) {
            settings.edit().remove(ServerProfiles.key("session")).remove(ServerProfiles.key("session_from_desktop")).apply();
        }
        saveHistory();
        saveQueue();
        changed();
    }

    private void retainNonTidalState() {
        TidalClient.Track current = index >= 0 && index < queue.size() ? queue.get(index) : null;
        for (int i = queue.size() - 1; i >= 0; i--) {
            if (queue.get(i).needsTidal()) {
                queue.remove(i);
                if (i < index) index--;
            }
        }
        if (current == null || current.needsTidal()) {
            copyOf = playingCopy = null;
            index = -1;
            resumePosition = 0;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i).needsTidal()) history.remove(i);
        }
    }

    TidalClient.Track current() {
        if (index < 0 || index >= queue.size()) return null;
        TidalClient.Track song = queue.get(index);
        return song == copyOf ? playingCopy : song;
    }

    void replaceQueue(List<TidalClient.Track> tracks, int start, boolean shuffled) {
        replaceQueue(tracks, start, shuffled, 0, true, "manual", false);
    }

    /** Only call after confirming any mode change and resolving every requested movement. */
    void playOrderedCycle(List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return;
        if (shuffle) toggleShuffle();
        if (repeat == Player.REPEAT_MODE_ONE) cycleRepeat();
        replaceQueueAt(tracks, 0);
    }

    /** An individual row tap keeps the existing queue if that specific song cannot play. */
    void replaceQueueAt(List<TidalClient.Track> tracks, int start) {
        replaceQueue(tracks, start, false, 0, false, "manual", false);
    }

    /** Replace the queue and start at {@code position} ms, e.g. when playback moves here from another device. */
    void replaceQueue(List<TidalClient.Track> tracks, int start, boolean shuffled, long position) {
        replaceQueue(tracks, start, shuffled, position, true, "", false);
    }

    void receiveTransfer(List<TidalClient.Track> tracks, int start, long position) {
        if (shuffle) toggleShuffle();
        replaceQueue(tracks, start, false, position, false, "", true);
    }

    void playSelection(List<TidalClient.Track> tracks, int start, boolean shuffled, boolean exact, boolean search) {
        replaceQueue(tracks, start, shuffled, 0, !exact, exact && search ? "search" : "manual", false);
    }

    void playShelf(String user, CloudPersonal.Shelf shelf, List<TidalClient.Track> tracks, int start, boolean exact) {
        if (user.isEmpty() || !user.equals(CloudPersonal.account(this))) return;
        replaceQueue(tracks, start, false, 0, !exact, "manual", false,
                new CloudPersonal.RecommendationQueue(user, shelf, tracks));
    }

    private void replaceQueue(List<TidalClient.Track> tracks, int start, boolean shuffled, long position,
            boolean skipUnavailable, String intent, boolean transfer) {
        replaceQueue(tracks, start, shuffled, position, skipUnavailable, intent, transfer, null);
    }

    private void replaceQueue(List<TidalClient.Track> tracks, int start, boolean shuffled, long position,
            boolean skipUnavailable, String intent, boolean transfer, CloudPersonal.RecommendationQueue source) {
        if (tracks.isEmpty() || start < 0 || start >= tracks.size()) return;
        List<TidalClient.Track> preShuffleOrder = null;
        List<TidalClient.Track> replacement = new ArrayList<>(tracks);
        if (shuffled) {
            preShuffleOrder = new ArrayList<>(tracks);
            Collections.shuffle(replacement);
            start = 0;
        } else if (shuffle) {
            preShuffleOrder = new ArrayList<>(tracks);
            TidalClient.Track first = replacement.remove(start);
            Collections.shuffle(replacement);
            replacement.add(0, first);
            start = 0;
        }
        if (PureLocal.on(this)) {
            selectOffline(replacement, start, skipUnavailable ? 1 : 0, skipUnavailable,
                    Math.max(0, position), true, false);
        } else {
            if (replacement.get(start).needsTidal() && tidal() == null) {
                error = "此曲目需要登录 TIDAL";
                changed();
                return;
            }
            if (!transfer && !intent.isEmpty()) markExplicitSkip(replacement.get(start));
            markIntent(replacement.get(start), intent);
            installQueue(replacement);
            recommendations = source;
            if (transfer) holdTransferredQueue(start);
            if (preShuffleOrder != null) originalQueue = preShuffleOrder;
            playAt(start, Math.max(0, position), true);
        }
    }

    void beginRadio(List<TidalClient.Track> tracks, RadioSession station) {
        markExplicitSkip(tracks.get(0));
        markIntent(tracks.get(0), "manual");
        installQueue(tracks);
        shuffle = false;
        repeat = Player.REPEAT_MODE_OFF;
        settings.edit().putBoolean("shuffle", false).putInt("repeat", repeat).apply();
        radio.attach(station);
        playAt(0, 0, true);
    }

    void radioQueueChanged(boolean resumeAtEnd) {
        queueRevision++;
        saveQueue();
        if (resumeAtEnd) next(true);
        else changed();
    }

    private void installQueue(List<TidalClient.Track> tracks) {
        radio.detach();
        recommendations = null;
        saveProgress();
        autoDjKey = "";
        index = -1;
        copyOf = playingCopy = null;
        originalQueue = null;
        queue.clear();
        queue.addAll(tracks);
        queueRevision++;
    }

    void enqueue(TidalClient.Track track, boolean playNext) {
        enqueueTracks(Collections.singletonList(track), playNext);
    }

    /** Remove everything after the current track. */
    void clearUpcoming() {
        radio.yieldToQueue();
        if (index + 1 >= queue.size()) return;
        queue.subList(index + 1, queue.size()).clear();
        queueRevision++;
        // Honour the user's edit when changed() next checks whether Auto DJ should refill.
        autoDjKey = current() == null ? "" : autoDjQueueKey();
        saveQueue();
        changed();
    }

    /** Insert after the current track, or append. An empty queue just receives the tracks. */
    void enqueueTracks(List<TidalClient.Track> tracks, boolean playNext) {
        if (tracks.isEmpty()) return;
        int at = playNext && index >= 0 && index < queue.size() ? radio.nextManualSlot() : queue.size();
        queue.addAll(at, radio.manual(tracks));
        queueRevision++;
        saveQueue();
        changed();
    }

    void enqueueAll(List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return;
        queue.addAll(radio.manual(tracks));
        queueRevision++;
        saveQueue();
        changed();
    }

    void remove(int at) {
        if (at == index) return;
        queue.remove(at);
        queueRevision++;
        if (at < index) index--;
        saveQueue();
        changed();
    }

    void move(int from, int to) {
        if (to < 0 || to >= queue.size()) return;
        TidalClient.Track track = queue.remove(from);
        queueRevision++;
        queue.add(to, track);
        if (index == from) index = to;
        else if (from < index && to >= index) index--;
        else if (from > index && to <= index) index++;
        saveQueue();
        changed();
    }

    /** Pure non-destructive unshuffle helper (unit-tested on JVM). Returns the new index of the current track. */
    static int restoreOriginalOrder(List<TidalClient.Track> currentQueue, int currentIndex,
                                    List<TidalClient.Track> originalSnapshot) {
        if (originalSnapshot == null || originalSnapshot.isEmpty() || currentQueue.isEmpty()) {
            return currentIndex;
        }
        TidalClient.Track currentTrack = (currentIndex >= 0 && currentIndex < currentQueue.size())
                ? currentQueue.get(currentIndex) : null;
        // Count remaining occurrences by identity (and fallback ID) so deletions while shuffled are honored.
        java.util.IdentityHashMap<TidalClient.Track, Boolean> remainingByRef = new java.util.IdentityHashMap<>();
        for (TidalClient.Track t : currentQueue) remainingByRef.put(t, Boolean.TRUE);
        List<TidalClient.Track> restored = new ArrayList<>(currentQueue.size());
        java.util.IdentityHashMap<TidalClient.Track, Boolean> placed = new java.util.IdentityHashMap<>();
        for (TidalClient.Track orig : originalSnapshot) {
            if (remainingByRef.containsKey(orig) && !placed.containsKey(orig)) {
                restored.add(orig);
                placed.put(orig, Boolean.TRUE);
            }
        }
        // Append any tracks newly added to the queue while shuffle was active.
        for (TidalClient.Track cur : currentQueue) {
            if (!placed.containsKey(cur)) {
                restored.add(cur);
                placed.put(cur, Boolean.TRUE);
            }
        }
        currentQueue.clear();
        currentQueue.addAll(restored);
        if (currentTrack == null) return -1;
        for (int i = 0; i < currentQueue.size(); i++) {
            if (currentQueue.get(i) == currentTrack) return i;
        }
        for (int i = 0; i < currentQueue.size(); i++) {
            if (currentQueue.get(i).id == currentTrack.id) return i;
        }
        return Math.max(0, Math.min(currentIndex, currentQueue.size() - 1));
    }

    void toggleShuffle() {
        radio.yieldToQueue();
        shuffle = !shuffle;
        settings.edit().putBoolean("shuffle", shuffle).apply();
        if (shuffle) {
            if (!queue.isEmpty()) {
                originalQueue = new ArrayList<>(queue);
                if (index + 1 < queue.size()) {
                    Collections.shuffle(queue.subList(index + 1, queue.size()));
                    queueRevision++;
                    saveQueue();
                }
            }
        } else if (originalQueue != null && !originalQueue.isEmpty() && !queue.isEmpty()) {
            index = restoreOriginalOrder(queue, index, originalQueue);
            originalQueue = null;
            queueRevision++;
            saveQueue();
        } else {
            originalQueue = null;
        }
        changed();
    }

    void cycleRepeat() {
        radio.yieldToQueue();
        switch (repeat) {
            case Player.REPEAT_MODE_OFF: repeat = Player.REPEAT_MODE_ALL; break;
            case Player.REPEAT_MODE_ALL: repeat = Player.REPEAT_MODE_ONE; break;
            default: repeat = Player.REPEAT_MODE_OFF;
        }
        settings.edit().putInt("repeat", repeat).apply();
        prepareNext();
        changed();
    }

    void setQuality(int selected) {
        if (selected < 0 || selected >= QUALITIES.length) return;
        if (selected != quality) {
            quality = selected;
            settings.edit().putInt("quality", quality).apply();
        }
        TidalClient.Track track = current();
        boolean hasMedia = player.getMediaItemCount() > 0;
        if (track != null && !track.isLocal() && (loading || hasMedia || !error.isEmpty())) {
            long position = loading || !hasMedia ? resumePosition : player.getCurrentPosition();
            boolean play = loading || !hasMedia ? intendedPlay : player.getPlayWhenReady();
            playAt(index, position, play);
        } else {
            prepareUpcomingStream();
            changed();
        }
    }

    void setNeteaseLevel(String level) {
        if (!NeteaseClient.knownLevel(level)) return;
        if (!level.equals(neteaseLevel)) {
            neteaseLevel = level;
            settings.edit().putString("netease_level", level).apply();
        }
        TidalClient.Track track = current();
        boolean hasMedia = player.getMediaItemCount() > 0;
        if (track != null && track.isNetease() && (loading || hasMedia || !error.isEmpty())) {
            long position = loading || !hasMedia ? resumePosition : player.getCurrentPosition();
            boolean play = loading || !hasMedia ? intendedPlay : player.getPlayWhenReady();
            playAt(index, position, play);
        } else {
            prepareUpcomingStream();
            changed();
        }
    }

    void advance() {
        if (loading || current() == null) return;
        if (player.getPlaybackState() == Player.STATE_ENDED) markNaturalEnd();
        if (PureLocal.on(this) && !localMediaLoaded()) {
            discardStream();
            stepOffline(1, true);
            return;
        }
        forgetResumePoint(current());
        if (repeat == Player.REPEAT_MODE_ONE) {
            if (sleepMode == SLEEP_TRACK) {
                finishSleep(-1);
                return;
            }
            markIntent(current(), "auto");
            switchListening(current());
            player.seekTo(0);
            player.play();
            return;
        }
        if (PureLocal.on(this)) {
            stepOffline(1, true);
            return;
        }
        int following = nextIndex();
        if (sleepStopsBefore(following)) {
            finishSleep(following);
            return;
        }
        next(true);
    }

    /** The song after the current one, wrapping around with repeat all; -1 at the end. */
    int nextIndex() {
        if (preparedIndex >= 0) return preparedIndex;
        int next = adjacentNext();
        if (next < 0 || PureLocal.on(this) || !isCloud(queue.get(next)) || CloudOfflineCache.isOnline(this)) return next;
        OfflineIndex files = CloudOfflineCache.index(this);
        for (int n = 0; n < queue.size(); n++) {
            TidalClient.Track candidate = queue.get(next);
            long id = Math.abs(candidate.id);
            if (!candidate.isWebdav() || !candidate.webdavUrl.contains("/api/stream/")
                    || files.saved.containsKey(id) || files.temporary.containsKey(id)) return next;
            if (++next == queue.size()) {
                if (repeat != Player.REPEAT_MODE_ALL) break;
                next = 0;
            }
        }
        return -1;
    }

    private int adjacentNext() {
        if (index + 1 < queue.size()) return index + 1;
        return repeat == Player.REPEAT_MODE_ALL && !queue.isEmpty() ? 0 : -1;
    }

    // ───────────── gapless playback (local, cached cloud & progressive streams) ─────────────

    /**
     * Queue the next song in the player too so ExoPlayer moves into it without a gap (live albums,
     * classical movements). Supports local files, offline-cached cloud files, online cloud
     * progressive streams, and pre-resolved progressive online streams.
     */
    void prepareNext() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post(this::prepareNext);
            return;
        }
        if (player == null) return;
        // The next slot may change after a queue edit or a new sleep/repeat setting.
        cancelAudioPrefetch();
        clearPrepared();
        prepareUpcomingStream();
        int version = nextGeneration;
        TidalClient.Track track = current();
        MediaItem item = player.getCurrentMediaItem();
        if (loading || track == null || item == null || !gapless
                || !item.mediaId.equals(Long.toString(track.id)) || repeat == Player.REPEAT_MODE_ONE) return;
        int following = adjacentNext();
        if (following < 0 || following == index || sleepMode == SLEEP_TRACK || sleepStopsBefore(following)) return;
        TidalClient.Track next = queue.get(following);
        if (resumePoint(next) > 0) return;

        if (PureLocal.on(this)) {
            nextLookup = resolveOffline(new ArrayList<>(queue), following, 1, repeat == Player.REPEAT_MODE_ALL,
                    (found, file) -> {
                        if (version != nextGeneration || loading || file == null || !PureLocal.on(this)) return;
                        if (file.isLocal()) {
                            prepareLocal(found, file);
                        } else if (isCloud(file)) {
                            prepareCloudCachedAsync(version, found, file);
                        }
                    });
        } else if (next.isLocal()) {
            prepareLocal(following, next);
        } else if (isCloud(next)) {
            // Immediately queue offline-cached cloud tracks for instant gapless transitions;
            // uncached cloud streams are queued near track end by prepareUpcomingStream().
            prepareCloudCachedAsync(version, following, next);
        }
    }

    private void prepareCloudCachedAsync(int version, int at, TidalClient.Track file) {
        if (sleepStopsBefore(at) || prefetchWorker.isShutdown()) return;
        nextLookup = prefetchWorker.submit(() -> {
            java.io.File cached = CloudOfflineCache.cachedAudioFile(this, file);
            if (cached == null) return;
            try {
                OfflineAudio.check(cached);
            } catch (IOException invalid) {
                return;
            }
            main.post(() -> {
                if (version != nextGeneration || loading || preparedIndex >= 0 || sleepStopsBefore(at)) return;
                if (at < 0 || at >= queue.size() || queue.get(at).id != file.id) return;
                preparedIndex = at;
                preparedTrack = file;
                preparedCached = true;
                preparedCloudRoute = null;
                preparedStream = null;
                player.addMediaItem(mediaItem(file).setUri(Uri.fromFile(cached)).build());
            });
        });
    }

    private void prepareCloudOnlineAsync(int version, int at, TidalClient.Track next) {
        if (sleepStopsBefore(at) || prefetchWorker.isShutdown() || PureLocal.on(this)) return;
        nextLookup = prefetchWorker.submit(() -> {
            java.io.File cached = CloudOfflineCache.cachedAudioFile(this, next);
            if (cached != null) {
                try {
                    OfflineAudio.check(cached);
                    main.post(() -> {
                        if (version != nextGeneration || loading || preparedIndex >= 0 || sleepStopsBefore(at)) return;
                        if (at < 0 || at >= queue.size() || queue.get(at).id != next.id) return;
                        preparedIndex = at;
                        preparedTrack = next;
                        preparedCached = true;
                        preparedCloudRoute = null;
                        preparedStream = null;
                        player.addMediaItem(mediaItem(next).setUri(Uri.fromFile(cached)).build());
                    });
                    return;
                } catch (IOException ignored) {}
            }
            try {
                okhttp3.Request audio = MediaServerClient.streamRequest(this, next.webdavUrl, false).build();
                CloudAudioRoute route = new CloudAudioRoute(audio,
                        ServerProfiles.current().audioCache, next.payload.toString());
                OkHttpDataSource.Factory src = new OkHttpDataSource.Factory(route.client(MediaServerClient.HTTP));
                ProgressiveMediaSource mediaSource = new ProgressiveMediaSource.Factory(src, DsdExtractor.FACTORY)
                        .setLoadErrorHandlingPolicy(new PlaybackLoadPolicy(route))
                        .createMediaSource(mediaItem(next).setUri(Uri.parse(audio.url().toString())).build());
                main.post(() -> {
                    if (version != nextGeneration || loading || preparedIndex >= 0 || sleepStopsBefore(at) || PureLocal.on(this)) return;
                    if (at < 0 || at >= queue.size() || queue.get(at).id != next.id) return;
                    preparedIndex = at;
                    preparedTrack = next;
                    preparedCached = false;
                    preparedCloudRoute = route;
                    preparedStream = null;
                    player.addMediaSource(mediaSource);
                });
            } catch (Exception ignored) {
                // Falls back cleanly to standard playAt() transition on track end.
            }
        });
    }

    private void prepareOnlineProgressive(int version, int at, TidalClient.Track next, TidalClient.Stream stream) {
        if (version != nextGeneration || loading || preparedIndex >= 0 || !gapless || PureLocal.on(this)) return;
        if (stream == null || stream.dash != null || stream.uri == null || sleepStopsBefore(at)) return;
        if (at < 0 || at >= queue.size() || queue.get(at).id != next.id) return;
        preparedIndex = at;
        preparedTrack = next;
        preparedCached = false;
        preparedCloudRoute = null;
        preparedStream = stream;
        MediaItem item = mediaItem(next).setUri(stream.uri).build();
        if (stream.fallbackUri != null) {
            DefaultHttpDataSource.Factory directFactory = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(6_000)
                    .setReadTimeoutMs(12_000);
            player.addMediaSource(new ProgressiveMediaSource.Factory(directFactory, DsdExtractor.FACTORY)
                    .createMediaSource(item));
        } else {
            player.addMediaItem(item);
        }
    }

    private void clearPrepared() {
        nextGeneration++;
        if (nextLookup != null) nextLookup.cancel(true);
        nextLookup = null;
        preparedIndex = -1;
        preparedTrack = null;
        preparedCached = false;
        preparedCloudRoute = null;
        preparedStream = null;
        int at = player.getCurrentMediaItemIndex();
        int count = player.getMediaItemCount();
        if (count > at + 1) player.removeMediaItems(at + 1, count);
    }

    private void prepareLocal(int at, TidalClient.Track file) {
        // A cloud copy retains its library identity and has no content URI.
        if (!file.isLocal() || sleepStopsBefore(at) || resumePoint(file) > 0) return;
        preparedIndex = at;
        preparedTrack = file;
        preparedCached = false;
        preparedCloudRoute = null;
        preparedStream = null;
        player.addMediaItem(mediaItem(file).setUri(file.localUri).build());
    }

    /** ExoPlayer moved into the queued next song by itself: make it the current one here too. */
    private void gaplessArrived(MediaItem item) {
        if (selectingOffline) return;
        markNaturalEnd();
        int following = preparedIndex;
        TidalClient.Track track = preparedTrack;
        boolean wasCached = preparedCached;
        CloudAudioRoute nextCloudRoute = preparedCloudRoute;
        TidalClient.Stream nextStream = preparedStream;
        if (following < 0 || track == null || !item.mediaId.equals(Long.toString(track.id))) {
            // The queue changed after the next song was queued: play what the queue says instead.
            next(true);
            return;
        }
        TidalClient.Track finished = current();
        markIntent(queue.get(following), "auto");
        if (finished != null) forgetResumePoint(finished);
        cancelResolve();
        index = following;
        playingCached = wasCached;
        cloudRoute = nextCloudRoute;
        buffers.cloud = nextCloudRoute != null;
        setPlayingCopy(queue.get(following), track);
        resumePosition = 0;
        error = "";
        netStatus = "";
        clearSourceInfo();
        if (nextStream != null) {
            actualQuality = nextStream.quality;
            sourceFormat = nextStream.format;
            sourceBitDepth = nextStream.bitDepth;
            sourceSampleRate = nextStream.sampleRate;
            sourceBitrate = nextStream.bitrate;
            activeFallbackUri = nextStream.fallbackUri;
            activeFallbackAuth = nextStream.fallbackAuth;
            usedStreamFallback = false;
            if (nextStream.bitDepth > 0 && nextStream.sampleRate > 0) {
                resolution = String.format(java.util.Locale.ROOT, " · %d bit / %.1f kHz",
                        nextStream.bitDepth, nextStream.sampleRate / 1000.0);
            }
        } else {
            activeFallbackUri = null;
            activeFallbackAuth = null;
            usedStreamFallback = false;
        }
        player.setWakeMode((track.isLocal() || wasCached) ? C.WAKE_MODE_LOCAL : C.WAKE_MODE_NETWORK);
        while (player.getCurrentMediaItemIndex() > 0) player.removeMediaItem(0);
        AudioPeq.applyReplayGainForTrack(this, track);
        remember(track);
        // A gapless transition can keep isPlaying true across the track boundary.
        onSaveOnPlayChanged();
        saveQueue();
        if (track.isLocal()) localBitrate(track, generation);
        changed();
    }

    boolean gapless;

    void setGapless(boolean enabled) {
        gapless = enabled;
        settings.edit().putBoolean("gapless", enabled).apply();
        prepareNext();
    }

    /** Sets playback speed (0.5×–2.0×), auto-locked to 1× whenever USB DAC Bit-Perfect is active. */
    boolean setPlaybackSpeed(float speed) {
        if (player == null) return false;
        if (directOutput != null && directOutput.isActiveOrPending()) {
            if (!PlaybackParameters.DEFAULT.equals(player.getPlaybackParameters())) {
                player.setPlaybackParameters(PlaybackParameters.DEFAULT);
            }
            return false;
        }
        float clamped = Math.max(0.5f, Math.min(2.0f, speed));
        player.setPlaybackParameters(new PlaybackParameters(clamped));
        changed();
        return true;
    }

    void setDirectOutput(boolean enabled) {
        if (directOutput == null) return;
        directOutput.setEnabled(enabled);
        AudioPeq.applyCurrent(this);
        if (player != null) {
            if (enabled && directOutput.isBypassingDsp()) {
                if (player.getVolume() != 1f) player.setVolume(1f);
                if (!PlaybackParameters.DEFAULT.equals(player.getPlaybackParameters())) {
                    player.setPlaybackParameters(PlaybackParameters.DEFAULT);
                }
            }
            player.setPreferredAudioDevice(directOutput.resolvePreferredAudioDevice());
            rebindAudioTrackForDirectOutput();
        }
        changed();
    }

    void setPreferredOutputDevice(int deviceId) {
        if (directOutput == null) return;
        boolean wasActive = directOutput.isActiveOrPending();
        directOutput.selectOutputDevice(deviceId);
        AudioPeq.applyCurrent(this);
        if (player != null) {
            player.setPreferredAudioDevice(directOutput.resolvePreferredAudioDevice());
            // Re-open AudioTrack when entering or leaving USB Bit-Perfect so mixer attributes apply immediately.
            if (directOutput.isEnabled() && (wasActive || directOutput.isActiveOrPending())) {
                rebindAudioTrackForDirectOutput();
            }
        }
        changed();
    }

    private void onDirectOutputTopologyChanged() {
        AudioPeq.applyCurrent(this);
        if (player != null && directOutput != null) {
            if (directOutput.isBypassingDsp()) {
                if (player.getVolume() != 1f) player.setVolume(1f);
                if (!PlaybackParameters.DEFAULT.equals(player.getPlaybackParameters())) {
                    player.setPlaybackParameters(PlaybackParameters.DEFAULT);
                }
            }
            player.setPreferredAudioDevice(directOutput.resolvePreferredAudioDevice());
            if (directOutput.isEnabled()) {
                rebindAudioTrackForDirectOutput();
            }
        }
        changed();
    }

    /** UI &amp; DSP refresh only when a format negotiates or initializes (NO AudioTrack stop/prepare stutter!). */
    private void onDirectOutputFormatNegotiated() {
        AudioPeq.applyCurrent(this);
        if (player != null && directOutput != null && directOutput.isActiveOrPending()) {
            if (player.getVolume() != 1f) player.setVolume(1f);
            if (!PlaybackParameters.DEFAULT.equals(player.getPlaybackParameters())) {
                player.setPlaybackParameters(PlaybackParameters.DEFAULT);
            }
        }
        changed();
    }

    /** Re-opens ExoPlayer's AudioTrack at the current position so Bit-Perfect mixer attributes take effect immediately. */
    private void rebindAudioTrackForDirectOutput() {
        if (player == null || loading || current() == null) return;
        int state = player.getPlaybackState();
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return;
        if (!player.isCurrentMediaItemSeekable()) return;
        Format curFmt = playingAudioFormat();
        if (curFmt != null && directOutput != null) {
            directOutput.prepareForFormat(curFmt);
        }
        long pos = Math.max(0L, player.getCurrentPosition());
        boolean wasPlaying = player.getPlayWhenReady();
        player.stop();
        player.prepare();
        if (pos > 0) player.seekTo(pos);
        player.setPlayWhenReady(wasPlaying);
    }

    // ───────────── sleep timer ─────────────

    static final int SLEEP_OFF = 0, SLEEP_TIME = 1, SLEEP_TRACK = 2, SLEEP_ALBUM = 3;
    private static final long SLEEP_FADE_MS = 30_000, SLEEP_FADE_END_MS = 10_000;
    int sleepMode = SLEEP_OFF;
    /** {@link android.os.SystemClock#elapsedRealtime} when a timed sleep stops playback. */
    long sleepAt;
    private final Runnable sleepTick = new Runnable() {
        @Override public void run() {
            if (sleepMode == SLEEP_OFF) return;
            boolean bitPerfect = directOutput != null && directOutput.isActiveOrPending();
            float volume = 1f;
            if (sleepMode == SLEEP_TIME) {
                long left = sleepAt - android.os.SystemClock.elapsedRealtime();
                if (left <= 0) {
                    finishSleep(-2);
                    return;
                }
                if (!bitPerfect && left < SLEEP_FADE_MS) volume = left / (float) SLEEP_FADE_MS;
            } else if (sleepStopsBefore(nextIndex()) && !loading && player.getDuration() > 0) {
                long left = player.getDuration() - player.getCurrentPosition();
                if (!bitPerfect && left < SLEEP_FADE_END_MS) volume = Math.max(0f, left / (float) SLEEP_FADE_END_MS);
            }
            if (!bitPerfect && player.getVolume() != volume) player.setVolume(volume);
            main.postDelayed(this, 500);
        }
    };

    /** Stop after {@code minutes}, fading out over the last 30 seconds. */
    void sleepIn(int minutes) {
        sleepAt = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L;
        startSleep(SLEEP_TIME);
    }

    /** Stop when this song ({@link #SLEEP_TRACK}) or this album ({@link #SLEEP_ALBUM}) ends. */
    void sleepAfter(int mode) {
        startSleep(mode);
    }

    private void startSleep(int mode) {
        sleepMode = mode;
        main.removeCallbacks(sleepTick);
        main.post(sleepTick);
        prepareNext();
        changed();
    }

    void cancelSleep() {
        sleepMode = SLEEP_OFF;
        main.removeCallbacks(sleepTick);
        player.setVolume(1f);
        prepareNext();
        changed();
    }

    /** Whether the sleep timer stops playback before the song at {@code following} (-1: none). */
    boolean sleepStopsBefore(int following) {
        if (sleepMode == SLEEP_TRACK) return true;
        if (sleepMode != SLEEP_ALBUM) return false;
        TidalClient.Track track = current();
        return following < 0 || following == index || track == null || !sameAlbum(track, queue.get(following));
    }

    static boolean sameAlbum(TidalClient.Track a, TidalClient.Track b) {
        if (a.albumId != 0 && b.albumId != 0) return a.albumId == b.albumId;
        return !a.album.isEmpty() && a.album.equals(b.album);
    }

    /**
     * The timer is up: pause (-2, mid-song), or at the end of a song move to {@code following}
     * without playing it when it is a local file, so play continues from there next time.
     */
    private void finishSleep(int following) {
        sleepMode = SLEEP_OFF;
        main.removeCallbacks(sleepTick);
        if (following == -2) {
            intendedPlay = false;
            player.pause();
            saveProgress();
        } else if (following >= 0 && following != index && queue.get(following).isLocal()) {
            playAt(following, 0, false);
        } else {
            player.pause();
        }
        player.setVolume(1f);
        if (notice != null) notice.accept("睡眠定时已到，播放已停止");
        prepareNext();
        changed();
    }

    /** "23 分钟后停止", "本曲结束后停止", or "" when off. */
    String sleepLabel() {
        switch (sleepMode) {
            case SLEEP_TIME:
                long left = Math.max(0, sleepAt - android.os.SystemClock.elapsedRealtime());
                long minutes = (left + 59_999) / 60_000;
                return minutes + " 分钟后停止";
            case SLEEP_TRACK: return "本曲结束后停止";
            case SLEEP_ALBUM: return "本专辑结束后停止";
            default: return "";
        }
    }

    // ───────────── resume long songs ─────────────

    /** Songs at least this long remember where they were left off. */
    static final long LONG_TRACK_MS = 10 * 60_000;
    private final String RESUME = ServerProfiles.key("resume_points");
    private static final int MAX_RESUME = 200;
    boolean resumeLong;
    private JSONObject resumePoints;

    void setResumeLong(boolean enabled) {
        resumeLong = enabled;
        settings.edit().putBoolean("resume_long", enabled).apply();
    }

    private JSONObject resumePoints() {
        if (resumePoints == null) {
            try {
                resumePoints = new JSONObject(settings.getString(RESUME, "{}"));
            } catch (org.json.JSONException broken) {
                resumePoints = new JSONObject();
            }
        }
        return resumePoints;
    }

    /** Where a long local song was left off, or 0. */
    long resumePoint(TidalClient.Track track) {
        if (!resumeLong || track == null || !track.isLocal()) return 0;
        JSONObject point = resumePoints().optJSONObject(Long.toString(track.id));
        return point == null ? 0 : point.optLong("p");
    }

    /** Remember a long song's position; near its start or end there is nothing to resume. */
    private void saveResumePoint(TidalClient.Track track, long position, long duration) {
        if (!resumeLong || track == null || !track.isLocal() || duration < LONG_TRACK_MS) return;
        JSONObject points = resumePoints();
        String key = Long.toString(track.id);
        try {
            if (position < 30_000 || duration - position < 30_000) {
                if (points.remove(key) == null) return;
            } else {
                points.put(key, new JSONObject().put("p", position).put("t", System.currentTimeMillis()));
                if (points.length() > MAX_RESUME) {
                    String oldest = null;
                    long when = Long.MAX_VALUE;
                    for (java.util.Iterator<String> keys = points.keys(); keys.hasNext(); ) {
                        String name = keys.next();
                        long saved = points.optJSONObject(name) == null ? 0 : points.optJSONObject(name).optLong("t");
                        if (saved < when) {
                            when = saved;
                            oldest = name;
                        }
                    }
                    if (oldest != null) points.remove(oldest);
                }
            }
        } catch (org.json.JSONException ignored) {
            return;
        }
        settings.edit().putString(RESUME, points.toString()).apply();
    }

    private void forgetResumePoint(TidalClient.Track track) {
        if (track == null || resumePoints().remove(Long.toString(track.id)) == null) return;
        settings.edit().putString(RESUME, resumePoints().toString()).apply();
    }

    void next() { next(false); }

    private void next(boolean continuous) {
        if (PureLocal.on(this)) {
            stepOffline(1, false);
            return;
        }
        int following = nextIndex();
        if (following >= 0) {
            if (!continuous) markExplicitSkip(queue.get(following));
            markIntent(queue.get(following), "auto");
            playAt(following, 0, true);
        } else if (adjacentNext() >= 0) {
            netStatus = "离线 · 队列中没有可播放的下一首";
            changed();
        }
    }

    void previous() {
        if (!loading && player.getCurrentPosition() > 3000) {
            markReplay();
            player.seekTo(0);
        } else if (PureLocal.on(this)) stepOffline(-1, false);
        else if (index > 0) playChosen(index - 1);
    }

    private void stepOffline(int direction, boolean naturalEnd) {
        int following = index < 0 && direction < 0 ? -1 : index + direction;
        boolean wrap = repeat == Player.REPEAT_MODE_ALL;
        if (wrap && !queue.isEmpty()) following = Math.floorMod(following, queue.size());
        if (following < 0 || following >= queue.size()) {
            if (naturalEnd && sleepStopsBefore(-1)) finishSleep(-1);
            return;
        }
        selectOffline(null, following, direction, wrap, 0, true, naturalEnd);
    }

    void toggle() {
        playbackIntent(loading ? !intendedPlay : !player.getPlayWhenReady()
                || player.getMediaItemCount() == 0 || player.getPlaybackState() == Player.STATE_ENDED
                || player.getPlayerError() != null);
    }

    void pauseForTransfer() {
        radio.yieldToQueue();
        playbackIntent(false);
    }

    boolean playbackRequested() {
        if (loading || cloudRetryTask != null) return intendedPlay;
        return player != null && player.getPlayWhenReady() && player.getMediaItemCount() > 0
                && player.getPlaybackState() != Player.STATE_ENDED && player.getPlayerError() == null;
    }

    private boolean localMediaLoaded() {
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || item.localConfiguration == null) return false;
        String scheme = item.localConfiguration.uri.getScheme();
        return "content".equals(scheme) || "file".equals(scheme);
    }

    /** Stop both loading and buffering, keeping the logical item and its last playback position. */
    private void discardStream() {
        saveProgress();
        long position = resumePosition;
        cancelResolve();
        loading = false;
        intendedPlay = false;
        player.pause();
        player.stop();
        player.clearMediaItems();
        clearSourceInfo();
        resumePosition = position;
        playingCached = false;
        saveQueue();
    }

    private void playbackIntent(boolean play) {
        if (PureLocal.on(this) && player.getMediaItemCount() > 0 && !localMediaLoaded()) discardStream();
        if (cloudRetryTask != null) {
            intendedPlay = play;
            main.removeCallbacks(cloudRetryTask);
            if (play) {
                scheduleRetry(0);
                netStatus = "正在恢复播放…";
            } else {
                player.pause();
                netStatus = "已暂停 · " + UiKit.formatTime(resumePosition);
            }
            changed();
            return;
        }
        if (loading) {
            intendedPlay = play;
            if (!play) player.pause();
            changed();
        } else if (!play) {
            intendedPlay = false;
            player.pause();
        } else if (index < 0 && !queue.isEmpty() && PureLocal.on(this)) {
            selectOffline(null, 0, 1, false, 0, true, false);
        } else if (player.getMediaItemCount() == 0 || player.getPlayerError() != null) {
            playAt(Math.max(0, index), resumePosition, true);
        } else if (player.getPlaybackState() == Player.STATE_ENDED) {
            markReplay();
            player.seekTo(0);
            player.play();
        } else {
            player.play();
        }
    }

    private TidalClient cloudTidal;
    private String cloudTidalKey = "";
    private Uri activeFallbackUri;
    private String activeFallbackAuth;
    private boolean usedStreamFallback;

    /** Active TIDAL client for local playback, browsing and downloads: local login first, then cloud-shared. */
    TidalClient tidal() {
        if (client != null) return client;
        if (!MediaServerClient.isCloudTidalReady(this)) {
            cloudTidal = null;
            cloudTidalKey = "";
            return null;
        }
        String origin = MediaServerClient.origin(this);
        String user = MediaServerClient.username(this);
        boolean hiRes = MediaServerClient.cloudTidalHiRes(this);
        String key = origin + "|" + user + "|" + hiRes;
        if (cloudTidal == null || !key.equals(cloudTidalKey)) {
            final android.content.Context appCtx = getApplicationContext();
            cloudTidal = TidalClient.cloud(
                    (method, path, form) -> {
                        MediaServerClient.CloudTidalReply rep = MediaServerClient.cloudTidalProxy(appCtx, method, path, form);
                        if (rep.status == 401) throw new TidalClient.HttpError(401, "云端 TIDAL 会话已失效，请在云端重新登录");
                        if (rep.status == 404) throw new TidalClient.HttpError(404, "当前地区或曲目暂无此内容");
                        if (rep.status == 403) throw new TidalClient.HttpError(403, "当前云端 TIDAL 账号无权访问此内容");
                        if (rep.status < 200 || rep.status >= 300) throw new TidalClient.HttpError(rep.status, "TIDAL HTTP " + rep.status);
                        return rep.body;
                    },
                    hiRes,
                    origin + ":" + user,
                    new TidalClient.Fallback() {
                        @Override public Uri uri(long trackId, String q, boolean download) {
                            return MediaServerClient.cloudOnlineStreamUri(appCtx, trackId,
                                    MediaServerClient.qTierForTidalQuality(q), download);
                        }
                        @Override public String auth() {
                            return MediaServerClient.cloudAuthHeader(appCtx);
                        }
                    });
            cloudTidalKey = key;
        }
        return cloudTidal;
    }

    NeteaseClient netease() {
        return new NeteaseClient(this);
    }

    QobuzClient qobuz() {
        return new QobuzClient(this);
    }

    private java.util.concurrent.Callable<TidalClient.Stream> streamLookup(TidalClient.Track track, String tidalQuality) {
        if (track.isNetease()) {
            NeteaseClient api = netease();
            String level = neteaseLevel;
            return () -> api.audio(track.id, level).stream;
        }
        if (track.isQobuz()) {
            QobuzClient api = qobuz();
            int format = QobuzClient.formatFor(quality);
            return () -> api.audio(track.id, format).stream;
        }
        TidalClient api = tidal();
        if (api == null) return () -> { throw new IOException("请先登录 TIDAL"); };
        return () -> api.stream(track.id, tidalQuality);
    }

    private String streamKey(int at, TidalClient.Track track) {
        String source;
        if (track.isLocal() || track.isSmb() || track.isWebdav()) return null;
        if (track.isNetease()) source = "netease:" + netease().catalogueAccount() + ":" + neteaseLevel;
        else if (track.isQobuz()) source = "qobuz:" + qobuz().catalogueAccount() + ":" + quality;
        else {
            TidalClient t = tidal();
            if (t == null) return null;
            source = "tidal:" + t.catalogueAccount("") + ":" + t.hasHiResSession() + ":" + quality;
        }
        return source + ":" + queueRevision + ":" + at + ":" + track.id;
    }

    void clearUpcomingStream() {
        main.removeCallbacks(checkUpcomingStream);
        upcomingStream.clear();
    }

    /** Resolve an upcoming stream near the end of a playing song and queue progressive tracks gaplessly. */
    private void prepareUpcomingStream() {
        main.removeCallbacks(checkUpcomingStream);
        int following = adjacentNext();
        if (player == null || prefetchWorker.isShutdown() || loading || !player.isPlaying()
                || index < 0 || PureLocal.on(this) || following < 0 || following == index || repeat == Player.REPEAT_MODE_ONE
                || sleepStopsBefore(following) || player.getDuration() <= 0) {
            upcomingStream.clear();
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        long delay = UpcomingStream.delayUntilLookup(player.getDuration(), player.getCurrentPosition(),
                player.getPlaybackParameters().speed, sleepMode == SLEEP_TIME ? sleepAt - now : Long.MAX_VALUE);
        if (delay != 0) {
            upcomingStream.clear();
            if (delay > 0) main.postDelayed(checkUpcomingStream, delay);
            return;
        }
        TidalClient.Track next = queue.get(following);
        if (isCloud(next)) {
            upcomingStream.clear();
            if (gapless && preparedIndex < 0 && resumePoint(next) == 0) {
                prepareCloudOnlineAsync(nextGeneration, following, next);
            }
            return;
        }
        String key = streamKey(following, next);
        if (key == null) {
            upcomingStream.clear();
            return;
        }
        final int ver = nextGeneration;
        final java.util.concurrent.Callable<TidalClient.Stream> lookup = streamLookup(next, QUALITIES[quality]);
        upcomingStream.prepare(key, now, prefetchWorker, () -> {
            TidalClient.Stream resolved = lookup.call();
            if (resolved != null && resolved.dash == null && resolved.uri != null && gapless) {
                main.post(() -> prepareOnlineProgressive(ver, following, next, resolved));
            }
            return resolved;
        });
    }

    void playChosen(int at) {
        if (at < 0 || at >= queue.size()) return;
        markExplicitSkip(queue.get(at));
        markIntent(queue.get(at), "manual");
        playAt(at, 0, true);
    }

    void playAt(int at, long requestedPosition, boolean autoPlay) {
        if (at < 0 || at >= queue.size()) return;
        if (PureLocal.on(this)) {
            selectOffline(null, at, 0, false, requestedPosition, autoPlay, false);
        } else {
            playResolved(at, queue.get(at), requestedPosition, autoPlay);
        }
    }

    /** Resolve readable downloaded copies on a worker, using the original queue order and identity. */
    private Future<?> resolveOffline(List<TidalClient.Track> tracks, int start, int step, boolean wrap,
            java.util.function.BiConsumer<Integer, TidalClient.Track> done) {
        return network.submit(() -> {
            TidalClient.Track[] file = {null};
            int found = OfflineQueue.find(tracks.size(), start, step, wrap, at -> {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                TidalClient.Track song = tracks.get(at);
                try {
                    DownloadTasks downloads = DownloadTasks.get(this);
                    if (song.isLocal()) file[0] = downloads.openable(song.localUri) ? song : null;
                    else if (isCloud(song)) {
                        java.io.File cached = CloudOfflineCache.cachedAudioFile(this, song);
                        file[0] = cached != null && cached.canRead() ? song : null;
                    } else {
                        TidalClient.Track copy = downloads.playableCopy(song);
                        file[0] = copy == null ? null : localLibrary.latest(copy);
                    }
                } catch (RuntimeException unavailable) {
                    // A document provider may disappear between listing and opening a saved file.
                    file[0] = null;
                }
                return file[0] != null;
            });
            main.post(() -> done.accept(found, file[0]));
        });
    }

    private void selectOffline(List<TidalClient.Track> replacement, int start, int step, boolean wrap,
            long position, boolean play, boolean naturalEnd) {
        List<TidalClient.Track> tracks = replacement == null ? queue : replacement;
        cancelResolve();
        int version = generation;
        long revision = queueRevision;
        selectingOffline = true;
        loading = true;
        intendedPlay = play;
        clearPrepared();
        if (!play) player.pause();
        changed();
        request = resolveOffline(new ArrayList<>(tracks), start, step, wrap, (found, file) -> {
            if (version != generation) return;
            selectingOffline = false;
            loading = false;
            boolean shouldPlay = intendedPlay;
            if (revision == queueRevision && file != null) {
                finishSelection(replacement, found, file, found == start ? position : 0, shouldPlay, naturalEnd);
                return;
            }
            intendedPlay = player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED
                    && player.getMediaItemCount() > 0;
            if (revision == queueRevision) {
                if (naturalEnd && sleepStopsBefore(-1)) finishSleep(-1);
                error = step == 0 ? "此歌曲没有可播放的本机文件" : "没有找到可播放的本机歌曲";
            }
            prepareNext();
            changed();
        });
    }

    private void finishSelection(List<TidalClient.Track> replacement, int at, TidalClient.Track file,
            long position, boolean play, boolean naturalEnd) {
        if (naturalEnd && sleepStopsBefore(at)) {
            finishSleep(-1);
            if (at == index) return;
            play = false;
        }
        if (replacement != null) installQueue(replacement);
        playResolved(at, file, position, play);
    }

    private void setPlayingCopy(TidalClient.Track song, TidalClient.Track file) {
        playingCopy = file == song ? null : file;
        copyOf = playingCopy == null ? null : song;
    }

    private void playResolved(int at, TidalClient.Track track, long requestedPosition, boolean autoPlay) {
        if (track.needsTidal() && tidal() == null) {
            error = "此曲目需要登录 TIDAL";
            changed();
            return;
        }
        TidalClient.Track leaving = current();
        MediaItem playing = player.getCurrentMediaItem();
        if (leaving != null && leaving != track && playing != null && !loading
                && playing.mediaId.equals(Long.toString(leaving.id))) {
            saveResumePoint(leaving, player.getCurrentPosition(), player.getDuration());
        }
        long resume = !retrying && requestedPosition == 0 ? resumePoint(track) : 0;
        if (!retrying) offeredForDownload = null;
        final long position = resume > 0 ? resume : requestedPosition;
        if (resume > 0 && notice != null) {
            notice.accept("从上次停下的 " + UiKit.formatTime(resume) + " 继续播放 · 点“上一首”从头开始");
        }
        String streamKey = streamKey(at, track);
        long expiresAt = upcomingStream.expiresAt();
        TidalClient.Stream prepared = qualityOverride == null && !retrying && streamKey != null
                ? upcomingStream.take(streamKey, android.os.SystemClock.elapsedRealtime()) : null;
        cancelResolve();
        activeFallbackUri = null;
        activeFallbackAuth = null;
        usedStreamFallback = false;
        loading = true;
        int version = generation;
        index = at;
        setPlayingCopy(queue.get(at), track);
        resumePosition = position;
        saveQueue();
        clearSourceInfo();
        outputConfig = null;
        String selected = qualityOverride != null ? qualityOverride : QUALITIES[quality];
        qualityOverride = null;
        if (retrying) retrying = false;
        else {
            retriesLeft = 1;
            cloudRetries = 0;
            renewCloud = false;
            netStatus = "";
        }
        cloudRoute = null;
        buffers.cloud = false;
        playingCached = false;
        error = "";
        intendedPlay = autoPlay;
        AudioPeq.applyReplayGainForTrack(this, track);
        player.pause();
        changed();
        // Files on this device need no network: no Wi-Fi lock, so the radio can sleep.
        player.setWakeMode(track.isLocal() ? C.WAKE_MODE_LOCAL : C.WAKE_MODE_NETWORK);
        if (track.isLocal()) {
            player.setMediaItem(mediaItem(track).setUri(track.localUri).build(), position);
            loading = false;
            player.setPlayWhenReady(intendedPlay);
            player.prepare();
            localBitrate(track, version);
            prepareNext();
            changed();
            return;
        }
        if (track.isWebdav()) {
            if (MediaServerClient.isMediaServerStreamUrl(this, track.webdavUrl)) {
                boolean renew = renewCloud;
                request = network.submit(() -> {
                    java.io.File offlineFile = CloudOfflineCache.cachedAudioFile(this, track);
                    if (offlineFile != null) {
                        try {
                            OfflineAudio.check(offlineFile);
                        } catch (java.io.IOException invalid) {
                            main.post(() -> {
                                if (version != generation) return;
                                loading = false;
                                player.stop();
                                player.clearMediaItems();
                                error = "离线文件无法读取，请移除后重新下载 · " + invalid.getMessage();
                                changed();
                            });
                            return;
                        }
                        main.post(() -> {
                            if (version != generation) return;
                            playingCached = true;
                            netStatus = "";
                            player.setWakeMode(C.WAKE_MODE_LOCAL);
                            player.setMediaItem(mediaItem(track).setUri(Uri.fromFile(offlineFile)).build(), position);
                            loading = false;
                            player.setPlayWhenReady(intendedPlay);
                            player.prepare();
                            prepareNext();
                            changed();
                        });
                        return;
                    }
                    if (PureLocal.on(this)) {
                        main.post(() -> {
                            if (version != generation) return;
                            loading = false;
                            error = "离线文件不可用，请检查存储位置";
                            changed();
                        });
                        return;
                    }
                    try {
                        String url = renew ? Uri.parse(track.webdavUrl).buildUpon()
                                .appendQueryParameter("renew", "1").build().toString() : track.webdavUrl;
                        okhttp3.Request audio = MediaServerClient.streamRequest(this, url, false).build();
                        CloudAudioRoute route = new CloudAudioRoute(audio,
                                ServerProfiles.current().audioCache, track.payload.toString());
                        OkHttpDataSource.Factory source = new OkHttpDataSource.Factory(route.client(MediaServerClient.HTTP));
                        main.post(() -> {
                            if (version != generation) return;
                            cloudRoute = route;
                            buffers.cloud = true;
                            renewCloud = false;
                            ProgressiveMediaSource mediaSource = new ProgressiveMediaSource.Factory(source, DsdExtractor.FACTORY)
                                    .setLoadErrorHandlingPolicy(new PlaybackLoadPolicy(route))
                                    .createMediaSource(mediaItem(track).setUri(Uri.parse(audio.url().toString())).build());
                            loading = false;
                            player.setPlayWhenReady(intendedPlay);
                            player.setMediaSource(mediaSource, position);
                            player.prepare();
                            prepareNext();
                            changed();
                        });
                    } catch (Exception problem) {
                        main.post(() -> {
                            if (version != generation) return;
                            // Transport errors now arrive through onPlayerError.
                            loading = false;
                            player.stop();
                            player.clearMediaItems();
                            error = "云媒体流不可用 · " + (problem.getMessage() != null ? problem.getMessage() : "请检查网络或重新登录");
                            changed();
                        });
                    }
                });
                return;
            }
            String streamUrl = MediaServerClient.resolveStreamUrl(this, track.webdavUrl);
            DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true);
            String lowerUrl = streamUrl.toLowerCase(java.util.Locale.ROOT);
            if (lowerUrl.contains(":5244") || lowerUrl.contains("/baidu/")) {
                httpFactory.setUserAgent("pan.baidu.com");
            }
            if (track.webdavAuth != null && !track.webdavAuth.isEmpty()) {
                httpFactory.setDefaultRequestProperties(Collections.singletonMap("Authorization", track.webdavAuth));
            }
            ProgressiveMediaSource mediaSource = new ProgressiveMediaSource.Factory(httpFactory, DsdExtractor.FACTORY)
                    .createMediaSource(mediaItem(track).setUri(Uri.parse(streamUrl)).build());
            loading = false;
            player.setPlayWhenReady(intendedPlay);
            player.setMediaSource(mediaSource, position);
            player.prepare();
            changed();
            return;
        }
        if (track.isSmb()) {
            SmbClient.Server smbServer = SmbClient.findServer(this, track.smbServerId);
            if (smbServer == null) {
                for (SmbClient.Server s : SmbClient.loadServers(this)) {
                    if (track.smbUrl.startsWith(s.rootUrl()) || (!s.host.isEmpty() && track.smbUrl.contains(s.host))) {
                        smbServer = s;
                        break;
                    }
                }
            }
            if (smbServer != null) {
                SmbDataSource.Factory smbFactory = new SmbDataSource.Factory(smbServer.createContext());
                ProgressiveMediaSource mediaSource = new ProgressiveMediaSource.Factory(smbFactory, DsdExtractor.FACTORY)
                        .createMediaSource(mediaItem(track).setUri(Uri.parse(track.smbUrl)).build());
                loading = false;
                player.setPlayWhenReady(intendedPlay);
                player.setMediaSource(mediaSource, position);
                player.prepare();
                changed();
            } else {
                error = "未找到对应的 SMB 服务器配置";
                loading = false;
                changed();
            }
            return;
        }
        java.util.concurrent.Callable<TidalClient.Stream> resolve = streamLookup(track, selected);
        request = network.submit(() -> {
            try {
                TidalClient.Stream stream = prepared != null ? prepared : resolve.call();
                DashManifest dash = stream.dash == null ? null : new DashManifestParser().parse(
                        Uri.EMPTY, new ByteArrayInputStream(stream.dash));
                if (dash != null && dash.dynamic) throw new IOException("暂不支持动态 DASH 清单");
                main.post(() -> {
                    if (version != generation || PureLocal.on(this)) return;
                    if (prepared != null && (android.os.SystemClock.elapsedRealtime() >= expiresAt
                            || !streamKey.equals(streamKey(index, track)))) {
                        playAt(index, position, intendedPlay);
                        return;
                    }
                    usingUpcomingStream = prepared != null;
                    activeFallbackUri = stream.fallbackUri;
                    activeFallbackAuth = stream.fallbackAuth;
                    usedStreamFallback = false;
                    MediaItem.Builder item = mediaItem(track);
                    if (stream.fallbackUri != null) {
                        // Direct CDN first with brisk connect timeout so blocked networks fall back quickly.
                        DefaultHttpDataSource.Factory directFactory = new DefaultHttpDataSource.Factory()
                                .setAllowCrossProtocolRedirects(true)
                                .setConnectTimeoutMs(6_000)
                                .setReadTimeoutMs(12_000);
                        if (dash == null) {
                            player.setMediaSource(new ProgressiveMediaSource.Factory(directFactory, DsdExtractor.FACTORY)
                                    .createMediaSource(item.setUri(stream.uri).build()), position);
                        } else {
                            player.setMediaSource(new DashMediaSource.Factory(directFactory)
                                    .createMediaSource(dash, item.setUri(Uri.EMPTY).build()), position);
                        }
                    } else if (dash == null) {
                        player.setMediaItem(item.setUri(stream.uri).build(), position);
                    } else {
                        player.setMediaSource(new DashMediaSource.Factory(new DefaultHttpDataSource.Factory())
                                .createMediaSource(dash, item.setUri(Uri.EMPTY).build()), position);
                    }
                    actualQuality = stream.quality;
                    sourceFormat = stream.format;
                    sourceBitDepth = stream.bitDepth;
                    sourceSampleRate = stream.sampleRate;
                    sourceBitrate = stream.bitrate;
                    error = "";
                    if (stream.bitDepth > 0 && stream.sampleRate > 0) {
                        resolution = String.format(java.util.Locale.ROOT, " · %d bit / %.1f kHz",
                                stream.bitDepth, stream.sampleRate / 1000.0);
                    }
                    loading = false;
                    player.setPlayWhenReady(intendedPlay);
                    player.prepare();
                    changed();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (version != generation) return;
                    if (prepared != null) {
                        playAt(index, position, intendedPlay);
                        return;
                    }
                    loading = false;
                    player.stop();
                    player.clearMediaItems();
                    error = "音频流不可用 · " + (problem instanceof IOException
                            ? problem.getMessage() : "响应格式无效");
                    changed();
                });
            }
        });
    }

    private boolean hasCurrentAudio(TidalClient.Track track) {
        if (track == null || player == null || loading || selectingOffline) return false;
        MediaItem item = player.getCurrentMediaItem();
        return item != null && item.mediaId.equals(Long.toString(track.id));
    }

    /** During an adaptive switch multiple tracks may be selected; only the renderer knows which is live. */
    Format playingAudioFormat() {
        if (!hasCurrentAudio(current())) return null;
        Format renderer = player.getAudioFormat();
        Format selected = null;
        int count = 0;
        for (androidx.media3.common.Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                selected = group.getTrackFormat(i);
                if (selected.equals(renderer)) return renderer;
                count++;
            }
        }
        return count == 1 ? selected : null;
    }

    /** The same source facts are shown locally and sent to the remote player. */
    AudioSpec playingAudioSpec() {
        TidalClient.Track track = current();
        if (!hasCurrentAudio(track)) return AudioSpec.playing(track, "", "", 0, 0, 0);
        Format input = playingAudioFormat();
        String codec = AudioSpec.streamFormat(input == null ? "" : input.sampleMimeType,
                input == null ? "" : input.codecs, sourceFormat);
        int rate = input != null && input.sampleRate > 0 ? input.sampleRate : sourceSampleRate;
        int depth = sourceBitDepth > 0 ? sourceBitDepth : sourceDepth(input);
        int bitrate = input != null && input.bitrate > 0 ? input.bitrate : sourceBitrate;
        return AudioSpec.playing(track, codec, actualQuality, depth, rate, bitrate);
    }

    private static int sourceDepth(Format format) {
        if (format == null) return 0;
        if ("audio/raw".equals(format.sampleMimeType)) {
            switch (format.pcmEncoding) {
                case C.ENCODING_PCM_8BIT: return 8;
                case C.ENCODING_PCM_16BIT:
                case C.ENCODING_PCM_16BIT_BIG_ENDIAN: return 16;
                case C.ENCODING_PCM_24BIT:
                case C.ENCODING_PCM_24BIT_BIG_ENDIAN: return 24;
                case C.ENCODING_PCM_FLOAT:
                case C.ENCODING_PCM_32BIT:
                case C.ENCODING_PCM_32BIT_BIG_ENDIAN: return 32;
                default: return 0;
            }
        }
        if ("audio/flac".equals(format.sampleMimeType) && !format.initializationData.isEmpty()) {
            byte[] data = format.initializationData.get(0);
            if (data.length >= 42 && data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C'
                    && (data[4] & 0x7f) == 0) {
                return (((data[20] & 1) << 4) | ((data[21] & 0xf0) >> 4)) + 1;
            }
        }
        return 0;
    }

    /** Read a local file's bitrate for the player page, unless another song started meanwhile. */
    private void localBitrate(TidalClient.Track track, int version) {
        request = network.submit(() -> {
            android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
            try {
                retriever.setDataSource(this, track.localUri);
                int bitrate = Integer.parseInt(retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE));
                main.post(() -> {
                    if (version != generation) return;
                    sourceBitrate = bitrate;
                    changed();
                });
            } catch (Exception ignored) {
                // Some document providers do not report file bitrate.
            } finally {
                try { retriever.release(); } catch (Exception ignored) {}
            }
        });
    }

    private static MediaItem.Builder mediaItem(TidalClient.Track track) {
        return new MediaItem.Builder().setMediaId(Long.toString(track.id))
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                        .setAlbumTitle(track.album)
                        .setArtworkUri(ArtworkLoader.sessionArtworkUri(track)).build());
    }

    private void remember(TidalClient.Track track) {
        if (!history.isEmpty() && history.get(0).id == track.id) return;
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).id == track.id) {
                history.remove(i);
                break;
            }
        }
        history.add(0, track);
        AudioPeq.onTrackChanged(this, track);
        if (history.size() > 50) history.remove(history.size() - 1);
        saveHistory();
    }

    private void saveHistory() {
        JSONArray saved = new JSONArray();
        for (TidalClient.Track item : history) saved.put(item.payload);
        settings.edit().putString(ServerProfiles.key("history"), saved.toString()).apply();
    }

    private void restoreStateAsync() {
        final long savedRev = settings.getLong(ServerProfiles.key("queueRevision"), 1L);
        queueRevision = savedRev;
        lastSavedQueueRevision = savedRev;
        final ServerProfiles.Profile owner = ServerProfiles.current();
        final java.io.File queueFile = new java.io.File(getFilesDir(), ServerProfiles.key("playback_queue") + ".json");
        final String historyKey = ServerProfiles.key("history");
        final String legacyQueueKey = ServerProfiles.key("queue");
        final String indexKey = ServerProfiles.key("queueIndex");
        final String posKey = ServerProfiles.key("position");
        ingestWorker.submit(owner.wrap(() -> {
            List<TidalClient.Track> restoredHistory = new ArrayList<>();
            List<TidalClient.Track> restoredQueue = new ArrayList<>();
            boolean migratedLegacy = false;
            restoreTracks(historyKey, restoredHistory);
            if (queueFile.isFile()) {
                try (java.io.InputStream in = new java.io.FileInputStream(queueFile)) {
                    String raw = TidalClient.readText(in, 32 * 1024 * 1024);
                    restoredQueue.addAll(decodeQueueJson(raw, this::findLocalTrack));
                } catch (Exception ignored) {
                    restoredQueue.clear();
                }
            } else if (settings.contains(legacyQueueKey)) {
                restoreTracks(legacyQueueKey, restoredQueue);
                migratedLegacy = true;
            }
            int savedIndex = settings.getInt(indexKey, -1);
            int finalIndex = savedIndex >= 0 && savedIndex < restoredQueue.size() ? savedIndex : -1;
            long finalPos = finalIndex < 0 ? 0 : Math.max(0, settings.getLong(posKey, 0));
            final boolean doMigrate = migratedLegacy;
            main.post(() -> {
                if (activeInstance != this || !owner.active()) return;
                if (history.isEmpty() && !restoredHistory.isEmpty()) {
                    history.addAll(restoredHistory);
                }
                if (queue.isEmpty() && queueRevision == savedRev) {
                    queue.addAll(restoredQueue);
                    index = finalIndex;
                    resumePosition = finalPos;
                    lastSavedQueueRevision = savedRev;
                    if (doMigrate) {
                        scheduleQueueWrite(new ArrayList<>(queue));
                        settings.edit().remove(legacyQueueKey).apply();
                    }
                    if (tidal() == null && !PureLocal.on(this)) retainNonTidalState();
                    changed();
                }
                queueRestored = true;
                if (pendingWidgetCommand != null) {
                    String cmd = pendingWidgetCommand;
                    pendingWidgetCommand = null;
                    handleWidgetCommand(cmd);
                }
            });
        }));
    }

    private void restoreTracks(String key, List<TidalClient.Track> target) {
        try {
            JSONArray saved = new JSONArray(settings.getString(key, "[]"));
            for (int i = 0; i < saved.length(); i++) {
                target.add(new TidalClient.Track(saved.getJSONObject(i)));
            }
        } catch (Exception ignored) {
            target.clear();
        }
    }

    private long lastSavedQueueRevision = -1;
    private final Object queueSaveLock = new Object();
    private List<TidalClient.Track> pendingQueueItems;
    private java.util.concurrent.ScheduledFuture<?> pendingQueueFuture;
    private final java.util.concurrent.ScheduledExecutorService queueSaver =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(ServerProfiles.scoped(task), "playback-queue-save");
                thread.setPriority(Thread.MIN_PRIORITY);
                thread.setDaemon(true);
                return thread;
            });

    static String encodeQueueJson(List<TidalClient.Track> items,
            java.util.function.LongFunction<TidalClient.Track> localLookup) {
        JSONArray saved = new JSONArray();
        for (TidalClient.Track track : items) {
            if (track == null) continue;
            if ((track.isLocal() || (track.id < 0 && !track.isWebdav() && !track.isSmb()))
                    && localLookup != null && localLookup.apply(track.id) != null) {
                saved.put(track.id);
            } else {
                saved.put(track.payload);
            }
        }
        return saved.toString();
    }

    static List<TidalClient.Track> decodeQueueJson(String raw,
            java.util.function.LongFunction<TidalClient.Track> localLookup) throws Exception {
        JSONArray saved = new JSONArray(raw);
        List<TidalClient.Track> out = new ArrayList<>(saved.length());
        for (int i = 0; i < saved.length(); i++) {
            JSONObject obj = saved.optJSONObject(i);
            if (obj != null) {
                out.add(new TidalClient.Track(obj));
            } else {
                long id = saved.optLong(i, 0L);
                if (id != 0L && localLookup != null) {
                    TidalClient.Track local = localLookup.apply(id);
                    if (local != null) out.add(local);
                }
            }
        }
        return out;
    }

    private void scheduleQueueWrite(List<TidalClient.Track> snapshot) {
        synchronized (queueSaveLock) {
            pendingQueueItems = snapshot;
            if (pendingQueueFuture != null) pendingQueueFuture.cancel(false);
            pendingQueueFuture = queueSaver.schedule(this::writePendingQueueNow, 250, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private TidalClient.Track findLocalTrack(long id) {
        if (localLibrary != null) {
            try {
                return localLibrary.track(id);
            } catch (IOException ignored) {}
        }
        if (mediaServerLibrary != null) {
            try {
                return mediaServerLibrary.track(id);
            } catch (IOException ignored) {}
        }
        return null;
    }

    private synchronized void writePendingQueueNow() {
        List<TidalClient.Track> snapshot;
        synchronized (queueSaveLock) {
            snapshot = pendingQueueItems;
            pendingQueueItems = null;
            pendingQueueFuture = null;
        }
        if (snapshot == null) return;
        java.io.File target = new java.io.File(getFilesDir(), ServerProfiles.key("playback_queue") + ".json");
        java.io.File tmp = null;
        try {
            String encoded = encodeQueueJson(snapshot, this::findLocalTrack);
            byte[] bytes = encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            tmp = java.io.File.createTempFile("queue-", ".tmp", getFilesDir());
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(bytes);
            }
            tmp.renameTo(target);
        } catch (Exception ignored) {
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
        }
    }

    void prepareServerSwitch() {
        radio.cancelIfRunning();
        playbackIntent(false);
        saveProgress();
        if (relay != null) {
            relay.close();
            relay = null;
        }
        // onDestroy flushes the queue and both libraries once, under the old profile.
    }

    void resumeAfterCancelledSwitch() {
        if (activeInstance == this) startRelay();
    }

    private void flushQueueSave() {
        synchronized (queueSaveLock) {
            if (pendingQueueFuture != null) {
                pendingQueueFuture.cancel(false);
                pendingQueueFuture = null;
            }
        }
        writePendingQueueNow();
        queueSaver.shutdown();
    }

    private void saveQueue() {
        android.content.SharedPreferences.Editor editor = settings.edit()
                .putLong(ServerProfiles.key("queueRevision"), queueRevision)
                .putInt(ServerProfiles.key("queueIndex"), index)
                .putLong(ServerProfiles.key("position"), resumePosition);
        if (settings.contains(ServerProfiles.key("queue"))) editor.remove(ServerProfiles.key("queue"));
        editor.apply();
        if (lastSavedQueueRevision != queueRevision) {
            lastSavedQueueRevision = queueRevision;
            scheduleQueueWrite(new ArrayList<>(queue));
        }
        prepareNext();
    }

    void saveProgress() {
        TidalClient.Track track = current();
        MediaItem item = player.getCurrentMediaItem();
        if (loading || track == null || item == null
                || !item.mediaId.equals(Long.toString(track.id))) return;
        long position = player.getPlaybackState() == Player.STATE_ENDED ? 0 : player.getCurrentPosition();
        if (position > 0) saveResumePoint(track, position, player.getDuration());
        if (position == resumePosition) return;
        resumePosition = position;
        settings.edit().putLong(ServerProfiles.key("position"), position).apply();
        MediaServerClient.pushHandoffQuietly(this);
    }

    long playbackPosition() {
        return loading || player.getMediaItemCount() == 0 ? resumePosition : player.getCurrentPosition();
    }

    private void clearSourceInfo() {
        actualQuality = "";
        sourceFormat = "";
        sourceBitDepth = 0;
        sourceSampleRate = 0;
        sourceBitrate = 0;
        resolution = "";
    }

    private void cancelResolve() {
        cancelAudioPrefetch();
        offlineChecks = 0;
        if (cloudRetryTask != null) {
            main.removeCallbacks(cloudRetryTask);
            cloudRetryTask = null;
            netStatus = "";
        }
        clearUpcomingStream();
        usingUpcomingStream = false;
        generation++;
        selectingOffline = false;
        if (request != null) request.cancel(true);
    }

    void libraryChanged() {
        localRevision++;
        // Songs deleted from the music folders may be downloads: stop marking them downloaded.
        DownloadTasks.get(this).checkFiles();
        changed();
    }

    /** Called after newly downloaded tracks are ingested; skips the full checkFiles() deletion scan. */
    void libraryIngested() {
        localRevision++;
        changed();
    }

    void fileDeleted(long id) {
        filesDeleted(Collections.singleton(id));
    }

    void filesDeleted(java.util.Set<Long> ids) {
        if (activeInstance != this) return;
        if (current() != null && ids.contains(current().id)) {
            cancelResolve();
            loading = false;
            player.stop();
            player.clearMediaItems();
            clearSourceInfo();
            if (playingCopy != null) {
                // The file disappeared; retain its catalogue entry and current position.
                copyOf = playingCopy = null;
                intendedPlay = false;
                error = "本机文件已移除";
            } else {
                index = -1;
                resumePosition = 0;
            }
        }
        boolean queueChanged = false;
        for (int i = queue.size() - 1; i >= 0; i--) {
            if (!ids.contains(queue.get(i).id)) continue;
            queue.remove(i);
            if (i < index) index--;
            queueChanged = true;
        }
        if (queueChanged) {
            queueRevision++;
            saveQueue();
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            if (ids.contains(history.get(i).id)) history.remove(i);
        }
        saveHistory();
        libraryChanged();
    }

    void fileRenamed(long id, TidalClient.Track replacement) {
        if (activeInstance != this) return;
        boolean active = current() != null && current().id == id;
        long position = player.getCurrentPosition();
        boolean playing = player.getPlayWhenReady();
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).id == id) queue.set(i, replacement);
        }
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).id == id) history.set(i, replacement);
        }
        queueRevision++;
        saveHistory();
        saveQueue();
        if (active) playAt(index, position, playing);
        libraryChanged();
    }

    void connectPlayerAccount(JSONObject account) throws Exception {
        String username = account.getString("username");
        String id = account.getString("id");
        String key = account.getString("key");
        if (settings.getBoolean(ServerProfiles.key("session_from_desktop"), false)) signOut();
        if (relay != null) relay.close();
        relay = PureLocal.on(this) ? null : new CentralRelay(this, ServerProfiles.origin(), id, key);
        if (!username.equals(MediaServerClient.username(this))) resetPersonalData();
        settings.edit().putString(ServerProfiles.key("player_account"), username)
                .putString(ServerProfiles.key("relay_origin"), ServerProfiles.origin()).putString(ServerProfiles.key("relay_id"), id)
                .putString(ServerProfiles.key("relay_key"), key).putBoolean(ServerProfiles.key("sync_desktop_session"), true).apply();
        MediaServerClient.onCloudAccountConnected(this, account);
    }

    private void resetPersonalData() {
        radio.cancelIfRunning();
        recommendations = null;
        reportListening(false);
        cloudPlay = null;
        LocalLibrary cloud = mediaServerLibrary;
        if (cloud != null) cloud.setVersionSearch(null);
        if (cloud != null) cloud.whenReady(() ->
                cloud.mergeSyncedProfile(java.util.Collections.emptyList(), java.util.Collections.emptyMap()));
    }

    void disconnectPlayerAccount() {
        resetPersonalData();
        if (relay != null) relay.close();
        relay = null;
        if (settings.getBoolean(ServerProfiles.key("session_from_desktop"), false)) signOut();
        settings.edit().remove(ServerProfiles.key("player_account")).remove(ServerProfiles.key("relay_origin"))
                .remove(ServerProfiles.key("relay_id")).remove(ServerProfiles.key("relay_key")).apply();
        MediaServerClient.onCloudAccountDisconnected(this);
    }

    String remoteLink() {
        return remote == null ? "" : remote.link();
    }

    String remoteAddress() {
        return remote == null ? "" : remote.address();
    }

    String remoteCode() {
        return remote == null ? "" : remote.code();
    }

    boolean remoteRequested() {
        return remoteRequested;
    }

    String remoteIssue() {
        return remoteIssue;
    }

    void setRemoteFiles(boolean enabled) {
        remoteFiles = enabled && localLibrary.hasFolders();
        remoteSettings.edit().putBoolean("files", remoteFiles).commit();
    }

    void setLendTidal(boolean enabled) {
        lendTidal = enabled;
        remoteSettings.edit().putBoolean("lend_login", enabled).commit();
    }

    void setRemoteRoutedLan(boolean enabled) {
        remoteRoutedLan = enabled;
        remoteSettings.edit().putBoolean("routed", enabled).commit();
    }

    void enableRemote() throws IOException {
        remoteRequested = true;
        remoteSettings.edit().putBoolean("enabled", true).commit();
        startRemote();
    }

    private void startRemote() throws IOException {
        main.removeCallbacks(restoreRemote);
        if (!remoteRequested || remote != null || !remoteAllowed()) return;
        try {
            remote = new LanRemote(this, remoteSettings);
            remoteIssue = "";
            remoteRetryMs = 5000;
        } catch (IOException | RuntimeException problem) {
            remoteIssue = problem instanceof java.net.BindException
                    ? "正在等待原遥控端口恢复" : "正在等待 Wi-Fi 或以太网连接";
            main.postDelayed(restoreRemote, remoteRetryMs);
            remoteRetryMs = Math.min(60_000, remoteRetryMs * 2);
            changed();
            if (problem instanceof IOException) throw (IOException) problem;
            throw new IOException(remoteIssue, problem);
        }
        changed();
    }

    void refreshRemoteCode() throws IOException {
        closeRemote();
        LanRemote.refreshCredentials(remoteSettings);
        startRemote();
    }

    void disconnectRemote(LanRemote active) {
        if (remote != active) return;
        closeRemote();
        remoteIssue = "正在恢复局域网遥控";
        changed();
        if (remoteRequested) main.post(restoreRemote);
    }

    void disableRemote() {
        remoteRequested = false;
        remoteSettings.edit().putBoolean("enabled", false).commit();
        closeRemote();
        remoteIssue = "";
        changed();
    }

    private void closeRemote() {
        main.removeCallbacks(restoreRemote);
        if (remote != null) remote.close();
        remote = null;
        if (remoteLoginPending) clearRemoteAuthorization();
    }

    DeviceLogin tidalDevice() { return remoteLoginDevice; }

    void configureRemoteLogin(DeviceLogin device) {
        clearRemoteAuthorization();
        if (!device.clientId.isEmpty()) remoteLoginDevice = device;
    }

    void showRemoteAuthorization(DeviceLogin.Challenge challenge) {
        remoteChallenge = challenge;
    }

    void clearRemoteAuthorization() {
        loginRevision++;
        if (remoteLoginRequest != null) remoteLoginRequest.cancel(true);
        remoteLoginRequest = null;
        remoteLoginPending = false;
        remoteChallenge = null;
        remoteLoginError = "";
    }

    private void beginRemoteLogin() throws IOException {
        if (remoteLoginPending || remoteChallenge != null) return;
        DeviceLogin device = remoteLoginDevice == null ? DeviceLogin.brokered() : remoteLoginDevice;
        long revision = ++loginRevision;
        remoteLoginPending = true;
        remoteLoginError = "";
        remoteLoginRequest = authWorker.submit(() -> {
            try {
                DeviceLogin.Challenge challenge = device.start();
                main.post(() -> {
                    if (revision == loginRevision) remoteChallenge = challenge;
                });
                TidalClient.Session account = device.await(challenge);
                String saved = account.toJson();
                main.post(() -> {
                    if (revision != loginRevision) return;
                    clearRemoteAuthorization();
                    changeAccount(account, saved);
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (revision != loginRevision) return;
                    clearRemoteAuthorization();
                    remoteLoginError = problem instanceof IOException ? problem.getMessage() : "TIDAL 授权失败";
                });
            }
        });
    }

    static JSONObject remoteTrack(TidalClient.Track track) throws org.json.JSONException {
        Uri cover = TidalClient.artwork(track.cover, 640);
        String coverUrl = cover == null ? "" : cover.toString();
        if (coverUrl.isEmpty() && track.isLocal()) {
            coverUrl = "/api/artwork/" + track.id;
        }
        int trackNumber = track.payload.optInt("trackNumber", 0);
        if (trackNumber == 0) {
            String raw = track.payload.optString("track_number").split("/", 2)[0].trim();
            try { trackNumber = Integer.parseInt(raw); } catch (Exception ignored) {}
        }
        int discNumber = track.payload.optInt("volumeNumber", 0);
        if (discNumber == 0) {
            String raw = track.payload.optString("disc_number").split("/", 2)[0].trim();
            try { discNumber = Integer.parseInt(raw); } catch (Exception ignored) {}
        }
        JSONObject res = new JSONObject().put("id", track.id).put("title", track.title)
                .put("artist", track.artist).put("album", track.album)
                .put("source", track.isLocal() ? "本地音乐" : track.isWebdav() ? "WebDAV" : track.isSmb() ? "SMB" : track.isNetease() ? "网易云" : track.isQobuz() ? "Qobuz" : "TIDAL")
                .put("kind", track.isLocal() ? "local" : track.isWebdav() ? "webdav" : track.isSmb() ? "smb" : track.isNetease() ? "netease" : track.isQobuz() ? "qobuz" : "tidal")
                .put("cover", coverUrl)
                .put("duration", DownloadTasks.length(track))
                .put("lyrics", track.isLocal() ? (track.payload.optString("lrc_uri").isEmpty()
                        ? (track.payload.optBoolean("lyrics_missing") ? "missing" : "none") : "saved") : "");
        if (trackNumber > 0) res.put("trackNumber", trackNumber);
        // A song of the cloud library: viewers can read its lyrics and details from the server
        // directly, and send it back by this id to be played from the cloud.
        if (track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(null, track.webdavUrl)) {
            res.put("cloudId", track.id).put("kind", "cloud").put("source", "云端曲库");
            if (coverUrl.isEmpty()) res.put("cover", ServerProfiles.origin() + "/api/artwork/" + track.id);
            String lrc = track.payload.optString("lrc_url");
            if (!lrc.isEmpty()) res.put("lyrics", "saved");
        }
        if (track.needsTidal()) {
            String quality = TidalClient.Collection.catalogueQuality(track.payload);
            if (!quality.isEmpty()) res.put("qualityLabel", quality);
            int depth = track.payload.optInt("bitDepth");
            int rate = track.payload.optInt("sampleRate");
            if (depth > 0 && rate > 0) res.put("bitDepth", depth).put("sampleRate", rate);
        }
        if (track.isQobuz()) {
            res.put("bitDepth", track.payload.optInt("bitDepth")).put("sampleRate", track.payload.optInt("sampleRate"));
            String qobuzAlbum = track.payload.optString("qobuz_album");
            if (!qobuzAlbum.isEmpty()) res.put("qobuzAlbum", QobuzClient.PREFIX + qobuzAlbum);
            String year = track.payload.optString("year");
            if (!year.isEmpty()) res.put("year", year);
        }
        if (discNumber > 0) res.put("discNumber", discNumber);
        if (track.isLocal()) {
            String year = track.payload.optString("year");
            if (!year.isEmpty()) res.put("year", year);
            String genre = track.payload.optString("genre");
            if (!genre.isEmpty()) res.put("genre", genre);
            String albumArtist = track.payload.optString("album_artist");
            if (!albumArtist.isEmpty()) res.put("albumArtist", albumArtist);
            res.put("lossless", DownloadTasks.lossless(track));
            AudioSpec spec = AudioSpec.catalogue(track);
            if (!spec.format.isEmpty()) res.put("audioFormat", spec.format);
            if (!spec.badge.isEmpty()) res.put("audioBadge", spec.badge);
            String summary = spec.summary();
            if (!summary.isEmpty()) res.put("audioSummary", summary);
            if (spec.bitDepth > 0) res.put("bitDepth", spec.bitDepth);
            if (spec.sampleRate > 0) res.put("sampleRate", spec.sampleRate);
            if (spec.bitrate > 0) res.put("bitrate", spec.bitrate);
        }
        return res;
    }

    private static final int REMOTE_QUEUE_WINDOW = 200;
    private long cachedQueueRev = -1;
    private int cachedQueueStart = -1;
    private int cachedQueueEnd = -1;
    private int cachedQueueIdx = -1;
    private JSONArray cachedQueueJson;

    private void fillScalarState(JSONObject state) throws org.json.JSONException {
        TidalClient.Track cur = current();
        boolean buffering = !loading && player.getPlaybackState() == Player.STATE_BUFFERING;
        state.put("nowPlaying", cur == null ? JSONObject.NULL : remoteTrack(cur))
                .put("playing", loading ? intendedPlay : buffering ? player.getPlayWhenReady() : player.isPlaying())
                .put("actualPlaying", !loading && player.isPlaying())
                .put("loading", loading || buffering).put("position", playbackPosition())
                .put("volumeControllable", volumeControllable(getSystemService(android.media.AudioManager.class)))
                .put("duration", loading ? 0 : Math.max(0, player.getDuration()))
                .put("time", System.currentTimeMillis())
                .put("speed", player == null ? 1.0 : (double) player.getPlaybackParameters().speed)
                .put("seekable", !loading && player.isCurrentMediaItemSeekable()).put("supportsPause", true)
                .put("remoteFiles", remoteFiles).put("fullMode", true).put("quality", quality)
                .put("loggedIn", tidal() != null).put("loginPending", remoteLoginPending)
                .put("shuffle", shuffle).put("autoDj", autoDj).put("repeat", remoteRepeat()).put("volume", mediaVolume()).put("requestedQuality", QUALITIES[quality]).put("requestedNetease", neteaseLevel)
                // Persistent across restarts so remote caches stay valid until files or downloads actually change.
                .put("filesRevision", localLibrary.revision() + "." + localRevision + "." + DownloadTasks.get(this).revision())
                .put("downloadsActive", DownloadTasks.get(this).hasActive())
                .put("sourcePath", cur != null && cur.isLocal() ? LocalMusicFiles.displayPath(cur.localUri)
                        : cur != null && cur.isWebdav() ? cur.webdavUrl
                        : cur != null && cur.isSmb() ? cur.smbUrl : "").put("error", error)
                .put("loginError", remoteLoginError)
                .put("audioSummary", loading || cur == null ? "" : playingAudioSpec().summary())
                .put("actualQuality", loading ? "" : actualQuality)
                .put("resolution", loading ? "" : resolution.replaceFirst("^ · ", ""))
                .put("outputSampleRate", outputConfig == null ? 0 : outputConfig.sampleRate);
        if (directOutput != null) {
            state.put("directOutput", directOutput.status().toJson());
        }
        if (remoteChallenge != null) {
            state.put("login", new JSONObject().put("code", remoteChallenge.userCode)
                    .put("url", remoteChallenge.verification.toString())
                    .put("page", remoteChallenge.verificationPage.toString()));
        }
    }

    /** O(1) playback state (~600 bytes) with nowPlaying only — independent of queue size. */
    JSONObject remoteStateSlim() throws org.json.JSONException {
        JSONObject state = new JSONObject()
                .put("slim", true)
                .put("queueTotal", queue.size())
                .put("rawIndex", index)
                .put("index", index)
                .put("revision", queueRevision)
                .put("queueRevision", queueRevision);
        fillScalarState(state);
        return state;
    }

    /** Paginated O(limit) slice of the playback queue. */
    JSONObject remoteQueuePage(int offset, int limit, boolean aroundCurrent) throws org.json.JSONException {
        int total = queue.size();
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 200));
        int start;
        if (aroundCurrent && total > safeLimit && index >= 0) {
            int anchor = Math.min(index, total - 1);
            start = Math.max(0, Math.min(anchor - safeLimit / 4, total - safeLimit));
        } else {
            start = Math.max(0, Math.min(offset, total));
        }
        int end = Math.min(total, start + safeLimit);
        JSONArray items = new JSONArray();
        for (int i = start; i < end; i++) {
            items.put(remoteTrack(i == index ? current() : queue.get(i)));
        }
        return new JSONObject()
                .put("items", items)
                .put("offset", start)
                .put("limit", safeLimit)
                .put("total", total)
                .put("hasPrev", start > 0)
                .put("hasMore", end < total)
                .put("index", index)
                .put("revision", queueRevision);
    }

    JSONObject remoteSnapshot() throws org.json.JSONException {
        return remoteSnapshot(-1, -1, REMOTE_QUEUE_WINDOW);
    }

    JSONObject remoteSnapshot(long sinceRevision, int sinceIndex, int maxQueue) throws org.json.JSONException {
        int total = queue.size();
        int start = 0;
        int end = total;
        if (maxQueue > 0 && total > maxQueue) {
            int anchor = Math.max(0, Math.min(index, total - 1));
            start = Math.max(0, Math.min(anchor - Math.min(40, maxQueue / 4), total - maxQueue));
            end = Math.min(total, start + maxQueue);
        }
        int relativeIndex = index >= start && index < end ? index - start : -1;
        boolean unchanged = sinceRevision >= 0 && sinceRevision == queueRevision && sinceIndex == index;
        JSONObject state = new JSONObject();
        if (unchanged) {
            state.put("queueUnchanged", true);
        } else {
            JSONArray items;
            if (cachedQueueJson != null && cachedQueueRev == queueRevision
                    && cachedQueueStart == start && cachedQueueEnd == end && cachedQueueIdx == index) {
                items = cachedQueueJson;
            } else {
                items = new JSONArray();
                for (int i = start; i < end; i++) {
                    items.put(remoteTrack(i == index ? current() : queue.get(i)));
                }
                cachedQueueRev = queueRevision;
                cachedQueueStart = start;
                cachedQueueEnd = end;
                cachedQueueIdx = index;
                cachedQueueJson = items;
            }
            state.put("queue", items);
        }
        state.put("queueOffset", start).put("queueTotal", total).put("rawIndex", index)
                .put("revision", queueRevision).put("queueRevision", queueRevision)
                .put("index", relativeIndex);
        fillScalarState(state);
        return state;
    }

    /** Media stream volume as 0–100, which is what the phone's volume keys change. */
    private int lastSetVolumePercent = -1;
    private int lastStreamVolume = -1;

    private int mediaVolume() {
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        if (audio == null) return 0;
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0;
        int streamVol = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        // If the hardware stream step hasn't changed since our last setMediaVolume,
        // preserve the user-requested fine percentage (e.g. 28%) instead of round-tripping
        // through coarse hardware steps (e.g. 4/15 -> 27%) which causes ping-pong oscillations.
        if (lastSetVolumePercent >= 0 && streamVol == lastStreamVolume) {
            return lastSetVolumePercent;
        }
        lastStreamVolume = streamVol;
        lastSetVolumePercent = Math.round(streamVol * 100f / max);
        return lastSetVolumePercent;
    }

    private static boolean volumeControllable(android.media.AudioManager audio) {
        return audio != null && !audio.isVolumeFixed()
                && audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) > 0;
    }

    static int remoteVolumeStep(double percent, int max) throws IOException {
        // All controllers send a percentage. In particular, 1 means 1%, never full scale.
        if (!(percent >= 0 && percent <= 100)) throw new IOException("音量无效");
        return (int) Math.round(percent * max / 100.0);
    }

    private void setMediaVolume(double percent) throws IOException {
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        if (!volumeControllable(audio)) throw new IOException("请在播放设备上调节硬件音量");
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        int target = remoteVolumeStep(percent, max);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0);
        lastStreamVolume = target;
        lastSetVolumePercent = (int) Math.round(percent);
    }

    /**
     * Retry a TIDAL stream once when playback fails for a reason a new stream can fix: Hi-Res audio
     * this phone cannot decode plays again as lossless, an expired or dropped stream is fetched again.
     * Continues from the same position. Returns false when the error should be shown instead.
     */
    private boolean recover(PlaybackException problem) {
        TidalClient.Track track = current();
        if (track == null || loading) return false;
        boolean decoding = undecodable(problem.errorCode);
        boolean stream = problem.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                || problem.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || problem.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT;
        if (usingUpcomingStream && stream) {
            // The provider can revoke a signed URL before our short reuse window ends.
            usingUpcomingStream = false;
            long position = Math.max(0, player.getCurrentPosition());
            int version = generation;
            main.post(() -> {
                if (version == generation && !PureLocal.on(this)) playAt(index, position, player.getPlayWhenReady());
            });
            return true;
        }
        if (activeFallbackUri != null && !usedStreamFallback
                && (stream || problem.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED)) {
            // Direct CDN failed (e.g. phone has no VPN for overseas CDN): switch automatically to cloud proxy stream.
            usedStreamFallback = true;
            Uri fallback = activeFallbackUri;
            String auth = activeFallbackAuth;
            long position = Math.max(0, player.getCurrentPosition());
            boolean shouldPlay = player.getPlayWhenReady() || intendedPlay;
            int version = generation;
            main.post(() -> {
                if (version != generation || PureLocal.on(this)) return;
                DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(true)
                        .setConnectTimeoutMs(10_000)
                        .setReadTimeoutMs(25_000)
                        .setUserAgent(MediaServerClient.browserUserAgent());
                if (auth != null && !auth.isEmpty()) {
                    httpFactory.setDefaultRequestProperties(Collections.singletonMap("Authorization", auth));
                }
                ProgressiveMediaSource mediaSource = new ProgressiveMediaSource.Factory(httpFactory, DsdExtractor.FACTORY)
                        .setLoadErrorHandlingPolicy(PATIENT_NETWORK)
                        .createMediaSource(mediaItem(track).setUri(fallback).build());
                error = "";
                loading = false;
                intendedPlay = shouldPlay;
                player.setPlayWhenReady(shouldPlay);
                player.setMediaSource(mediaSource, position);
                player.prepare();
                changed();
            });
            return true;
        }
        if (!playingCached && isCloud(track) && (stream || problem.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED)) {
            // Signal lost for longer than the player's own retries, or upstream cloud drive rate-limited.
            UpstreamHint hint = inspectUpstreamError(problem);
            boolean direct = cloudRoute != null && cloudRoute.isDirect();
            if (!direct && hint != null && hint.httpStatus >= 400 && hint.httpStatus < 500 && !hint.rateLimited) {
                try {
                    MediaServerClient.checkStreamAccess(this, hint.httpStatus, false);
                } catch (IOException denied) {
                    error = "云媒体流不可用 · " + denied.getMessage();
                    changed();
                    return true;
                }
                return false;
            }
            renewCloud = cloudRoute != null && hint != null && !hint.rateLimited
                    && cloudRoute.renewDirectLink(hint.httpStatus);
            return retryCloud(Math.max(0, player.getCurrentPosition()), player.getPlayWhenReady(), hint);
        }
        if (!track.needsTidal() || retriesLeft <= 0) return false;
        // An omitted response tier can still be retried at a lower setting after a decode error.
        boolean hiRes = "HI_RES_LOSSLESS".equals(actualQuality) || actualQuality.isEmpty() && quality == 3;
        if (!(decoding && hiRes) && !stream) return false;
        retriesLeft--;
        retrying = true;
        if (decoding) qualityOverride = "LOSSLESS";
        long position = Math.max(0, player.getCurrentPosition());
        int version = generation;
        main.post(() -> {
            if (version == generation && !PureLocal.on(this)) playAt(index, position, true);
        });
        return true;
    }

    private boolean isCloud(TidalClient.Track track) {
        return track != null && track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(this, track.webdavUrl);
    }

    private static final class UpstreamHint {
        final int httpStatus;
        final boolean rateLimited;
        final long retryAfterMs;
        final String message;

        UpstreamHint(int httpStatus, boolean rateLimited, long retryAfterMs, String message) {
            this.httpStatus = httpStatus;
            this.rateLimited = rateLimited;
            this.retryAfterMs = retryAfterMs;
            this.message = message == null ? "" : message;
        }
    }

    private static UpstreamHint inspectUpstreamError(PlaybackException problem) {
        Throwable cur = problem;
        for (int depth = 0; depth < 6 && cur != null; depth++, cur = cur.getCause()) {
            if (cur instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException http =
                        (androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) cur;
                int status = http.responseCode;
                boolean rateLimited = status == 429 || status == 503;
                long retryAfterMs = 0L;
                String msg = "";
                if (http.headerFields != null) {
                    for (java.util.Map.Entry<String, List<String>> e : http.headerFields.entrySet()) {
                        String k = e.getKey();
                        if (k == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                        String v = e.getValue().get(0);
                        if ("x-upstream-status".equalsIgnoreCase(k) && "rate_limited".equalsIgnoreCase(v)) {
                            rateLimited = true;
                        } else if ("retry-after".equalsIgnoreCase(k)) {
                            try {
                                retryAfterMs = Math.max(0L, Long.parseLong(v.trim()) * 1000L);
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                }
                if (http.responseBody != null && http.responseBody.length > 0 && http.responseBody.length <= 4096) {
                    try {
                        String raw = new String(http.responseBody, java.nio.charset.StandardCharsets.UTF_8).trim();
                        if (raw.startsWith("{")) {
                            JSONObject j = new JSONObject(raw);
                            msg = j.optString("error", "").trim();
                            if ("UPSTREAM_RATE_LIMITED".equalsIgnoreCase(j.optString("code", ""))) {
                                rateLimited = true;
                            }
                            long ra = j.optLong("retryAfter", 0L);
                            if (ra > 0) retryAfterMs = Math.max(retryAfterMs, ra * 1000L);
                        }
                    } catch (Exception ignored) {}
                }
                if (status == 502 && msg.isEmpty()) {
                    msg = "云盘上游拉流异常（HTTP 502），可能触发临时限流，请稍候重试";
                }
                return new UpstreamHint(status, rateLimited, retryAfterMs, msg);
            }
        }
        return null;
    }

    /** A failed Media3 load keeps its logical queue entry and last audible position. */
    private boolean retryCloud(long position, boolean play, UpstreamHint hint) {
        boolean online = CloudOfflineCache.isOnline(this);
        if (cloudRetries >= CLOUD_RETRY_LIMIT && online) return false;
        buffers.signalStall();
        cancelAudioPrefetch();
        int status = hint == null ? 0 : hint.httpStatus;
        boolean limited = hint != null && hint.rateLimited;
        long delay = PlaybackBufferPolicy.retryMs(cloudRetries, status, limited,
                hint == null ? 0 : hint.retryAfterMs);
        retryNotBefore = limited || status == 502 || status == 503 || (hint != null && hint.retryAfterMs > 0)
                ? SystemClock.elapsedRealtime() + delay : 0;
        loading = true;
        intendedPlay = play;
        error = "";
        resumePosition = position;
        settings.edit().putLong(ServerProfiles.key("position"), position).apply();
        int version = generation;
        int at = index;
        if (cloudRetryTask != null) main.removeCallbacks(cloudRetryTask);
        cloudRetryTask = () -> {
            if (version != generation || index != at || PureLocal.on(this) || !intendedPlay) return;
            if (!CloudOfflineCache.isOnline(this)) {
                // Back off offline polling (15s -> 30s -> 60s -> 120s) and stop after 8 checks;
                // ConnectivityManager's networkBack() wakes playback automatically once online.
                offlineChecks++;
                netStatus = offlineMessage();
                if (offlineChecks <= 8) {
                    long backoff = Math.min(120_000L, 15_000L << Math.min(3, offlineChecks - 1));
                    scheduleRetry(backoff);
                } else {
                    retryDue = Long.MAX_VALUE;
                }
                changed();
                return;
            }
            offlineChecks = 0;
            cloudRetryTask = null;
            cloudRetries++;
            retrying = true;
            playAt(at, resumePosition, true);
        };
        if (!play) {
            netStatus = "已暂停 · " + UiKit.formatTime(position);
        } else {
            String reason = hint != null && !hint.message.isEmpty() ? hint.message :
                    limited ? "云盘限流，等待重试" : "信号弱，正在重连";
            netStatus = online ? reason + "（第 " + (cloudRetries + 1) + "/" + CLOUD_RETRY_LIMIT + " 次）"
                    : offlineMessage();
            scheduleRetry(online ? delay : 15_000);
        }
        changed();
        return true;
    }

    private String offlineMessage() {
        return "网络已断开 · 恢复后将从 " + UiKit.formatTime(resumePosition) + " 自动继续";
    }

    private void scheduleRetry(long delay) {
        long now = SystemClock.elapsedRealtime();
        retryDue = Math.max(retryNotBefore, now + delay);
        main.removeCallbacks(cloudRetryTask);
        main.postDelayed(cloudRetryTask, retryDue - now);
    }

    private void networkBack() {
        if (cloudRetryTask == null || !intendedPlay || PureLocal.on(this)) return;
        long now = SystemClock.elapsedRealtime();
        if (retryNotBefore > now || retryDue <= now + 500) return;
        scheduleRetry(500);
        netStatus = "网络已恢复 · 正在重连…";
        changed();
    }

    private static final LoadErrorHandlingPolicy PATIENT_NETWORK = new PlaybackLoadPolicy(null);

    private static final class PlaybackLoadPolicy extends DefaultLoadErrorHandlingPolicy {
        final CloudAudioRoute route;

        PlaybackLoadPolicy(CloudAudioRoute route) {
            super(route == null ? 30 : 3);
            this.route = route;
        }

        @Override public long getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo info) {
            if (super.getRetryDelayMsFor(info) == C.TIME_UNSET) return C.TIME_UNSET;
            int status = info.exception instanceof HttpDataSource.InvalidResponseCodeException
                    ? ((HttpDataSource.InvalidResponseCodeException) info.exception).responseCode : 0;
            if (route != null && info.exception instanceof HttpDataSource.HttpDataSourceException) {
                if (!route.retryInPlayer(status) || status == 502 || info.errorCount > 3) return C.TIME_UNSET;
                return 350L << Math.max(0, info.errorCount - 1);
            } else if (status >= 400 && status < 500) {
                return C.TIME_UNSET;
            }
            return Math.min(1_000L * info.errorCount, 5_000L);
        }
    }

    private void cancelAudioPrefetch() {
        CloudOfflineCache.cancelPrefetch();
        ServerProfiles.current().audioCache.cancelPrefetch();
        if (checkingQueue != null) checkingQueue.cancel(true);
        checkingQueue = null;
    }

    private TidalClient.Track offeredForDownload;

    void onSaveOnPlayChanged() {
        offeredForDownload = null;
        savePlayingIfEnabled();
    }

    /** A transferred queue entry can lack the server's explicit music category. */
    TidalClient.Track playingLibraryTrack() {
        TidalClient.Track track = current();
        if (!CloudOfflineCache.isLibrarySong(track, ServerProfiles.origin())) return null;
        if (track.payload.has("classical") || mediaServerLibrary == null) return track;
        if (!mediaServerLibrary.isReady()) return null;
        TidalClient.Track full = mediaServerLibrary.trackOrNull(track.id);
        return CloudOfflineCache.isLibrarySong(full, ServerProfiles.origin()) ? full : track;
    }

    private void savePlayingIfEnabled() {
        TidalClient.Track track = current();
        if (track == null || track == offeredForDownload || !isPlaying() || !hasCurrentAudio(track)
                || !isCloud(track) || PureLocal.on(this)) return;
        TidalClient.Track source = playingLibraryTrack();
        if (source != null && CloudOfflineCache.enqueuePlaying(this, source, playingCached))
            offeredForDownload = track;
    }

    private final Runnable prefetchQueue = new Runnable() {
        @Override public void run() {
            // Wi-Fi and permissions may become available during a long movement.
            savePlayingIfEnabled();
            prefetchUpcoming();
            if (player != null && player.isPlaying()) main.postDelayed(this, PREFETCH_CHECK_MS);
        }
    };

    private void prefetchUpcoming() {
        TidalClient.Track playing = current();
        if (player == null || playing == null || loading || !player.isPlaying() || PureLocal.on(this)
                || index < 0 || prefetchWorker.isShutdown() || checkingQueue != null && !checkingQueue.isDone()) return;
        PlaybackBufferPolicy.Link link = buffers.link;
        float speed = player.getPlaybackParameters().speed;
        long duration = player.getDuration();
        long remaining = duration > 0 ? (long) ((duration - player.getCurrentPosition()) / speed) : -1;
        boolean buffered = playingCached || playing.isLocal()
                || (duration > 0 && player.getBufferedPosition() >= duration - 500);
        if (!PlaybackBufferPolicy.canPrefetch(link, buffers.recovering(),
                (long) (player.getTotalBufferedDuration() / speed), buffers.getAllocator().getTotalBytesAllocated(),
                buffered)) return;

        List<TidalClient.Track> upcoming = new ArrayList<>();
        int at = index;
        boolean timeLeft = sleepMode != SLEEP_TIME || remaining > 0 && sleepAt - SystemClock.elapsedRealtime() > remaining;
        int limit = link == PlaybackBufferPolicy.Link.LAN && sleepMode != SLEEP_TIME ? 2 : 1;
        for (int n = 0; timeLeft && repeat != Player.REPEAT_MODE_ONE && n < limit; n++) {
            at = at + 1 < queue.size() ? at + 1 : repeat == Player.REPEAT_MODE_ALL ? 0 : -1;
            if (at < 0 || at == index || sleepStopsBefore(at) || !isCloud(queue.get(at))) break;
            upcoming.add(queue.get(at));
        }
        boolean cloudSong = isCloud(playing);
        if (!cloudSong && upcoming.isEmpty()) return;
        long epoch = CloudOfflineCache.state().prefetchEpoch.get();
        // File checks and opening a Range are never done on the UI or player threads.
        checkingQueue = prefetchWorker.submit(() -> {
            if (!CloudOfflineCache.prefetchAllowed(epoch) || CloudOfflineCache.isBusy()) return;
            if (cloudSong) CloudOfflineCache.prefetchAsync(this, Collections.singletonList(playing), false, epoch);
            if (upcoming.isEmpty()) return;
            boolean allowed = !CloudOfflineCache.wifiOnly(this) || CloudOfflineCache.isOnWifi(this);
            boolean download = allowed && MediaServerClient.canDownload(this);
            TidalClient.Track next = upcoming.get(0);
            boolean fetchingNext = false;
            for (TidalClient.Track candidate : upcoming) {
                AudioSpec spec = AudioSpec.catalogue(candidate);
                boolean whole = download && PlaybackBufferPolicy.preferWholeTrack(link, "DSD".equals(spec.format),
                        candidate.payload.optLong("duration"), spec.bitrate);
                CloudOfflineCache.prefetchAsync(this, Collections.singletonList(candidate), whole, epoch);
                if (candidate == next) fetchingNext = whole;
                // Don't start the second file ahead of a large next track.
                if (!whole) break;
            }
            if (fetchingNext || remaining > 60_000 || CloudOfflineCache.cachedAudioFile(this, next) != null
                    || !CloudOfflineCache.prefetchAllowed(epoch)) return;
            if (!allowed || MediaServerClient.streamQuality(this) != 3) {
                // Link lookup only. No speculative audio on Wi-Fi-only cellular or transcodes.
                MediaServerClient.warmNext(this, next, false);
                return;
            }
            okhttp3.Request audio = MediaServerClient.streamRequest(this, next.webdavUrl, false).build();
            CloudAudioRoute route = new CloudAudioRoute(audio, ServerProfiles.current().audioCache, next.payload.toString());
            if (CloudOfflineCache.prefetchAllowed(epoch) && !CloudOfflineCache.isBusy())
                route.prefetch(MediaServerClient.HTTP);
        });
    }

    private static boolean undecodable(int code) {
        return code == PlaybackException.ERROR_CODE_DECODING_FAILED
                || code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED;
    }

    /** Readable cause, keeping the player's code for reference. */
    private static String describe(PlaybackException problem) {
        UpstreamHint hint = inspectUpstreamError(problem);
        if (hint != null && !hint.message.isEmpty()) {
            return hint.message;
        }
        int code = problem.errorCode;
        String reason;
        if (undecodable(code)) reason = "此设备无法解码该音频，可在播放音质中改用 High 或更低音质";
        else if (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) reason = "音频地址已失效、无权访问或云盘上游限流";
        else if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) reason = "网络连接失败";
        else if (code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) reason = "音频文件或清单已损坏";
        else if (code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                || code == PlaybackException.ERROR_CODE_IO_NO_PERMISSION) reason = "无法读取本地文件";
        else return problem.getErrorCodeName();
        return reason + "（" + problem.getErrorCodeName() + "）";
    }

    /** Repeat mode in the relay's convention (0 off, 1 queue, 2 single track), shared by every client. */
    private int remoteRepeat() {
        return repeat == Player.REPEAT_MODE_ONE ? 2 : repeat == Player.REPEAT_MODE_ALL ? 1 : 0;
    }

    void remoteControl(String operation, JSONObject input) throws Exception {
        if ((input.has("expectedTrackId") && (current() == null || current().id != input.getLong("expectedTrackId")))
                || input.optInt("expectedIndex", index) != index
                || (input.has("expectedTrackId") && input.optLong("revision", queueRevision) != queueRevision)) {
            throw new IOException("正在播放的歌曲已更换，请重试");
        }
        switch (operation) {
            case "login": beginRemoteLogin(); break;
            case "cancel-login":
                if (remoteLoginPending) clearRemoteAuthorization();
                break;
            case "toggle": toggle(); break;
            case "pause": playbackIntent(false); break;
            case "resume": playbackIntent(true); break;
            case "prev": case "previous": previous(); break;
            case "next": next(); break;
            case "shuffle": toggleShuffle(); break;
            case "repeat": cycleRepeat(); break;
            case "volume": setMediaVolume(input.getDouble("value")); break;
            case "clear": case "clear-upcoming": {
                long rev = input.optLong("revision", input.optLong("queueRevision", -1));
                if (rev != -1 && rev != queueRevision) throw new IOException("队列已更新，请重试");
                clearUpcoming();
                break;
            }
            case "quality": {
                String value = input.getString("value");
                if (value.startsWith("netease:")) {
                    if (!NeteaseClient.knownLevel(value.substring(8))) throw new IOException("音质无效");
                    setNeteaseLevel(value.substring(8));
                    break;
                }
                int selected = java.util.Arrays.asList(QUALITIES).indexOf(value);
                if (selected < 0) throw new IOException("音质无效");
                setQuality(selected);
                break;
            }
            case "seek":
                if (!loading && player.isCurrentMediaItemSeekable() && player.getDuration() > 0) {
                    player.seekTo(Math.max(0, Math.min(player.getDuration(), input.getLong("ms"))));
                }
                break;
            case "play":
            case "remove":
            case "move":
                long rev = input.optLong("revision", input.optLong("queueRevision", -1));
                if (rev != -1 && rev != queueRevision) throw new IOException("队列已更新，请重试");
                int at = "move".equals(operation) && input.has("from") ? input.getInt("from") : input.getInt("index");
                if (at < 0 || at >= queue.size()) throw new IOException("队列项不存在");
                if ("play".equals(operation)) playChosen(at);
                else if ("move".equals(operation)) move(at, input.getInt("to"));
                else {
                    if (at == index) throw new IOException("正在播放的歌曲不能移除");
                    remove(at);
                }
                break;
            default: throw new IOException("未知遥控操作");
        }
    }

    void changed() {
        if (activeInstance != this) return;
        if (listener != null) listener.run();
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post(this::afterChange);
            return;
        }
        afterChange();
    }

    boolean isPlaying() {
        return player != null && player.isPlaying();
    }

    private String lastBtLyric = "";

    /** Broadcasts active lyric line / track metadata to Bluetooth car head units & smartwatches. */
    void broadcastBluetoothLyric(String lyricLine) {
        TidalClient.Track cur = current();
        if (cur == null) return;
        String clean = lyricLine == null ? "" : lyricLine.trim();
        if (clean.equals(lastBtLyric)) return;
        lastBtLyric = clean;
        try {
            Intent i = new Intent("com.android.music.metachanged");
            i.putExtra("id", cur.id);
            i.putExtra("track", clean.isEmpty() ? cur.title : clean);
            i.putExtra("artist", cur.artist == null ? "" : cur.artist);
            i.putExtra("album", cur.album == null ? "" : cur.album);
            i.putExtra("playing", isPlaying());
            sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    private void afterChange() {
        trackListening();
        radio.tick();
        maybeAutoDj();
        updateSessionCustomLayout();
        TidalClient.Track cur = current();
        long curId = cur == null ? Long.MIN_VALUE : cur.id;
        boolean playing = isPlaying();
        boolean hasArt = ArtworkLoader.cachedSessionBitmap(cur) != null;
        if (curId != lastWidgetTrackId || playing != lastWidgetPlaying || hasArt != lastWidgetHadArt) {
            lastWidgetTrackId = curId;
            lastWidgetPlaying = playing;
            lastWidgetHadArt = hasArt;
            MusicWidgetProvider.updateAll(this, cur, playing);
            if (cur != null) {
                try {
                    Intent i = new Intent("com.android.music.playstatechanged");
                    i.putExtra("id", cur.id);
                    i.putExtra("track", cur.title == null ? "" : cur.title);
                    i.putExtra("artist", cur.artist == null ? "" : cur.artist);
                    i.putExtra("album", cur.album == null ? "" : cur.album);
                    i.putExtra("playing", playing);
                    sendBroadcast(i);
                } catch (Throwable ignored) {}
            }
        }
    }

    /** True when a play lasted &ge; 30 s or &ge; 50% of the track duration (avoids skip/start play-count inflation). */
    static boolean shouldReportCloudPlay(long playedSeconds, long durationSeconds) {
        if (playedSeconds < ListeningLog.MIN_PLAY_SECONDS) return false;
        if (playedSeconds * 1000L >= 30_000L) return true;
        return durationSeconds > 0L && playedSeconds * 2L >= durationSeconds;
    }

    /** Capture the action at selection, without labelling decoder retries as new plays. */
    private void markIntent(TidalClient.Track track, String intent) {
        if (!CloudPersonal.cloudTrack(track) || PureLocal.on(this)) return;
        nextIntentId = track.id;
        nextIntent = "manual".equals(intent) && cloudPlay != null && cloudPlay.id == track.id ? "replay" : intent;
    }

    /** Never turn a playback-state transition, buffering, a transfer or a retry into a negative vote. */
    private void markExplicitSkip(TidalClient.Track next) {
        if (cloudPlay != null && cloudPlay.id != next.id && !cloudPlay.ended && !loading && player.isPlaying()
                && listening.playingSince >= 0 && listening.track != null && listening.track.id == cloudPlay.id)
            cloudPlay.skipped = true;
    }

    long recommendationSeed(String user) {
        return cloudPlay != null && cloudPlay.user.equals(user) && cloudPlay.owner.active()
                && current() != null && current().id == cloudPlay.id ? cloudPlay.id : 0;
    }

    private void markReplay() {
        if (cloudPlay == null || current() == null || cloudPlay.id != current().id) return;
        markIntent(current(), "replay");
        switchListening(current());
    }

    /** A seek to the end, an explicit skip or a stop does not count as natural completion. */
    private void markNaturalEnd() {
        if (cloudPlay == null || cloudPlay.skipped || android.os.SystemClock.elapsedRealtime() - lastSeekAt < 1500L) return;
        cloudPlay.ended = true;
        reportListening(false);
    }

    /** Ends the previous song's play in the listening log once a different song is current. */
    private void trackListening() {
        TidalClient.Track now = current();
        TidalClient.Track logged = listening.track;
        if (now == null ? logged == null : logged != null && logged.id == now.id
                && (nextIntent.isEmpty() || nextIntentId != now.id)) return;
        switchListening(now);
    }

    private void switchListening(TidalClient.Track now) {
        reportListening(false);
        if (cloudPlay != null && listening.track != null && radio.active())
            radio.left(cloudPlay, listeningElapsed(), listeningDuration());
        ListeningLog.Entry done = now == null ? listening.finish() : listening.switchTo(now, player.isPlaying());
        ListeningLog.get(this).record(done);
        cloudPlay = null;
        listeningIntent = now != null && now.id == nextIntentId ? nextIntent : "";
        nextIntent = "";
        if (listening.playingSince >= 0) startCloudListening(now);
    }

    private void startCloudListening(TidalClient.Track now) {
        if (cloudPlay != null || !CloudPersonal.cloudTrack(now)) return;
        String user = CloudPersonal.account(this);
        // A queue restored while paused can sit idle for days before the first note.
        if (user.isEmpty()) return;
        CloudPersonal.Origin origin = radio.origin(user, now);
        if (origin == null && recommendations != null) origin = recommendations.find(user, now);
        cloudPlay = new CloudPersonal.Play(user, now.id, System.currentTimeMillis(), listeningIntent, origin);
        radio.played(cloudPlay);
    }

    private long listeningElapsed() {
        return listening.playedMs + (listening.playingSince < 0 ? 0 :
                android.os.SystemClock.elapsedRealtime() - listening.playingSince);
    }

    private long listeningDuration() {
        return listening.durationMs > 0 ? listening.durationMs / 1000 : DownloadTasks.length(listening.track);
    }

    private void reportListening(boolean checkpoint) {
        if (cloudPlay != null && listening.track != null)
            cloudPlay.report(this, listeningElapsed(), listeningDuration(), checkpoint);
    }

    void setAutoDj(boolean enabled) {
        if (enabled) radio.enableDj();
        if (enabled && !autoDj) autoDjKey = "";
        autoDj = enabled;
        settings.edit().putBoolean("auto_dj", enabled).apply();
        changed();
    }

    private String autoDjQueueKey() {
        return current().id + ":" + queue.size();
    }

    // The relay checks both the track and the queue revision before pausing the
    // sender. Don't let Auto DJ change that revision during the first track.
    private void holdTransferredQueue(int start) {
        autoDjKey = queue.get(start).id + ":" + queue.size();
        if (start != queue.size() - 1) return;
        // With no next track, resume normal refill after the 12 s receipt window.
        long revision = queueRevision;
        main.postDelayed(() -> {
            if (queueRevision != revision || index != start) return;
            autoDjKey = "";
            maybeAutoDj();
        }, 15000);
    }

    private void maybeAutoDj() {
        if (radio.blocksDj() || !autoDj || autoDjBusy || selectingOffline || repeat != Player.REPEAT_MODE_OFF || index < 0 || index >= queue.size()) return;
        if (queue.size() - 1 - index > AutoDj.TRIGGER_REMAINING) return;
        if (!(intendedPlay || player.isPlaying())) return;
        String key = autoDjQueueKey();
        if (key.equals(autoDjKey)) return;
        autoDjKey = key;
        autoDjBusy = true;
        List<TidalClient.Track> seeds = new ArrayList<>(queue.subList(Math.max(0, index - 4), index + 1));
        java.util.Set<Long> exclude = new java.util.HashSet<>(autoDjAdded);
        for (TidalClient.Track track : queue) exclude.add(track.id);
        long revision = queueRevision;
        CloudPersonal.Selection source = new CloudPersonal.Selection(this);
        aiWorker.execute(() -> {
            AutoDj.Plan plan = null;
            try {
                if (source.current(this)) plan = autoDjPlan(source, seeds, exclude);
            } catch (RuntimeException problem) {
                android.util.Log.w("AutoDj", "planning failed", problem);
            }
            AutoDj.Plan chosen = plan;
            main.post(() -> {
                autoDjBusy = false;
                if (radio.blocksDj()) return;
                if (selectingOffline || !source.current(this)) {
                    autoDjKey = "";
                    return;
                }
                if (chosen == null || chosen.tracks.isEmpty()) return;
                // 期间用户改了队列（手动加歌、清空等），就不再追加。
                if (revision != queueRevision || index < 0 || queue.size() - 1 - index > AutoDj.TRIGGER_REMAINING) return;
                List<TidalClient.Track> accepted = new ArrayList<>();
                for (TidalClient.Track track : source.recommendations(chosen.tracks, exclude)) {
                    accepted.add(track);
                    autoDjAdded.add(track.id);
                }
                if (accepted.isEmpty()) return;
                enqueueAll(accepted);
                autoDjKey = autoDjQueueKey();
                if (notice != null) {
                    notice.accept(chosen.byAi
                            ? "✨ AI 已为你续播 " + accepted.size() + " 首" + (chosen.theme.isEmpty() ? "同频曲目" : "「" + chosen.theme + "」")
                            : "已按当前曲风从本地曲库续播 " + accepted.size() + " 首");
                }
            });
        });
    }

    /** Runs on {@link #aiWorker}: AI picks from the library candidates, or the best-scored ones without AI. */
    private AutoDj.Plan autoDjPlan(CloudPersonal.Selection source, List<TidalClient.Track> seeds, java.util.Set<Long> exclude) {
        List<TidalClient.Track> library = source.recommendations(source.library.search("", null), exclude);
        AutoDj.Signals signals = source.signals(this);
        List<AutoDj.Candidate> pool = AutoDj.pool(seeds, exclude, library, new java.util.Random(), signals);
        if (pool.isEmpty()) return null;
        if (AiProxy.available(this)) { // offline: skip straight to the library match
            try {
                String prompt = AutoDj.prompt(seeds, pool, AutoDj.BATCH);
                String reply = AiProxy.chat(this, AutoDj.request(prompt)).optString("content");
                AutoDj.Plan plan = AutoDj.parse(reply, pool, seeds.get(seeds.size() - 1), AutoDj.BATCH);
                if (plan != null && !plan.tracks.isEmpty()) {
                    int picked = plan.tracks.size();
                    List<TidalClient.Track> full = AutoDj.topUp(plan.tracks, pool, AutoDj.BATCH);
                    android.util.Log.i("AutoDj", "AI picked " + picked + ", topped up to " + full.size()
                            + " from " + pool.size() + " candidates, theme " + plan.theme);
                    return new AutoDj.Plan(plan.theme, full, true);
                }
            } catch (IOException | org.json.JSONException problem) {
                android.util.Log.i("AutoDj", "AI unavailable, using library match: " + problem.getMessage());
            }
        }
        List<TidalClient.Track> picks = AutoDj.heuristic(pool, AutoDj.BATCH);
        android.util.Log.i("AutoDj", "library match (no AI): " + picks.size() + " from " + pool.size() + " candidates");
        return new AutoDj.Plan("", picks, false);
    }

    @Override public void onDestroy() {
        radio.detach();
        if (activeInstance == this) activeInstance = null;
        main.removeCallbacksAndMessages(null);
        MusicWidgetProvider.updateAll(this, null, false);
        prefetchWorker.shutdownNow();
        ServerProfiles.current().audioCache.clear();
        if (networkUp != null) {
            try {
                getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(networkUp);
            } catch (RuntimeException ignored) {
            }
        }
        DownloadTasks.get(this).setSavedListener(null);
        main.removeCallbacks(notifyIngested);
        ingestWorker.shutdownNow();
        ServerProfiles.Profile owner = ServerProfiles.current();
        if (owner.media.leaving) {
            owner.saving = true;
            new Thread(owner.wrap(() -> {
                try {
                    flushQueueSave();
                    if (mediaServerLibrary != null) mediaServerLibrary.retireAfterSwitch();
                    if (localLibrary != null) localLibrary.flushSave();
                } finally {
                    owner.saving = false;
                }
            }), "save-before-switch").start();
        } else {
            if (localLibrary != null) localLibrary.flushSave();
            if (mediaServerLibrary != null) mediaServerLibrary.retireAfterSwitch();
            flushQueueSave();
        }
        if (relay != null) relay.close();
        closeRemote();
        clearRemoteAuthorization();
        saveProgress();
        switchListening(null);
        main.removeCallbacks(saveCheckpoint);
        main.removeCallbacks(prefetchQueue);
        cancelResolve();
        nextGeneration++;
        if (nextLookup != null) nextLookup.cancel(true);
        main.removeCallbacks(sleepTick);
        network.shutdownNow();
        authWorker.shutdownNow();
        bitmapExecutor.shutdownNow();
        aiWorker.shutdownNow();
        spectrumTap.release();
        removeSession(session);
        session.release();
        AudioPeq.release();
        if (directOutput != null) directOutput.release();
        player.release();
        super.onDestroy();
    }
}
