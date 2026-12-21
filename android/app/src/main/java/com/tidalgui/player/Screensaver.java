package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;

/**
 * Atmospheric Hi-Fi listening-room screensaver for {@link MainActivity}.
 * Features a full-bleed blurred album-art ambient canvas, horizontal swipeable pages
 * (Cover Showcase · Full Synced Lyrics · NetEase Hot Comments), draggable progress scrubber,
 * tactile previous / play-pause / next transport controls, and swipe-up dismissal.
 */
@UnstableApi
final class Screensaver {
    private static final int CANVAS_BG = ScreensaverModel.CANVAS_BG;
    private static final int INK_PRIMARY = 0xfff7f8fa;
    private static final int INK_SECONDARY = 0xc8e4eaf2;
    private static final int INK_MUTED = 0x90d6deea;
    private static final int INK_TIME_TOTAL = 0x8ad6deea;
    private static final int INK_PLAY_DARK = 0xff10141c;
    private static final int GLASS_PILL_BG = 0x1effffff;
    private static final int GLASS_PILL_STROKE = 0x26ffffff;
    private static final int GLASS_PILL_PRESSED = 0x38ffffff;
    private static final int GLASS_CARD_BG = 0x18ffffff;
    private static final int GLASS_CARD_STROKE = 0x24ffffff;
    private static final int TRACK_GROOVE = 0x30ffffff;
    private static final int PLAY_BTN_BG = 0xf5faf8f4;
    private static final int PLAY_BTN_PRESSED = 0xd8e8e4dc;

    private static final int CONTROL_NONE = 0;
    private static final int CONTROL_EXIT = 1;
    private static final int CONTROL_PREV = 2;
    private static final int CONTROL_PLAY_PAUSE = 3;
    private static final int CONTROL_NEXT = 4;
    private static final int CONTROL_QUEUE = 5;
    private static final int CONTROL_FAVORITE = 6;
    private static final int CONTROL_REPEAT = 7;
    private static final int CONTROL_CLOCK = 8;
    private static final int CONTROL_COMMENTS_HOT = 9;
    private static final int CONTROL_COMMENTS_LATEST = 15;
    private static final int CONTROL_COMMENTS_REMATCH = 16;
    private static final int CONTROL_TAB_BASE = 10;
    private static final int CONTROL_VISUAL_MODE_BASE = 20;

    private static final int GESTURE_NONE = 0;
    private static final int GESTURE_SCRUB = 1;
    private static final int GESTURE_SWIPE_UP = 2;
    private static final int GESTURE_SWIPE_H = 3;
    private static final int GESTURE_SCROLL_V = 4;
    private static final int GESTURE_QUEUE_DRAG = 5;

    private static final int MAX_QUEUE_SHEET_ITEMS = 160;

    private static final long SEEK_HOLD_MS = 700L;
    private static final long MANUAL_LYRIC_SCROLL_HOLD_MS = 3800L;
    private static final int COMMENT_CACHE_LIMIT = 16;

    private static final class CommentCacheEntry {
        final long trackId;
        final List<ScreensaverModel.CommentItem> hotItems;
        final List<ScreensaverModel.CommentItem> latestItems;
        final Set<Long> latestSeen;
        int latestOffset;
        long latestBefore;
        boolean hasMore;
        long total;
        final List<NeteaseCommentMatcher.ScoredCandidate> candidates;
        final String matchDesc;
        final String notice;

        CommentCacheEntry(long trackId, List<ScreensaverModel.CommentItem> hotItems,
                List<ScreensaverModel.CommentItem> latestItems, Set<Long> latestSeen,
                int latestOffset, long latestBefore, boolean hasMore, long total,
                List<NeteaseCommentMatcher.ScoredCandidate> candidates, String matchDesc, String notice) {
            this.trackId = trackId;
            this.hotItems = hotItems == null ? new ArrayList<>() : new ArrayList<>(hotItems);
            this.latestItems = latestItems == null ? new ArrayList<>() : new ArrayList<>(latestItems);
            this.latestSeen = latestSeen == null ? new HashSet<>() : latestSeen;
            this.latestOffset = latestOffset;
            this.latestBefore = latestBefore;
            this.hasMore = hasMore;
            this.total = total;
            this.candidates = candidates == null ? Collections.emptyList() : candidates;
            this.matchDesc = matchDesc == null ? "" : matchDesc;
            this.notice = notice == null ? "" : notice;
        }
    }

    final MainActivity ui;
    private FrameLayout windowRoot;
    private FrameLayout overlay;
    private ImageView ambientBackView;
    private ImageView ambientView;
    private Bitmap lastAmbientBitmap;
    private View washScrimView;
    private LinearLayout stageShell;
    private FrameLayout topBar;
    private LinearLayout statusPill;
    private View statusDot;
    private TextView statusLabel;
    private TextView clockView;
    private FrameLayout exitButton;
    private TextView hudToastView;
    private int brightnessMode = ScreensaverModel.DEFAULT_BRIGHTNESS_MODE;
    private final Runnable hideHudToastTask = this::hideHudToast;

    // Swipeable 3-page viewport: 0=Cover, 1=Full Lyrics, 2=NetEase Hot Comments
    private FrameLayout pageViewport;
    private final View[] pages = new View[ScreensaverModel.PAGE_COUNT];
    private final TextView[] pageTabViews = new TextView[ScreensaverModel.PAGE_COUNT];
    private int activePage = ScreensaverModel.PAGE_COVER;

    // Page 0: Cover showcase
    private LinearLayout coverPage;
    private FrameLayout coverStageBox;
    private View coverGlowView;
    private FrameLayout coverFrame;
    private ImageView coverView;
    private TextView composerView;
    private TextView titleView;
    private TextView movementView;
    private TextView artistAlbumView;
    private LinearLayout lyricBox;
    private TextView lyricView;
    private TextView lyricTransView;

    // Page 1: Full-screen ambient synced lyrics
    private LinearLayout lyricsPage;
    private ImageView lyricsMiniCover;
    private TextView lyricsHeaderTitle;
    private TextView lyricsHeaderSub;
    private ScrollView lyricsScroll;
    private LinearLayout lyricsList;
    private final List<LinearLayout> lyricRowViews = new ArrayList<>();
    private final List<TextView> lyricRowMainViews = new ArrayList<>();
    private final List<TextView> lyricRowTransViews = new ArrayList<>();
    private final List<Long> lyricRowTimestamps = new ArrayList<>();
    private int highlightedFullLyricRow = -1;
    private long lastManualLyricScrollAt;
    private TextView lyricGuideBtn;
    private TextView lyricMatchBtn;
    private boolean showingGuide;
    private boolean generatingGuide;
    private Future<?> guideRequest;

    // Page 2: NetEase hot & latest comments
    private LinearLayout commentsPage;
    private ImageView commentsMiniCover;
    private TextView commentsHeaderTitle;
    private TextView commentsHeaderSub;
    private TextView commentsHotTab;
    private TextView commentsLatestTab;
    private TextView commentsRematchBtn;
    private TextView commentsLoadMoreBtn;
    private ScrollView commentsScroll;
    private LinearLayout commentsList;
    private final Map<String, CommentCacheEntry> commentCache = new LinkedHashMap<>(8, 0.75f, true);
    private String commentsTrackKey = "";
    private boolean commentsShowHot = true;
    private boolean commentsLoadingMore;
    private Future<?> commentsRequest;
    private java.text.DateFormat commentDateFormat;

    // Page 3: Hi-Fi Visualizers (Dual VU Meters · Spinning Vinyl · Ambient Spectrum)
    private LinearLayout visualPage;
    private ImageView visualMiniCover;
    private TextView visualHeaderTitle;
    private TextView visualHeaderSub;
    private final TextView[] visualModeTabs = new TextView[ScreensaverModel.VISUAL_COUNT];
    private ScreensaverVisualView visualView;
    private int visualMode = ScreensaverModel.VISUAL_VU;
    private boolean visualLoopRunning;
    private long visualQuietSince;
    private final Runnable visualTickTask = this::visualTick;

    // Persistent controls dock
    private FrameLayout progressHitZone;
    private FrameLayout progressTrack;
    private View progressFill;
    private View progressDot;
    private TextView elapsedView;
    private TextView audioSpecView;
    private TextView durationView;
    private FrameLayout favoriteButton;
    private ImageView favoriteIcon;
    private FrameLayout prevButton;
    private ImageView prevIcon;
    private FrameLayout playPauseButton;
    private ImageView playPauseIcon;
    private FrameLayout nextButton;
    private ImageView nextIcon;
    private FrameLayout repeatButton;
    private ImageView repeatIcon;
    private LinearLayout swipeHintBox;

    // Frosted-glass playback queue drawer sheet (toggled via top-left statusPill)
    private FrameLayout queueBackdrop;
    private LinearLayout queueSheet;
    private TextView queueHeaderSub;
    private FrameLayout queueCloseButton;
    private ScrollView queueScroll;
    private LinearLayout queueList;
    private final List<LinearLayout> queueRowViews = new ArrayList<>();
    private final List<Integer> queueRowIndices = new ArrayList<>();
    private boolean queueSheetOpen;
    private boolean queueClosePressed;
    private boolean queueBackdropDown;

    private int savedCutoutMode = -1;
    private ScreensaverModel.AmbientPalette activePalette = ScreensaverModel.extractAmbientPalette(null);
    private boolean showing;
    private boolean exitingAnimation;
    private boolean keepScreenOnApplied;
    private boolean landscapeMode;
    private int timeoutSeconds = ScreensaverModel.DEFAULT_SECONDS;
    private long lastInteractionAt = SystemClock.uptimeMillis();
    private long enteredAt;
    private int lastShiftStep = -1;
    private long lastElapsedMs;
    private long lastDurationMs;

    private long scrubTargetMs;
    private long pendingSeekMs = -1L;
    private long pendingSeekUntilMs;

    private boolean gestureCaptured;
    private int gestureMode = GESTURE_NONE;
    private int pressedControl = CONTROL_NONE;
    private ScrollView activeScrollTarget;
    private float downRawX;
    private float downRawY;
    private float prevRawY;
    private int touchSlopPx;
    private int minSwipeDistancePx;
    private int minFlingVelocityPx;
    private int minHSwipeDistancePx;
    private VelocityTracker velocityTracker;
    private final Rect hitRect = new Rect();
    private final int[] locBuf = new int[2];
    private final Runnable fadeHintsTask = this::dimChromeHints;
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final Date clockDate = new Date();

    private String renderedTrackKey = "";
    private Boolean renderedPlaying;
    private String lyricTrackKey = "";
    private List<ScreensaverModel.TimedLine> syncedLyrics = Collections.emptyList();
    private String plainLyricsFallback = "";
    private int activeLyricIndex = -1;
    private String shownLyricKey = "";

    final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
            if (queueSheetOpen) {
                closeQueueSheet(true);
                return;
            }
            if (activePage != ScreensaverModel.PAGE_COVER) {
                switchToPage(ScreensaverModel.PAGE_COVER, true);
                return;
            }
            exit(true);
        }
    };

    Screensaver(MainActivity ui) {
        this.ui = ui;
    }

    FrameLayout wrapContentView(LinearLayout root) {
        SharedPreferences prefs = ui.getSharedPreferences("tidal", Context.MODE_PRIVATE);
        timeoutSeconds = ScreensaverModel.normalizeSeconds(
                prefs.getInt(ScreensaverModel.PREF_KEY, ScreensaverModel.DEFAULT_SECONDS));
        visualMode = ScreensaverModel.normalizeVisualMode(
                prefs.getInt(ScreensaverModel.VISUAL_PREF_KEY, ScreensaverModel.VISUAL_VU));
        brightnessMode = ScreensaverModel.normalizeBrightnessMode(
                prefs.getInt(ScreensaverModel.BRIGHTNESS_PREF_KEY, ScreensaverModel.DEFAULT_BRIGHTNESS_MODE));
        ViewConfiguration vc = ViewConfiguration.get(ui);
        touchSlopPx = vc.getScaledTouchSlop();
        minSwipeDistancePx = ui.dp(68);
        minHSwipeDistancePx = ui.dp(56);
        minFlingVelocityPx = Math.max(vc.getScaledMinimumFlingVelocity() * 2, ui.dp(420));
        commentDateFormat = DateFormat.getMediumDateFormat(ui);
        lastInteractionAt = SystemClock.uptimeMillis();
        windowRoot = new FrameLayout(ui);
        windowRoot.setBackgroundColor(ListeningRoomColors.BG);
        windowRoot.addView(root, new FrameLayout.LayoutParams(-1, -1));
        return windowRoot;
    }

    private ViewGroup hostContainer() {
        Window window = ui.getWindow();
        if (window != null && window.getDecorView() instanceof ViewGroup) {
            return (ViewGroup) window.getDecorView();
        }
        return windowRoot;
    }

    int timeoutSeconds() {
        return timeoutSeconds;
    }

    String timeoutLabel() {
        return ScreensaverModel.labelForSeconds(timeoutSeconds);
    }

    void setTimeoutSeconds(int seconds) {
        timeoutSeconds = ScreensaverModel.normalizeSeconds(seconds);
        ui.getSharedPreferences("tidal", Context.MODE_PRIVATE)
                .edit().putInt(ScreensaverModel.PREF_KEY, timeoutSeconds).apply();
        lastInteractionAt = SystemClock.uptimeMillis();
        if (timeoutSeconds == 0 && showing) exit(false);
        tick();
    }

    void chooseTimeout() {
        int current = ScreensaverModel.indexForSeconds(timeoutSeconds);
        ActionSheet.choose(ui, "播放屏保", ScreensaverModel.OPTION_LABELS, current, index -> {
            setTimeoutSeconds(ScreensaverModel.OPTION_SECONDS[index]);
            if (ui.page == Page.SETTINGS) ui.render();
        });
    }

    String brightnessLabel() {
        return ScreensaverModel.brightnessLabel(brightnessMode);
    }

    void chooseBrightnessMode() {
        int current = ScreensaverModel.normalizeBrightnessMode(brightnessMode);
        ActionSheet.choose(ui, "屏保亮度", ScreensaverModel.BRIGHTNESS_LABELS, current, index -> {
            brightnessMode = ScreensaverModel.normalizeBrightnessMode(index);
            ui.getSharedPreferences("tidal", Context.MODE_PRIVATE)
                    .edit().putInt(ScreensaverModel.BRIGHTNESS_PREF_KEY, brightnessMode).apply();
            if (showing) applyDimBrightness(true);
            if (ui.page == Page.SETTINGS) ui.render();
        });
    }

    boolean isShowing() {
        return showing;
    }

    void onStart() {
        lastInteractionAt = SystemClock.uptimeMillis();
        tick();
    }

    void onStop() {
        ui.handler.removeCallbacks(fadeHintsTask);
        ui.handler.removeCallbacks(hideHudToastTask);
        stopVisualLoop();
        cancelGuideRequest();
        cancelCommentsRequest();
        recycleVelocity();
        gestureMode = GESTURE_NONE;
        pendingSeekMs = -1L;
        if (showing || exitingAnimation) exit(false);
        syncKeepScreenOn(false);
    }

    void onWindowFocusChanged(boolean hasFocus) {
        if (hasFocus && !showing) {
            lastInteractionAt = SystemClock.uptimeMillis();
        }
    }

    void onConfigurationChanged() {
        if (!showing) return;
        buildOverlay();
        renderedTrackKey = "";
        renderedPlaying = null;
        lyricTrackKey = "";
        commentsTrackKey = "";
        shownLyricKey = "";
        update();
    }

    boolean interceptTouch(MotionEvent event) {
        int action = event.getActionMasked();
        if (!showing && !gestureCaptured) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                lastInteractionAt = SystemClock.uptimeMillis();
            }
            return false;
        }

        lastInteractionAt = SystemClock.uptimeMillis();
        if (!showing) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                gestureCaptured = false;
                gestureMode = GESTURE_NONE;
                pressedControl = CONTROL_NONE;
                activeScrollTarget = null;
                recycleVelocity();
            }
            return true;
        }

        if (queueSheetOpen) {
            return handleQueueSheetTouch(event);
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                gestureCaptured = true;
                gestureMode = GESTURE_NONE;
                pressedControl = CONTROL_NONE;
                activeScrollTarget = null;
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                prevRawY = downRawY;
                recycleVelocity();
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(event);
                pulseChromeHints();

                int directControl = hitTestControl(downRawX, downRawY);
                if (directControl != CONTROL_NONE) {
                    pressedControl = directControl;
                    setControlPressed(pressedControl, true);
                    return true;
                }

                if (isInsideView(progressHitZone, downRawX, downRawY, ui.dp(14), ui.dp(14)) && canSeekCurrent()) {
                    gestureMode = GESTURE_SCRUB;
                    setScrubVisuals(true);
                    updateScrubFromRawX(downRawX);
                    return true;
                }

                ScrollView pageScroll = currentScrollView();
                if (pageScroll != null && isInsideView(pageScroll, downRawX, downRawY, 0, 0)) {
                    activeScrollTarget = pageScroll;
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!gestureCaptured) return true;
                if (velocityTracker != null) velocityTracker.addMovement(event);
                float rawX = event.getRawX();
                float rawY = event.getRawY();

                if (gestureMode == GESTURE_SCRUB) {
                    updateScrubFromRawX(rawX);
                    return true;
                }

                float dx = rawX - downRawX;
                float dy = rawY - downRawY;

                if (pressedControl != CONTROL_NONE && hitTestControl(rawX, rawY) != pressedControl) {
                    setControlPressed(pressedControl, false);
                    pressedControl = CONTROL_NONE;
                }

                if (gestureMode == GESTURE_NONE) {
                    boolean horiz = Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.15f;
                    boolean vert = Math.abs(dy) > touchSlopPx && Math.abs(dy) > Math.abs(dx) * 1.15f;
                    if (horiz && isInsideView(pageViewport, downRawX, downRawY, ui.dp(24), ui.dp(24))) {
                        cancelPressedControl();
                        gestureMode = GESTURE_SWIPE_H;
                        cancelPageAnimations();
                    } else if (vert) {
                        cancelPressedControl();
                        if (activeScrollTarget != null && canScrollVerticallyAny(activeScrollTarget)) {
                            gestureMode = GESTURE_SCROLL_V;
                            if (activeScrollTarget == lyricsScroll) {
                                lastManualLyricScrollAt = SystemClock.uptimeMillis();
                            }
                        } else if (dy < 0f) {
                            gestureMode = GESTURE_SWIPE_UP;
                            if (overlay != null) overlay.animate().cancel();
                        }
                    }
                }

                if (gestureMode == GESTURE_SWIPE_H) {
                    float adjustedDx = dx;
                    if ((activePage == 0 && dx > 0f) || (activePage == ScreensaverModel.PAGE_COUNT - 1 && dx < 0f)) {
                        adjustedDx = dx * 0.28f;
                    }
                    positionPages(adjustedDx);
                } else if (gestureMode == GESTURE_SCROLL_V && activeScrollTarget != null) {
                    int deltaScroll = Math.round(prevRawY - rawY);
                    if (deltaScroll != 0) {
                        activeScrollTarget.scrollBy(0, deltaScroll);
                        if (activeScrollTarget == lyricsScroll) {
                            lastManualLyricScrollAt = SystemClock.uptimeMillis();
                        }
                    }
                } else if (gestureMode == GESTURE_SWIPE_UP && overlay != null) {
                    float clampedDy = Math.min(0f, dy);
                    int h = Math.max(1, overlay.getHeight());
                    float progress = Math.min(1f, -clampedDy / (h * 0.45f));
                    overlay.setTranslationY(clampedDy * 0.92f);
                    overlay.setAlpha(1f - progress * 0.50f);
                }
                prevRawY = rawY;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (!gestureCaptured) return true;
                gestureCaptured = false;
                float rawX = event.getRawX();
                float rawY = event.getRawY();

                if (gestureMode == GESTURE_SCRUB) {
                    updateScrubFromRawX(rawX);
                    long target = scrubTargetMs;
                    gestureMode = GESTURE_NONE;
                    setScrubVisuals(false);
                    recycleVelocity();
                    commitSeek(target);
                    return true;
                }

                float vx = 0f;
                float vy = 0f;
                if (velocityTracker != null) {
                    velocityTracker.addMovement(event);
                    velocityTracker.computeCurrentVelocity(1000);
                    vx = velocityTracker.getXVelocity();
                    vy = velocityTracker.getYVelocity();
                    recycleVelocity();
                }

                int mode = gestureMode;
                gestureMode = GESTURE_NONE;

                if (mode == GESTURE_SWIPE_H) {
                    float dx = rawX - downRawX;
                    int next = ScreensaverModel.resolveHorizontalSwipe(
                            activePage, ScreensaverModel.PAGE_COUNT, dx, vx, minHSwipeDistancePx, minFlingVelocityPx);
                    switchToPage(next, true);
                    activeScrollTarget = null;
                    return true;
                }

                if (mode == GESTURE_SCROLL_V) {
                    if (activeScrollTarget != null) {
                        activeScrollTarget.fling(Math.round(-vy));
                        if (activeScrollTarget == lyricsScroll) {
                            lastManualLyricScrollAt = SystemClock.uptimeMillis();
                        }
                    }
                    activeScrollTarget = null;
                    return true;
                }

                if (mode == GESTURE_SWIPE_UP) {
                    activeScrollTarget = null;
                    float dy = rawY - downRawY;
                    if (ScreensaverModel.shouldDismissOnSwipeUp(dy, vy, minSwipeDistancePx, minFlingVelocityPx)) {
                        exitBySwipeUp();
                    } else if (overlay != null) {
                        overlay.animate()
                                .translationY(0f)
                                .alpha(1f)
                                .setDuration(220)
                                .setInterpolator(new DecelerateInterpolator())
                                .start();
                    }
                    return true;
                }

                int releasedControl = pressedControl;
                pressedControl = CONTROL_NONE;
                if (releasedControl != CONTROL_NONE) {
                    setControlPressed(releasedControl, false);
                    if (hitTestControl(rawX, rawY) == releasedControl) {
                        dispatchControl(releasedControl);
                        activeScrollTarget = null;
                        return true;
                    }
                }

                // Single tap on a synced lyric row or empty-state action button inside Page 1
                if (activePage == ScreensaverModel.PAGE_LYRICS && activeScrollTarget == lyricsScroll) {
                    if (isInsideView(lyricGuideBtn, rawX, rawY, ui.dp(6), ui.dp(6))) {
                        if (overlay != null) overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        startGuideGeneration();
                        activeScrollTarget = null;
                        return true;
                    }
                    if (isInsideView(lyricMatchBtn, rawX, rawY, ui.dp(6), ui.dp(6))) {
                        if (overlay != null) overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        openLyricsMatcher();
                        activeScrollTarget = null;
                        return true;
                    }
                    if (canSeekCurrent()) {
                        long seekMs = findTappedLyricTimestamp(rawX, rawY);
                        if (seekMs >= 0L) {
                            if (overlay != null) overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                            lastManualLyricScrollAt = 0L;
                            commitSeek(seekMs);
                            activeScrollTarget = null;
                            return true;
                        }
                    }
                }

                // Single tap on "Load More" button inside Page 2 comments list
                if (activePage == ScreensaverModel.PAGE_COMMENTS && activeScrollTarget == commentsScroll
                        && isInsideView(commentsLoadMoreBtn, rawX, rawY, ui.dp(8), ui.dp(8))) {
                    if (overlay != null) overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    loadMoreComments();
                    activeScrollTarget = null;
                    return true;
                }

                activeScrollTarget = null;
                pulseChromeHints();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                gestureCaptured = false;
                int prevMode = gestureMode;
                gestureMode = GESTURE_NONE;
                activeScrollTarget = null;
                if (prevMode == GESTURE_SCRUB) {
                    setScrubVisuals(false);
                    applyProgressWidth();
                } else if (prevMode == GESTURE_SWIPE_H) {
                    switchToPage(activePage, true);
                }
                cancelPressedControl();
                recycleVelocity();
                if (overlay != null && showing) {
                    overlay.animate().translationY(0f).alpha(1f).setDuration(200).start();
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void cancelPressedControl() {
        if (pressedControl != CONTROL_NONE) {
            setControlPressed(pressedControl, false);
            pressedControl = CONTROL_NONE;
        }
    }

    private ScrollView currentScrollView() {
        if (activePage == ScreensaverModel.PAGE_LYRICS) return lyricsScroll;
        if (activePage == ScreensaverModel.PAGE_COMMENTS) return commentsScroll;
        return null;
    }

    private static boolean canScrollVerticallyAny(ScrollView sv) {
        return sv != null && (sv.canScrollVertically(1) || sv.canScrollVertically(-1));
    }

    private long findTappedLyricTimestamp(float rawX, float rawY) {
        if (lyricRowViews.isEmpty() || lyricRowViews.size() != lyricRowTimestamps.size()) return -1L;
        for (int i = 0; i < lyricRowViews.size(); i++) {
            View row = lyricRowViews.get(i);
            if (isInsideView(row, rawX, rawY, 0, ui.dp(2))) {
                return lyricRowTimestamps.get(i);
            }
        }
        return -1L;
    }

    private void recycleVelocity() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private boolean isInsideView(View view, float rawX, float rawY, int slopX, int slopY) {
        if (view == null || !view.isShown()) return false;
        view.getLocationOnScreen(locBuf);
        hitRect.set(locBuf[0] - slopX, locBuf[1] - slopY,
                locBuf[0] + view.getWidth() + slopX,
                locBuf[1] + view.getHeight() + slopY);
        return hitRect.contains(Math.round(rawX), Math.round(rawY));
    }

    private int hitTestControl(float rawX, float rawY) {
        int btnSlop = ui.dp(8);
        if (isInsideView(playPauseButton, rawX, rawY, btnSlop, btnSlop)) return CONTROL_PLAY_PAUSE;
        if (isInsideView(prevButton, rawX, rawY, btnSlop, btnSlop)) return CONTROL_PREV;
        if (isInsideView(nextButton, rawX, rawY, btnSlop, btnSlop)) return CONTROL_NEXT;
        if (isInsideView(favoriteButton, rawX, rawY, btnSlop, btnSlop)) return CONTROL_FAVORITE;
        if (isInsideView(repeatButton, rawX, rawY, btnSlop, btnSlop)) return CONTROL_REPEAT;
        if (isInsideView(statusPill, rawX, rawY, ui.dp(12), ui.dp(12))) return CONTROL_QUEUE;
        if (isInsideView(clockView, rawX, rawY, ui.dp(14), ui.dp(12))) return CONTROL_CLOCK;
        if (isInsideView(exitButton, rawX, rawY, ui.dp(14), ui.dp(14))) return CONTROL_EXIT;
        for (int i = 0; i < pageTabViews.length; i++) {
            if (isInsideView(pageTabViews[i], rawX, rawY, ui.dp(6), ui.dp(8))) {
                return CONTROL_TAB_BASE + i;
            }
        }
        if (activePage == ScreensaverModel.PAGE_COMMENTS) {
            if (isInsideView(commentsHotTab, rawX, rawY, ui.dp(5), ui.dp(8))) return CONTROL_COMMENTS_HOT;
            if (isInsideView(commentsLatestTab, rawX, rawY, ui.dp(5), ui.dp(8))) return CONTROL_COMMENTS_LATEST;
            if (isInsideView(commentsRematchBtn, rawX, rawY, ui.dp(6), ui.dp(8))) return CONTROL_COMMENTS_REMATCH;
        }
        if (activePage == ScreensaverModel.PAGE_VISUAL) {
            for (int i = 0; i < visualModeTabs.length; i++) {
                if (isInsideView(visualModeTabs[i], rawX, rawY, ui.dp(5), ui.dp(8))) {
                    return CONTROL_VISUAL_MODE_BASE + i;
                }
            }
        }
        return CONTROL_NONE;
    }

    private void setControlPressed(int control, boolean pressed) {
        View target = null;
        if (control >= CONTROL_TAB_BASE && control < CONTROL_TAB_BASE + ScreensaverModel.PAGE_COUNT) {
            target = pageTabViews[control - CONTROL_TAB_BASE];
        } else if (control >= CONTROL_VISUAL_MODE_BASE
                && control < CONTROL_VISUAL_MODE_BASE + ScreensaverModel.VISUAL_COUNT) {
            target = visualModeTabs[control - CONTROL_VISUAL_MODE_BASE];
        } else {
            switch (control) {
                case CONTROL_EXIT:
                    target = exitButton;
                    if (exitButton != null) {
                        exitButton.setBackground(ui.shapeWithStroke(
                                pressed ? GLASS_PILL_PRESSED : GLASS_PILL_BG,
                                pressed ? activePalette.luminousAccent : GLASS_PILL_STROKE, 1, 19));
                    }
                    break;
                case CONTROL_QUEUE:
                    target = statusPill;
                    if (statusPill != null) {
                        statusPill.setBackground(ui.shapeWithStroke(
                                pressed ? GLASS_PILL_PRESSED : GLASS_PILL_BG,
                                pressed ? activePalette.luminousAccent : GLASS_PILL_STROKE, 1, 16));
                    }
                    break;
                case CONTROL_CLOCK:
                    target = clockView;
                    break;
                case CONTROL_COMMENTS_HOT:
                    target = commentsHotTab;
                    break;
                case CONTROL_COMMENTS_LATEST:
                    target = commentsLatestTab;
                    break;
                case CONTROL_COMMENTS_REMATCH:
                    target = commentsRematchBtn;
                    break;
                case CONTROL_FAVORITE:
                    target = favoriteButton;
                    if (favoriteButton != null) {
                        favoriteButton.setBackground(ui.shape(pressed ? 0x24ffffff : 0x00000000, 22));
                    }
                    break;
                case CONTROL_REPEAT:
                    target = repeatButton;
                    if (repeatButton != null) {
                        repeatButton.setBackground(ui.shape(pressed ? 0x24ffffff : 0x00000000, 22));
                    }
                    break;
                case CONTROL_PREV:
                    target = prevButton;
                    if (prevButton != null) {
                        prevButton.setBackground(ui.shape(pressed ? 0x2cffffff : 0x0effffff, 27));
                    }
                    break;
                case CONTROL_NEXT:
                    target = nextButton;
                    if (nextButton != null) {
                        nextButton.setBackground(ui.shape(pressed ? 0x2cffffff : 0x0effffff, 27));
                    }
                    break;
                case CONTROL_PLAY_PAUSE:
                    target = playPauseButton;
                    if (playPauseButton != null) {
                        playPauseButton.setBackground(ui.shape(pressed ? PLAY_BTN_PRESSED : PLAY_BTN_BG, 33));
                    }
                    break;
                default:
                    break;
            }
        }
        if (target != null) {
            float scale = pressed ? 0.90f : 1f;
            target.animate().scaleX(scale).scaleY(scale).setDuration(pressed ? 85 : 150).start();
        }
    }

    private void dispatchControl(int control) {
        if (overlay != null) {
            overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
        if (control >= CONTROL_TAB_BASE && control < CONTROL_TAB_BASE + ScreensaverModel.PAGE_COUNT) {
            switchToPage(control - CONTROL_TAB_BASE, true);
            return;
        }
        if (control >= CONTROL_VISUAL_MODE_BASE
                && control < CONTROL_VISUAL_MODE_BASE + ScreensaverModel.VISUAL_COUNT) {
            setVisualMode(control - CONTROL_VISUAL_MODE_BASE);
            return;
        }
        switch (control) {
            case CONTROL_EXIT:
                exit(true);
                break;
            case CONTROL_QUEUE:
                openQueueSheet();
                break;
            case CONTROL_CLOCK:
                cycleBrightnessMode();
                break;
            case CONTROL_COMMENTS_HOT:
                setCommentsTab(true);
                break;
            case CONTROL_COMMENTS_LATEST:
                setCommentsTab(false);
                break;
            case CONTROL_COMMENTS_REMATCH:
                openCommentRematchPicker();
                break;
            case CONTROL_FAVORITE:
                toggleCurrentFavorite();
                break;
            case CONTROL_REPEAT:
                ui.remoteScreens.control("repeat");
                updateQuickControls();
                break;
            case CONTROL_PREV:
                pendingSeekMs = -1L;
                ui.remoteScreens.control("previous");
                break;
            case CONTROL_NEXT:
                pendingSeekMs = -1L;
                ui.remoteScreens.control("next");
                break;
            case CONTROL_PLAY_PAUSE: {
                boolean nextPlaying = !(renderedPlaying != null ? renderedPlaying : isActivelyPlaying());
                applyPlayingVisualState(nextPlaying, true);
                ui.remoteScreens.control("toggle");
                break;
            }
            default:
                break;
        }
    }

    private void switchToPage(int targetPage, boolean animate) {
        int clamped = Math.max(0, Math.min(ScreensaverModel.PAGE_COUNT - 1, targetPage));
        activePage = clamped;
        updatePageTabStyles();

        int width = pageViewport == null ? 0 : pageViewport.getWidth();
        if (width <= 0) {
            for (int i = 0; i < pages.length; i++) {
                if (pages[i] != null) {
                    pages[i].setVisibility(i == activePage ? View.VISIBLE : View.INVISIBLE);
                    pages[i].setTranslationX(0f);
                }
            }
        } else {
            for (int i = 0; i < pages.length; i++) {
                View p = pages[i];
                if (p == null) continue;
                float destX = (i - activePage) * width;
                p.setVisibility(View.VISIBLE);
                p.animate().cancel();
                if (animate) {
                    int idx = i;
                    p.animate()
                            .translationX(destX)
                            .setDuration(240)
                            .setInterpolator(new DecelerateInterpolator())
                            .withEndAction(() -> {
                                if (pages[idx] != null && idx != activePage && gestureMode != GESTURE_SWIPE_H) {
                                    pages[idx].setVisibility(View.INVISIBLE);
                                }
                            }).start();
                } else {
                    p.setTranslationX(destX);
                    p.setVisibility(i == activePage ? View.VISIBLE : View.INVISIBLE);
                }
            }
        }

        if (activePage == ScreensaverModel.PAGE_LYRICS) {
            lastManualLyricScrollAt = 0L;
            scrollFullLyricsToActive(false);
        } else if (activePage == ScreensaverModel.PAGE_COMMENTS) {
            ensureCurrentCommentsLoaded();
        }
        syncVisualLoopState();
    }

    private void cancelPageAnimations() {
        for (View p : pages) {
            if (p != null) p.animate().cancel();
        }
    }

    private void positionPages(float dragOffsetX) {
        if (pageViewport == null) return;
        int width = pageViewport.getWidth();
        if (width <= 0) return;
        for (int i = 0; i < pages.length; i++) {
            View p = pages[i];
            if (p == null) continue;
            float x = (i - activePage) * width + dragOffsetX;
            p.setVisibility(Math.abs(x) < width * 1.25f ? View.VISIBLE : View.INVISIBLE);
            p.setTranslationX(x);
        }
    }

    private void updatePageTabStyles() {
        for (int i = 0; i < pageTabViews.length; i++) {
            TextView tab = pageTabViews[i];
            if (tab == null) continue;
            boolean selected = i == activePage;
            tab.setTextColor(selected ? activePalette.luminousAccent : 0x7ae4eaf2);
            tab.setTypeface(Typeface.create("sans-serif", selected ? Typeface.BOLD : Typeface.NORMAL));
            tab.setBackground(selected
                    ? ui.shapeWithStroke(activePalette.pillBg,
                    (0x4a << 24) | (activePalette.luminousAccent & 0x00ffffff), 1, 12)
                    : null);
        }
    }

    private boolean canSeekCurrent() {
        if (lastDurationMs <= 0L) return false;
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            return state != null && state.seekable && state.durationMs > 0;
        }
        PlaybackService service = ui.playback;
        return service != null && !service.loading
                && service.player.isCurrentMediaItemSeekable()
                && service.player.getDuration() > 0;
    }

    private void updateScrubFromRawX(float rawX) {
        if (progressTrack == null || lastDurationMs <= 0L) return;
        progressTrack.getLocationOnScreen(locBuf);
        int width = progressTrack.getWidth();
        if (width <= 0) return;
        scrubTargetMs = ScreensaverModel.scrubTargetMs(rawX, locBuf[0], width, lastDurationMs);
        applyProgressWidth();
        if (elapsedView != null) {
            String preview = UiKit.formatTime(scrubTargetMs);
            if (!TextUtils.equals(elapsedView.getText(), preview)) elapsedView.setText(preview);
        }
    }

    private void setScrubVisuals(boolean active) {
        if (progressDot != null) {
            float s = active ? 1.45f : 1f;
            progressDot.animate().scaleX(s).scaleY(s).setDuration(120).start();
        }
        if (progressTrack != null) {
            progressTrack.animate().scaleY(active ? 1.45f : 1f).setDuration(120).start();
        }
        if (elapsedView != null) {
            elapsedView.setTextColor(active ? activePalette.luminousAccent : INK_SECONDARY);
        }
    }

    private void commitSeek(long targetMs) {
        if (lastDurationMs <= 0L) return;
        long clamped = Math.max(0L, Math.min(lastDurationMs, targetMs));
        pendingSeekMs = clamped;
        pendingSeekUntilMs = SystemClock.uptimeMillis() + SEEK_HOLD_MS;
        lastElapsedMs = clamped;
        applyProgressWidth();
        if (elapsedView != null) elapsedView.setText(UiKit.formatTime(clamped));

        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            if (state == null || !state.seekable || state.durationMs <= 0) return;
            try {
                ui.devices.send(new JSONObject().put("op", "seek").put("ms", Math.min(state.durationMs, clamped)));
            } catch (org.json.JSONException ignored) {}
            return;
        }
        PlaybackService service = ui.playback;
        if (service == null || service.loading || !service.player.isCurrentMediaItemSeekable()) return;
        long duration = service.player.getDuration();
        if (duration > 0) {
            service.player.seekTo(Math.min(duration, clamped));
        }
    }

    private void pulseChromeHints() {
        ui.handler.removeCallbacks(fadeHintsTask);
        if (exitButton != null) exitButton.animate().alpha(1f).setDuration(160).start();
        if (swipeHintBox != null) swipeHintBox.animate().alpha(0.85f).setDuration(160).start();
        ui.handler.postDelayed(fadeHintsTask, 3200);
    }

    private void dimChromeHints() {
        if (!showing) return;
        if (exitButton != null) exitButton.animate().alpha(0.62f).setDuration(550).start();
        if (swipeHintBox != null) swipeHintBox.animate().alpha(0.38f).setDuration(550).start();
    }

    boolean interceptKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (isHardwareMediaOrVolumeKey(code)) return false;
        if (showing) {
            if (code == KeyEvent.KEYCODE_BACK) return false;
            lastInteractionAt = SystemClock.uptimeMillis();
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                exit(true);
            }
            return true;
        }
        lastInteractionAt = SystemClock.uptimeMillis();
        return false;
    }

    private static boolean isHardwareMediaOrVolumeKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                return true;
            default:
                return false;
        }
    }

    boolean isActivelyPlaying() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            return state != null && state.current() != null && state.playing;
        }
        PlaybackService service = ui.playback;
        if (service == null || service.current() == null) return false;
        return service.loading ? service.intendedPlay
                : service.player.getPlayWhenReady() && service.player.getPlaybackState() != Player.STATE_ENDED;
    }

    void tick() {
        boolean playing = isActivelyPlaying();
        syncKeepScreenOn(playing);
        long now = SystemClock.uptimeMillis();
        if (!showing) {
            if (!ScreensaverModel.canAccumulateIdle(
                    timeoutSeconds, ui.started, ui.hasWindowFocus(), ui.keyboardHidden, playing)) {
                lastInteractionAt = now;
                return;
            }
            if (ScreensaverModel.shouldEnter(timeoutSeconds, ui.started, ui.hasWindowFocus(),
                    ui.keyboardHidden, playing, false, now - lastInteractionAt)) {
                enter();
            }
            return;
        }
        update();
        applyPixelShift(now);
    }

    void enter() {
        ViewGroup host = hostContainer();
        if (showing || host == null || ui.isDestroyed()) return;
        showing = true;
        exitingAnimation = false;
        queueSheetOpen = false;
        gestureMode = GESTURE_NONE;
        pendingSeekMs = -1L;
        activePage = ScreensaverModel.PAGE_COVER;
        enteredAt = SystemClock.uptimeMillis();
        lastShiftStep = 0;
        renderedTrackKey = "";
        renderedPlaying = null;
        lyricTrackKey = "";
        commentsTrackKey = "";
        syncedLyrics = Collections.emptyList();
        plainLyricsFallback = "";
        activeLyricIndex = -1;
        highlightedFullLyricRow = -1;
        shownLyricKey = "";
        backCallback.setEnabled(true);
        ui.nowPlaying.spectrum.park();
        if (ui.root != null) {
            ui.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        syncKeepScreenOn(isActivelyPlaying());
        applyImmersiveBars(true);
        applyDimBrightness(true);
        buildOverlay();
        overlay.setAlpha(0f);
        overlay.setTranslationY(0f);
        overlay.animate().alpha(1f).setDuration(260).start();
        pulseChromeHints();
        update();
    }

    private void exitBySwipeUp() {
        if (!showing) return;
        int h = overlay != null && overlay.getHeight() > 0 ? overlay.getHeight() : ui.dp(400);
        finishExitState();
        if (overlay != null) {
            exitingAnimation = true;
            FrameLayout closing = overlay;
            closing.animate().cancel();
            closing.animate()
                    .translationY(-h * 0.42f)
                    .alpha(0f)
                    .setDuration(200)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        exitingAnimation = false;
                        if (!showing && closing.getParent() instanceof ViewGroup) {
                            ((ViewGroup) closing.getParent()).removeView(closing);
                            if (overlay == closing) clearOverlayRefs();
                            ui.syncWindowInsets();
                        }
                    }).start();
        } else {
            removeOverlayNow();
        }
    }

    void exit(boolean animate) {
        if (!showing && !exitingAnimation) return;
        finishExitState();
        if (animate && overlay != null) {
            exitingAnimation = true;
            FrameLayout closing = overlay;
            closing.animate().cancel();
            closing.animate()
                    .translationY(-ui.dp(36))
                    .alpha(0f)
                    .setDuration(190)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        exitingAnimation = false;
                        if (!showing && closing.getParent() instanceof ViewGroup) {
                            ((ViewGroup) closing.getParent()).removeView(closing);
                            if (overlay == closing) clearOverlayRefs();
                            ui.syncWindowInsets();
                        }
                    }).start();
        } else {
            exitingAnimation = false;
            removeOverlayNow();
        }
    }

    private void finishExitState() {
        showing = false;
        queueSheetOpen = false;
        queueClosePressed = false;
        queueBackdropDown = false;
        gestureMode = GESTURE_NONE;
        pendingSeekMs = -1L;
        pressedControl = CONTROL_NONE;
        activeScrollTarget = null;
        stopVisualLoop();
        cancelGuideRequest();
        cancelCommentsRequest();
        ui.handler.removeCallbacks(fadeHintsTask);
        ui.handler.removeCallbacks(hideHudToastTask);
        lastInteractionAt = SystemClock.uptimeMillis();
        backCallback.setEnabled(false);
        if (ui.root != null) {
            ui.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
        applyDimBrightness(false);
        applyImmersiveBars(false);
        syncKeepScreenOn(isActivelyPlaying());
        if (ui.started && ui.page == Page.PLAYER && ui.spectrumMode) {
            ui.nowPlaying.spectrum.start();
        }
    }

    private void cancelCommentsRequest() {
        if (commentsRequest != null) {
            commentsRequest.cancel(true);
            commentsRequest = null;
        }
    }

    private void removeOverlayNow() {
        if (overlay != null) {
            overlay.animate().cancel();
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
        }
        clearOverlayRefs();
        if (!showing) ui.syncWindowInsets();
    }

    private void clearOverlayRefs() {
        overlay = null;
        ambientBackView = null;
        ambientView = null;
        lastAmbientBitmap = null;
        washScrimView = null;
        stageShell = null;
        topBar = null;
        statusPill = null;
        statusDot = null;
        statusLabel = null;
        clockView = null;
        exitButton = null;
        hudToastView = null;
        pageViewport = null;
        for (int i = 0; i < pages.length; i++) pages[i] = null;
        for (int i = 0; i < pageTabViews.length; i++) pageTabViews[i] = null;
        coverPage = null;
        coverStageBox = null;
        coverGlowView = null;
        coverFrame = null;
        coverView = null;
        composerView = null;
        titleView = null;
        movementView = null;
        artistAlbumView = null;
        lyricBox = null;
        lyricView = null;
        lyricTransView = null;
        lyricsPage = null;
        lyricsMiniCover = null;
        lyricsHeaderTitle = null;
        lyricsHeaderSub = null;
        lyricsScroll = null;
        lyricsList = null;
        lyricRowViews.clear();
        lyricRowMainViews.clear();
        lyricRowTransViews.clear();
        lyricRowTimestamps.clear();
        highlightedFullLyricRow = -1;
        lyricGuideBtn = null;
        lyricMatchBtn = null;
        showingGuide = false;
        generatingGuide = false;
        commentsPage = null;
        commentsMiniCover = null;
        commentsHeaderTitle = null;
        commentsHeaderSub = null;
        commentsHotTab = null;
        commentsLatestTab = null;
        commentsRematchBtn = null;
        commentsLoadMoreBtn = null;
        commentsScroll = null;
        commentsList = null;
        visualPage = null;
        visualMiniCover = null;
        visualHeaderTitle = null;
        visualHeaderSub = null;
        for (int i = 0; i < visualModeTabs.length; i++) visualModeTabs[i] = null;
        visualView = null;
        progressHitZone = null;
        progressTrack = null;
        progressFill = null;
        progressDot = null;
        elapsedView = null;
        audioSpecView = null;
        durationView = null;
        favoriteButton = null;
        favoriteIcon = null;
        prevButton = null;
        prevIcon = null;
        playPauseButton = null;
        playPauseIcon = null;
        nextButton = null;
        nextIcon = null;
        repeatButton = null;
        repeatIcon = null;
        swipeHintBox = null;
        queueBackdrop = null;
        queueSheet = null;
        queueHeaderSub = null;
        queueCloseButton = null;
        queueScroll = null;
        queueList = null;
        queueRowViews.clear();
        queueRowIndices.clear();
        queueSheetOpen = false;
        renderedPlaying = null;
    }

    private void buildOverlay() {
        removeOverlayNow();
        ViewGroup host = hostContainer();
        if (host == null) return;

        overlay = new FrameLayout(ui);
        overlay.setBackgroundColor(CANVAS_BG);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setContentDescription("听音室播放屏保，左右滑切换封面歌词热评，上滑或点击右上角收起");

        Configuration config = ui.getResources().getConfiguration();
        landscapeMode = config.screenWidthDp > config.screenHeightDp && config.screenWidthDp >= 480;
        int screenW = ui.getResources().getDisplayMetrics().widthPixels;
        int screenH = ui.getResources().getDisplayMetrics().heightPixels;

        // Layer 1: Dual stacked full-bleed blurred album artwork for smooth 420ms crossfade
        ambientBackView = new ImageView(ui);
        ambientBackView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ambientBackView.setAlpha(0.68f);
        overlay.addView(ambientBackView, new FrameLayout.LayoutParams(-1, -1));

        ambientView = new ImageView(ui);
        ambientView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ambientView.setAlpha(0.68f);
        overlay.addView(ambientView, new FrameLayout.LayoutParams(-1, -1));

        // Layer 2: Multi-stop tinted velvet atmospheric scrim for cinematic depth & AAA contrast
        washScrimView = new View(ui);
        applyAmbientScrim(activePalette);
        overlay.addView(washScrimView, new FrameLayout.LayoutParams(-1, -1));

        // Layer 3: Foreground listening-room shell
        LinearLayout shell = ui.column();
        shell.setClipChildren(false);
        shell.setClipToPadding(false);
        int padH = ui.dp(landscapeMode ? 32 : 24);
        int padTop = ui.dp(landscapeMode ? 12 : 18);
        int padBottom = ui.dp(10);
        shell.setPadding(padH, padTop, padH, padBottom);
        overlay.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets cutout = insets.getInsets(WindowInsets.Type.displayCutout());
                shell.setPadding(padH + cutout.left, padTop + cutout.top,
                        padH + cutout.right, padBottom + cutout.bottom);
            }
            return insets;
        });

        // Top Bar: subtle frosted status pill (left) + centered live clock + circular close button (right)
        topBar = new FrameLayout(ui);
        topBar.setMinimumHeight(ui.dp(38));

        statusPill = ui.row();
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setPadding(ui.dp(11), ui.dp(6), ui.dp(11), ui.dp(6));
        statusPill.setBackground(ui.shapeWithStroke(GLASS_PILL_BG, GLASS_PILL_STROKE, 1, 16));
        statusPill.setContentDescription("查看播放列表");

        statusDot = new View(ui);
        statusDot.setBackground(ui.shape(activePalette.luminousAccent, 4));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(ui.dp(6), ui.dp(6));
        dotLp.setMarginEnd(ui.dp(7));
        statusPill.addView(statusDot, dotLp);

        statusLabel = ui.single("正在播放", 12, INK_SECONDARY, true);
        statusLabel.setLetterSpacing(0.03f);
        statusPill.addView(statusLabel, new LinearLayout.LayoutParams(-2, -2));

        ImageView pillQueueIcon = new ImageView(ui);
        pillQueueIcon.setImageDrawable(new PlayerIcon("queue", 0xa8e4eaf2, ui.dp(12)));
        LinearLayout.LayoutParams pqLp = new LinearLayout.LayoutParams(ui.dp(12), ui.dp(12));
        pqLp.setMarginStart(ui.dp(7));
        statusPill.addView(pillQueueIcon, pqLp);
        topBar.addView(statusPill, new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));

        clockView = ui.single("", 13, 0xc4f0f4f8, true);
        clockView.setFontFeatureSettings("tnum");
        clockView.setLetterSpacing(0.06f);
        topBar.addView(clockView, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        exitButton = new FrameLayout(ui);
        exitButton.setBackground(ui.shapeWithStroke(GLASS_PILL_BG, GLASS_PILL_STROKE, 1, 19));
        exitButton.setContentDescription("退出屏保");
        ImageView closeIcon = new ImageView(ui);
        closeIcon.setImageDrawable(new PlayerIcon("close", 0xe0f0f4f8, ui.dp(14)));
        exitButton.addView(closeIcon, new FrameLayout.LayoutParams(ui.dp(14), ui.dp(14), Gravity.CENTER));
        topBar.addView(exitButton, new FrameLayout.LayoutParams(ui.dp(38), ui.dp(38), Gravity.END | Gravity.CENTER_VERTICAL));
        shell.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        // Pixel-shifted stage wrapper containing the 3 swipeable pages
        stageShell = ui.column();
        stageShell.setClipChildren(false);
        stageShell.setClipToPadding(false);

        pageViewport = new FrameLayout(ui);
        pageViewport.setClipChildren(true);

        int estW = Math.max(ui.dp(240), screenW - padH * 2);
        int estViewportH = Math.max(ui.dp(240), screenH - padTop - padBottom - ui.dp(220));
        int coverSize = computeCoverSize(landscapeMode, estW, estViewportH);

        pages[ScreensaverModel.PAGE_COVER] = buildCoverPage(coverSize);
        pages[ScreensaverModel.PAGE_LYRICS] = buildFullLyricsPage();
        pages[ScreensaverModel.PAGE_COMMENTS] = buildCommentsPage();
        pages[ScreensaverModel.PAGE_VISUAL] = buildVisualPage();

        for (int i = 0; i < pages.length; i++) {
            pageViewport.addView(pages[i], new FrameLayout.LayoutParams(-1, -1));
        }

        pageViewport.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            int h = b - t;
            if (w <= 0 || h <= 0) return;
            if (w != or - ol && gestureMode != GESTURE_SWIPE_H) {
                switchToPage(activePage, false);
            }
            if (coverFrame != null && coverStageBox != null) {
                int updatedSize = computeCoverSize(landscapeMode, w, h);
                ViewGroup.LayoutParams boxLp = coverStageBox.getLayoutParams();
                if (boxLp.width != updatedSize || boxLp.height != updatedSize) {
                    boxLp.width = updatedSize;
                    boxLp.height = updatedSize;
                    coverStageBox.setLayoutParams(boxLp);

                    ViewGroup.LayoutParams frameLp = coverFrame.getLayoutParams();
                    frameLp.width = updatedSize;
                    frameLp.height = updatedSize;
                    coverFrame.setLayoutParams(frameLp);

                    if (coverGlowView != null) {
                        int glow = updatedSize + ui.dp(36);
                        ViewGroup.LayoutParams glowLp = coverGlowView.getLayoutParams();
                        glowLp.width = glow;
                        glowLp.height = glow;
                        coverGlowView.setLayoutParams(glowLp);
                        applyCoverGlow(activePalette.glowHalo);
                    }
                }
            }
        });

        stageShell.addView(pageViewport, new LinearLayout.LayoutParams(-1, 0, 1));
        shell.addView(stageShell, new LinearLayout.LayoutParams(-1, 0, 1));

        // Minimal frosted page-switcher bar (封面 · 歌词 · 热评)
        LinearLayout pageTabsRow = ui.row();
        pageTabsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(-2, -2);
        tabsLp.gravity = Gravity.CENTER_HORIZONTAL;
        tabsLp.topMargin = ui.dp(4);
        tabsLp.bottomMargin = ui.dp(8);
        for (int i = 0; i < ScreensaverModel.PAGE_COUNT; i++) {
            TextView tab = ui.single(ScreensaverModel.PAGE_LABELS[i], 11, 0x7ae4eaf2, false);
            tab.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
            tab.setLetterSpacing(0.05f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (i > 0) lp.setMarginStart(ui.dp(6));
            pageTabsRow.addView(tab, lp);
            pageTabViews[i] = tab;
        }
        shell.addView(pageTabsRow, tabsLp);

        // Persistent Bottom Controls Dock (always accessible on Cover, Lyrics, and Comments)
        LinearLayout controlsDock = buildControlsDock();
        shell.addView(controlsDock, new LinearLayout.LayoutParams(-1, -2));

        // Ultra-minimal bottom swipe pill
        swipeHintBox = ui.column();
        swipeHintBox.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hintBoxLp = new LinearLayout.LayoutParams(-2, -2);
        hintBoxLp.gravity = Gravity.CENTER_HORIZONTAL;
        hintBoxLp.topMargin = ui.dp(landscapeMode ? 4 : 8);
        View pillHandle = new View(ui);
        pillHandle.setBackground(ui.shape(0x48ffffff, 2));
        swipeHintBox.addView(pillHandle, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(3)));
        shell.addView(swipeHintBox, hintBoxLp);

        seedInitialCoverDrawable(coverView);
        syncMiniCoverDrawables();
        updatePageTabStyles();
        switchToPage(activePage, false);

        overlay.addView(shell, new FrameLayout.LayoutParams(-1, -1));

        // Floating frosted HUD toast (e.g. brightness preset feedback)
        hudToastView = ui.single("", 12, INK_PRIMARY, true);
        hudToastView.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        hudToastView.setBackground(ui.shapeWithStroke(0xd0141820, 0x38ffffff, 1, 16));
        hudToastView.setElevation(ui.dp(12));
        hudToastView.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hudLp.topMargin = ui.dp(66);
        overlay.addView(hudToastView, hudLp);

        buildQueueSheetOverlay(screenH);
        overlay.addView(queueBackdrop, new FrameLayout.LayoutParams(-1, -1));
        host.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.requestApplyInsets();
    }

    private LinearLayout buildCoverPage(int coverSize) {
        coverPage = new LinearLayout(ui);
        coverPage.setOrientation(landscapeMode ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        coverPage.setGravity(landscapeMode ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL);
        coverPage.setClipChildren(false);
        coverPage.setClipToPadding(false);

        coverStageBox = new FrameLayout(ui);
        coverStageBox.setClipChildren(false);
        coverStageBox.setClipToPadding(false);

        coverGlowView = new View(ui);
        applyCoverGlow(activePalette.glowHalo);
        int glowSize = coverSize + ui.dp(36);
        coverStageBox.addView(coverGlowView, new FrameLayout.LayoutParams(glowSize, glowSize, Gravity.CENTER));

        coverFrame = new FrameLayout(ui);
        coverFrame.setBackground(ui.shape(0xff141820, 18));
        coverFrame.setClipToOutline(true);
        coverFrame.setElevation(ui.dp(20));

        coverView = new ImageView(ui) {
            @Override public void setImageBitmap(Bitmap bm) {
                super.setImageBitmap(bm);
                refreshPaletteAndAmbient(getDrawable());
                syncMiniCoverDrawables();
            }
            @Override public void setImageDrawable(Drawable drawable) {
                super.setImageDrawable(drawable);
                refreshPaletteAndAmbient(drawable);
                syncMiniCoverDrawables();
            }
        };
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverFrame.addView(coverView, new FrameLayout.LayoutParams(-1, -1));

        View specularRim = new View(ui);
        specularRim.setBackground(ui.shapeWithStroke(0x00000000, 0x26ffffff, 1, 18));
        coverFrame.addView(specularRim, new FrameLayout.LayoutParams(-1, -1));
        coverStageBox.addView(coverFrame, new FrameLayout.LayoutParams(coverSize, coverSize, Gravity.CENTER));

        LinearLayout metaCol = ui.column();
        int textGravity = landscapeMode ? Gravity.START : Gravity.CENTER_HORIZONTAL;
        metaCol.setGravity(textGravity);

        composerView = ui.text("", 12, activePalette.luminousAccent, true);
        composerView.setGravity(textGravity);
        composerView.setLetterSpacing(0.06f);
        composerView.setMaxLines(1);
        composerView.setEllipsize(TextUtils.TruncateAt.END);
        composerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(-1, -2);
        compLp.bottomMargin = ui.dp(3);
        metaCol.addView(composerView, compLp);

        titleView = new TextView(ui);
        titleView.setTextSize(21);
        titleView.setTextColor(INK_PRIMARY);
        titleView.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        titleView.setGravity(textGravity);
        titleView.setMaxLines(3);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setLineSpacing(0f, 1.12f);
        titleView.setShadowLayer(ui.dp(6), 0f, ui.dp(2), 0x55000000);
        metaCol.addView(titleView, new LinearLayout.LayoutParams(-1, -2));

        movementView = ui.text("", 13, activePalette.luminousAccent, true);
        movementView.setGravity(textGravity);
        movementView.setMaxLines(2);
        movementView.setEllipsize(TextUtils.TruncateAt.END);
        movementView.setVisibility(View.GONE);
        LinearLayout.LayoutParams movLp = new LinearLayout.LayoutParams(-1, -2);
        movLp.topMargin = ui.dp(4);
        metaCol.addView(movementView, movLp);

        artistAlbumView = ui.text("", 14, INK_SECONDARY, false);
        artistAlbumView.setGravity(textGravity);
        artistAlbumView.setMaxLines(2);
        artistAlbumView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams artistLp = new LinearLayout.LayoutParams(-1, -2);
        artistLp.topMargin = ui.dp(5);
        metaCol.addView(artistAlbumView, artistLp);

        // Luminous synced lyric preview on Cover page
        lyricBox = ui.column();
        lyricBox.setGravity(textGravity);
        lyricBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams lyricBoxLp = new LinearLayout.LayoutParams(-1, -2);
        lyricBoxLp.topMargin = ui.dp(12);

        lyricView = ui.text("", 16, activePalette.luminousAccent, true);
        lyricView.setTextSize(16.5f);
        lyricView.setGravity(textGravity);
        lyricView.setMaxLines(2);
        lyricView.setEllipsize(TextUtils.TruncateAt.END);
        lyricView.setLineSpacing(0f, 1.18f);
        lyricView.setShadowLayer(ui.dp(6), 0f, ui.dp(2), 0x55000000);
        lyricBox.addView(lyricView, new LinearLayout.LayoutParams(-1, -2));

        lyricTransView = ui.text("", 13, 0x6ce4eaf2, false);
        lyricTransView.setGravity(textGravity);
        lyricTransView.setMaxLines(1);
        lyricTransView.setEllipsize(TextUtils.TruncateAt.END);
        lyricTransView.setVisibility(View.GONE);
        LinearLayout.LayoutParams transLp = new LinearLayout.LayoutParams(-1, -2);
        transLp.topMargin = ui.dp(3);
        lyricBox.addView(lyricTransView, transLp);
        metaCol.addView(lyricBox, lyricBoxLp);

        if (landscapeMode) {
            coverPage.addView(coverStageBox, new LinearLayout.LayoutParams(coverSize, coverSize));
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(0, -2, 1);
            metaLp.setMarginStart(ui.dp(30));
            coverPage.addView(metaCol, metaLp);
        } else {
            coverPage.addView(new View(ui), new LinearLayout.LayoutParams(1, 0, 0.8f));
            LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(coverSize, coverSize);
            coverLp.gravity = Gravity.CENTER_HORIZONTAL;
            coverPage.addView(coverStageBox, coverLp);
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(-1, -2);
            metaLp.topMargin = ui.dp(16);
            coverPage.addView(metaCol, metaLp);
            coverPage.addView(new View(ui), new LinearLayout.LayoutParams(1, 0, 1.0f));
        }
        return coverPage;
    }

    private LinearLayout buildFullLyricsPage() {
        lyricsPage = ui.column();
        lyricsPage.setPadding(0, ui.dp(10), 0, ui.dp(4));

        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(10));

        FrameLayout thumbWrap = new FrameLayout(ui);
        thumbWrap.setBackground(ui.shape(0xff141820, 8));
        thumbWrap.setClipToOutline(true);
        lyricsMiniCover = new ImageView(ui);
        lyricsMiniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbWrap.addView(lyricsMiniCover, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
        thumbLp.setMarginEnd(ui.dp(12));
        header.addView(thumbWrap, thumbLp);

        LinearLayout info = ui.column();
        lyricsHeaderTitle = ui.single("", 15, INK_PRIMARY, true);
        lyricsHeaderSub = ui.single("", 12, INK_MUTED, false);
        info.addView(lyricsHeaderTitle);
        info.addView(lyricsHeaderSub);
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        lyricsPage.addView(header, new LinearLayout.LayoutParams(-1, -2));

        lyricsScroll = new ScrollView(ui);
        lyricsScroll.setVerticalScrollBarEnabled(false);
        lyricsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        lyricsScroll.setVerticalFadingEdgeEnabled(true);
        lyricsScroll.setFadingEdgeLength(ui.dp(28));

        lyricsList = ui.column();
        lyricsList.setGravity(Gravity.CENTER_HORIZONTAL);
        lyricsList.setPadding(ui.dp(6), ui.dp(36), ui.dp(6), ui.dp(48));
        lyricsScroll.addView(lyricsList, new FrameLayout.LayoutParams(-1, -2));
        lyricsPage.addView(lyricsScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return lyricsPage;
    }

    private LinearLayout buildCommentsPage() {
        commentsPage = ui.column();
        commentsPage.setPadding(0, ui.dp(10), 0, ui.dp(4));

        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(10));

        FrameLayout thumbWrap = new FrameLayout(ui);
        thumbWrap.setBackground(ui.shape(0xff141820, 8));
        thumbWrap.setClipToOutline(true);
        commentsMiniCover = new ImageView(ui);
        commentsMiniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbWrap.addView(commentsMiniCover, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
        thumbLp.setMarginEnd(ui.dp(12));
        header.addView(thumbWrap, thumbLp);

        LinearLayout info = ui.column();
        commentsHeaderTitle = ui.single("网易云热评", 14, INK_PRIMARY, true);
        commentsHeaderSub = ui.single("", 11, INK_MUTED, false);
        info.addView(commentsHeaderTitle);
        info.addView(commentsHeaderSub);
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout tabWrap = ui.row();
        tabWrap.setGravity(Gravity.CENTER_VERTICAL);
        tabWrap.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        tabWrap.setBackground(ui.shapeWithStroke(0x16ffffff, 0x20ffffff, 1, 14));
        commentsHotTab = ui.single("热评", 11, activePalette.luminousAccent, true);
        commentsHotTab.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        commentsLatestTab = ui.single("最新", 11, 0x80e4eaf2, false);
        commentsLatestTab.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        tabWrap.addView(commentsHotTab, new LinearLayout.LayoutParams(-2, -2));
        tabWrap.addView(commentsLatestTab, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams twLp = new LinearLayout.LayoutParams(-2, -2);
        twLp.setMarginStart(ui.dp(8));
        header.addView(tabWrap, twLp);

        commentsRematchBtn = ui.single("换歌", 11, 0xb8e4eaf2, false);
        commentsRematchBtn.setPadding(ui.dp(9), ui.dp(6), ui.dp(9), ui.dp(6));
        commentsRematchBtn.setBackground(ui.shapeWithStroke(0x16ffffff, 0x22ffffff, 1, 13));
        commentsRematchBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(-2, -2);
        rmLp.setMarginStart(ui.dp(6));
        header.addView(commentsRematchBtn, rmLp);

        commentsPage.addView(header, new LinearLayout.LayoutParams(-1, -2));
        updateCommentsTabStyles();

        commentsScroll = new ScrollView(ui);
        commentsScroll.setVerticalScrollBarEnabled(false);
        commentsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        commentsScroll.setVerticalFadingEdgeEnabled(true);
        commentsScroll.setFadingEdgeLength(ui.dp(24));

        commentsList = ui.column();
        commentsList.setPadding(0, ui.dp(4), 0, ui.dp(18));
        commentsScroll.addView(commentsList, new FrameLayout.LayoutParams(-1, -2));
        commentsPage.addView(commentsScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return commentsPage;
    }

    private LinearLayout buildVisualPage() {
        visualPage = ui.column();
        visualPage.setPadding(0, ui.dp(10), 0, ui.dp(4));

        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8));

        FrameLayout thumbWrap = new FrameLayout(ui);
        thumbWrap.setBackground(ui.shape(0xff141820, 8));
        thumbWrap.setClipToOutline(true);
        visualMiniCover = new ImageView(ui);
        visualMiniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbWrap.addView(visualMiniCover, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34));
        thumbLp.setMarginEnd(ui.dp(10));
        header.addView(thumbWrap, thumbLp);

        LinearLayout info = ui.column();
        visualHeaderTitle = ui.single("", 14, INK_PRIMARY, true);
        visualHeaderSub = ui.single("", 11, INK_MUTED, false);
        info.addView(visualHeaderTitle);
        info.addView(visualHeaderSub);
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        // Segmented Hi-Fi visual style switcher: VU 表 · 黑胶 · 频谱
        LinearLayout modeRow = ui.row();
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        modeRow.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        modeRow.setBackground(ui.shapeWithStroke(0x16ffffff, 0x20ffffff, 1, 14));
        for (int i = 0; i < ScreensaverModel.VISUAL_COUNT; i++) {
            TextView tab = ui.single(ScreensaverModel.VISUAL_LABELS[i], 11, 0x88e4eaf2, false);
            tab.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
            modeRow.addView(tab, new LinearLayout.LayoutParams(-2, -2));
            visualModeTabs[i] = tab;
        }
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(-2, -2);
        mrLp.setMarginStart(ui.dp(8));
        header.addView(modeRow, mrLp);
        visualPage.addView(header, new LinearLayout.LayoutParams(-1, -2));

        visualView = new ScreensaverVisualView(ui);
        visualView.setMode(visualMode);
        visualView.setAccentColor(activePalette.luminousAccent);
        visualPage.addView(visualView, new LinearLayout.LayoutParams(-1, 0, 1));
        updateVisualModeTabStyles();
        return visualPage;
    }

    private void setVisualMode(int mode) {
        int normalized = ScreensaverModel.normalizeVisualMode(mode);
        visualMode = normalized;
        ui.getSharedPreferences("tidal", Context.MODE_PRIVATE)
                .edit().putInt(ScreensaverModel.VISUAL_PREF_KEY, visualMode).apply();
        if (visualView != null) {
            visualView.setMode(visualMode);
        }
        updateVisualModeTabStyles();
        syncVisualLoopState();
    }

    private void updateVisualModeTabStyles() {
        for (int i = 0; i < visualModeTabs.length; i++) {
            TextView tab = visualModeTabs[i];
            if (tab == null) continue;
            boolean selected = i == visualMode;
            tab.setTextColor(selected ? activePalette.luminousAccent : 0x80e4eaf2);
            tab.setTypeface(Typeface.create("sans-serif", selected ? Typeface.BOLD : Typeface.NORMAL));
            tab.setBackground(selected ? ui.shape(activePalette.pillBg, 11) : null);
        }
    }

    private void syncVisualLoopState() {
        boolean needLoop = showing && activePage == ScreensaverModel.PAGE_VISUAL && visualView != null;
        if (!needLoop) {
            stopVisualLoop();
            return;
        }
        boolean needPcmTap = visualMode != ScreensaverModel.VISUAL_VINYL
                && visualMode != ScreensaverModel.VISUAL_CLOCK
                && !ui.remoteScreens.remoteMode();
        if (ui.playback != null) {
            ui.playback.spectrumTap.setListening(needPcmTap);
        }
        if (!visualLoopRunning) {
            visualLoopRunning = true;
            visualQuietSince = 0L;
            visualView.resetMotion();
            ui.handler.removeCallbacks(visualTickTask);
            ui.handler.post(visualTickTask);
        }
    }

    private void stopVisualLoop() {
        visualLoopRunning = false;
        visualQuietSince = 0L;
        ui.handler.removeCallbacks(visualTickTask);
        if (ui.playback != null && (!ui.spectrumMode || showing)) {
            ui.playback.spectrumTap.setListening(false);
        }
    }

    private void visualTick() {
        if (!visualLoopRunning || !showing || activePage != ScreensaverModel.PAGE_VISUAL
                || visualView == null || ui.isDestroyed()) {
            stopVisualLoop();
            return;
        }
        boolean remote = ui.remoteScreens.remoteMode();
        boolean playing = isActivelyPlaying();
        SpectrumTap tap = (!remote && ui.playback != null) ? ui.playback.spectrumTap : null;
        boolean usesPcm = visualMode != ScreensaverModel.VISUAL_VINYL
                && visualMode != ScreensaverModel.VISUAL_CLOCK;
        if (tap != null && usesPcm) {
            tap.setListening(true);
        }
        String note = "";
        if (!remote && usesPcm && playing && tap != null && !tap.heardRecently()) {
            long now = SystemClock.uptimeMillis();
            if (visualQuietSince == 0L) visualQuietSince = now;
            else if (now - visualQuietSince > 1800L) {
                boolean offload = ui.playback != null && ui.playback.outputConfig != null && ui.playback.outputConfig.offload;
                note = offload ? "硬件直通输出下不采集频谱，可切到「黑胶」" : "等待 PCM 音频信号…";
            }
        } else {
            visualQuietSince = 0L;
        }
        visualView.step(playing, tap, remote, note);
        ui.handler.postDelayed(visualTickTask, 32);
    }

    private LinearLayout buildControlsDock() {
        LinearLayout dock = ui.column();
        dock.setGravity(Gravity.CENTER_HORIZONTAL);
        dock.setClipChildren(false);
        dock.setClipToPadding(false);

        progressHitZone = new FrameLayout(ui);
        progressHitZone.setClipChildren(false);
        progressHitZone.setClipToPadding(false);
        progressHitZone.setPadding(ui.dp(14), 0, ui.dp(14), 0);

        progressTrack = new FrameLayout(ui);
        progressTrack.setBackground(ui.shape(TRACK_GROOVE, 4));
        progressTrack.setClipToOutline(true);
        progressFill = new View(ui);
        applyProgressFillGradient();
        progressTrack.addView(progressFill, new FrameLayout.LayoutParams(0, -1));
        progressHitZone.addView(progressTrack,
                new FrameLayout.LayoutParams(-1, ui.dp(6), Gravity.CENTER_VERTICAL));

        progressDot = new View(ui);
        progressDot.setBackground(ui.shape(0xffffffff, 8));
        progressDot.setElevation(ui.dp(4));
        progressHitZone.addView(progressDot,
                new FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER_VERTICAL | Gravity.START));
        progressHitZone.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) applyProgressWidth();
            if (android.os.Build.VERSION.SDK_INT >= 29 && r - l > 0 && b - t > 0) {
                v.setSystemGestureExclusionRects(Collections.singletonList(
                        new android.graphics.Rect(0, 0, r - l, b - t)));
            }
        });
        dock.addView(progressHitZone, new LinearLayout.LayoutParams(-1, ui.dp(48)));

        FrameLayout timeRow = new FrameLayout(ui);
        timeRow.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        elapsedView = ui.single("0:00", 12, INK_SECONDARY, true);
        elapsedView.setFontFeatureSettings("tnum");
        timeRow.addView(elapsedView, new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));

        audioSpecView = ui.single("", 10, 0xc8e8eef6, true);
        audioSpecView.setLetterSpacing(0.05f);
        audioSpecView.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
        audioSpecView.setBackground(ui.shapeWithStroke(0x16ffffff, 0x20ffffff, 1, 8));
        audioSpecView.setVisibility(View.GONE);
        timeRow.addView(audioSpecView, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        durationView = ui.single("0:00", 12, INK_TIME_TOTAL, true);
        durationView.setFontFeatureSettings("tnum");
        timeRow.addView(durationView, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));

        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(-1, -2);
        timeLp.topMargin = ui.dp(1);
        dock.addView(timeRow, timeLp);

        LinearLayout transportRow = ui.row();
        transportRow.setGravity(Gravity.CENTER_VERTICAL);
        transportRow.setClipChildren(false);
        transportRow.setClipToPadding(false);

        favoriteButton = new FrameLayout(ui);
        favoriteButton.setContentDescription("收藏歌曲");
        favoriteIcon = new ImageView(ui);
        favoriteIcon.setImageDrawable(new PlayerIcon("heart", 0x90e4eaf2, ui.dp(19)));
        favoriteButton.addView(favoriteIcon, new FrameLayout.LayoutParams(ui.dp(19), ui.dp(19), Gravity.CENTER));
        transportRow.addView(favoriteButton, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));

        transportRow.addView(new View(ui), new LinearLayout.LayoutParams(0, 1, 1));

        prevButton = new FrameLayout(ui);
        prevButton.setBackground(ui.shape(0x0effffff, 27));
        prevButton.setContentDescription("上一首");
        prevIcon = new ImageView(ui);
        prevIcon.setImageDrawable(new PlayerIcon("previous", 0xf2ffffff, ui.dp(24)));
        prevButton.addView(prevIcon, new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
        transportRow.addView(prevButton, new LinearLayout.LayoutParams(ui.dp(50), ui.dp(50)));

        playPauseButton = new FrameLayout(ui);
        playPauseButton.setBackground(ui.shape(PLAY_BTN_BG, 33));
        playPauseButton.setElevation(ui.dp(14));
        playPauseButton.setContentDescription("播放或暂停");
        playPauseIcon = new ImageView(ui);
        playPauseIcon.setImageDrawable(new PlayerIcon("pause", INK_PLAY_DARK, ui.dp(25)));
        playPauseButton.addView(playPauseIcon, new FrameLayout.LayoutParams(ui.dp(25), ui.dp(25), Gravity.CENTER));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64));
        playLp.setMarginStart(ui.dp(22));
        playLp.setMarginEnd(ui.dp(22));
        transportRow.addView(playPauseButton, playLp);

        nextButton = new FrameLayout(ui);
        nextButton.setBackground(ui.shape(0x0effffff, 27));
        nextButton.setContentDescription("下一首");
        nextIcon = new ImageView(ui);
        nextIcon.setImageDrawable(new PlayerIcon("next", 0xf2ffffff, ui.dp(24)));
        nextButton.addView(nextIcon, new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
        transportRow.addView(nextButton, new LinearLayout.LayoutParams(ui.dp(50), ui.dp(50)));

        transportRow.addView(new View(ui), new LinearLayout.LayoutParams(0, 1, 1));

        repeatButton = new FrameLayout(ui);
        repeatButton.setContentDescription("循环模式");
        repeatIcon = new ImageView(ui);
        repeatIcon.setImageDrawable(new PlayerIcon("repeat", 0x90e4eaf2, ui.dp(19)));
        repeatButton.addView(repeatIcon, new FrameLayout.LayoutParams(ui.dp(19), ui.dp(19), Gravity.CENTER));
        transportRow.addView(repeatButton, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));

        LinearLayout.LayoutParams transLp = new LinearLayout.LayoutParams(-1, -2);
        transLp.topMargin = ui.dp(landscapeMode ? 10 : 14);
        dock.addView(transportRow, transLp);

        return dock;
    }

    private int computeCoverSize(boolean landscape, int viewportW, int viewportH) {
        if (landscape) {
            return Math.max(ui.dp(130), Math.min(ui.dp(240), Math.min(viewportH - ui.dp(16), Math.round(viewportW * 0.36f))));
        }
        int maxByHeight = viewportH - ui.dp(146);
        int maxByWidth = Math.round(viewportW * 0.88f);
        return Math.max(ui.dp(164), Math.min(ui.dp(286), Math.min(maxByWidth, maxByHeight)));
    }

    private void applyAmbientScrim(ScreensaverModel.AmbientPalette palette) {
        if (washScrimView == null) return;
        int top = (0x76 << 24) | (palette.scrimTop & 0x00ffffff);
        int mid = (0xb4 << 24) | (palette.scrimMid & 0x00ffffff);
        int bottom = (0xee << 24) | (palette.scrimBottom & 0x00ffffff);
        GradientDrawable scrim = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, mid, bottom});
        washScrimView.setBackground(scrim);
    }

    private void applyCoverGlow(int glowColor) {
        if (coverGlowView == null) return;
        GradientDrawable glow = new GradientDrawable();
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setColors(new int[]{glowColor, (0x16 << 24) | (glowColor & 0x00ffffff), 0x00000000});
        ViewGroup.LayoutParams lp = coverGlowView.getLayoutParams();
        float radius = (lp != null && lp.width > 0) ? lp.width / 2f : ui.dp(155);
        glow.setGradientRadius(radius);
        coverGlowView.setBackground(glow);
    }

    private void applyProgressFillGradient() {
        if (progressFill == null) return;
        GradientDrawable bar = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{activePalette.luminousAccent, 0xfff8fafc});
        bar.setCornerRadius(ui.dp(3));
        progressFill.setBackground(bar);
    }

    private void applyDynamicPalette(ScreensaverModel.AmbientPalette palette) {
        activePalette = palette;
        applyAmbientScrim(palette);
        applyCoverGlow(palette.glowHalo);
        applyProgressFillGradient();
        applyQueueSheetSurface();
        updatePageTabStyles();
        updateVisualModeTabStyles();
        updateCommentsTabStyles();
        if (visualView != null) visualView.setAccentColor(palette.luminousAccent);
        updateQuickControls();
        if (composerView != null) composerView.setTextColor(palette.luminousAccent);
        if (movementView != null) movementView.setTextColor(palette.luminousAccent);
        if (lyricView != null) lyricView.setTextColor(palette.luminousAccent);
        if (highlightedFullLyricRow >= 0 && highlightedFullLyricRow < lyricRowMainViews.size()) {
            lyricRowMainViews.get(highlightedFullLyricRow).setTextColor(palette.luminousAccent);
        }
        if (gestureMode == GESTURE_SCRUB && elapsedView != null) {
            elapsedView.setTextColor(palette.luminousAccent);
        }
        boolean playing = renderedPlaying != null ? renderedPlaying : isActivelyPlaying();
        if (statusDot != null) {
            statusDot.setBackground(ui.shape(playing ? palette.luminousAccent : 0x66ffffff, 4));
        }
    }

    private void seedInitialCoverDrawable(ImageView target) {
        ImageView source = ui.cover != null && ui.cover.getDrawable() != null ? ui.cover
                : ui.miniArt != null && ui.miniArt.getDrawable() != null ? ui.miniArt : null;
        if (source != null && source.getDrawable() != null) {
            Drawable.ConstantState cs = source.getDrawable().getConstantState();
            target.setImageDrawable(cs != null ? cs.newDrawable(ui.getResources()) : source.getDrawable());
        } else {
            target.setImageResource(R.drawable.listening_room);
        }
    }

    private void syncMiniCoverDrawables() {
        if (coverView == null) return;
        Drawable d = coverView.getDrawable();
        if (d == null) return;
        Drawable.ConstantState cs = d.getConstantState();
        if (lyricsMiniCover != null) {
            lyricsMiniCover.setImageDrawable(cs != null ? cs.newDrawable(ui.getResources()) : d);
        }
        if (commentsMiniCover != null) {
            commentsMiniCover.setImageDrawable(cs != null ? cs.newDrawable(ui.getResources()) : d);
        }
        if (visualMiniCover != null) {
            visualMiniCover.setImageDrawable(cs != null ? cs.newDrawable(ui.getResources()) : d);
        }
        if (visualView != null) {
            visualView.setCoverDrawable(d);
        }
    }

    private void refreshPaletteAndAmbient(Drawable drawable) {
        if (ambientView == null || drawable == null) return;
        try {
            int size = 64;
            Bitmap tiny = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(tiny);
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(1.38f);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            paint.setColorFilter(new ColorMatrixColorFilter(cm));

            if (drawable instanceof BitmapDrawable && ((BitmapDrawable) drawable).getBitmap() != null) {
                Bitmap src = ((BitmapDrawable) drawable).getBitmap();
                if (!src.isRecycled()) {
                    int marginX = src.getWidth() * 10 / 100;
                    int marginY = src.getHeight() * 10 / 100;
                    Rect crop = new Rect(marginX, marginY, src.getWidth() - marginX, src.getHeight() - marginY);
                    canvas.drawBitmap(src, crop, new Rect(0, 0, size, size), paint);
                }
            } else {
                drawable.setBounds(0, 0, size, size);
                drawable.draw(canvas);
            }
            int[] pixels = new int[size * size];
            tiny.getPixels(pixels, 0, size, 0, 0, size, size);
            ScreensaverModel.AmbientPalette palette = ScreensaverModel.extractAmbientPalette(pixels);
            applyDynamicPalette(palette);

            ScreensaverModel.blurArgb(pixels, size, size, 10);
            tiny.setPixels(pixels, 0, size, 0, 0, size, size);
            if (ambientBackView != null && lastAmbientBitmap != null && !lastAmbientBitmap.isRecycled()) {
                ambientBackView.setImageBitmap(lastAmbientBitmap);
                ambientBackView.setAlpha(0.68f);
                ambientView.animate().cancel();
                ambientView.setAlpha(0f);
                ambientView.setImageBitmap(tiny);
                ambientView.animate()
                        .alpha(0.68f)
                        .setDuration(420)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            } else {
                ambientView.setAlpha(0.68f);
                ambientView.setImageBitmap(tiny);
            }
            lastAmbientBitmap = tiny;
        } catch (RuntimeException ignored) {}
    }

    void update() {
        boolean playing = isActivelyPlaying();
        syncKeepScreenOn(playing);
        if (!showing || overlay == null) return;
        updateClock();
        applyPlayingVisualState(playing, renderedPlaying != null);
        updateQuickControls();
        if (ui.remoteScreens.remoteMode()) {
            updateRemote(playing);
        } else {
            updateLocal(playing);
        }
    }

    private void updateQuickControls() {
        boolean remote = ui.remoteScreens.remoteMode();
        if (favoriteButton != null && favoriteIcon != null) {
            if (remote || ui.playback == null || ui.playback.current() == null) {
                favoriteButton.setAlpha(0.32f);
                favoriteIcon.setImageDrawable(new PlayerIcon("heart", 0x70e4eaf2, ui.dp(19)));
            } else {
                favoriteButton.setAlpha(1f);
                TidalClient.Track cur = ui.playback.current();
                boolean liked = (cur.isLocal() || cur.isWebdav() || cur.isNetease())
                        ? ui.activeLibrary().liked(cur.id)
                        : ui.favoriteIds.contains(cur.id);
                favoriteIcon.setImageDrawable(new PlayerIcon(
                        liked ? "heart-filled" : "heart",
                        liked ? 0xffff6b84 : 0x9ae4eaf2,
                        ui.dp(19)));
                favoriteButton.setContentDescription(liked ? "取消收藏" : "收藏歌曲");
            }
        }
        if (repeatButton != null && repeatIcon != null) {
            int repeatMode = Player.REPEAT_MODE_OFF;
            if (remote) {
                RemoteDevices.State st = ui.devices == null ? null : ui.devices.state;
                if (st != null) repeatMode = st.repeat;
            } else if (ui.playback != null) {
                repeatMode = ui.playback.repeat;
            }
            boolean active = repeatMode != Player.REPEAT_MODE_OFF;
            String iconName = repeatMode == Player.REPEAT_MODE_ONE ? "repeat-one" : "repeat";
            repeatIcon.setImageDrawable(new PlayerIcon(iconName,
                    active ? activePalette.luminousAccent : 0x8ee4eaf2,
                    ui.dp(19)));
            repeatButton.setContentDescription(repeatMode == Player.REPEAT_MODE_ONE ? "单曲循环"
                    : repeatMode == Player.REPEAT_MODE_ALL ? "队列循环" : "关闭循环");
        }
    }

    private void toggleCurrentFavorite() {
        if (ui.remoteScreens.remoteMode() || ui.playback == null || ui.playback.current() == null) return;
        TidalClient.Track cur = ui.playback.current();
        if (cur.isLocal() || cur.isWebdav() || cur.isNetease()) {
            ui.activeLibrary().toggleLike(cur);
            ui.playback.libraryChanged();
            ui.nowPlaying.updatePlayer();
        } else if (!ui.favoriteBusy) {
            ui.changeFavorite(cur, !ui.favoriteIds.contains(cur.id));
        }
        updateQuickControls();
        if (favoriteIcon != null) {
            favoriteIcon.setScaleX(0.75f);
            favoriteIcon.setScaleY(0.75f);
            favoriteIcon.animate().scaleX(1.12f).scaleY(1.12f).setDuration(130)
                    .withEndAction(() -> {
                        if (favoriteIcon != null) {
                            favoriteIcon.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        }
                    }).start();
        }
    }

    private void updateClock() {
        if (clockView == null) return;
        clockDate.setTime(System.currentTimeMillis());
        String now = clockFormat.format(clockDate);
        if (!TextUtils.equals(clockView.getText(), now)) {
            clockView.setText(now);
        }
    }

    private void applyPlayingVisualState(boolean playing, boolean animate) {
        boolean changed = renderedPlaying == null || renderedPlaying != playing;
        renderedPlaying = playing;
        if (!changed) return;

        if (playPauseIcon != null) {
            playPauseIcon.setImageDrawable(new PlayerIcon(playing ? "pause" : "play", INK_PLAY_DARK, ui.dp(25)));
            playPauseIcon.setTranslationX(playing ? 0f : ui.dp(2));
        }
        if (playPauseButton != null) {
            playPauseButton.setContentDescription(playing ? "暂停" : "播放");
        }
        if (statusDot != null) {
            statusDot.setBackground(ui.shape(playing ? activePalette.luminousAccent : 0x66ffffff, 4));
        }
        if (coverStageBox != null) {
            float targetScale = playing ? 1f : 0.93f;
            float targetAlpha = playing ? 1f : 0.86f;
            if (animate) {
                coverStageBox.animate()
                        .scaleX(targetScale)
                        .scaleY(targetScale)
                        .alpha(targetAlpha)
                        .setDuration(260)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            } else {
                coverStageBox.setScaleX(targetScale);
                coverStageBox.setScaleY(targetScale);
                coverStageBox.setAlpha(targetAlpha);
            }
        }
    }

    private void updatePlayStatusBadge(boolean playing, int oneBasedIndex, int total) {
        if (statusDot != null) {
            statusDot.setBackground(ui.shape(playing ? activePalette.luminousAccent : 0x66ffffff, 4));
        }
        if (statusLabel != null) {
            String base;
            if (ui.remoteScreens.remoteMode()) {
                base = (playing ? "" : "暂停 · ") + ui.devices.targetName();
            } else if (total > 1 && oneBasedIndex > 0 && oneBasedIndex <= total) {
                base = String.format(Locale.ROOT, "%02d / %02d", oneBasedIndex, total);
            } else {
                base = playing ? "正在播放" : "已暂停";
            }
            if (!TextUtils.equals(statusLabel.getText(), base)) statusLabel.setText(base);
        }
    }

    private void updateAudioSpecBadge(String badgeText, boolean highlighted) {
        if (audioSpecView == null) return;
        String clean = badgeText == null ? "" : badgeText.trim();
        if (clean.isEmpty()) {
            audioSpecView.setVisibility(View.GONE);
            return;
        }
        audioSpecView.setVisibility(View.VISIBLE);
        if (!TextUtils.equals(audioSpecView.getText(), clean)) {
            audioSpecView.setText(clean);
        }
        audioSpecView.setTextColor(highlighted ? activePalette.luminousAccent : 0xc2e2e8f0);
        audioSpecView.setBackground(ui.shapeWithStroke(
                highlighted ? activePalette.pillBg : 0x16ffffff,
                highlighted ? (0x48 << 24) | (activePalette.luminousAccent & 0x00ffffff) : 0x20ffffff,
                1, 8));
    }

    private static String formatLocalAudioSpec(AudioSpec spec) {
        if (spec == null) return "";
        String badge = spec.badge == null ? "" : spec.badge.trim();
        String res = spec.resolution();
        if (!badge.isEmpty() && !res.isEmpty()) return badge + " · " + res;
        if (!badge.isEmpty()) return badge;
        return res;
    }

    private void updateLocal(boolean playing) {
        PlaybackService service = ui.playback;
        TidalClient.Track current = service == null ? null : service.current();
        if (current == null) {
            updatePlayStatusBadge(false, 0, 0);
            updateAudioSpecBadge("", false);
            setTrackLabels("", "尚未播放", "", "", "");
            updateTiming(0, 0);
            updateLyricLine("", 0);
            return;
        }
        updatePlayStatusBadge(playing, service.index + 1, service.queue.size());
        AudioSpec spec = service.playingAudioSpec();
        updateAudioSpecBadge(formatLocalAudioSpec(spec), spec != null && spec.highlighted);

        String key = "local:" + current.id + ":" + current.cover + ":" + current.localUri;
        if (!key.equals(renderedTrackKey)) {
            boolean trackSwitched = !renderedTrackKey.isEmpty();
            renderedTrackKey = key;
            pendingSeekMs = -1L;
            ClassicalMeta.NowPlayingInfo np = ClassicalMeta.nowPlayingInfo(current);
            String composer = np.classical && !np.composer.isEmpty() ? np.composer : "";
            String title = np.classical ? np.primaryTitle : UiKit.displayTitle(current);
            String movement = np.classical && !np.movement.isEmpty() ? np.movement : "";
            String artist = np.classical && !np.performerLine.isEmpty() ? np.performerLine : current.artist;
            String album = current.album == null ? "" : current.album.trim();
            setTrackLabels(composer, title, movement, artist, album);
            ui.artwork.load(coverView, current, 640);
            if (trackSwitched) animateCoverChange();
            if (activePage == ScreensaverModel.PAGE_COMMENTS) {
                ensureCurrentCommentsLoaded();
            }
            if (queueSheetOpen) {
                populateQueueSheet(false);
            }
        }
        long playerDur = service.loading ? 0 : service.player.getDuration();
        long duration = playerDur > 0 ? playerDur : DownloadTasks.length(current) * 1000L;
        long elapsed = Math.max(0, service.playbackPosition());
        updateTiming(elapsed, duration);
        updateLyricLine(TrackExtras.lyricKey(current), gestureMode == GESTURE_SCRUB ? scrubTargetMs : elapsed);
    }

    private void updateRemote(boolean playing) {
        RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        if (current == null) {
            updatePlayStatusBadge(false, 0, 0);
            updateAudioSpecBadge("", false);
            setTrackLabels("", "尚未播放", "", "", "");
            updateTiming(0, 0);
            updateLyricLine("", 0);
            return;
        }
        updatePlayStatusBadge(playing, state.index + 1, state.queue.size());
        String remoteSpec = state.quality == null ? "" : state.quality.trim();
        updateAudioSpecBadge(remoteSpec, remoteSpec.contains("Hi-Res") || remoteSpec.contains("DSD"));

        String key = "remote:" + current.id + ":" + current.cover;
        if (!key.equals(renderedTrackKey)) {
            boolean trackSwitched = !renderedTrackKey.isEmpty();
            renderedTrackKey = key;
            pendingSeekMs = -1L;
            setTrackLabels("", current.title, "", current.artist, current.album);
            String artName = current.album.isEmpty() ? current.title : current.album;
            ui.artwork.load(coverView, current.cover, 640, artName);
            if (trackSwitched) animateCoverChange();
            if (activePage == ScreensaverModel.PAGE_COMMENTS) {
                ensureCurrentCommentsLoaded();
            }
            if (queueSheetOpen) {
                populateQueueSheet(false);
            }
        }
        long duration = Math.max(0, state.durationMs);
        long elapsed = Math.max(0, state.position());
        updateTiming(elapsed, duration);
        String lKey = current.tidalId > 0 ? "tidal:" + current.tidalId : "remote:" + current.id;
        updateLyricLine(lKey, gestureMode == GESTURE_SCRUB ? scrubTargetMs : elapsed);
    }

    private void animateCoverChange() {
        if (coverFrame == null) return;
        coverFrame.animate().cancel();
        coverFrame.setAlpha(0.45f);
        coverFrame.setScaleX(0.95f);
        coverFrame.setScaleY(0.95f);
        coverFrame.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(280)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void setTrackLabels(String composer, String title, String movement, String artist, String album) {
        String cleanComposer = composer == null ? "" : composer.trim();
        String cleanTitle = title == null ? "" : title.trim();
        String cleanMovement = movement == null ? "" : movement.trim();
        String cleanArtist = artist == null ? "" : artist.trim();
        String cleanAlbum = album == null ? "" : album.trim();
        if (cleanAlbum.equalsIgnoreCase(cleanTitle) || cleanAlbum.equalsIgnoreCase(cleanArtist)) {
            cleanAlbum = "";
        }
        if (composerView != null) {
            composerView.setText(cleanComposer);
            composerView.setVisibility(cleanComposer.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (titleView != null) {
            titleView.setText(cleanTitle);
            titleView.setTextSize(cleanTitle.length() > 30 ? 18.5f : 21f);
        }
        if (movementView != null) {
            movementView.setText(cleanMovement);
            movementView.setVisibility(cleanMovement.isEmpty() ? View.GONE : View.VISIBLE);
        }
        String sub;
        if (!cleanArtist.isEmpty() && !cleanAlbum.isEmpty()) {
            sub = cleanArtist + "  ·  " + cleanAlbum;
        } else if (!cleanArtist.isEmpty()) {
            sub = cleanArtist;
        } else {
            sub = cleanAlbum;
        }
        if (artistAlbumView != null) {
            artistAlbumView.setText(sub);
            artistAlbumView.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (lyricsHeaderTitle != null) lyricsHeaderTitle.setText(cleanTitle.isEmpty() ? "歌词" : cleanTitle);
        if (lyricsHeaderSub != null) lyricsHeaderSub.setText(sub.isEmpty() ? "同步歌词" : sub);
        if (commentsHeaderTitle != null) commentsHeaderTitle.setText(cleanTitle.isEmpty() ? "网易云热评" : cleanTitle);
        if (commentsHeaderSub != null) commentsHeaderSub.setText(cleanArtist.isEmpty() ? "网易云热评" : cleanArtist + "  ·  网易云热评");
        if (visualHeaderTitle != null) visualHeaderTitle.setText(cleanTitle.isEmpty() ? "音频仪表" : cleanTitle);
        if (visualHeaderSub != null) visualHeaderSub.setText(cleanArtist.isEmpty() ? "实时监听" : cleanArtist);
    }

    private void updateTiming(long elapsedMs, long durationMs) {
        lastDurationMs = durationMs;
        long effectiveElapsed = elapsedMs;
        if (pendingSeekMs >= 0L) {
            long now = SystemClock.uptimeMillis();
            if (Math.abs(elapsedMs - pendingSeekMs) <= 1200L || now >= pendingSeekUntilMs) {
                pendingSeekMs = -1L;
            } else {
                effectiveElapsed = pendingSeekMs;
            }
        }
        if (gestureMode != GESTURE_SCRUB) {
            lastElapsedMs = effectiveElapsed;
        }
        applyProgressWidth();
        long shownElapsed = gestureMode == GESTURE_SCRUB ? scrubTargetMs : lastElapsedMs;
        if (elapsedView != null) {
            String elapsedText = UiKit.formatTime(shownElapsed);
            if (!TextUtils.equals(elapsedView.getText(), elapsedText)) elapsedView.setText(elapsedText);
        }
        if (durationView != null) {
            String totalText = UiKit.formatTime(durationMs);
            if (!TextUtils.equals(durationView.getText(), totalText)) durationView.setText(totalText);
        }
    }

    private void applyProgressWidth() {
        if (progressTrack == null || progressFill == null) return;
        int width = progressTrack.getWidth();
        if (width <= 0) return;
        long displayElapsed = gestureMode == GESTURE_SCRUB ? scrubTargetMs : lastElapsedMs;
        double ratio = lastDurationMs <= 0 ? 0.0 : Math.max(0.0, Math.min(1.0, displayElapsed / (double) lastDurationMs));
        int fill = (int) Math.round(width * ratio);
        ViewGroup.LayoutParams lp = progressFill.getLayoutParams();
        if (lp.width != fill) {
            lp.width = fill;
            progressFill.setLayoutParams(lp);
        }
        if (progressDot != null) {
            int dotW = progressDot.getWidth() > 0 ? progressDot.getWidth() : ui.dp(16);
            float dotX = Math.max(0f, Math.min(width - dotW, (float) (width * ratio - dotW / 2.0)));
            progressDot.setTranslationX(dotX);
            progressDot.setVisibility(lastDurationMs > 0 ? View.VISIBLE : View.INVISIBLE);
        }
    }

    void onLyricsReady() {
        if (!showing) return;
        lyricTrackKey = "";
        update();
    }

    private void updateLyricLine(String key, long elapsedMs) {
        if (lyricView == null) return;
        if (key.isEmpty()) {
            syncedLyrics = Collections.emptyList();
            plainLyricsFallback = "";
            setLyricText("", "", "", false);
            rebuildFullLyricsList(false);
            return;
        }
        if (!key.equals(lyricTrackKey)) {
            TrackExtras.LyricPayload cached = ui.trackExtras.cachedLyrics(key);
            if (cached == null) {
                lyricTrackKey = key;
                syncedLyrics = Collections.emptyList();
                plainLyricsFallback = "";
                activeLyricIndex = -1;
                setLyricText("", "", "", false);
                rebuildFullLyricsList(true);
                ui.trackExtras.ensureCurrentLyricsCached();
                return;
            }
            lyricTrackKey = key;
            showingGuide = false;
            generatingGuide = false;
            cancelGuideRequest();
            String subtitles = "";
            String rawLyrics = "";
            if (cached.data != null) {
                subtitles = cached.data.isNull("subtitles") ? "" : cached.data.optString("subtitles");
                rawLyrics = cached.data.isNull("lyrics") ? "" : cached.data.optString("lyrics");
                if (subtitles.isEmpty()) subtitles = rawLyrics;
            }
            syncedLyrics = ScreensaverModel.parseSyncedLyrics(subtitles);
            plainLyricsFallback = syncedLyrics.isEmpty() ? rawLyrics.trim() : "";
            if (syncedLyrics.isEmpty() && plainLyricsFallback.isEmpty()) {
                String cachedGuide = cachedGuideForCurrent();
                if (cachedGuide != null && !cachedGuide.trim().isEmpty()) {
                    List<ScreensaverModel.TimedLine> guideLines = ScreensaverModel.parseSyncedLyrics(cachedGuide);
                    if (!guideLines.isEmpty()) {
                        syncedLyrics = guideLines;
                        showingGuide = true;
                    } else {
                        plainLyricsFallback = cachedGuide.trim();
                        showingGuide = true;
                    }
                }
            }
            activeLyricIndex = -1;
            rebuildFullLyricsList(false);
        }
        if (syncedLyrics.isEmpty()) {
            setLyricText("", "", "", false);
            return;
        }
        int nextIndex = ScreensaverModel.activeLineIndex(syncedLyrics, activeLyricIndex, elapsedMs);
        boolean changed = nextIndex != activeLyricIndex;
        activeLyricIndex = nextIndex;
        String activeMain = ScreensaverModel.activeLyricText(syncedLyrics, nextIndex);
        setLyricText(
                activeMain,
                ScreensaverModel.activeLyricTranslation(syncedLyrics, nextIndex),
                ScreensaverModel.nextLyricText(syncedLyrics, nextIndex),
                true);
        if (changed && activeMain != null && !activeMain.isEmpty()) {
            PlaybackService svc = PlaybackService.activeInstance;
            if (svc != null) svc.broadcastBluetoothLyric(activeMain);
        }
        if (changed || highlightedFullLyricRow < 0) {
            highlightFullLyricsRow(nextIndex);
        }
    }

    private void setLyricText(String nextMain, String nextTrans, String upcomingLine, boolean trackHasLyrics) {
        if (lyricView == null || lyricBox == null) return;
        if (!trackHasLyrics) {
            if (lyricBox.getVisibility() != View.GONE) {
                lyricBox.setVisibility(View.GONE);
            }
            shownLyricKey = "";
            return;
        }
        if (lyricBox.getVisibility() != View.VISIBLE) {
            lyricBox.setVisibility(View.VISIBLE);
        }
        boolean hasTranslation = !nextTrans.isEmpty();
        String secondary = hasTranslation ? nextTrans : upcomingLine;
        String combined = nextMain + "\n" + secondary + "\n" + (hasTranslation ? "T" : "N");
        if (combined.equals(shownLyricKey)) return;
        shownLyricKey = combined;
        lyricView.animate().cancel();
        if (lyricTransView != null) lyricTransView.animate().cancel();

        if (nextMain.isEmpty()) {
            lyricView.setText("♪  ·  ·  ·");
            lyricView.animate().alpha(0.45f).setDuration(180).start();
        } else {
            lyricView.setAlpha(0.22f);
            lyricView.setText(nextMain);
            lyricView.animate().alpha(1f).setDuration(190).start();
        }
        if (lyricTransView != null) {
            if (secondary.isEmpty()) {
                lyricTransView.setVisibility(View.GONE);
                lyricTransView.setText("");
            } else {
                lyricTransView.setVisibility(View.VISIBLE);
                lyricTransView.setTextColor(hasTranslation ? 0xb4e4eaf2 : 0x66e4eaf2);
                lyricTransView.setAlpha(0.22f);
                lyricTransView.setText(secondary);
                lyricTransView.animate().alpha(1f).setDuration(200).start();
            }
        }
    }

    private void rebuildFullLyricsList(boolean loading) {
        if (lyricsList == null) return;
        lyricsList.removeAllViews();
        lyricRowViews.clear();
        lyricRowMainViews.clear();
        lyricRowTransViews.clear();
        lyricRowTimestamps.clear();
        lyricGuideBtn = null;
        lyricMatchBtn = null;
        highlightedFullLyricRow = -1;

        if (loading) {
            addCenteredEmptyMessage(lyricsList, "正在加载歌词…", "");
            return;
        }
        if (generatingGuide) {
            addCenteredEmptyMessage(lyricsList, "✨ AI 正在编写聆听导览…", "生成后将自动按时间段同步显示");
            return;
        }
        if (!syncedLyrics.isEmpty()) {
            if (showingGuide) {
                TextView badge = ui.single("✨ AI 聆听导览", 11, activePalette.luminousAccent, true);
                badge.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
                badge.setBackground(ui.shapeWithStroke(activePalette.pillBg,
                        (0x48 << 24) | (activePalette.luminousAccent & 0x00ffffff), 1, 12));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
                bLp.bottomMargin = ui.dp(12);
                lyricsList.addView(badge, bLp);
            }
            for (ScreensaverModel.TimedLine line : syncedLyrics) {
                if (line.text.isEmpty()) continue;
                LinearLayout row = ui.column();
                row.setGravity(Gravity.CENTER_HORIZONTAL);
                row.setPadding(ui.dp(8), ui.dp(9), ui.dp(8), ui.dp(9));

                TextView main = ui.text(line.text, showingGuide ? 15 : 16, 0x5ce4eaf2, false);
                main.setGravity(Gravity.CENTER_HORIZONTAL);
                main.setLineSpacing(0f, 1.26f);
                row.addView(main, new LinearLayout.LayoutParams(-1, -2));

                TextView trans = null;
                if (!line.translation.isEmpty()) {
                    trans = ui.text(line.translation, 13, 0x4ae4eaf2, false);
                    trans.setGravity(Gravity.CENTER_HORIZONTAL);
                    LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-1, -2);
                    tLp.topMargin = ui.dp(3);
                    row.addView(trans, tLp);
                }
                lyricsList.addView(row, new LinearLayout.LayoutParams(-1, -2));
                lyricRowViews.add(row);
                lyricRowMainViews.add(main);
                lyricRowTransViews.add(trans);
                lyricRowTimestamps.add(line.atMs);
            }
            if (lyricsScroll != null) lyricsScroll.scrollTo(0, 0);
            return;
        }
        if (!plainLyricsFallback.isEmpty()) {
            TextView plain = ui.text(plainLyricsFallback, 15, 0xcce4eaf2, false);
            plain.setGravity(Gravity.CENTER_HORIZONTAL);
            plain.setLineSpacing(ui.dp(6), 1.15f);
            plain.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(24));
            lyricsList.addView(plain, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        addEmptyLyricsWithActions();
    }

    private String cachedGuideForCurrent() {
        if (ui.remoteScreens.remoteMode() || ui.playback == null || ui.playback.current() == null) return null;
        TidalClient.Track cur = ui.playback.current();
        return ui.playback.localLibrary.listeningGuide(cur);
    }

    private void addEmptyLyricsWithActions() {
        LinearLayout box = ui.column();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(20), ui.dp(42), ui.dp(20), ui.dp(28));
        TextView t = ui.text("此歌曲暂无同步歌词", 15, INK_SECONDARY, true);
        t.setGravity(Gravity.CENTER);
        box.addView(t);

        boolean localMode = !ui.remoteScreens.remoteMode() && ui.playback != null && ui.playback.current() != null;
        TidalClient.Track cur = localMode ? ui.playback.current() : null;
        boolean canGuide = cur != null && AiProxy.available(ui);
        boolean canMatch = cur != null && !PureLocal.on(ui)
                && (cur.isLocal() || cur.isWebdav() || cur.isSmb());

        if (canGuide) {
            lyricGuideBtn = ui.single("✨ 生成 AI 聆听导览", 13, activePalette.luminousAccent, true);
            lyricGuideBtn.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(10));
            lyricGuideBtn.setBackground(ui.shapeWithStroke(activePalette.pillBg,
                    (0x52 << 24) | (activePalette.luminousAccent & 0x00ffffff), 1, 20));
            LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-2, -2);
            gLp.topMargin = ui.dp(18);
            box.addView(lyricGuideBtn, gLp);
        }
        if (canMatch) {
            lyricMatchBtn = ui.single("在线搜索 / 匹配歌词", 13, INK_PRIMARY, true);
            lyricMatchBtn.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(10));
            lyricMatchBtn.setBackground(ui.shapeWithStroke(GLASS_PILL_BG, GLASS_PILL_STROKE, 1, 20));
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(-2, -2);
            mLp.topMargin = ui.dp(12);
            box.addView(lyricMatchBtn, mLp);
        }
        if (!canGuide && !canMatch) {
            TextView hint = ui.text("左滑可查看网易云热评或实时音频仪表", 12, INK_MUTED, false);
            hint.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
            hLp.topMargin = ui.dp(10);
            box.addView(hint, hLp);
        }
        lyricsList.addView(box, new LinearLayout.LayoutParams(-1, -2));
    }

    private void cancelGuideRequest() {
        if (guideRequest != null) {
            guideRequest.cancel(true);
            guideRequest = null;
        }
    }

    private void startGuideGeneration() {
        if (generatingGuide || ui.remoteScreens.remoteMode()
                || ui.playback == null || ui.playback.current() == null || !AiProxy.available(ui)) return;
        TidalClient.Track track = ui.playback.current();
        String expectedKey = TrackExtras.lyricKey(track);
        long durMs = !ui.playback.loading && ui.playback.player.getDuration() > 0
                ? ui.playback.player.getDuration() : DownloadTasks.length(track) * 1000L;
        long totalSec = Math.max(1L, durMs / 1000L);
        generatingGuide = true;
        rebuildFullLyricsList(false);
        cancelGuideRequest();
        guideRequest = ui.worker.submit(() -> {
            String lrc = null;
            try {
                float[] loudness = track.isLocal() ? GuideEvidence.measure(ui, track.localUri) : null;
                GuideEvidence evidence = GuideEvidence.of(loudness, "");
                lrc = ListeningGuide.generate(ui, track, totalSec, "", evidence);
            } catch (Exception ignored) {}
            String result = lrc;
            ui.runOnUiThread(() -> {
                if (!showing || ui.isDestroyed() || !expectedKey.equals(lyricTrackKey)) return;
                generatingGuide = false;
                if (result != null && !result.trim().isEmpty()) {
                    List<ScreensaverModel.TimedLine> parsed = ScreensaverModel.parseSyncedLyrics(result);
                    showingGuide = true;
                    if (!parsed.isEmpty()) {
                        syncedLyrics = parsed;
                        plainLyricsFallback = "";
                    } else {
                        syncedLyrics = Collections.emptyList();
                        plainLyricsFallback = result.trim();
                    }
                    activeLyricIndex = -1;
                    rebuildFullLyricsList(false);
                    update();
                } else {
                    showHudToast("AI 聆听导览暂时无法生成");
                    rebuildFullLyricsList(false);
                }
            });
        });
    }

    private void openLyricsMatcher() {
        if (ui.remoteScreens.remoteMode() || ui.playback == null || ui.playback.current() == null) return;
        ui.trackExtras.downloadLyricsDialog(ui.playback.current());
    }

    private void highlightFullLyricsRow(int syncedIndex) {
        if (lyricRowViews.isEmpty() || syncedLyrics.isEmpty()) return;
        int targetRow = -1;
        if (syncedIndex >= 0 && syncedIndex < syncedLyrics.size()) {
            long targetTs = syncedLyrics.get(syncedIndex).atMs;
            String targetText = syncedLyrics.get(syncedIndex).text;
            for (int i = 0; i < lyricRowTimestamps.size(); i++) {
                if (lyricRowTimestamps.get(i) == targetTs
                        && TextUtils.equals(lyricRowMainViews.get(i).getText(), targetText)) {
                    targetRow = i;
                    break;
                }
            }
        }
        if (targetRow == highlightedFullLyricRow) return;
        if (highlightedFullLyricRow >= 0 && highlightedFullLyricRow < lyricRowMainViews.size()) {
            styleFullLyricRow(highlightedFullLyricRow, false);
        }
        highlightedFullLyricRow = targetRow;
        if (targetRow >= 0 && targetRow < lyricRowMainViews.size()) {
            styleFullLyricRow(targetRow, true);
            scrollFullLyricsToActive(true);
        }
    }

    private void styleFullLyricRow(int rowIdx, boolean active) {
        TextView main = lyricRowMainViews.get(rowIdx);
        main.setTextSize(active ? 19.5f : 16f);
        main.setTextColor(active ? activePalette.luminousAccent : 0x5ce4eaf2);
        main.setTypeface(Typeface.create("sans-serif", active ? Typeface.BOLD : Typeface.NORMAL));
        main.setShadowLayer(active ? ui.dp(6) : 0f, 0f, active ? ui.dp(2) : 0f, active ? 0x55000000 : 0);
        TextView trans = lyricRowTransViews.get(rowIdx);
        if (trans != null) {
            trans.setTextColor(active ? 0xbce4eaf2 : 0x4ae4eaf2);
        }
    }

    private void scrollFullLyricsToActive(boolean smooth) {
        if (lyricsScroll == null || highlightedFullLyricRow < 0
                || highlightedFullLyricRow >= lyricRowViews.size()) return;
        if (SystemClock.uptimeMillis() - lastManualLyricScrollAt < MANUAL_LYRIC_SCROLL_HOLD_MS) return;
        View row = lyricRowViews.get(highlightedFullLyricRow);
        lyricsScroll.post(() -> {
            if (lyricsScroll == null || row == null) return;
            int viewportH = lyricsScroll.getHeight();
            if (viewportH <= 0) return;
            int targetY = Math.max(0, row.getTop() - (viewportH - row.getHeight()) / 2);
            if (smooth) lyricsScroll.smoothScrollTo(0, targetY);
            else lyricsScroll.scrollTo(0, targetY);
        });
    }

    // ───────────── Page 2: NetEase Hot Comments ─────────────

    private NeteaseCommentMatcher.Target currentCommentTarget() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            RemoteDevices.Track track = state == null ? null : state.current();
            return track == null ? null : NeteaseCommentMatcher.Target.fromRemotePlaying(track, state.durationMs);
        }
        PlaybackService service = ui.playback;
        TidalClient.Track track = service == null ? null : service.current();
        return track == null ? null : NeteaseCommentMatcher.Target.fromTrack(track);
    }

    private void setCommentsTab(boolean hot) {
        if (commentsShowHot == hot) return;
        commentsShowHot = hot;
        updateCommentsTabStyles();
        CommentCacheEntry cached = commentCache.get(commentsTrackKey);
        if (cached != null) {
            renderCommentsEntry(cached, true);
        }
    }

    private void updateCommentsTabStyles() {
        if (commentsHotTab != null) {
            commentsHotTab.setTextColor(commentsShowHot ? activePalette.luminousAccent : 0x80e4eaf2);
            commentsHotTab.setTypeface(Typeface.create("sans-serif", commentsShowHot ? Typeface.BOLD : Typeface.NORMAL));
            commentsHotTab.setBackground(commentsShowHot ? ui.shape(activePalette.pillBg, 11) : null);
        }
        if (commentsLatestTab != null) {
            commentsLatestTab.setTextColor(!commentsShowHot ? activePalette.luminousAccent : 0x80e4eaf2);
            commentsLatestTab.setTypeface(Typeface.create("sans-serif", !commentsShowHot ? Typeface.BOLD : Typeface.NORMAL));
            commentsLatestTab.setBackground(!commentsShowHot ? ui.shape(activePalette.pillBg, 11) : null);
        }
    }

    private void ensureCurrentCommentsLoaded() {
        if (commentsList == null) return;
        String trackKey = renderedTrackKey;
        if (trackKey.isEmpty()) {
            commentsTrackKey = "";
            if (commentsRematchBtn != null) commentsRematchBtn.setVisibility(View.GONE);
            renderCommentsNotice("尚未播放歌曲", "");
            return;
        }
        if (trackKey.equals(commentsTrackKey)) return;
        commentsTrackKey = trackKey;
        commentsLoadingMore = false;
        cancelCommentsRequest();

        if (PureLocal.on(ui)) {
            if (commentsRematchBtn != null) commentsRematchBtn.setVisibility(View.GONE);
            renderCommentsNotice("纯本地模式下不联网查看评论", "");
            return;
        }
        NeteaseCommentMatcher.Target target = currentCommentTarget();
        if (commentsRematchBtn != null) {
            boolean showRematch = target != null && target.directNeteaseId <= 0 && !target.title.isEmpty();
            commentsRematchBtn.setVisibility(showRematch ? View.VISIBLE : View.GONE);
        }
        CommentCacheEntry cached = commentCache.get(trackKey);
        if (cached != null) {
            renderCommentsEntry(cached, true);
            return;
        }
        if (target == null || (target.directNeteaseId <= 0 && target.title.isEmpty())) {
            renderCommentsNotice("当前歌曲缺少标题信息，无法匹配评论", "");
            return;
        }
        renderCommentsNotice("正在匹配网易云热评…", "");
        NeteaseClient api = ui.playback != null
                ? ui.playback.netease()
                : new NeteaseClient(ui.getSharedPreferences("tidal", Context.MODE_PRIVATE));
        String expectedKey = trackKey;
        commentsRequest = ui.worker.submit(() -> {
            CommentCacheEntry result = fetchCommentsSync(api, target, 0L, null);
            ui.runOnUiThread(() -> {
                if (!showing || ui.isDestroyed() || !expectedKey.equals(commentsTrackKey)) return;
                putCommentCache(expectedKey, result);
                renderCommentsEntry(result, true);
            });
        });
    }

    private void putCommentCache(String key, CommentCacheEntry entry) {
        commentCache.put(key, entry);
        while (commentCache.size() > COMMENT_CACHE_LIMIT) {
            String oldest = commentCache.keySet().iterator().next();
            commentCache.remove(oldest);
        }
    }

    private CommentCacheEntry fetchCommentsSync(NeteaseClient api, NeteaseCommentMatcher.Target target,
            long overrideNeteaseId, List<NeteaseCommentMatcher.ScoredCandidate> knownCandidates) {
        try {
            long neteaseId = overrideNeteaseId > 0 ? overrideNeteaseId : target.directNeteaseId;
            String matchDesc = "";
            List<NeteaseCommentMatcher.ScoredCandidate> candidates =
                    knownCandidates != null ? knownCandidates : Collections.emptyList();
            if (neteaseId <= 0) {
                TidalClient.Track cached = NeteaseCommentMatcher.loadCached(ui, target);
                if (cached != null && cached.id > 0) {
                    neteaseId = cached.id;
                    matchDesc = cached.title;
                } else {
                    NeteaseCommentMatcher.MatchResult res = NeteaseCommentMatcher.resolve(api, target, null);
                    candidates = res.candidates;
                    if (res.matched != null && res.matched.id > 0) {
                        NeteaseCommentMatcher.saveCached(ui, target, res.matched);
                        neteaseId = res.matched.id;
                        matchDesc = res.matched.title;
                    } else {
                        return new CommentCacheEntry(0L, Collections.emptyList(), Collections.emptyList(),
                                new HashSet<>(), 0, 0L, false, -1L, candidates, "",
                                "未在网易云自动匹配到同名歌曲，可点右上角「换歌」手动选择");
                    }
                }
            }
            JSONObject page = api.comments(neteaseId, 0, 0);
            long total = page.optLong("total", -1);
            List<ScreensaverModel.CommentItem> hot = ScreensaverModel.parseCommentArray(
                    page.optJSONArray("hotComments"), true, 30, new HashSet<>());
            Set<Long> latestSeen = new HashSet<>();
            List<ScreensaverModel.CommentItem> latest = ScreensaverModel.parseCommentArray(
                    page.optJSONArray("comments"), false, 30, latestSeen);
            int rawCount = page.optJSONArray("comments") == null ? 0 : page.optJSONArray("comments").length();
            long lastTime = latest.isEmpty() ? 0L : latest.get(latest.size() - 1).timeMs;
            boolean hasMore = page.optBoolean("more") && rawCount > 0;
            String notice = (hot.isEmpty() && latest.isEmpty()) ? "这首歌在网易云暂无评论" : "";
            return new CommentCacheEntry(neteaseId, hot, latest, latestSeen, rawCount, lastTime,
                    hasMore, total, candidates, matchDesc, notice);
        } catch (Exception error) {
            return new CommentCacheEntry(0L, Collections.emptyList(), Collections.emptyList(),
                    new HashSet<>(), 0, 0L, false, -1L, Collections.emptyList(), "",
                    "网易云评论加载失败：" + UiKit.readable(error));
        }
    }

    private void loadMoreComments() {
        if (commentsLoadingMore) return;
        CommentCacheEntry entry = commentCache.get(commentsTrackKey);
        if (entry == null || entry.trackId <= 0 || !entry.hasMore) return;
        commentsLoadingMore = true;
        if (commentsLoadMoreBtn != null) commentsLoadMoreBtn.setText("正在加载更多…");
        NeteaseClient api = ui.playback != null
                ? ui.playback.netease()
                : new NeteaseClient(ui.getSharedPreferences("tidal", Context.MODE_PRIVATE));
        String expectedKey = commentsTrackKey;
        int startOffset = entry.latestOffset;
        long cursor = startOffset >= 5000 ? entry.latestBefore : 0L;
        long trackId = entry.trackId;
        ui.worker.submit(() -> {
            try {
                JSONObject page = api.comments(trackId, Math.min(startOffset, 5000), cursor);
                ui.runOnUiThread(() -> {
                    commentsLoadingMore = false;
                    if (!showing || ui.isDestroyed() || !expectedKey.equals(commentsTrackKey)) return;
                    List<ScreensaverModel.CommentItem> added = ScreensaverModel.parseCommentArray(
                            page.optJSONArray("comments"), false, 30, entry.latestSeen);
                    int rawCount = page.optJSONArray("comments") == null ? 0 : page.optJSONArray("comments").length();
                    entry.latestItems.addAll(added);
                    entry.latestOffset += rawCount;
                    if (!added.isEmpty()) {
                        long tailTime = added.get(added.size() - 1).timeMs;
                        if (tailTime > 0L) entry.latestBefore = tailTime;
                    }
                    entry.hasMore = page.optBoolean("more") && rawCount > 0;
                    renderCommentsEntry(entry, false);
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    commentsLoadingMore = false;
                    if (commentsLoadMoreBtn != null) commentsLoadMoreBtn.setText("加载失败，点此重试");
                });
            }
        });
    }

    private void openCommentRematchPicker() {
        NeteaseCommentMatcher.Target target = currentCommentTarget();
        if (target == null || target.directNeteaseId > 0 || PureLocal.on(ui)) return;
        CommentCacheEntry entry = commentCache.get(commentsTrackKey);
        if (entry != null && !entry.candidates.isEmpty()) {
            showCommentCandidateSheet(target, entry.trackId, entry.candidates);
            return;
        }
        showHudToast("正在检索网易云候选版本…");
        NeteaseClient api = ui.playback != null
                ? ui.playback.netease()
                : new NeteaseClient(ui.getSharedPreferences("tidal", Context.MODE_PRIVATE));
        String expectedKey = commentsTrackKey;
        ui.worker.submit(() -> {
            try {
                NeteaseCommentMatcher.MatchResult res = NeteaseCommentMatcher.resolve(api, target, null);
                ui.runOnUiThread(() -> {
                    if (!showing || ui.isDestroyed() || !expectedKey.equals(commentsTrackKey)) return;
                    if (res.candidates.isEmpty()) {
                        showHudToast("未在网易云搜到其他候选版本");
                    } else {
                        long curId = entry == null ? 0L : entry.trackId;
                        showCommentCandidateSheet(target, curId, res.candidates);
                    }
                });
            } catch (Exception error) {
                ui.runOnUiThread(() -> {
                    if (showing && !ui.isDestroyed()) showHudToast("搜索失败：" + UiKit.readable(error));
                });
            }
        });
    }

    private void showCommentCandidateSheet(NeteaseCommentMatcher.Target target, long currentId,
            List<NeteaseCommentMatcher.ScoredCandidate> candidates) {
        int limit = Math.min(12, candidates.size());
        String[] labels = new String[limit];
        for (int i = 0; i < limit; i++) {
            NeteaseCommentMatcher.ScoredCandidate c = candidates.get(i);
            TidalClient.Track t = c.track;
            String album = t.album.isEmpty() ? "" : " · 《" + t.album + "》";
            String mark = t.id == currentId ? " ★当前" : c.confident ? " ★推荐" : "";
            labels[i] = t.title + " - " + t.artist + album + mark;
        }
        ActionSheet.list(ui, "选择网易云评论匹配歌曲", labels, which -> {
            if (!showing || which < 0 || which >= limit) return;
            TidalClient.Track picked = candidates.get(which).track;
            NeteaseCommentMatcher.saveCached(ui, target, picked);
            String expectedKey = commentsTrackKey;
            commentCache.remove(expectedKey);
            renderCommentsNotice("正在加载所选版本评论…", "");
            NeteaseClient api = ui.playback != null
                    ? ui.playback.netease()
                    : new NeteaseClient(ui.getSharedPreferences("tidal", Context.MODE_PRIVATE));
            cancelCommentsRequest();
            commentsRequest = ui.worker.submit(() -> {
                CommentCacheEntry updated = fetchCommentsSync(api, target, picked.id, candidates);
                ui.runOnUiThread(() -> {
                    if (!showing || ui.isDestroyed() || !expectedKey.equals(commentsTrackKey)) return;
                    putCommentCache(expectedKey, updated);
                    renderCommentsEntry(updated, true);
                });
            });
        });
    }

    private void renderCommentsNotice(String title, String detail) {
        if (commentsList == null) return;
        commentsLoadMoreBtn = null;
        commentsList.removeAllViews();
        addCenteredEmptyMessage(commentsList, title, detail);
    }

    private void renderCommentsEntry(CommentCacheEntry entry, boolean resetScroll) {
        if (commentsList == null) return;
        commentsLoadMoreBtn = null;
        commentsList.removeAllViews();
        if (commentsHeaderSub != null) {
            String base = commentsHeaderSub.getText() == null ? "" : commentsHeaderSub.getText().toString();
            int sep = base.indexOf("  ·  ");
            String artistPrefix = sep > 0 ? base.substring(0, sep) : "";
            String countLabel = entry.total > 0
                    ? "共 " + ScreensaverModel.compactLikeCount(entry.total) + " 条评论"
                    : "网易云评论";
            commentsHeaderSub.setText(artistPrefix.isEmpty() ? countLabel : artistPrefix + "  ·  " + countLabel);
        }
        List<ScreensaverModel.CommentItem> shown = commentsShowHot
                ? (entry.hotItems.isEmpty() ? entry.latestItems : entry.hotItems)
                : entry.latestItems;
        if (shown.isEmpty()) {
            String fallback = !entry.notice.isEmpty() ? entry.notice
                    : (commentsShowHot ? "暂无热门评论，可切到「最新」查看" : "暂无最新评论");
            addCenteredEmptyMessage(commentsList, fallback, "");
            return;
        }
        for (ScreensaverModel.CommentItem item : shown) {
            commentsList.addView(buildCommentCard(item));
        }
        if (!commentsShowHot && entry.hasMore) {
            commentsLoadMoreBtn = ui.single(commentsLoadingMore ? "正在加载更多…" : "加载更多评论",
                    13, activePalette.luminousAccent, true);
            commentsLoadMoreBtn.setGravity(Gravity.CENTER);
            commentsLoadMoreBtn.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
            commentsLoadMoreBtn.setBackground(ui.shapeWithStroke(GLASS_CARD_BG, GLASS_CARD_STROKE, 1, 14));
            LinearLayout.LayoutParams lmLp = new LinearLayout.LayoutParams(-1, -2);
            lmLp.topMargin = ui.dp(4);
            lmLp.bottomMargin = ui.dp(8);
            commentsList.addView(commentsLoadMoreBtn, lmLp);
        }
        if (resetScroll && commentsScroll != null) commentsScroll.scrollTo(0, 0);
    }

    private LinearLayout buildCommentCard(ScreensaverModel.CommentItem item) {
        LinearLayout card = ui.column();
        card.setBackground(ui.shapeWithStroke(GLASS_CARD_BG, GLASS_CARD_STROKE, 1, 16));
        card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(13));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = ui.dp(10);
        card.setLayoutParams(cardLp);

        LinearLayout meta = ui.row();
        meta.setGravity(Gravity.CENTER_VERTICAL);

        String initial = item.author.isEmpty() ? "云" : item.author.substring(0, 1);
        TextView avatar = ui.single(initial, 12, activePalette.luminousAccent, true);
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(ui.shape(activePalette.pillBg, 14));
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28));
        avLp.setMarginEnd(ui.dp(9));
        meta.addView(avatar, avLp);

        LinearLayout authorCol = ui.column();
        authorCol.addView(ui.single(item.author, 13, 0xeef4f8ff, true));
        if (item.timeMs > 0 && commentDateFormat != null) {
            String dateText = (item.hot ? "热评 · " : "") + commentDateFormat.format(new Date(item.timeMs));
            authorCol.addView(ui.single(dateText, 10, 0x80d6deea, false));
        } else if (item.hot) {
            authorCol.addView(ui.single("热门评论", 10, 0x80d6deea, false));
        }
        meta.addView(authorCol, new LinearLayout.LayoutParams(0, -2, 1));

        if (item.likes > 0) {
            TextView likes = ui.single("♥ " + ScreensaverModel.compactLikeCount(item.likes),
                    11, activePalette.luminousAccent, true);
            likes.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
            likes.setBackground(ui.shape(activePalette.pillBg, 10));
            meta.addView(likes, new LinearLayout.LayoutParams(-2, -2));
        }
        card.addView(meta, new LinearLayout.LayoutParams(-1, -2));

        TextView body = ui.text(item.content, 14, 0xf0f4f8ff, false);
        body.setLineSpacing(ui.dp(3), 1.06f);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(-1, -2);
        bodyLp.topMargin = ui.dp(9);
        card.addView(body, bodyLp);
        return card;
    }

    private void addCenteredEmptyMessage(LinearLayout container, String title, String detail) {
        LinearLayout box = ui.column();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(20), ui.dp(64), ui.dp(20), ui.dp(40));
        TextView t = ui.text(title, 15, INK_SECONDARY, true);
        t.setGravity(Gravity.CENTER);
        box.addView(t);
        if (detail != null && !detail.isEmpty()) {
            TextView d = ui.text(detail, 12, INK_MUTED, false);
            d.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(-1, -2);
            dLp.topMargin = ui.dp(8);
            box.addView(d, dLp);
        }
        container.addView(box, new LinearLayout.LayoutParams(-1, -2));
    }

    // ───────────── Frosted-Glass Playback Queue Sheet ─────────────

    private void buildQueueSheetOverlay(int screenH) {
        queueBackdrop = new FrameLayout(ui);
        queueBackdrop.setBackgroundColor(0x82000000);
        queueBackdrop.setVisibility(View.GONE);

        queueSheet = ui.column();
        queueSheet.setElevation(ui.dp(24));
        applyQueueSheetSurface();

        View grabber = new View(ui);
        grabber.setBackground(ui.shape(0x46ffffff, 2));
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(4));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.topMargin = ui.dp(10);
        grabLp.bottomMargin = ui.dp(6);
        queueSheet.addView(grabber, grabLp);

        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(18), ui.dp(4), ui.dp(14), ui.dp(12));

        LinearLayout titleCol = ui.column();
        titleCol.addView(ui.single("播放列表", 17, INK_PRIMARY, true));
        queueHeaderSub = ui.single("", 12, INK_MUTED, false);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = ui.dp(2);
        titleCol.addView(queueHeaderSub, subLp);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        queueCloseButton = new FrameLayout(ui);
        queueCloseButton.setBackground(ui.shapeWithStroke(GLASS_PILL_BG, GLASS_PILL_STROKE, 1, 17));
        queueCloseButton.setContentDescription("关闭播放列表");
        ImageView closeIcon = new ImageView(ui);
        closeIcon.setImageDrawable(new PlayerIcon("close", 0xdcf0f4f8, ui.dp(13)));
        queueCloseButton.addView(closeIcon, new FrameLayout.LayoutParams(ui.dp(13), ui.dp(13), Gravity.CENTER));
        header.addView(queueCloseButton, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        queueSheet.addView(header, new LinearLayout.LayoutParams(-1, -2));

        View divider = new View(ui);
        divider.setBackgroundColor(0x1affffff);
        queueSheet.addView(divider, new LinearLayout.LayoutParams(-1, 1));

        queueScroll = new ScrollView(ui);
        queueScroll.setVerticalScrollBarEnabled(false);
        queueScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        queueScroll.setVerticalFadingEdgeEnabled(true);
        queueScroll.setFadingEdgeLength(ui.dp(20));

        queueList = ui.column();
        queueList.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(20));
        queueScroll.addView(queueList, new FrameLayout.LayoutParams(-1, -2));
        queueSheet.addView(queueScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        int sheetH = Math.max(ui.dp(280), Math.round(screenH * (landscapeMode ? 0.84f : 0.72f)));
        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(-1, sheetH, Gravity.BOTTOM);
        if (landscapeMode) {
            int sideMargin = ui.dp(64);
            sheetLp.leftMargin = sideMargin;
            sheetLp.rightMargin = sideMargin;
        }
        queueBackdrop.addView(queueSheet, sheetLp);
    }

    private void applyQueueSheetSurface() {
        if (queueSheet == null) return;
        GradientDrawable bg = new GradientDrawable();
        int baseColor = (0xf2 << 24) | (activePalette.scrimMid & 0x00ffffff);
        bg.setColor(baseColor);
        bg.setStroke(Math.max(1, ui.dp(1)), 0x26ffffff);
        float r = ui.dp(24);
        bg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        queueSheet.setBackground(bg);
    }

    private void openQueueSheet() {
        if (!showing || queueBackdrop == null || queueSheet == null || queueSheetOpen) return;
        queueSheetOpen = true;
        gestureMode = GESTURE_NONE;
        queueClosePressed = false;
        queueBackdropDown = false;
        populateQueueSheet(true);

        queueBackdrop.animate().cancel();
        queueSheet.animate().cancel();
        queueBackdrop.setVisibility(View.VISIBLE);
        queueBackdrop.setAlpha(0f);
        int startY = queueSheet.getHeight() > 0 ? queueSheet.getHeight() : ui.dp(460);
        queueSheet.setTranslationY(startY);
        queueBackdrop.animate().alpha(1f).setDuration(200).start();
        queueSheet.animate()
                .translationY(0f)
                .setDuration(250)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void closeQueueSheet(boolean animate) {
        if (!queueSheetOpen || queueBackdrop == null || queueSheet == null) return;
        queueSheetOpen = false;
        gestureMode = GESTURE_NONE;
        queueClosePressed = false;
        queueBackdropDown = false;
        activeScrollTarget = null;
        if (!animate) {
            queueBackdrop.setVisibility(View.GONE);
            queueSheet.setTranslationY(0f);
            return;
        }
        int endY = queueSheet.getHeight() > 0 ? queueSheet.getHeight() : ui.dp(460);
        queueBackdrop.animate().cancel();
        queueSheet.animate().cancel();
        queueBackdrop.animate().alpha(0f).setDuration(190).start();
        queueSheet.animate()
                .translationY(endY)
                .setDuration(210)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> {
                    if (!queueSheetOpen && queueBackdrop != null) {
                        queueBackdrop.setVisibility(View.GONE);
                        queueSheet.setTranslationY(0f);
                    }
                }).start();
    }

    private void populateQueueSheet(boolean scrollToActive) {
        if (queueList == null) return;
        queueList.removeAllViews();
        queueRowViews.clear();
        queueRowIndices.clear();

        View activeRowToReveal = null;
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
            List<RemoteDevices.Track> list = state == null ? Collections.emptyList() : state.queue;
            int total = list.size();
            int currentIdx = state == null ? -1 : state.index;
            updateQueueSheetHeader(total, currentIdx, ui.devices == null ? "" : ui.devices.targetName());
            if (total == 0) {
                addCenteredEmptyMessage(queueList, "播放列表为空", "");
                return;
            }
            int[] window = ScreensaverModel.queueWindow(total, currentIdx, MAX_QUEUE_SHEET_ITEMS);
            for (int i = window[0]; i < window[1]; i++) {
                RemoteDevices.Track t = list.get(i);
                boolean current = i == currentIdx;
                LinearLayout row = buildQueueRow(i, t.title, t.artist, t.album, 0L, current,
                        art -> ui.artwork.load(art, t.cover, 120, t.album.isEmpty() ? t.title : t.album));
                queueList.addView(row);
                queueRowViews.add(row);
                queueRowIndices.add(i);
                if (current) activeRowToReveal = row;
            }
        } else {
            PlaybackService service = ui.playback;
            List<TidalClient.Track> list = service == null ? Collections.emptyList() : service.queue;
            int total = list.size();
            int currentIdx = service == null ? -1 : service.index;
            updateQueueSheetHeader(total, currentIdx, "");
            if (total == 0) {
                addCenteredEmptyMessage(queueList, "播放列表为空", "");
                return;
            }
            int[] window = ScreensaverModel.queueWindow(total, currentIdx, MAX_QUEUE_SHEET_ITEMS);
            for (int i = window[0]; i < window[1]; i++) {
                TidalClient.Track t = list.get(i);
                boolean current = i == currentIdx;
                long durMs = DownloadTasks.length(t) * 1000L;
                LinearLayout row = buildQueueRow(i, UiKit.displayTitle(t), t.artist, t.album, durMs, current,
                        art -> ui.artwork.load(art, t, 120));
                queueList.addView(row);
                queueRowViews.add(row);
                queueRowIndices.add(i);
                if (current) activeRowToReveal = row;
            }
        }

        if (scrollToActive && activeRowToReveal != null && queueScroll != null) {
            View target = activeRowToReveal;
            queueScroll.post(() -> {
                if (queueScroll == null || target == null) return;
                int h = queueScroll.getHeight();
                int y = Math.max(0, target.getTop() - Math.max(0, h / 3));
                queueScroll.scrollTo(0, y);
            });
        }
    }

    private void updateQueueSheetHeader(int total, int currentIdx, String remoteName) {
        if (queueHeaderSub == null) return;
        String text;
        if (total <= 0) {
            text = remoteName.isEmpty() ? "当前没有待播歌曲" : remoteName + " · 空列表";
        } else if (currentIdx >= 0 && currentIdx < total) {
            text = String.format(Locale.ROOT, "共 %d 首  ·  正在播放第 %d 首", total, currentIdx + 1);
            if (!remoteName.isEmpty()) text = remoteName + "  ·  " + text;
        } else {
            text = String.format(Locale.ROOT, "共 %d 首歌曲", total);
            if (!remoteName.isEmpty()) text = remoteName + "  ·  " + text;
        }
        queueHeaderSub.setText(text);
    }

    private LinearLayout buildQueueRow(int index, String title, String artist, String album,
            long durationMs, boolean current, java.util.function.Consumer<ImageView> loadArt) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(10), ui.dp(8), ui.dp(12), ui.dp(8));
        row.setMinimumHeight(ui.dp(54));
        if (current) {
            row.setBackground(ui.shapeWithStroke(
                    activePalette.pillBg,
                    (0x4a << 24) | (activePalette.luminousAccent & 0x00ffffff),
                    1, 14));
        }
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.bottomMargin = ui.dp(4);
        row.setLayoutParams(rowLp);

        TextView num = ui.single(String.format(Locale.ROOT, "%02d", index + 1),
                12, current ? activePalette.luminousAccent : 0x70d6deea, current);
        num.setFontFeatureSettings("tnum");
        num.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(ui.dp(24), -2);
        numLp.setMarginEnd(ui.dp(8));
        row.addView(num, numLp);

        FrameLayout thumbWrap = new FrameLayout(ui);
        thumbWrap.setBackground(ui.shape(0xff141820, 8));
        thumbWrap.setClipToOutline(true);
        ImageView art = new ImageView(ui);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbWrap.addView(art, new FrameLayout.LayoutParams(-1, -1));
        loadArt.accept(art);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
        artLp.setMarginEnd(ui.dp(11));
        row.addView(thumbWrap, artLp);

        LinearLayout info = ui.column();
        String cleanTitle = title == null || title.trim().isEmpty() ? "未知曲目" : title.trim();
        TextView titleTv = ui.single(cleanTitle, 14, current ? activePalette.luminousAccent : INK_PRIMARY, true);
        info.addView(titleTv);

        String cleanArtist = artist == null ? "" : artist.trim();
        String cleanAlbum = album == null ? "" : album.trim();
        if (cleanAlbum.equalsIgnoreCase(cleanTitle) || cleanAlbum.equalsIgnoreCase(cleanArtist)) cleanAlbum = "";
        String sub = !cleanArtist.isEmpty() && !cleanAlbum.isEmpty()
                ? cleanArtist + " · " + cleanAlbum
                : (!cleanArtist.isEmpty() ? cleanArtist : cleanAlbum);
        if (current) sub = sub.isEmpty() ? "正在播放" : "正在播放 · " + sub;
        if (!sub.isEmpty()) {
            TextView subTv = ui.single(sub, 11, current ? 0xd0e8eef6 : INK_MUTED, false);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
            subLp.topMargin = ui.dp(2);
            info.addView(subTv, subLp);
        }
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        if (durationMs > 0L) {
            TextView durTv = ui.single(UiKit.formatTime(durationMs), 11, 0x78d6deea, false);
            durTv.setFontFeatureSettings("tnum");
            LinearLayout.LayoutParams durLp = new LinearLayout.LayoutParams(-2, -2);
            durLp.setMarginStart(ui.dp(8));
            row.addView(durTv, durLp);
        }
        return row;
    }

    private boolean handleQueueSheetTouch(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                gestureCaptured = true;
                gestureMode = GESTURE_NONE;
                activeScrollTarget = null;
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                prevRawY = downRawY;
                recycleVelocity();
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(event);

                queueClosePressed = isInsideView(queueCloseButton, downRawX, downRawY, ui.dp(12), ui.dp(12));
                if (queueClosePressed && queueCloseButton != null) {
                    queueCloseButton.animate().scaleX(0.90f).scaleY(0.90f).setDuration(80).start();
                }
                queueBackdropDown = !isInsideView(queueSheet, downRawX, downRawY, 0, 0);
                if (!queueClosePressed && !queueBackdropDown && isInsideView(queueScroll, downRawX, downRawY, 0, 0)) {
                    activeScrollTarget = queueScroll;
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!gestureCaptured) return true;
                if (velocityTracker != null) velocityTracker.addMovement(event);
                float rawX = event.getRawX();
                float rawY = event.getRawY();
                float dx = rawX - downRawX;
                float dy = rawY - downRawY;

                if (queueClosePressed && !isInsideView(queueCloseButton, rawX, rawY, ui.dp(12), ui.dp(12))) {
                    queueClosePressed = false;
                    if (queueCloseButton != null) queueCloseButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                }

                if (gestureMode == GESTURE_NONE && Math.abs(dy) > touchSlopPx && Math.abs(dy) > Math.abs(dx)) {
                    if (queueClosePressed && queueCloseButton != null) {
                        queueClosePressed = false;
                        queueCloseButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    }
                    boolean atTopPullingDown = dy > 0f && (activeScrollTarget == null || !activeScrollTarget.canScrollVertically(-1));
                    if (atTopPullingDown && !queueBackdropDown) {
                        gestureMode = GESTURE_QUEUE_DRAG;
                        if (queueSheet != null) queueSheet.animate().cancel();
                    } else if (activeScrollTarget != null && canScrollVerticallyAny(activeScrollTarget)) {
                        gestureMode = GESTURE_SCROLL_V;
                    }
                }

                if (gestureMode == GESTURE_QUEUE_DRAG && queueSheet != null) {
                    queueSheet.setTranslationY(Math.max(0f, dy));
                } else if (gestureMode == GESTURE_SCROLL_V && activeScrollTarget != null) {
                    int delta = Math.round(prevRawY - rawY);
                    if (delta != 0) activeScrollTarget.scrollBy(0, delta);
                }
                prevRawY = rawY;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (!gestureCaptured) return true;
                gestureCaptured = false;
                float rawX = event.getRawX();
                float rawY = event.getRawY();
                float vy = 0f;
                if (velocityTracker != null) {
                    velocityTracker.addMovement(event);
                    velocityTracker.computeCurrentVelocity(1000);
                    vy = velocityTracker.getYVelocity();
                    recycleVelocity();
                }
                int mode = gestureMode;
                gestureMode = GESTURE_NONE;

                if (queueCloseButton != null) {
                    queueCloseButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                }

                if (mode == GESTURE_QUEUE_DRAG) {
                    float dy = rawY - downRawY;
                    if (dy >= ui.dp(88) || (dy >= ui.dp(32) && vy >= minFlingVelocityPx)) {
                        closeQueueSheet(true);
                    } else if (queueSheet != null) {
                        queueSheet.animate().translationY(0f).setDuration(200)
                                .setInterpolator(new DecelerateInterpolator()).start();
                    }
                    activeScrollTarget = null;
                    return true;
                }
                if (mode == GESTURE_SCROLL_V) {
                    if (activeScrollTarget != null) activeScrollTarget.fling(Math.round(-vy));
                    activeScrollTarget = null;
                    return true;
                }
                if (queueClosePressed && isInsideView(queueCloseButton, rawX, rawY, ui.dp(12), ui.dp(12))) {
                    closeQueueSheet(true);
                    activeScrollTarget = null;
                    return true;
                }
                if (queueBackdropDown && !isInsideView(queueSheet, rawX, rawY, 0, 0)) {
                    closeQueueSheet(true);
                    activeScrollTarget = null;
                    return true;
                }
                int tappedQueueIndex = findTappedQueueIndex(rawX, rawY);
                if (tappedQueueIndex >= 0) {
                    if (overlay != null) overlay.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    playQueueIndex(tappedQueueIndex);
                    closeQueueSheet(true);
                }
                activeScrollTarget = null;
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                gestureCaptured = false;
                gestureMode = GESTURE_NONE;
                queueClosePressed = false;
                queueBackdropDown = false;
                activeScrollTarget = null;
                recycleVelocity();
                if (queueCloseButton != null) queueCloseButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                if (queueSheet != null && queueSheetOpen) {
                    queueSheet.animate().translationY(0f).setDuration(180).start();
                }
                return true;
            }
            default:
                return true;
        }
    }

    private int findTappedQueueIndex(float rawX, float rawY) {
        if (queueRowViews.isEmpty() || queueRowViews.size() != queueRowIndices.size()) return -1;
        if (!isInsideView(queueScroll, rawX, rawY, 0, 0)) return -1;
        for (int i = 0; i < queueRowViews.size(); i++) {
            if (isInsideView(queueRowViews.get(i), rawX, rawY, 0, 0)) {
                return queueRowIndices.get(i);
            }
        }
        return -1;
    }

    private void playQueueIndex(int index) {
        pendingSeekMs = -1L;
        if (ui.remoteScreens.remoteMode()) {
            ui.remoteScreens.remoteQueueCommand("play", index, 0);
            return;
        }
        PlaybackService service = ui.playback;
        if (service != null && index >= 0 && index < service.queue.size()) {
            service.playAt(index, 0, true);
        }
    }

    private void applyPixelShift(long nowUptimeMs) {
        if (stageShell == null) return;
        int step = (int) ((nowUptimeMs - enteredAt) / 60_000L);
        if (step == lastShiftStep) return;
        lastShiftStep = step;
        int[] shift = ScreensaverModel.pixelShiftDp(step);
        stageShell.animate()
                .translationX(ui.dp(shift[0]))
                .translationY(ui.dp(shift[1]))
                .setDuration(1200)
                .start();
    }

    private void syncKeepScreenOn(boolean playing) {
        boolean want = ScreensaverModel.shouldKeepScreenOn(ui.started, playing, showing);
        if (want == keepScreenOnApplied) return;
        Window window = ui.getWindow();
        if (window == null) return;
        keepScreenOnApplied = want;
        if (want) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void cycleBrightnessMode() {
        brightnessMode = (brightnessMode + 1) % ScreensaverModel.BRIGHTNESS_COUNT;
        ui.getSharedPreferences("tidal", Context.MODE_PRIVATE)
                .edit().putInt(ScreensaverModel.BRIGHTNESS_PREF_KEY, brightnessMode).apply();
        applyDimBrightness(true);
        showHudToast("☀ 屏保亮度 · " + ScreensaverModel.brightnessLabel(brightnessMode));
    }

    private void showHudToast(String message) {
        if (hudToastView == null || message == null || message.isEmpty()) return;
        ui.handler.removeCallbacks(hideHudToastTask);
        hudToastView.animate().cancel();
        hudToastView.setText(message);
        hudToastView.setVisibility(View.VISIBLE);
        hudToastView.setAlpha(0f);
        hudToastView.setTranslationY(-ui.dp(6));
        hudToastView.animate().alpha(1f).translationY(0f).setDuration(170).start();
        ui.handler.postDelayed(hideHudToastTask, 1800);
    }

    private void hideHudToast() {
        if (hudToastView == null || hudToastView.getVisibility() != View.VISIBLE) return;
        hudToastView.animate()
                .alpha(0f)
                .translationY(-ui.dp(4))
                .setDuration(220)
                .withEndAction(() -> {
                    if (hudToastView != null) hudToastView.setVisibility(View.GONE);
                }).start();
    }

    private void applyDimBrightness(boolean dim) {
        Window window = ui.getWindow();
        if (window == null) return;
        WindowManager.LayoutParams lp = window.getAttributes();
        float target;
        if (dim) {
            float sysFloat = Settings.System.getFloat(ui.getContentResolver(), "screen_brightness_float", -1f);
            int raw = Settings.System.getInt(ui.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 180);
            target = ScreensaverModel.brightnessForMode(brightnessMode, sysFloat, raw);
        } else {
            target = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        }
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target;
            window.setAttributes(lp);
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveBars(boolean immersive) {
        Window window = ui.getWindow();
        if (window == null) return;
        View decor = window.getDecorView();
        if (immersive) {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams lp = window.getAttributes();
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                    window.setAttributes(lp);
                }
                window.setDecorFitsSystemWindows(false);
                window.setStatusBarColor(android.graphics.Color.TRANSPARENT);
                window.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(0, mask);
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            } else {
                if (Build.VERSION.SDK_INT >= 28) {
                    WindowManager.LayoutParams lp = window.getAttributes();
                    if (savedCutoutMode < 0) savedCutoutMode = lp.layoutInDisplayCutoutMode;
                    if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        window.setAttributes(lp);
                    }
                }
                window.setStatusBarColor(CANVAS_BG);
                window.setNavigationBarColor(CANVAS_BG);
                int flags = (decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
                        & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                decor.setSystemUiVisibility(flags);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 30) {
                // Keep edge-to-edge (setDecorFitsSystemWindows(false)) and ALWAYS cutout mode —
                // flipping setDecorFitsSystemWindows(true) or restoring DEFAULT cutout mode causes
                // DecorView to reserve a top band while root also applies safe-area insets.
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int defaultBehavior = Build.VERSION.SDK_INT >= 31
                            ? WindowInsetsController.BEHAVIOR_DEFAULT
                            : WindowInsetsController.BEHAVIOR_SHOW_BARS_BY_SWIPE;
                    controller.setSystemBarsBehavior(defaultBehavior);
                    controller.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            } else {
                if (Build.VERSION.SDK_INT >= 28 && savedCutoutMode >= 0) {
                    WindowManager.LayoutParams lp = window.getAttributes();
                    lp.layoutInDisplayCutoutMode = savedCutoutMode;
                    savedCutoutMode = -1;
                    window.setAttributes(lp);
                }
                int flags = decor.getSystemUiVisibility()
                        & ~(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
                decor.setSystemUiVisibility(flags);
            }
            ui.applySystemBarAppearance(ListeningRoomColors.isLight());
            ui.syncWindowInsets();
        }
    }
}
