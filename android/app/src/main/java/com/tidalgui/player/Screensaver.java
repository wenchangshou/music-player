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
import android.view.Gravity;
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
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Bright gallery art-poster ("The Frame" / matte vinyl exhibition print) screensaver for {@link MainActivity}.
 * Uses warm cotton-paper canvas (#F4F1EA) washed with watercolor tones from the current album cover,
 * a gallery-matted floating artwork frame, dynamic album-extracted pigment accents, bold Swiss
 * typography, and interactive swipe-up / explicit button dismissal.
 */
@UnstableApi
final class Screensaver {
    private static final int PAPER_BG = ScreensaverModel.PAPER_BG;         // #F4F1EA warm cotton paper
    private static final int MAT_FRAME_BG = 0xfffcfbf8;                    // Crisp gallery mat board
    private static final int MAT_BORDER = 0x180f172a;                      // Subtle architectural frame edge
    private static final int INK_PRIMARY = 0xff11151c;                     // Deep carbon ink
    private static final int INK_ARTIST = 0xff28303d;                      // Rich slate charcoal
    private static final int INK_ALBUM = 0xff667182;                       // Warm stone grey
    private static final int INK_LYRIC = 0xff181e29;                       // Crisp editorial ink
    private static final int INK_LYRIC_TRANS = 0xff667182;
    private static final int INK_TIME_ELAPSED = 0xff141922;
    private static final int INK_TIME_TOTAL = 0xff687384;
    private static final int TRACK_GROOVE = 0x1c0f172a;
    private static final int HAIRLINE_DIVIDER = 0x140f172a;

    final MainActivity ui;
    private FrameLayout windowRoot;
    private FrameLayout overlay;
    private ImageView ambientView;
    private View washScrimView;
    private LinearLayout stage;
    private LinearLayout topBar;
    private LinearLayout statusPill;
    private View statusDot;
    private TextView statusLabel;
    private LinearLayout exitButton;
    private FrameLayout coverMat;
    private ImageView coverView;
    private TextView composerView;
    private TextView titleView;
    private TextView movementView;
    private TextView artistView;
    private TextView albumView;
    private LinearLayout lyricRow;
    private View lyricAccentBar;
    private TextView lyricView;
    private TextView lyricTransView;
    private FrameLayout progressContainer;
    private FrameLayout progressTrack;
    private View progressFill;
    private View progressDot;
    private TextView elapsedView;
    private TextView durationView;
    private LinearLayout swipeHintBox;

    private int savedCutoutMode = -1;
    private int activeAccent = ScreensaverModel.DEFAULT_POSTER_ACCENT;
    private int activeSoftBg = 0x1fb56924;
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

    private boolean gestureCaptured;
    private boolean swipingUp;
    private boolean exitPressed;
    private float downRawX;
    private float downRawY;
    private int touchSlopPx;
    private int minSwipeDistancePx;
    private int minFlingVelocityPx;
    private VelocityTracker velocityTracker;
    private final Rect hitRect = new Rect();
    private final Runnable fadeHintsTask = this::dimChromeHints;

    private String renderedTrackKey = "";
    private String lyricTrackKey = "";
    private List<ScreensaverModel.TimedLine> syncedLyrics = Collections.emptyList();
    private int activeLyricIndex = -1;
    private String shownLyricKey = "";

    final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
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
        ViewConfiguration vc = ViewConfiguration.get(ui);
        touchSlopPx = vc.getScaledTouchSlop();
        minSwipeDistancePx = ui.dp(68);
        minFlingVelocityPx = Math.max(vc.getScaledMinimumFlingVelocity() * 2, ui.dp(420));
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

    boolean isShowing() {
        return showing;
    }

    void onStart() {
        lastInteractionAt = SystemClock.uptimeMillis();
        tick();
    }

    void onStop() {
        ui.handler.removeCallbacks(fadeHintsTask);
        recycleVelocity();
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
                recycleVelocity();
            }
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                gestureCaptured = true;
                swipingUp = false;
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                recycleVelocity();
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(event);
                exitPressed = isInsideExitButton(downRawX, downRawY);
                setExitButtonPressed(exitPressed);
                pulseChromeHints();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!gestureCaptured) return true;
                if (velocityTracker != null) velocityTracker.addMovement(event);
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (exitPressed && !isInsideExitButton(event.getRawX(), event.getRawY())) {
                    exitPressed = false;
                    setExitButtonPressed(false);
                }
                if (!swipingUp && dy < -touchSlopPx && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                    swipingUp = true;
                    exitPressed = false;
                    setExitButtonPressed(false);
                    if (overlay != null) overlay.animate().cancel();
                }
                if (swipingUp && overlay != null) {
                    float clampedDy = Math.min(0f, dy);
                    int h = Math.max(1, overlay.getHeight());
                    float progress = Math.min(1f, -clampedDy / (h * 0.45f));
                    overlay.setTranslationY(clampedDy * 0.92f);
                    overlay.setAlpha(1f - progress * 0.50f);
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (!gestureCaptured) return true;
                gestureCaptured = false;
                float vy = 0f;
                if (velocityTracker != null) {
                    velocityTracker.addMovement(event);
                    velocityTracker.computeCurrentVelocity(1000);
                    vy = velocityTracker.getYVelocity();
                    recycleVelocity();
                }
                float dy = event.getRawY() - downRawY;
                boolean releasedOnExit = exitPressed && isInsideExitButton(event.getRawX(), event.getRawY());
                exitPressed = false;
                setExitButtonPressed(false);

                if (releasedOnExit && !swipingUp) {
                    exit(true);
                    return true;
                }
                if (swipingUp) {
                    swipingUp = false;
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
                pulseChromeHints();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                gestureCaptured = false;
                swipingUp = false;
                exitPressed = false;
                setExitButtonPressed(false);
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

    private void recycleVelocity() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private boolean isInsideExitButton(float rawX, float rawY) {
        if (exitButton == null || !exitButton.isShown()) return false;
        int[] loc = new int[2];
        exitButton.getLocationOnScreen(loc);
        int slop = ui.dp(12);
        hitRect.set(loc[0] - slop, loc[1] - slop,
                loc[0] + exitButton.getWidth() + slop,
                loc[1] + exitButton.getHeight() + slop);
        return hitRect.contains(Math.round(rawX), Math.round(rawY));
    }

    private void setExitButtonPressed(boolean pressed) {
        if (exitButton == null) return;
        exitButton.setBackground(ui.shapeWithStroke(
                pressed ? 0x240f172a : 0x100f172a,
                pressed ? activeAccent : 0x220f172a, 1, 18));
    }

    private void pulseChromeHints() {
        ui.handler.removeCallbacks(fadeHintsTask);
        if (exitButton != null) exitButton.animate().alpha(1f).setDuration(160).start();
        if (swipeHintBox != null) swipeHintBox.animate().alpha(1f).setDuration(160).start();
        ui.handler.postDelayed(fadeHintsTask, 3200);
    }

    private void dimChromeHints() {
        if (!showing) return;
        if (exitButton != null) exitButton.animate().alpha(0.75f).setDuration(500).start();
        if (swipeHintBox != null) swipeHintBox.animate().alpha(0.62f).setDuration(500).start();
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
        enteredAt = SystemClock.uptimeMillis();
        lastShiftStep = 0;
        renderedTrackKey = "";
        lyricTrackKey = "";
        syncedLyrics = Collections.emptyList();
        activeLyricIndex = -1;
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
                        }
                    }).start();
        } else {
            exitingAnimation = false;
            removeOverlayNow();
        }
    }

    private void finishExitState() {
        showing = false;
        ui.handler.removeCallbacks(fadeHintsTask);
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

    private void removeOverlayNow() {
        if (overlay != null) {
            overlay.animate().cancel();
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
        }
        clearOverlayRefs();
    }

    private void clearOverlayRefs() {
        overlay = null;
        ambientView = null;
        washScrimView = null;
        stage = null;
        topBar = null;
        statusPill = null;
        statusDot = null;
        statusLabel = null;
        exitButton = null;
        coverMat = null;
        coverView = null;
        composerView = null;
        titleView = null;
        movementView = null;
        artistView = null;
        albumView = null;
        lyricRow = null;
        lyricAccentBar = null;
        lyricView = null;
        lyricTransView = null;
        progressContainer = null;
        progressTrack = null;
        progressFill = null;
        progressDot = null;
        elapsedView = null;
        durationView = null;
        swipeHintBox = null;
    }

    private void buildOverlay() {
        removeOverlayNow();
        ViewGroup host = hostContainer();
        if (host == null) return;

        overlay = new FrameLayout(ui);
        overlay.setBackgroundColor(PAPER_BG);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setContentDescription("画廊播放屏保，上滑或点击右上角收起");

        Configuration config = ui.getResources().getConfiguration();
        landscapeMode = config.screenWidthDp > config.screenHeightDp && config.screenWidthDp >= 480;
        int screenW = ui.getResources().getDisplayMetrics().widthPixels;
        int screenH = ui.getResources().getDisplayMetrics().heightPixels;

        // Layer 1: Soft watercolor bleed from the album cover across the upper half of the poster
        ambientView = new ImageView(ui);
        ambientView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ambientView.setAlpha(0.24f);
        overlay.addView(ambientView, new FrameLayout.LayoutParams(-1, -1));

        // Layer 2: Warm museum cotton-paper wash (softly tinted top -> crisp matte paper bottom)
        washScrimView = new View(ui);
        applyWashGradient(PAPER_BG);
        overlay.addView(washScrimView, new FrameLayout.LayoutParams(-1, -1));

        // Layer 3: Editorial Poster Layout Shell
        LinearLayout shell = ui.column();
        int padH = ui.dp(landscapeMode ? 36 : 24);
        int padTop = ui.dp(landscapeMode ? 18 : 20);
        int padBottom = ui.dp(12);
        shell.setPadding(padH, padTop, padH, padBottom);
        overlay.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets cutout = insets.getInsets(WindowInsets.Type.displayCutout());
                shell.setPadding(padH + cutout.left, padTop + cutout.top,
                        padH + cutout.right, padBottom + cutout.bottom);
            }
            return insets;
        });

        // Top Header: Album-pigment status capsule on left + tactile ceramic 「收起 ✕」 pill on right
        topBar = ui.row();
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        statusPill = ui.row();
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setPadding(ui.dp(12), ui.dp(6), ui.dp(13), ui.dp(6));
        statusPill.setBackground(ui.shape(activeSoftBg, 16));

        statusDot = new View(ui);
        statusDot.setBackground(ui.shape(activeAccent, 4));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(ui.dp(7), ui.dp(7));
        dotLp.setMarginEnd(ui.dp(7));
        statusPill.addView(statusDot, dotLp);

        statusLabel = ui.single("正在播放", 13, activeAccent, true);
        statusLabel.setLetterSpacing(0.02f);
        statusPill.addView(statusLabel, new LinearLayout.LayoutParams(-2, -2));

        topBar.addView(statusPill, new LinearLayout.LayoutParams(-2, -2));
        topBar.addView(new View(ui), new LinearLayout.LayoutParams(0, 0, 1));

        exitButton = ui.row();
        exitButton.setGravity(Gravity.CENTER);
        exitButton.setPadding(ui.dp(14), ui.dp(7), ui.dp(13), ui.dp(7));
        setExitButtonPressed(false);
        exitButton.setContentDescription("退出屏保");
        TextView exitText = ui.single("收起", 13, INK_ARTIST, true);
        LinearLayout.LayoutParams exitTextLp = new LinearLayout.LayoutParams(-2, -2);
        exitTextLp.setMarginEnd(ui.dp(5));
        exitButton.addView(exitText, exitTextLp);
        ImageView closeIcon = new ImageView(ui);
        closeIcon.setImageDrawable(new PlayerIcon("close", INK_ARTIST, ui.dp(12)));
        exitButton.addView(closeIcon, new LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)));
        topBar.addView(exitButton, new LinearLayout.LayoutParams(-2, -2));
        shell.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        // Center Stage: Gallery-Matted Artwork Frame + Bold Swiss Poster Typography
        stage = new LinearLayout(ui);
        stage.setOrientation(landscapeMode ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        stage.setGravity(landscapeMode ? Gravity.CENTER_VERTICAL : Gravity.TOP);

        int innerW = Math.max(ui.dp(240), screenW - padH * 2);
        int innerH = Math.max(ui.dp(300), screenH - padTop - padBottom - ui.dp(128));
        int coverSize = computeCoverSize(landscapeMode, innerW, innerH);

        // Gallery Mat Board Frame (#FCFBF8 mat around the artwork, casting a rich shadow)
        coverMat = new FrameLayout(ui);
        int matPad = ui.dp(7);
        coverMat.setPadding(matPad, matPad, matPad, matPad);
        coverMat.setBackground(ui.shapeWithStroke(MAT_FRAME_BG, MAT_BORDER, 1, 20));
        coverMat.setElevation(ui.dp(20));

        FrameLayout innerArtClip = new FrameLayout(ui);
        innerArtClip.setBackground(ui.shape(0xffe6e2d8, 14));
        innerArtClip.setClipToOutline(true);

        coverView = new ImageView(ui) {
            @Override public void setImageBitmap(Bitmap bm) {
                super.setImageBitmap(bm);
                refreshPaletteAndAmbient(getDrawable());
            }
            @Override public void setImageDrawable(Drawable drawable) {
                super.setImageDrawable(drawable);
                refreshPaletteAndAmbient(drawable);
            }
        };
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        innerArtClip.addView(coverView, new FrameLayout.LayoutParams(-1, -1));
        coverMat.addView(innerArtClip, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(coverSize, coverSize);
        if (!landscapeMode) {
            coverLp.gravity = Gravity.CENTER_HORIZONTAL;
            coverLp.topMargin = ui.dp(14);
        }
        stage.addView(coverMat, coverLp);

        // Swiss Editorial Left-Aligned Typography Column
        LinearLayout metaCol = ui.column();
        metaCol.setGravity(landscapeMode ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        LinearLayout.LayoutParams metaHostLp = landscapeMode
                ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, 0, 1);
        if (landscapeMode) {
            metaHostLp.setMarginStart(ui.dp(32));
        } else {
            metaHostLp.topMargin = ui.dp(20);
        }

        composerView = ui.text("", 14, activeAccent, true);
        composerView.setLetterSpacing(0.04f);
        composerView.setMaxLines(2);
        composerView.setEllipsize(TextUtils.TruncateAt.END);
        composerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(-1, -2);
        compLp.bottomMargin = ui.dp(4);
        metaCol.addView(composerView, compLp);

        titleView = new TextView(ui);
        titleView.setTextSize(25);
        titleView.setTextColor(INK_PRIMARY);
        titleView.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        titleView.setMaxLines(3);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setLineSpacing(0f, 1.10f);
        metaCol.addView(titleView, new LinearLayout.LayoutParams(-1, -2));

        movementView = ui.text("", 15, activeAccent, true);
        movementView.setMaxLines(2);
        movementView.setEllipsize(TextUtils.TruncateAt.END);
        movementView.setVisibility(View.GONE);
        LinearLayout.LayoutParams movLp = new LinearLayout.LayoutParams(-1, -2);
        movLp.topMargin = ui.dp(5);
        metaCol.addView(movementView, movLp);

        artistView = ui.text("", 18, INK_ARTIST, true);
        artistView.setMaxLines(2);
        artistView.setEllipsize(TextUtils.TruncateAt.END);
        artistView.setLineSpacing(0f, 1.12f);
        LinearLayout.LayoutParams artistLp = new LinearLayout.LayoutParams(-1, -2);
        artistLp.topMargin = ui.dp(7);
        metaCol.addView(artistView, artistLp);

        albumView = ui.text("", 15, INK_ALBUM, false);
        albumView.setMaxLines(2);
        albumView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams albumLp = new LinearLayout.LayoutParams(-1, -2);
        albumLp.topMargin = ui.dp(4);
        metaCol.addView(albumView, albumLp);

        // Synced Lyric Quote with dynamic album-pigment vertical bar
        LinearLayout lyricSpacerWrap = ui.column();
        lyricSpacerWrap.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lyricWrapLp = landscapeMode
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(-1, 0, 1);
        if (landscapeMode) lyricWrapLp.topMargin = ui.dp(18);
        else lyricWrapLp.topMargin = ui.dp(8);

        lyricRow = ui.row();
        lyricRow.setGravity(Gravity.CENTER_VERTICAL);

        lyricAccentBar = new View(ui);
        lyricAccentBar.setBackground(ui.shape(activeAccent, 2));
        lyricAccentBar.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ui.dp(4), -1);
        barLp.topMargin = ui.dp(3);
        barLp.bottomMargin = ui.dp(3);
        barLp.setMarginEnd(ui.dp(12));
        lyricRow.addView(lyricAccentBar, barLp);

        LinearLayout lyricLinesCol = ui.column();
        lyricView = ui.text("", 17, INK_LYRIC, true);
        lyricView.setMaxLines(2);
        lyricView.setEllipsize(TextUtils.TruncateAt.END);
        lyricView.setLineSpacing(0f, 1.22f);
        lyricLinesCol.addView(lyricView, new LinearLayout.LayoutParams(-1, -2));

        lyricTransView = ui.text("", 13, INK_LYRIC_TRANS, false);
        lyricTransView.setMaxLines(1);
        lyricTransView.setEllipsize(TextUtils.TruncateAt.END);
        lyricTransView.setVisibility(View.GONE);
        LinearLayout.LayoutParams transLp = new LinearLayout.LayoutParams(-1, -2);
        transLp.topMargin = ui.dp(3);
        lyricLinesCol.addView(lyricTransView, transLp);

        lyricRow.addView(lyricLinesCol, new LinearLayout.LayoutParams(0, -2, 1));
        lyricSpacerWrap.addView(lyricRow, new LinearLayout.LayoutParams(-1, -2));
        metaCol.addView(lyricSpacerWrap, lyricWrapLp);

        stage.addView(metaCol, metaHostLp);
        shell.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        // Bottom Poster Dock: Editorial hairline + sculpted pigment progress + 15.5sp tabular time
        LinearLayout bottomDock = ui.column();
        bottomDock.setGravity(Gravity.CENTER_HORIZONTAL);

        View divider = new View(ui);
        divider.setBackgroundColor(HAIRLINE_DIVIDER);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, 1);
        divLp.bottomMargin = ui.dp(12);
        bottomDock.addView(divider, divLp);

        progressContainer = new FrameLayout(ui);
        progressTrack = new FrameLayout(ui);
        progressTrack.setBackground(ui.shape(TRACK_GROOVE, 3));
        progressFill = new View(ui);
        progressFill.setBackground(ui.shape(activeAccent, 3));
        progressTrack.addView(progressFill, new FrameLayout.LayoutParams(0, -1));
        FrameLayout.LayoutParams trackLp = new FrameLayout.LayoutParams(-1, ui.dp(5), Gravity.CENTER_VERTICAL);
        progressContainer.addView(progressTrack, trackLp);

        progressDot = new View(ui);
        progressDot.setBackground(ui.shapeWithStroke(activeAccent, MAT_FRAME_BG, 2, 6));
        FrameLayout.LayoutParams dotPlayLp = new FrameLayout.LayoutParams(ui.dp(12), ui.dp(12), Gravity.CENTER_VERTICAL | Gravity.START);
        progressContainer.addView(progressDot, dotPlayLp);
        progressContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) applyProgressWidth();
        });
        bottomDock.addView(progressContainer, new LinearLayout.LayoutParams(-1, ui.dp(14)));

        LinearLayout timeRow = ui.row();
        timeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams timeRowLp = new LinearLayout.LayoutParams(-1, -2);
        timeRowLp.topMargin = ui.dp(5);

        elapsedView = ui.text("0:00", 15, INK_TIME_ELAPSED, true);
        elapsedView.setFontFeatureSettings("tnum");
        durationView = ui.text("0:00", 15, INK_TIME_TOTAL, true);
        durationView.setFontFeatureSettings("tnum");
        durationView.setGravity(Gravity.END);

        timeRow.addView(elapsedView, new LinearLayout.LayoutParams(-2, -2));
        timeRow.addView(new View(ui), new LinearLayout.LayoutParams(0, 0, 1));
        timeRow.addView(durationView, new LinearLayout.LayoutParams(-2, -2));
        bottomDock.addView(timeRow, timeRowLp);

        swipeHintBox = ui.column();
        swipeHintBox.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hintBoxLp = new LinearLayout.LayoutParams(-2, -2);
        hintBoxLp.topMargin = ui.dp(10);
        View pillHandle = new View(ui);
        pillHandle.setBackground(ui.shape(0x2e0f172a, 2));
        swipeHintBox.addView(pillHandle, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(4)));
        TextView swipeLabel = ui.single("上滑返回", 11, INK_ALBUM, false);
        swipeLabel.setPadding(0, ui.dp(3), 0, 0);
        swipeHintBox.addView(swipeLabel, new LinearLayout.LayoutParams(-2, -2));
        bottomDock.addView(swipeHintBox, hintBoxLp);

        shell.addView(bottomDock, new LinearLayout.LayoutParams(-1, -2));

        // Seed cover after views exist so palette extraction colors every accent immediately
        seedInitialCoverDrawable(coverView);

        overlay.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            int h = b - t;
            if (w <= 0 || h <= 0 || coverMat == null) return;
            int availW = w - shell.getPaddingLeft() - shell.getPaddingRight();
            int availH = h - shell.getPaddingTop() - shell.getPaddingBottom() - ui.dp(128);
            int updatedSize = computeCoverSize(landscapeMode, availW, availH);
            ViewGroup.LayoutParams clp = coverMat.getLayoutParams();
            if (clp.width != updatedSize || clp.height != updatedSize) {
                clp.width = updatedSize;
                clp.height = updatedSize;
                coverMat.setLayoutParams(clp);
            }
        });

        overlay.addView(shell, new FrameLayout.LayoutParams(-1, -1));
        host.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.requestApplyInsets();
    }

    private int computeCoverSize(boolean landscape, int availW, int availH) {
        if (landscape) {
            return Math.max(ui.dp(160), Math.min(ui.dp(296), Math.min(availH - ui.dp(8), Math.round(availW * 0.42f))));
        }
        // Lock to full poster column width whenever vertical height permits, for true Swiss grid alignment.
        return Math.max(ui.dp(180), Math.min(availW, Math.round(availH * 0.64f)));
    }

    private void applyWashGradient(int topWash) {
        if (washScrimView == null) return;
        int midPaper = 0xe4000000 | (PAPER_BG & 0x00ffffff);
        GradientDrawable wash = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{
                        (0xd8 << 24) | (topWash & 0x00ffffff),
                        midPaper,
                        PAPER_BG
                });
        washScrimView.setBackground(wash);
    }

    private void applyDynamicPalette(ScreensaverModel.PosterPalette palette) {
        activeAccent = palette.accentInk;
        activeSoftBg = palette.accentSoftBg;
        applyWashGradient(palette.topWash);
        if (statusPill != null) statusPill.setBackground(ui.shape(activeSoftBg, 16));
        if (composerView != null) composerView.setTextColor(activeAccent);
        if (movementView != null) movementView.setTextColor(activeAccent);
        if (lyricAccentBar != null) lyricAccentBar.setBackground(ui.shape(activeAccent, 2));
        if (progressFill != null) progressFill.setBackground(ui.shape(activeAccent, 3));
        if (progressDot != null) {
            progressDot.setBackground(ui.shapeWithStroke(activeAccent, MAT_FRAME_BG, 2, 6));
        }
        boolean playing = isActivelyPlaying();
        if (statusDot != null) {
            statusDot.setBackground(ui.shape(playing ? activeAccent : INK_ALBUM, 4));
        }
        if (statusLabel != null) {
            statusLabel.setTextColor(playing ? activeAccent : INK_ARTIST);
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

    private void refreshPaletteAndAmbient(Drawable drawable) {
        if (ambientView == null || drawable == null) return;
        try {
            int size = 56;
            Bitmap tiny = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(tiny);
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(1.45f);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            paint.setColorFilter(new ColorMatrixColorFilter(cm));

            if (drawable instanceof BitmapDrawable && ((BitmapDrawable) drawable).getBitmap() != null) {
                Bitmap src = ((BitmapDrawable) drawable).getBitmap();
                if (!src.isRecycled()) {
                    int marginX = src.getWidth() * 12 / 100;
                    int marginY = src.getHeight() * 12 / 100;
                    Rect crop = new Rect(marginX, marginY, src.getWidth() - marginX, src.getHeight() - marginY);
                    canvas.drawBitmap(src, crop, new Rect(0, 0, size, size), paint);
                }
            } else {
                drawable.setBounds(0, 0, size, size);
                drawable.draw(canvas);
            }
            int[] pixels = new int[size * size];
            tiny.getPixels(pixels, 0, size, 0, 0, size, size);
            ScreensaverModel.PosterPalette palette = ScreensaverModel.extractPosterPalette(pixels);
            applyDynamicPalette(palette);

            ScreensaverModel.blurArgb(pixels, size, size, 9);
            tiny.setPixels(pixels, 0, size, 0, 0, size, size);
            ambientView.setImageBitmap(tiny);
        } catch (RuntimeException ignored) {}
    }

    void update() {
        boolean playing = isActivelyPlaying();
        syncKeepScreenOn(playing);
        if (!showing || overlay == null) return;
        if (ui.remoteScreens.remoteMode()) {
            updateRemote(playing);
        } else {
            updateLocal(playing);
        }
    }

    private void updatePlayStatusBadge(boolean playing, int oneBasedIndex, int total) {
        if (statusDot != null) {
            statusDot.setBackground(ui.shape(playing ? activeAccent : INK_ALBUM, 4));
        }
        if (statusPill != null) {
            statusPill.setBackground(ui.shape(playing ? activeSoftBg : 0x120f172a, 16));
        }
        if (statusLabel != null) {
            statusLabel.setTextColor(playing ? activeAccent : INK_ARTIST);
            String base = ui.remoteScreens.remoteMode()
                    ? (playing ? "遥控播放 · " + ui.devices.targetName() : "已暂停 · " + ui.devices.targetName())
                    : (playing ? "正在播放" : "已暂停");
            if (total > 1 && oneBasedIndex > 0 && oneBasedIndex <= total) {
                base += String.format(Locale.ROOT, "  ·  %02d / %02d", oneBasedIndex, total);
            }
            if (!TextUtils.equals(statusLabel.getText(), base)) statusLabel.setText(base);
        }
    }

    private void updateLocal(boolean playing) {
        PlaybackService service = ui.playback;
        TidalClient.Track current = service == null ? null : service.current();
        if (current == null) {
            updatePlayStatusBadge(false, 0, 0);
            setTrackLabels("", "尚未播放", "", "", "");
            updateTiming(0, 0);
            updateLyricLine("", 0);
            return;
        }
        updatePlayStatusBadge(playing, service.index + 1, service.queue.size());
        String key = "local:" + current.id + ":" + current.cover + ":" + current.localUri;
        if (!key.equals(renderedTrackKey)) {
            renderedTrackKey = key;
            ClassicalMeta.NowPlayingInfo np = ClassicalMeta.nowPlayingInfo(current);
            String composer = np.classical && !np.composer.isEmpty() ? np.composer : "";
            String title = np.classical ? np.primaryTitle : UiKit.displayTitle(current);
            String movement = np.classical && !np.movement.isEmpty() ? np.movement : "";
            String artist = np.classical && !np.performerLine.isEmpty() ? np.performerLine : current.artist;
            String album = current.album == null ? "" : current.album.trim();
            setTrackLabels(composer, title, movement, artist, album);
            ui.artwork.load(coverView, current, 640);
        }
        long playerDur = service.loading ? 0 : service.player.getDuration();
        long duration = playerDur > 0 ? playerDur : DownloadTasks.length(current) * 1000L;
        long elapsed = Math.max(0, service.playbackPosition());
        updateTiming(elapsed, duration);
        updateLyricLine(TrackExtras.lyricKey(current), elapsed);
    }

    private void updateRemote(boolean playing) {
        RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
        RemoteDevices.Track current = state == null ? null : state.current();
        if (current == null) {
            updatePlayStatusBadge(false, 0, 0);
            setTrackLabels("", "尚未播放", "", "", "");
            updateTiming(0, 0);
            updateLyricLine("", 0);
            return;
        }
        updatePlayStatusBadge(playing, state.index + 1, state.queue.size());
        String key = "remote:" + current.id + ":" + current.cover;
        if (!key.equals(renderedTrackKey)) {
            renderedTrackKey = key;
            setTrackLabels("", current.title, "", current.artist, current.album);
            String artName = current.album.isEmpty() ? current.title : current.album;
            ui.artwork.load(coverView, current.cover, 640, artName);
        }
        long duration = Math.max(0, state.durationMs);
        long elapsed = Math.max(0, state.position());
        updateTiming(elapsed, duration);
        String lKey = current.tidalId > 0 ? "tidal:" + current.tidalId : "remote:" + current.id;
        updateLyricLine(lKey, elapsed);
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
            titleView.setTextSize(cleanTitle.length() > 42 ? 22 : 25);
        }
        if (movementView != null) {
            movementView.setText(cleanMovement);
            movementView.setVisibility(cleanMovement.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (artistView != null) {
            artistView.setText(cleanArtist);
            artistView.setVisibility(cleanArtist.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (albumView != null) {
            albumView.setText(cleanAlbum);
            albumView.setVisibility(cleanAlbum.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void updateTiming(long elapsedMs, long durationMs) {
        lastElapsedMs = elapsedMs;
        lastDurationMs = durationMs;
        applyProgressWidth();
        if (elapsedView != null) {
            String elapsedText = UiKit.formatTime(elapsedMs);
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
        double ratio = lastDurationMs <= 0 ? 0.0 : Math.max(0.0, Math.min(1.0, lastElapsedMs / (double) lastDurationMs));
        int fill = (int) Math.round(width * ratio);
        ViewGroup.LayoutParams lp = progressFill.getLayoutParams();
        if (lp.width != fill) {
            lp.width = fill;
            progressFill.setLayoutParams(lp);
        }
        if (progressDot != null) {
            int dotW = progressDot.getWidth() > 0 ? progressDot.getWidth() : ui.dp(12);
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
            setLyricText("", "");
            return;
        }
        if (!key.equals(lyricTrackKey)) {
            TrackExtras.LyricPayload cached = ui.trackExtras.cachedLyrics(key);
            if (cached == null) {
                lyricTrackKey = key;
                syncedLyrics = Collections.emptyList();
                activeLyricIndex = -1;
                setLyricText("", "");
                ui.trackExtras.ensureCurrentLyricsCached();
                return;
            }
            lyricTrackKey = key;
            String subtitles = "";
            if (cached.data != null) {
                subtitles = cached.data.isNull("subtitles") ? "" : cached.data.optString("subtitles");
                if (subtitles.isEmpty() && !cached.data.isNull("lyrics")) {
                    subtitles = cached.data.optString("lyrics");
                }
            }
            syncedLyrics = ScreensaverModel.parseSyncedLyrics(subtitles);
            activeLyricIndex = -1;
        }
        int nextIndex = ScreensaverModel.activeLineIndex(syncedLyrics, activeLyricIndex, elapsedMs);
        activeLyricIndex = nextIndex;
        setLyricText(
                ScreensaverModel.activeLyricText(syncedLyrics, nextIndex),
                ScreensaverModel.activeLyricTranslation(syncedLyrics, nextIndex));
    }

    private void setLyricText(String nextMain, String nextTrans) {
        if (lyricView == null) return;
        String combined = nextMain + "\n" + nextTrans;
        if (combined.equals(shownLyricKey)) return;
        shownLyricKey = combined;
        lyricView.animate().cancel();
        if (lyricTransView != null) lyricTransView.animate().cancel();
        if (nextMain.isEmpty()) {
            if (lyricAccentBar != null) lyricAccentBar.setVisibility(View.INVISIBLE);
            lyricView.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                if (lyricView != null && shownLyricKey.startsWith("\n")) lyricView.setText("");
            }).start();
            if (lyricTransView != null) {
                lyricTransView.setVisibility(View.GONE);
                lyricTransView.setText("");
            }
        } else {
            if (lyricAccentBar != null) lyricAccentBar.setVisibility(View.VISIBLE);
            lyricView.setAlpha(0.2f);
            lyricView.setText(nextMain);
            lyricView.animate().alpha(1f).setDuration(190).start();
            if (lyricTransView != null) {
                if (nextTrans.isEmpty()) {
                    lyricTransView.setVisibility(View.GONE);
                    lyricTransView.setText("");
                } else {
                    lyricTransView.setVisibility(View.VISIBLE);
                    lyricTransView.setAlpha(0.2f);
                    lyricTransView.setText(nextTrans);
                    lyricTransView.animate().alpha(1f).setDuration(190).start();
                }
            }
        }
    }

    private void applyPixelShift(long nowUptimeMs) {
        if (stage == null) return;
        int step = (int) ((nowUptimeMs - enteredAt) / 60_000L);
        if (step == lastShiftStep) return;
        lastShiftStep = step;
        int[] shift = ScreensaverModel.pixelShiftDp(step);
        stage.animate()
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

    private void applyDimBrightness(boolean dim) {
        Window window = ui.getWindow();
        if (window == null) return;
        WindowManager.LayoutParams lp = window.getAttributes();
        float target;
        if (dim) {
            int raw = Settings.System.getInt(ui.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
            target = ScreensaverModel.dimmedBrightness(raw);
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
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = window.getAttributes();
                if (savedCutoutMode < 0) savedCutoutMode = lp.layoutInDisplayCutoutMode;
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    window.setAttributes(lp);
                }
            }
            window.setStatusBarColor(PAPER_BG);
            window.setNavigationBarColor(PAPER_BG);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(mask, mask);
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            } else {
                int flags = decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                decor.setSystemUiVisibility(flags);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 28 && savedCutoutMode >= 0) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.layoutInDisplayCutoutMode = savedCutoutMode;
                savedCutoutMode = -1;
                window.setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(true);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            } else {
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
        }
    }
}
