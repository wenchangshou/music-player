package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: NowPlayingScreen. */
@UnstableApi
final class NowPlayingScreen {
    final MainActivity ui;

    NowPlayingScreen(MainActivity ui) {
        this.ui = ui;
        spectrum = new SpectrumStage(ui);
    }

    TextView time;
    TextView composerLabel;
    TextView movementLabel;
    Button outputButton;
    Button eqButton;

    void buildMini() {
        ui.mini = ui.column();
        ui.mini.setBackground(ui.shapeWithStroke(ListeningRoomColors.CONTROL_SURFACE, ListeningRoomColors.BORDER, 1, 12));
        ui.mini.setClipToOutline(true);
        if (ListeningRoomColors.isLight()) ui.mini.setElevation(ui.dp(3));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(ui.dp(8), 0, ui.dp(8), ui.dp(4));
        ui.root.addView(ui.mini, params);

        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(6), 0, ui.dp(2), 0);
        bar.setMinimumHeight(ui.dp(52));
        ui.mini.addView(bar);

        LinearLayout track = ui.row();
        track.setGravity(Gravity.CENTER_VERTICAL);
        track.setMinimumHeight(ui.dp(52));
        track.setOnClickListener(v -> ui.open(Page.PLAYER));
        track.setFocusable(true);
        bar.addView(track, new LinearLayout.LayoutParams(0, -2, 1));
        ui.miniArt = ui.art(36);
        ui.miniArt.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        track.addView(ui.miniArt);
        LinearLayout info = ui.column();
        info.setGravity(Gravity.CENTER_VERTICAL);
        info.setPadding(ui.dp(8), 0, 0, 0);
        ui.miniTitle = ui.marquee("", 14, INK, true);
        ui.miniArtist = ui.marquee("", 12, MUTED, false);
        track.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo node) {
                super.onInitializeAccessibilityNodeInfo(host, node);
                node.setContentDescription("打开播放器，" + ui.miniTitle.getText() + " " + ui.miniArtist.getText());
            }
        });
        info.addView(ui.miniTitle);
        info.addView(ui.miniArtist);
        track.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        GestureDetector gestures = new GestureDetector(ui, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent event) {
                return track.performClick();
            }
            @Override public boolean onFling(MotionEvent start, MotionEvent end, float velocityX, float velocityY) {
                if (start == null || end == null) return false;
                float dx = end.getX() - start.getX();
                if (Math.abs(dx) > ui.dp(48) && Math.abs(dx) > Math.abs(end.getY() - start.getY())
                        && Math.abs(velocityX) > ui.dp(180)) {
                    ui.remoteScreens.control(dx < 0 ? "next" : "previous");
                    return true;
                }
                return false;
            }
        });
        track.setOnTouchListener((view, event) -> {
            gestures.onTouchEvent(event);
            view.setPressed(event.getActionMasked() == MotionEvent.ACTION_DOWN);
            return true;
        });

        bar.addView(ui.glyph("devices", ui.remoteScreens.remoteMode() ? ACCENT : MUTED, 18, "选择输出设备", this::showOutputDevicePicker),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        bar.addView(ui.glyph("queue", MUTED, 18, "查看播放队列", () -> ui.open(Page.QUEUE)),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        ui.miniPlay = ui.glyph("play", INK, 18, "播放", this::toggle);
        ui.miniPlay.setBackground(ui.shape(ListeningRoomColors.isLight() ? RAISED : SURFACE, 20));
        bar.addView(ui.miniPlay, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));

        ui.miniTrack = new android.widget.FrameLayout(ui);
        ui.miniTrack.setBackgroundColor(ListeningRoomColors.TRACK_BG);
        ui.miniProgress = new View(ui);
        ui.miniProgress.setBackgroundColor(ACCENT);
        ui.miniTrack.addView(ui.miniProgress, new android.widget.FrameLayout.LayoutParams(0, -1));
        ui.mini.addView(ui.miniTrack, new LinearLayout.LayoutParams(-1, ui.dp(2)));
    }

    android.widget.ImageButton sleepButton;
    String visibleSleep;

    /** Sleep timer: stop after a time (fading out), at the end of this song or of this album. */
    void chooseSleep() {
        PlaybackService playback = ui.playback;
        if (playback == null) return;
        int[] minutes = {15, 30, 45, 60, 90};
        List<String> labels = new ArrayList<>();
        for (int value : minutes) labels.add(value + " 分钟后");
        labels.add("播完这首后");
        labels.add("播完这张专辑后");
        if (playback.sleepMode != PlaybackService.SLEEP_OFF) labels.add("关闭定时（" + playback.sleepLabel() + "）");
        ActionSheet.list(ui, "睡眠定时", labels.toArray(new String[0]), which -> {
            if (ui.playback == null) return;
            if (which < minutes.length) ui.playback.sleepIn(minutes[which]);
            else if (which == minutes.length) ui.playback.sleepAfter(PlaybackService.SLEEP_TRACK);
            else if (which == minutes.length + 1) ui.playback.sleepAfter(PlaybackService.SLEEP_ALBUM);
            else ui.playback.cancelSleep();
            String label = ui.playback.sleepLabel();
            ui.toast(label.isEmpty() ? "已关闭睡眠定时" : "睡眠定时 · " + label);
            updatePlayer();
        });
    }

    /** The sleep button lights up and reads the time left while a timer runs. */
    void updateSleep() {
        if (sleepButton == null || ui.playback == null) return;
        String label = ui.playback.sleepLabel();
        if (label.equals(visibleSleep)) return;
        visibleSleep = label;
        sleepButton.setImageDrawable(new PlayerIcon("sleep", label.isEmpty() ? MUTED : ACCENT, ui.dp(18)));
        sleepButton.setContentDescription(label.isEmpty() ? "睡眠定时" : "睡眠定时 · " + label);
    }

    void buildNowPlaying() {
        visibleSleep = null;
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(2));
        top.addView(ui.glyph("down", INK, 20, "收起播放器", () -> showPlaybackMode(false)),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        top.addView(ui.glyph("screensaver", MUTED, 19, "进入播放屏保", () -> ui.screensaver.enter()),
                new LinearLayout.LayoutParams(ui.dp(44), ui.dp(48)));

        LinearLayout headerCol = ui.column();
        headerCol.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.playerHeading = ui.text("正在播放", 13, INK, true);
        ui.playerHeading.setGravity(Gravity.CENTER);
        ui.playerHeading.setSingleLine();
        ui.playerHeading.setEllipsize(TextUtils.TruncateAt.END);
        headerCol.addView(ui.playerHeading);

        ui.playerSubHeading = ui.marquee("", 10, MUTED, false);
        ui.playerSubHeading.setGravity(Gravity.CENTER);
        ui.longPressToCopy(ui.playerSubHeading, "专辑名", this::currentAlbumText);
        headerCol.addView(ui.playerSubHeading);
        top.addView(headerCol, new LinearLayout.LayoutParams(0, -2, 1));

        boolean remote = ui.remoteScreens.remoteMode();
        if (!remote) {
            sleepButton = ui.glyph("sleep", MUTED, 18, "睡眠定时", this::chooseSleep);
            top.addView(sleepButton, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        } else sleepButton = null;
        top.addView(ui.glyph("more", INK, 20, "歌曲选项", () -> {
            if (remote) ui.remoteScreens.remoteNowPlayingMenu();
            else if (ui.playback != null && ui.playback.current() != null) ui.catalogueScreens.trackMenu(ui.playback.current(), false);
        }), new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        ui.root.addView(top);

        Configuration window = ui.getResources().getConfiguration();
        boolean wide = window.screenWidthDp >= 560 && window.screenWidthDp > window.screenHeightDp;
        LinearLayout panes = wide ? ui.row() : ui.column();
        panes.setBaselineAligned(false);
        ui.root.addView(panes, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout stage = ui.column();
        panes.addView(stage, wide ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, 0, 1));

        GestureDetector[] stageTouch = new GestureDetector[1];
        // The stage watches every touch, so a sideways swipe turns the page even over the lyrics.
        android.widget.FrameLayout artStage = new android.widget.FrameLayout(ui) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                boolean coverPage = stagePage() == PAGE_COVER;
                if (stageTouch[0] != null) stageTouch[0].onTouchEvent(event);
                if (!coverPage) super.dispatchTouchEvent(event);
                return true;
            }
        };
        GradientDrawable stageBackdrop = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{ListeningRoomColors.STAGE_TOP, BG});
        artStage.setBackground(stageBackdrop);

        android.widget.FrameLayout artFrame = new android.widget.FrameLayout(ui);
        ui.cover = ui.art(0);
        if (ListeningRoomColors.isLight()) {
            artStage.setClipChildren(false);
            artFrame.setClipChildren(false);
            ui.cover.setBackground(ui.shape(RAISED, 14));
            ui.cover.setElevation(ui.dp(8));
        }
        ui.cover.setImageResource(R.drawable.listening_room);
        ui.cover.setContentDescription("放大封面");
        ui.cover.setOnClickListener(v -> zoomPlayingCover());
        ImageView shownCover = ui.cover;
        artFrame.addView(ui.cover, new android.widget.FrameLayout.LayoutParams(-1, -1));

        ui.lyricsPane = new android.widget.FrameLayout(ui);
        ui.lyricsPane.setBackgroundColor(BG);
        ui.lyricsPane.setVisibility(View.GONE);

        artStage.addView(artFrame, new android.widget.FrameLayout.LayoutParams(ui.dp(190), ui.dp(190), Gravity.CENTER));
        artStage.addView(ui.lyricsPane, new android.widget.FrameLayout.LayoutParams(-1, -1));
        spectrum.mount(artStage);
        infoPane = new ScrollView(ui);
        infoPane.setVisibility(View.GONE);
        infoPane.setBackgroundColor(BG);
        artStage.addView(infoPane, new android.widget.FrameLayout.LayoutParams(-1, -1));
        infoMode = false;
        infoKey = "";

        // Square cover fills the stage; lyrics use the stage's full width above the controls.
        artStage.addOnLayoutChangeListener((v, left, topPos, right, bottom, oldL, oldT, oldR, oldB) -> {
            int w = right - left - ui.dp(24);
            int h = bottom - topPos - ui.dp(8);
            int size = Math.max(0, Math.min(w, h));
            android.widget.FrameLayout.LayoutParams lp = (android.widget.FrameLayout.LayoutParams) artFrame.getLayoutParams();
            if (lp.width != size || lp.height != size) {
                lp.width = size;
                lp.height = size;
                lp.gravity = Gravity.CENTER;
                artFrame.setLayoutParams(lp);
            }
        });

        // Swipe sideways: cover → lyrics → spectrum → info. Tap the cover to enlarge it,
        // swipe down on the cover or the spectrum to shrink the player.
        stageTouch[0] = new GestureDetector(ui, new GestureDetector.SimpleOnGestureListener() {
            private boolean coverPressed;

            private boolean insideCover(MotionEvent event) {
                float x = event.getX(), y = event.getY();
                return stagePage() == PAGE_COVER && shownCover.isShown()
                        && x >= artFrame.getLeft() && x < artFrame.getRight()
                        && y >= artFrame.getTop() && y < artFrame.getBottom();
            }

            @Override public boolean onDown(MotionEvent event) {
                coverPressed = insideCover(event);
                return true;
            }

            @Override public boolean onSingleTapUp(MotionEvent event) {
                return coverPressed && shownCover == ui.cover && ui.page == Page.PLAYER
                        && insideCover(event) && shownCover.performClick();
            }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                int page = stagePage();
                if (dy > ui.dp(50) && Math.abs(velocityY) > ui.dp(200) && Math.abs(dy) > Math.abs(dx) * 1.5f
                        && (page == PAGE_COVER || page == PAGE_SPECTRUM)) {
                    showPlaybackMode(false);
                    return true;
                }
                if (Math.abs(dx) > ui.dp(56) && Math.abs(velocityX) > ui.dp(200) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    turnStage(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });
        stageTouch[0].setOnDoubleTapListener(null);
        stage.addView(artStage, new LinearLayout.LayoutParams(-1, 0, 1));
        stageTabs = new FrameLayout(ui);
        stage.addView(stageTabs);
        shownStagePage = -1;

        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(8));

        LinearLayout titleRow = ui.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(0, ui.dp(4), 0, 0);

        LinearLayout song = ui.column();
        composerLabel = ui.single("", 11, GOLD, true);
        composerLabel.setVisibility(View.GONE);
        composerLabel.setPadding(0, 0, ui.dp(8), ui.dp(2));
        composerLabel.setOnClickListener(v -> openPlayingComposer());

        ui.title = ui.lines("", 19, INK, true, 3);
        ui.tapToExpand(ui.title, 3);
        ui.longPressToCopy(ui.title, "歌曲名", () -> textOf(ui.title));

        movementLabel = ui.lines("", 13, GOLD, true, 2);
        movementLabel.setVisibility(View.GONE);
        movementLabel.setPadding(0, ui.dp(2), ui.dp(8), 0);
        ui.tapToExpand(movementLabel, 2);
        ui.longPressToCopy(movementLabel, "乐章名", () -> textOf(movementLabel));

        ui.subtitle = ui.lines("", 12, ACCENT, false, 2);
        ui.subtitle.setCompoundDrawablePadding(ui.dp(4));
        ui.subtitle.setPadding(0, ui.dp(4), ui.dp(8), ui.dp(2));
        ui.subtitle.setMinimumHeight(ui.dp(28));
        ui.subtitle.setOnClickListener(v -> {
            if (ui.remoteScreens.hasPlayingArtist()) ui.remoteScreens.openPlayingArtist();
        });
        ui.longPressToCopy(ui.subtitle, "演奏家", () -> textOf(ui.subtitle));
        ui.playerAlbum = ui.lines("", 12, ACCENT, false, 2);
        ui.playerAlbum.setVisibility(View.GONE);
        ui.playerAlbum.setPadding(0, ui.dp(2), ui.dp(8), ui.dp(4));
        ui.playerAlbum.setMinimumHeight(ui.dp(28));
        ui.playerAlbum.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                new PlayerIcon("forward", ACCENT, ui.dp(16)), null);
        ui.playerAlbum.setCompoundDrawablePadding(ui.dp(4));
        ui.playerAlbum.setOnClickListener(v -> ui.remoteScreens.openPlayingAlbum());
        ui.longPressToCopy(ui.playerAlbum, "专辑名", this::currentAlbumText);

        song.addView(composerLabel);
        song.addView(ui.title);
        song.addView(movementLabel);
        LinearLayout meta = ui.column();
        meta.addView(ui.subtitle);
        meta.addView(ui.playerAlbum);
        song.addView(meta);
        lyricMeta = meta;
        titleRow.addView(song, new LinearLayout.LayoutParams(0, -2, 1));

        ui.favorite = ui.glyph("heart", MUTED, 18, "收藏歌曲", () -> {
            if (ui.playback != null && ui.playback.current() != null) {
                TidalClient.Track cur = ui.playback.current();
                if (cur.isLocal() || cur.isWebdav() || cur.isNetease()) {
                    LocalLibrary owner = favoriteLibrary(cur);
                    owner.toggleLike(cur);
                    if (owner == ui.playback.mediaServerLibrary && cur.isWebdav()
                            && MediaServerClient.isMediaServerStreamUrl(ui, cur.webdavUrl)
                            && owner.liked(cur.id) && !PureLocal.on(ui) && CloudOfflineCache.saveLikes(ui)
                            && !CloudOfflineCache.isCachedRecently(ui, cur)) {
                        CloudOfflineCache.enqueue(ui, java.util.Collections.singletonList(cur), false);
                    }
                    ui.playback.libraryChanged();
                    updatePlayer();
                } else ui.changeFavorite(cur, !ui.favoriteIds.contains(cur.id));
            }
        });
        titleRow.addView(ui.favorite, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        body.addView(titleRow);

        LinearLayout specCard = ui.row();
        specCard.setGravity(Gravity.CENTER_VERTICAL);
        specCard.setBackground(ui.shapeWithStroke(ListeningRoomColors.SPEC_CARD_BG, ListeningRoomColors.BORDER, 1, 12));
        if (ListeningRoomColors.isLight()) specCard.setElevation(ui.dp(1));
        specCard.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        specCard.setMinimumHeight(ui.dp(48));
        LinearLayout.LayoutParams specLp = new LinearLayout.LayoutParams(-1, -2);
        specLp.topMargin = ui.dp(6);
        specLp.bottomMargin = ui.dp(4);
        specCard.setLayoutParams(specLp);
        specCard.setOnClickListener(v -> {
            if (ui.remoteScreens.remoteMode() || ui.playback != null && ui.playback.current() != null
                    && (ui.playback.current().isLocal() || ui.playback.current().isWebdav() || ui.playback.current().isSmb())) {
                showStagePage(PAGE_INFO, 1);
            } else chooseQuality();
        });

        ui.playerSpecTag = ui.single("", 11, GOLD, true);
        ui.playerSpecTag.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
        ui.playerSpecTag.setBackground(ui.shapeWithStroke(ListeningRoomColors.ACCENT_TINT,
                ListeningRoomColors.isLight() ? ListeningRoomColors.ACCENT_BORDER : GOLD, 1, 6));
        specCard.addView(ui.playerSpecTag);

        ui.playerSpecFormat = ui.single("", 12, INK, true);
        ui.playerSpecFormat.setPadding(ui.dp(6), 0, 0, 0);
        ui.playerSpecFormat.setSingleLine();
        ui.playerSpecFormat.setEllipsize(TextUtils.TruncateAt.END);
        specCard.addView(ui.playerSpecFormat, new LinearLayout.LayoutParams(0, -2, 1));

        ui.playerSpecEngine = ui.single("", 11, MUTED, false);
        ui.playerSpecEngine.setPadding(ui.dp(4), 0, 0, 0);
        specCard.addView(ui.playerSpecEngine);

        ui.playerQuality = new Button(ui);
        ui.playerQuality.setVisibility(View.GONE);
        ui.playerDetails = new Button(ui);
        ui.playerDetails.setVisibility(View.GONE);
        ui.playerComments = new Button(ui);
        ui.playerComments.setVisibility(View.GONE);

        body.addView(specCard);
        lyricSpec = specCard;

        ui.seek = new SeekBar(ui);
        ui.seek.setMax(1000);
        ui.seek.setProgressDrawable(buildSeekTrackDrawable());
        ui.seek.setThumb(buildSeekThumbDrawable());
        ui.seek.setThumbOffset(ui.dp(10));
        ui.seek.setSplitTrack(false);
        ui.seek.setContentDescription("播放进度");
        ui.seek.setMinimumHeight(ui.dp(52));
        ui.seek.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        ui.seek.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
            return false;
        });
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ui.seek.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l > 0 && b - t > 0) {
                    v.setSystemGestureExclusionRects(java.util.Collections.singletonList(
                            new android.graphics.Rect(0, 0, r - l, b - t)));
                }
            });
        }
        LinearLayout.LayoutParams seekLayout = new LinearLayout.LayoutParams(-1, ui.dp(52));
        seekLayout.topMargin = ui.dp(4);
        seekLayout.setMarginStart(ui.dp(12));
        seekLayout.setMarginEnd(ui.dp(12));
        body.addView(ui.seek, seekLayout);
        ui.seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser) return;
                long dur = currentDurationMs();
                if (dur > 0 && time != null) {
                    long previewMs = dur * value / bar.getMax();
                    String previewText = UiKit.formatTime(previewMs);
                    if (!TextUtils.equals(time.getText(), previewText)) time.setText(previewText);
                }
                if (!ui.dragging && (ui.remoteScreens.remoteMode()
                        || ui.playback != null && ui.playback.player.isCurrentMediaItemSeekable())) {
                    seekTo(bar);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {
                ui.dragging = true;
                if (time != null) time.setTextColor(GOLD);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (time != null) time.setTextColor(MUTED);
                seekTo(bar);
                ui.dragging = false;
            }
        });

        LinearLayout timing = ui.row();
        timing.setGravity(Gravity.CENTER_VERTICAL);
        timing.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        time = ui.text("0:00", 10, MUTED, false);
        timing.addView(time, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout nextRow = ui.row();
        nextRow.setGravity(Gravity.CENTER_VERTICAL);
        ui.playerNextTrack = ui.text("", 11, MUTED, false);
        ui.playerNextTrack.setGravity(Gravity.CENTER);
        ui.playerNextTrack.setSingleLine();
        ui.playerNextTrack.setEllipsize(TextUtils.TruncateAt.END);
        ui.playerNextTrack.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));
        ui.playerNextTrack.setOnClickListener(v -> ui.open(Page.QUEUE));
        nextRow.addView(ui.playerNextTrack, new LinearLayout.LayoutParams(0, -2, 1));
        if (!remote) nextRow.addView(ui.forYou.suggestButton(), new LinearLayout.LayoutParams(-2, -2));
        timing.addView(nextRow, new LinearLayout.LayoutParams(0, -2, 1));
        lyricNext = nextRow;

        View spacer = new View(ui);
        spacer.setVisibility(View.GONE);
        timing.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1));
        lyricTimingSpacer = spacer;

        ui.total = ui.text("0:00", 10, MUTED, false);
        ui.total.setGravity(Gravity.END);
        timing.addView(ui.total, new LinearLayout.LayoutParams(-2, -2));
        body.addView(timing);

        LinearLayout transport = ui.row();
        transport.setGravity(Gravity.CENTER);
        body.addView(transport, new LinearLayout.LayoutParams(-1, ui.dp(52)));

        ui.shuffle = ui.glyph("shuffle", MUTED, 18, "随机播放", () -> ui.remoteScreens.control("shuffle"));
        ui.repeat = ui.glyph("repeat", MUTED, 18, "循环模式", () -> ui.remoteScreens.control("repeat"));
        ui.play = ui.glyph("play", ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : BG, 20, "播放", this::toggle);
        ui.play.setBackground(ui.shape(GOLD, 26));
        if (ListeningRoomColors.isLight()) ui.play.setElevation(ui.dp(4));

        transport.addView(ui.shuffle, new LinearLayout.LayoutParams(0, ui.dp(52), 1));
        transport.addView(ui.glyph("previous", INK, 20, "上一首", () -> ui.remoteScreens.control("previous")),
                new LinearLayout.LayoutParams(0, ui.dp(52), 1));
        transport.addView(ui.play, new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)));
        transport.addView(ui.glyph("next", INK, 20, "下一首", () -> ui.remoteScreens.control("next")),
                new LinearLayout.LayoutParams(0, ui.dp(52), 1));
        transport.addView(ui.repeat, new LinearLayout.LayoutParams(0, ui.dp(52), 1));

        LinearLayout extras = ui.row();
        extras.setGravity(Gravity.CENTER);
        extras.setPadding(0, ui.dp(6), 0, 0);

        // Kept off screen: other screens still update its visibility.
        ui.playerLyrics = new Button(ui);
        spectrumButton = null;
        outputButton = ui.secondary(remote ? ui.devices.targetName() : "输出", this::showOutputDevicePicker);
        eqButton = ui.secondary(AudioPeq.shortLabel(ui), () -> AudioPeq.showDialog(ui));
        ui.playerQueueBtn = ui.secondary("队列", () -> ui.open(Page.QUEUE));
        Button notes = ui.secondary("手札", ui.aiScreens::showNotes);
        for (Button action : new Button[]{ui.withIcon(outputButton, "devices", MUTED),
                ui.withIcon(eqButton, "eq", MUTED),
                ui.withIcon(ui.playerQueueBtn, "queue", MUTED), ui.withIcon(notes, "note", MUTED)}) {
            action.setSingleLine();
            action.setEllipsize(TextUtils.TruncateAt.END);
            action.setMinimumHeight(ui.dp(48));
            action.setPadding(ui.dp(6), action.getPaddingTop(), ui.dp(6), action.getPaddingBottom());
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, 1);
            if (extras.getChildCount() > 0) cell.setMarginStart(ui.dp(5));
            extras.addView(action, cell);
        }
        updateOutputButton();
        body.addView(extras);
        lyricExtras = extras;

        ui.message = ui.text("", 12, MUTED, false);
        ui.message.setGravity(Gravity.CENTER);
        body.addView(ui.message);
        // Keep part of the stage visible while allowing the controls to scroll on short displays.
        ScrollView controls = new ScrollView(ui) {
            @Override protected void onMeasure(int width, int height) {
                if (!wide && MeasureSpec.getMode(height) == MeasureSpec.AT_MOST) {
                    height = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(height) * 2 / 3, MeasureSpec.AT_MOST);
                }
                super.onMeasure(width, height);
            }
        };
        controls.addView(body);
        panes.addView(controls, wide ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, -2));
        setLyricChrome(ui.lyricsMode || ui.spectrumMode);
        paintSpectrumPill();
        updateStageTabs();
    }

    static final int PAGE_COVER = 0, PAGE_LYRICS = 1, PAGE_SPECTRUM = 2, PAGE_INFO = 3;
    static final String[] PAGE_NAMES = {"封面", "歌词", "频谱", "信息"};
    private ScrollView infoPane;
    private boolean infoMode;
    private String infoKey = "";
    private FrameLayout stageTabs;
    private int shownStagePage = -1;

    int stagePage() {
        if (infoMode) return PAGE_INFO;
        if (ui.lyricsMode) return PAGE_LYRICS;
        if (ui.spectrumMode) return PAGE_SPECTRUM;
        return PAGE_COVER;
    }

    /** One page further in {@code step}'s direction, wrapping around; skips pages that cannot open. */
    void turnStage(int step) {
        int target = Math.floorMod(stagePage() + step, PAGE_NAMES.length);
        showStagePage(target, step);
    }

    void showStagePage(int page, int step) {
        for (int tries = 0; tries < PAGE_NAMES.length; tries++) {
            if (stagePage() == page) break;
            leaveStagePage();
            enterStagePage(page);
            if (stagePage() == page) break;
            // No lyrics for this song, for example: go on to the next page.
            page = Math.floorMod(page + (step < 0 ? -1 : 1), PAGE_NAMES.length);
        }
        updateStageTabs();
    }

    private void leaveStagePage() {
        if (infoMode) closeInfo();
        if (ui.lyricsMode) ui.trackExtras.closeLyrics();
        if (ui.spectrumMode) toggleSpectrum();
    }

    private void enterStagePage(int page) {
        if (page == PAGE_LYRICS) ui.trackExtras.toggleLyrics();
        else if (page == PAGE_SPECTRUM) toggleSpectrum();
        else if (page == PAGE_INFO) openInfo();
    }

    private void openInfo() {
        if (infoPane == null) return;
        infoMode = true;
        infoKey = "";
        refreshInfo();
        if (!infoMode) return;
        infoPane.setVisibility(View.VISIBLE);
        if (ui.cover != null) ui.cover.setVisibility(View.INVISIBLE);
        setLyricChrome(true);
    }

    private void closeInfo() {
        infoMode = false;
        infoKey = "";
        if (infoPane != null) {
            infoPane.removeAllViews();
            infoPane.setVisibility(View.GONE);
        }
        if (ui.cover != null) ui.cover.setVisibility(View.VISIBLE);
        setLyricChrome(false);
    }

    /** Rebuilds the 信息 page when the song or what is known about its audio changes. */
    void refreshInfo() {
        if (!infoMode || infoPane == null || ui.page != Page.PLAYER) return;
        String key;
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            RemoteDevices.Track track = state == null ? null : state.current();
            key = track == null ? "empty" : "r" + track.id + ":" + state.quality + ":" + state.volume
                    + ":" + state.requested + ":" + state.requestedNetease + ":" + state.sourcePath + ":" + state.error;
        } else {
            PlaybackService service = ui.playback;
            TidalClient.Track track = service == null ? null : service.current();
            long directRev = (service != null && service.directOutput != null) ? service.directOutput.revision() : 0L;
            key = track == null ? "empty" : track.id + ":" + service.actualQuality + ":" + service.sourceFormat + ":"
                    + service.sourceSampleRate + ":" + service.sourceBitDepth + ":" + service.sourceBitrate + ":"
                    + service.loading + ":" + selectedQualityName() + ":" + System.identityHashCode(service.playingAudioFormat())
                    + ":" + System.identityHashCode(service.outputConfig) + ":" + directRev + ":" + AudioPeq.isEnabled(ui);
        }
        if (key.equals(infoKey)) return;
        infoKey = key;
        LinearLayout body = ui.remoteScreens.remoteMode() ? remoteDetailsBody() : playerDetailsBody(false);
        infoPane.removeAllViews();
        if (body == null) {
            TextView none = ui.text("暂无播放信息", 14, MUTED, false);
            none.setGravity(Gravity.CENTER);
            none.setPadding(0, ui.dp(40), 0, 0);
            infoPane.addView(none);
            return;
        }
        body.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(16));
        infoPane.addView(body);
    }

    private void updateStageTabs() {
        if (ui.page != Page.PLAYER || stageTabs == null) return;
        int page = stagePage();
        if (page == shownStagePage) return;
        shownStagePage = page;
        stageTabs.removeAllViews();
        stageTabs.addView(ui.tabs(PAGE_NAMES, page, target -> {
            leaveStagePage();
            enterStagePage(target);
            if (stagePage() != target) {
                enterStagePage(page);
                ui.toast("当前歌曲暂时无法打开" + PAGE_NAMES[target]);
            }
            updateStageTabs();
        }), new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    }

    void zoomPlayingCover() {
        if (ui.cover == null) return;
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.Track rt = ui.devices != null && ui.devices.state != null ? ui.devices.state.current() : null;
            String rtTitle = rt == null ? "" : (!rt.album.isEmpty() ? rt.album : rt.title);
            String rtCover = rt == null ? "" : rt.cover;
            ui.zoomCover(ui.cover,
                    rtCover.isEmpty() ? null : image -> ui.artwork.load(image, rtCover, 1280, rtTitle),
                    rtTitle, null, rtCover);
            return;
        }
        TidalClient.Track track = ui.playback == null ? null : ui.playback.current();
        String title = track == null ? "" : (!track.album.isEmpty() ? track.album : track.title);
        ui.zoomCover(ui.cover,
                track == null ? null : image -> ui.artwork.load(image, track, 1280),
                title, track, track == null ? null : track.cover);
    }

    final SpectrumStage spectrum;
    private Button spectrumButton;
    private boolean spectrumPillReady;
    private boolean spectrumPillOn;

    /** Cover, lyrics, or the spectrum. The three share one stage. */
    void toggleSpectrum() {
        if (ui.spectrumMode) {
            ui.spectrumMode = false;
            spectrum.stop(true);
            paintSpectrumPill();
            return;
        }
        ui.spectrumMode = true;
        if (ui.lyricsMode) ui.trackExtras.closeLyrics();
        else spectrum.start();
        paintSpectrumPill();
    }

    void paintSpectrumPill() {
        if (spectrumButton == null) return;
        boolean on = ui.spectrumMode;
        if (spectrumPillReady && spectrumPillOn == on) return;
        spectrumPillReady = true;
        spectrumPillOn = on;
        spectrumButton.setTextColor(on ? GOLD : ListeningRoomColors.CHIP_TEXT);
        spectrumButton.setBackground(ui.shape(on ? ListeningRoomColors.ACCENT_TINT_STRONG : ListeningRoomColors.CHIP_BG, 8));
        spectrumButton.setCompoundDrawablesRelativeWithIntrinsicBounds(
                new PlayerIcon("spectrum", on ? GOLD : ListeningRoomColors.CHIP_ICON, ui.dp(14)), null, null, null);
        spectrumButton.setContentDescription(on ? "关闭频谱" : "频谱");
    }

    private static String textOf(TextView view) {
        return view == null || view.getText() == null ? "" : view.getText().toString().trim();
    }

    private String currentAlbumText() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.Track current = ui.devices != null && ui.devices.state != null ? ui.devices.state.current() : null;
            if (current != null && !TextUtils.isEmpty(current.album)) return current.album.trim();
        } else if (ui.playback != null && ui.playback.current() != null) {
            String album = ui.playback.current().album;
            if (!TextUtils.isEmpty(album)) return album.trim();
        }
        String shown = textOf(ui.playerAlbum);
        if (shown.startsWith("专辑 · ")) return shown.substring("专辑 · ".length()).trim();
        return textOf(ui.playerSubHeading);
    }

    private View lyricSpec;
    private View lyricMeta;
    private View lyricNext;
    private View lyricTimingSpacer;
    private View lyricExtras;

    void setLyricChrome(boolean expandedStage) {
        boolean hasTrack = ui.remoteScreens.remoteMode()
                ? ui.devices.state != null && ui.devices.state.current() != null
                : ui.playback != null && ui.playback.current() != null;
        if (lyricSpec != null) lyricSpec.setVisibility(!expandedStage && hasTrack ? View.VISIBLE : View.GONE);
        if (lyricMeta != null) lyricMeta.setVisibility(expandedStage ? View.GONE : View.VISIBLE);
        if (lyricNext != null) lyricNext.setVisibility(expandedStage ? View.GONE : View.VISIBLE);
        if (lyricTimingSpacer != null) lyricTimingSpacer.setVisibility(expandedStage ? View.VISIBLE : View.GONE);
        if (lyricExtras != null) lyricExtras.setVisibility(expandedStage ? View.GONE : View.VISIBLE);
        if (ui.title != null) ui.title.setTextSize(expandedStage ? 16 : 20);
        if (ui.seek != null) {
            int seekHeight = ui.dp(expandedStage ? 28 : 40);
            ui.seek.setMinimumHeight(seekHeight);
            android.view.ViewGroup.LayoutParams lp = ui.seek.getLayoutParams();
            if (lp != null && lp.height != seekHeight) {
                lp.height = seekHeight;
                ui.seek.setLayoutParams(lp);
            }
        }
    }

    void showPlaybackMode(boolean immersive) {
        if (immersive) {
            if (ui.page != Page.PLAYER) ui.open(Page.PLAYER);
            return;
        }
        if (ui.page == Page.PLAYER) ui.goBack();
    }

    private long pendingSeekMs = -1L;
    private long pendingSeekUntilMs = 0L;
    private static final long SEEK_HOLD_MS = 1800L;

    private android.graphics.drawable.Drawable buildSeekTrackDrawable() {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(ui.dp(3));
        bg.setColor(ListeningRoomColors.TRACK_BG);
        bg.setSize(-1, ui.dp(6));

        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.RECTANGLE);
        fill.setCornerRadius(ui.dp(3));
        fill.setColor(GOLD);
        fill.setSize(-1, ui.dp(6));

        android.graphics.drawable.ClipDrawable clip = new android.graphics.drawable.ClipDrawable(
                fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
        android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{bg, clip});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        return layers;
    }

    private android.graphics.drawable.Drawable buildSeekThumbDrawable() {
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(GOLD);
        thumb.setStroke(ui.dp(2), BG);
        thumb.setSize(ui.dp(20), ui.dp(20));
        return thumb;
    }

    private long currentDurationMs() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            return state == null ? 0L : Math.max(0L, state.durationMs);
        }
        return ui.playback == null || ui.playback.loading ? 0L : Math.max(0L, ui.playback.player.getDuration());
    }

    void showPlayerDetails() {
        if (ui.remoteScreens.remoteMode()) {
            showRemoteDetails();
            return;
        }
        LinearLayout body = playerDetailsBody();
        if (body == null) return;
        TidalClient.Track track = ui.playback.current();
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);
        AlertDialog.Builder dialog = new AlertDialog.Builder(ui).setTitle("播放信息")
                .setView(scroll).setPositiveButton("关闭", null);
        if (!track.isLocal() && !track.isWebdav() && !track.isSmb()) dialog.setNeutralButton("选择音质", (view, choice) -> chooseQuality());
        dialog.show();
    }

    /** 播放信息 of this phone's track: the 信息 page of the player and the dialog share it. */
    LinearLayout playerDetailsBody() {
        return playerDetailsBody(true);
    }

    /**
     * 播放信息 in three sections of the same tiles: the source audio, the Android output, and the
     * file. {@code withTitle} adds the song's name, for the dialog; the 信息 page has it above.
     */
    LinearLayout playerDetailsBody(boolean withTitle) {
        PlaybackService service = ui.playback;
        TidalClient.Track track = service == null ? null : service.current();
        if (track == null) return null;
        Format format = service.playingAudioFormat();
        AudioSpec spec = service.playingAudioSpec();
        int channels = format == null ? 0 : format.channelCount;
        boolean file = track.isLocal() || track.isWebdav() || track.isSmb();
        String sourceName = sourceName(track);

        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(18));
        if (withTitle) body.addView(ui.text(track.title, 17, INK, true));

        infoSection(body, "音源");
        audioInfoRow(body, "格式", spec.format.isEmpty() ? "未知" : spec.format, "来源", sourceName);
        audioInfoRow(body, "采样率", spec.sampleRate > 0 ? spec.rateLabel() : "未知",
                "位深", audioValue(spec.bitDepth, " bit"));
        audioInfoRow(body, "比特率", audioValue(spec.bitrate / 1000, " kbps"),
                "声道", channels == 2 ? "立体声" : channels == 1 ? "单声道" : audioValue(channels, " 声道"));
        if (!file) {
            if (!service.actualQuality.isEmpty() && !spec.badge.isEmpty()) infoLine(body, "实际音质 · " + spec.badge, false);
            infoLine(body, "已选音质 · " + selectedQualityName(), false);
        }
        if (track.needsTidal() && service.quality == 3 && !service.loading
                && ("LOSSLESS".equals(service.actualQuality) || "HIGH".equals(service.actualQuality)
                || "LOW".equals(service.actualQuality)) && spec.bitDepth <= 16) {
            infoLine(body, service.client != null && service.client.hasHiResSession()
                    ? "已选 Max，本次实际音质为 " + spec.badge + "。"
                    : "当前没有可用的 Max（HiRes FLAC）会话。请在「音源 → 登录 TIDAL」用设备链接登录。", false);
        }

        infoSection(body, "输出与信号路径");
        androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig output = service.outputConfig;
        DirectOutput.Status direct = service.directOutput == null ? null : service.directOutput.status();
        float speed = service.player.getPlaybackParameters().speed;
        String pinnedName = service.directOutput == null ? "" : service.directOutput.selectedDeviceName();
        String outDevice = !pinnedName.isEmpty() ? pinnedName
                : (direct != null && direct.active && !direct.deviceName.isEmpty()) ? direct.deviceName
                : audioDevice();
        String outRateLabel = output == null ? "未知" : audioRate(output.sampleRate);
        if (direct != null && direct.active && direct.activeSampleRate > 0) {
            outRateLabel = DirectOutput.formatRate(direct.activeSampleRate)
                    + (direct.activeBitDepth > 0 ? " / " + direct.activeBitDepth + "bit" : "");
        } else if (output != null && spec.sampleRate > 0 && output.sampleRate > 0 && output.sampleRate != spec.sampleRate) {
            outRateLabel = audioRate(output.sampleRate) + " (SRC)";
        }
        String outMode = (direct != null && direct.active) ? "Bit-Perfect 直通"
                : output == null ? "未知" : output.offload ? "硬件卸载" : "Android 音轨";
        String dspLabel = DirectOutput.shouldBypassDsp(ui) ? "已旁路 (直通)"
                : AudioPeq.isEnabled(ui) ? AudioPeq.shortLabel(ui) : "关闭";
        audioInfoRow(body, "输出设备", outDevice, "音轨采样率", outRateLabel);
        audioInfoRow(body, "输出模式", outMode, "音效 / DSP", dspLabel);
        audioInfoRow(body, "直通状态", direct == null ? "未开启" : direct.headline,
                "播放速度", speed == 1f ? "1×" : speed + "×");
        if (direct != null && !direct.detail.isEmpty()) {
            infoLine(body, direct.detail, false);
        }
        if (service.directOutput != null) {
            boolean directOn = service.directOutput.isEnabled();
            body.addView(ui.toolbar(
                    ui.secondary("切换输出设备", this::showOutputDevicePicker),
                    ui.secondary(directOn ? "关闭 USB DAC 直通" : "开启 USB DAC 直通", () -> {
                        service.setDirectOutput(!directOn);
                        DirectOutput.Status next = service.directOutput.status();
                        ui.toast(!directOn ? ("已开启源码直通 · " + next.headline) : "已关闭源码直通");
                        refreshInfo();
                        updateOutputButton();
                    }),
                    ui.secondary("检测 DAC 能力", ui.settingsScreens::showDirectOutputDiagnostics)
            ));
        }

        infoSection(body, "文件");
        sourceRows(body, sourceName, track.isLocal() ? LocalMusicFiles.displayPath(track.localUri)
                : track.isWebdav() ? track.webdavUrl : track.isSmb() ? track.smbUrl : "");
        releaseFacts(body, track.payload);
        return body;
    }

    private void infoSection(LinearLayout body, String name) {
        TextView heading = ui.text(name, 12, GOLD, true);
        heading.setPadding(ui.dp(2), ui.dp(16), 0, ui.dp(2));
        body.addView(heading);
    }

    private void infoLine(LinearLayout body, String text, boolean selectable) {
        TextView line = ui.text(text, 13, MUTED, false);
        line.setPadding(ui.dp(2), ui.dp(4), ui.dp(2), 0);
        line.setTextIsSelectable(selectable);
        body.addView(line);
    }

    private void openPlayingComposer() {
        if (ui.remoteScreens.remoteMode() || ui.playback == null || ui.playback.current() == null) return;
        TidalClient.Track cur = ui.playback.current();
        ClassicalMeta.ParsedWork pw = ClassicalMeta.parse(cur);
        if (pw.composerKey.isEmpty()) return;
        ui.openClassicalComposer(pw.composerKey);
    }

    void releaseFacts(LinearLayout body, JSONObject payload) {
        fact(body, "作品", payload.optString("work"));
        fact(body, "乐章", payload.optString("part"));
        fact(body, "作曲", payload.optString("composer"));
        fact(body, "指挥", payload.optString("conductor"));
        fact(body, "乐团", payload.optString("ensemble"));
        fact(body, "作词", payload.optString("lyricist"));
        fact(body, "制作", payload.optString("producer"));
        fact(body, "厂牌", payload.optString("label"));
        fact(body, "版权", payload.optString("copyright"));
        fact(body, "UPC", payload.optString("upc"));
        String description = payload.optString("description").trim();
        if (description.isEmpty()) return;
        TextView essay = ui.text(description, 13, INK, false);
        essay.setPadding(0, ui.dp(8), 0, 0);
        essay.setMaxLines(5);
        essay.setEllipsize(TextUtils.TruncateAt.END);
        essay.setTextIsSelectable(true);
        essay.setOnClickListener(view -> {
            essay.setMaxLines(Integer.MAX_VALUE);
            essay.setEllipsize(null);
        });
        body.addView(essay);
    }

    void fact(LinearLayout body, String name, String value) {
        if (value == null || value.trim().isEmpty()) return;
        TextView line = ui.text(name + " · " + value.trim(), 13, MUTED, false);
        line.setTextIsSelectable(true);
        body.addView(line);
    }

    /** 来源 and, for local music, the file path (selectable so it can be copied). */
    void sourceRows(LinearLayout body, String source, String path) {
        body.addView(ui.text("来源 · " + source, 13, MUTED, false));
        if (path.isEmpty()) return;
        TextView file = ui.text("文件路径 · " + path, 13, MUTED, false);
        file.setTextIsSelectable(true);
        body.addView(file);
    }

    /** 播放信息 of the controlled device, from what it reports. */
    void showRemoteDetails() {
        LinearLayout body = remoteDetailsBody();
        if (body == null) return;
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);
        new AlertDialog.Builder(ui).setTitle("播放信息 · " + ui.devices.targetName())
                .setView(scroll).setPositiveButton("关闭", null).show();
    }

    LinearLayout remoteDetailsBody() {
        RemoteDevices.State state = ui.devices == null ? null : ui.devices.state;
        RemoteDevices.Track track = state == null ? null : state.current();
        if (track == null) return null;
        String name = ui.devices.targetName();
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(18));
        body.addView(ui.text(track.title, 17, INK, true));
        if (!track.artist.isEmpty()) body.addView(ui.text(track.artist, 13, MUTED, false));
        body.addView(ui.text("播放设备 · " + name, 13, MUTED, false));
        boolean local = "本地音乐".equals(track.source);
        sourceRows(body, local ? "本地文件" : track.source, state.sourcePath);
        if (!state.quality.isEmpty()) body.addView(ui.text("实际音质 · " + state.quality, 13, MUTED, false));
        String selected = remoteSelectedQuality(state);
        if (!selected.isEmpty()) body.addView(ui.secondary("已选音质 · " + selected, this::chooseQuality));
        if (state.volume >= 0) body.addView(ui.text("音量 · " + state.volume, 13, MUTED, false));
        if (!state.error.isEmpty()) body.addView(ui.text(state.error, 13, ListeningRoomColors.DANGER, false));
        return body;
    }

    /**
     * Lyrics of the controlled device's track, following its position. TIDAL lyrics come from this
     * phone's own TIDAL login; other tracks are asked from the device, which can read its own files.
     */
    void showRemoteLyrics() {
        RemoteDevices.State state = ui.devices.state;
        RemoteDevices.Track track = state == null ? null : state.current();
        if (track == null) return;
        TidalClient.Track shown;
        try {
            shown = new TidalClient.Track(new JSONObject().put("id", track.id).put("title", track.title));
        } catch (Exception impossible) {
            return;
        }
        LyricsDialog view = ui.trackExtras.inlineLyrics(shown, millis -> {
            try {
                if (ui.remoteScreens.remoteMode()) ui.devices.send(new JSONObject().put("op", "seek").put("ms", millis));
            } catch (org.json.JSONException ignored) {}
        });
        TidalClient api = ui.remoteScreens.tidalApi();
        if (track.tidalId > 0 && api != null) {
            long id = track.tidalId;
            ui.trackExtras.loadOnce("tidal:" + id, view, true, () -> api.lyrics(id), NowPlayingScreen::showLyricPayload);
            return;
        }
        if (!ui.remoteScreens.remoteHasLibrary() || ui.devices.target == null) {
            view.unavailable(ui.devices.targetName() + " 上的这首歌暂时无法读取歌词");
            return;
        }
        String key = "remote:" + track.id;
        TrackExtras.LyricPayload cached = ui.trackExtras.cachedLyrics(key);
        if (cached != null) {
            showLyricPayload(view, cached);
            return;
        }
        if (!ui.trackExtras.beginLyricLoad(key)) return;
        int epoch = ui.trackExtras.lyricEpoch(key);
        try {
            ui.devices.query(new JSONObject().put("op", "library").put("action", "lyrics").put("id", track.id),
                    (result, error) -> {
                        TrackExtras.LyricPayload payload;
                        if (!error.isEmpty()) payload = new TrackExtras.LyricPayload(null, error);
                        else {
                            // The device sends synced or plain lyrics as "lyrics"; the dialog parses either.
                            String words = result.optString("lyrics");
                            try {
                                payload = new TrackExtras.LyricPayload(
                                        new JSONObject().put("subtitles", words).put("lyrics", words), null);
                            } catch (org.json.JSONException ignored) {
                                payload = new TrackExtras.LyricPayload(null, "歌词内容无法解析");
                            }
                        }
                        ui.trackExtras.finishLoad(key, epoch, payload, NowPlayingScreen::showLyricPayload);
                    });
        } catch (org.json.JSONException ignored) {
            ui.trackExtras.finishLoad(key, epoch, new TrackExtras.LyricPayload(null, "歌词内容无法解析"),
                    NowPlayingScreen::showLyricPayload);
        }
    }

    private static void showLyricPayload(LyricsDialog view, TrackExtras.LyricPayload payload) {
        if (payload.data != null) view.display(payload.data);
        else view.unavailable(payload.error);
    }

    void audioInfoRow(LinearLayout parent, String left, String leftValue, String right, String rightValue) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(4), 0, ui.dp(2));
        row.addView(audioInfoTile(left, leftValue), new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, -2, 1);
        second.leftMargin = ui.dp(8);
        row.addView(audioInfoTile(right, rightValue), second);
        parent.addView(row);
    }

    LinearLayout audioInfoTile(String label, String value) {
        LinearLayout tile = ui.column();
        tile.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(9));
        tile.setBackground(ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10));
        tile.addView(ui.single(label, 11, MUTED, false));
        TextView shown = ui.single(value, 15, INK, true);
        shown.setPadding(0, ui.dp(2), 0, 0);
        tile.addView(shown);
        return tile;
    }

    String audioDevice() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                android.media.AudioAttributes attributes = new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build();
                List<android.media.AudioDeviceInfo> routes = ui.getSystemService(android.media.AudioManager.class)
                        .getAudioDevicesForAttributes(attributes);
                if (!routes.isEmpty()) {
                    List<String> names = new ArrayList<>();
                    for (android.media.AudioDeviceInfo device : routes) {
                        String name = device.getProductName().toString();
                        if (!name.isEmpty() && !names.contains(name)) names.add(name);
                    }
                    if (!names.isEmpty()) return TextUtils.join("、", names);
                }
            } catch (RuntimeException ignored) {}
        }
        return "未知";
    }

    static String audioRate(int rate) {
        return rate > 0 ? String.format(Locale.ROOT, "%.1f kHz", rate / 1000.0) : "未知";
    }

    static String audioValue(int value, String unit) {
        return value > 0 ? value + unit : "未知";
    }

    private static String sourceName(TidalClient.Track track) {
        if (track.isLocal()) return "本地文件";
        if (track.isWebdav()) return "WebDAV";
        if (track.isSmb()) return "SMB";
        if (track.isNetease()) return "网易云";
        return track.isQobuz() ? "Qobuz" : "TIDAL";
    }

    private void showAudioSummary(AudioSpec spec, Format input) {
        AudioBadge badge = ui.audioBadge(spec);
        ui.playerSpecTag.setVisibility(badge == null ? View.GONE : View.VISIBLE);
        if (badge != null) {
            ui.playerSpecTag.setText(badge.text);
            ui.playerSpecTag.setTextColor(badge.textColor);
            ui.playerSpecTag.setBackground(ui.shapeWithStroke(badge.bgColor, badge.borderColor, 1, 4));
        }
        String detail = spec.detail();
        ui.playerSpecFormat.setText(detail.isEmpty() && badge == null ? "音频格式待确认" : detail);
        int channels = input == null ? 0 : input.channelCount;
        DirectOutput.Status direct = ui.playback.directOutput == null ? null : ui.playback.directOutput.status();
        boolean bitPerfect = direct != null && direct.active;
        String engine = bitPerfect
                ? "Bit-Perfect 直通"
                : ui.playback.outputConfig != null && ui.playback.outputConfig.offload
                ? "硬件卸载" : channels == 2 ? "立体声" : channels > 0 ? channels + " 声道" : "";
        ui.playerSpecEngine.setText(engine);
        ui.playerSpecEngine.setTextColor(bitPerfect ? GOLD : MUTED);
        ui.playerSpecEngine.setVisibility(engine.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void seekTo(SeekBar bar) {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            if (state == null || !state.seekable || state.durationMs <= 0) return;
            long targetMs = state.durationMs * bar.getProgress() / bar.getMax();
            pendingSeekMs = targetMs;
            pendingSeekUntilMs = android.os.SystemClock.uptimeMillis() + SEEK_HOLD_MS;
            if (ui.lyrics != null && state.current() != null) ui.lyrics.seekSync(state.current().id, targetMs);
            try {
                ui.devices.send(new JSONObject().put("op", "seek").put("ms", targetMs));
            } catch (org.json.JSONException ignored) {}
            return;
        }
        if (ui.playback == null || ui.playback.loading || !ui.playback.player.isCurrentMediaItemSeekable()) return;
        long duration = ui.playback.player.getDuration();
        if (duration > 0) {
            long targetMs = duration * bar.getProgress() / bar.getMax();
            pendingSeekMs = targetMs;
            pendingSeekUntilMs = android.os.SystemClock.uptimeMillis() + SEEK_HOLD_MS;
            if (ui.lyrics != null && ui.playback.current() != null) ui.lyrics.seekSync(ui.playback.current().id, targetMs);
            ui.playback.player.seekTo(targetMs);
        }
    }

    void toggle() {
        ui.remoteScreens.control("toggle");
    }

    private static final String[] QOBUZ_CHOICES = {
            QobuzClient.FORMAT_NAMES[0], QobuzClient.FORMAT_NAMES[2], QobuzClient.FORMAT_NAMES[3]};
    private static final int[] QOBUZ_LEVELS = {3, 0, 1};

    private static int qobuzChoice(int quality) {
        if (quality < 0 || quality >= PlaybackService.QUALITIES.length) return -1;
        int format = QobuzClient.formatFor(quality);
        for (int i = 0; i < QOBUZ_LEVELS.length; i++) {
            if (QobuzClient.formatFor(QOBUZ_LEVELS[i]) == format) return i;
        }
        return -1;
    }

    private String remoteSelectedQuality(RemoteDevices.State state) {
        RemoteDevices.Track track = state.current();
        if (track == null) return "";
        if ("网易云".equals(track.source)) return NeteaseClient.levelName(state.requestedNetease);
        int level = java.util.Arrays.asList(PlaybackService.QUALITIES).indexOf(state.requested);
        if (level < 0) return "";
        if ("Qobuz".equals(track.source)) return QOBUZ_CHOICES[qobuzChoice(level)];
        return "TIDAL".equals(track.source) ? PlaybackService.QUALITY_NAMES[level] : "";
    }

    /** Quality picker for the current source, on this player or the selected remote device. */
    void chooseQuality() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            if (state == null) return;
            RemoteDevices.Track current = state.current();
            if (current != null && "网易云".equals(current.source)) {
                int level = java.util.Arrays.asList(NeteaseClient.PLAY_LEVELS).indexOf(state.requestedNetease);
                ActionSheet.choose(ui, ui.devices.targetName() + " 的网易云音质", NeteaseClient.PLAY_CHOICES, level, choice -> {
                            try {
                                ui.devices.send(new JSONObject().put("op", "quality")
                                        .put("value", "netease:" + NeteaseClient.PLAY_LEVELS[choice]));
                            } catch (org.json.JSONException ignored) {}
                        });
                return;
            }
            int selected = java.util.Arrays.asList(PlaybackService.QUALITIES).indexOf(state.requested);
            boolean qobuz = current != null && "Qobuz".equals(current.source);
            ActionSheet.choose(ui, ui.devices.targetName() + " 的播放音质",
                    qobuz ? QOBUZ_CHOICES : PlaybackService.QUALITY_CHOICES,
                    qobuz ? qobuzChoice(selected) : selected, choice -> {
                        try {
                            int level = qobuz ? QOBUZ_LEVELS[choice] : choice;
                            ui.devices.send(new JSONObject().put("op", "quality").put("value", PlaybackService.QUALITIES[level]));
                        } catch (org.json.JSONException ignored) {}
                    });
            return;
        }
        if (ui.playback == null) return;
        TidalClient.Track track = ui.playback.current();
        if (track != null && track.isNetease()) chooseNeteaseQuality();
        else if (track != null && track.isQobuz()) {
            ActionSheet.choose(ui, "Qobuz 播放音质", QOBUZ_CHOICES, qobuzChoice(ui.playback.quality),
                    choice -> ui.playback.setQuality(QOBUZ_LEVELS[choice]));
        } else chooseTidalQuality();
    }

    void chooseTidalQuality() {
        if (ui.playback == null) return;
        ActionSheet.choose(ui, "TIDAL 播放音质", PlaybackService.QUALITY_CHOICES, ui.playback.quality, selected -> {
                    ui.playback.setQuality(selected);
                    if (ui.page == Page.SETTINGS) ui.render();
                });
    }

    void chooseNeteaseQuality() {
        if (ui.playback == null) return;
        int selected = java.util.Arrays.asList(NeteaseClient.PLAY_LEVELS).indexOf(ui.playback.neteaseLevel);
        ActionSheet.choose(ui, "网易云播放音质", NeteaseClient.PLAY_CHOICES, selected, choice -> {
                    ui.playback.setNeteaseLevel(NeteaseClient.PLAY_LEVELS[choice]);
                    if (ui.page == Page.SETTINGS) ui.render();
                });
    }

    /** The selected quality for the current track, by its official name. */
    String selectedQualityName() {
        TidalClient.Track track = ui.playback.current();
        if (track != null && track.isNetease()) return NeteaseClient.levelName(ui.playback.neteaseLevel);
        if (track != null && track.isQobuz()) return QOBUZ_CHOICES[qobuzChoice(ui.playback.quality)];
        return PlaybackService.QUALITY_NAMES[ui.playback.quality];
    }

    void updatePlayer() {
        if (ui.playback == null || ui.isDestroyed()) return;
        ui.screensaver.update();
        if (ui.visibleLocalRevision != ui.playback.localRevision
                && (ui.page == Page.HOME || ui.page == Page.LOCAL || ui.page == Page.CLASSICAL
                || (ui.page == Page.SEARCH && ui.searchSource == SearchSource.LOCAL))) {
            ui.render();
            return;
        }
        if (ui.visibleAccount != ui.remoteScreens.tidalApi()) {
            ui.visibleAccount = ui.remoteScreens.tidalApi();
            ui.importExport.clearFavorites();
            if ((ui.page == Page.SEARCH && ui.searchSource != SearchSource.LOCAL) || ui.page == Page.LIBRARY || ui.page == Page.COLLECTION) ui.catalogueScreens.load(false);
            else ui.render();
            return;
        }
        if ((ui.page == Page.CONNECTIONS && !ui.visibleRemoteLink.equals(ui.playback.remoteLink()))
                || (ui.page == Page.QUEUE && (ui.visibleQueueIndex != ui.playback.index
                || ui.visibleQueueRevision != ui.playback.queueRevision) && !ui.moveQueueHighlight())) {
            ui.render();
            return;
        }
        if (ui.remoteScreens.remoteMode()) {
            if (composerLabel != null) composerLabel.setVisibility(View.GONE);
            if (movementLabel != null) movementLabel.setVisibility(View.GONE);
            ui.remoteScreens.updateRemotePlayer();
            updateOutputButton();
            if (ui.seek != null) {
                RemoteDevices.State state = ui.devices.state;
                RemoteDevices.Track track = state == null ? null : state.current();
                ui.playerSubHeading.setVisibility(View.GONE);
                ui.playerSpecTag.setText(track == null ? "" : track.source);
                ui.playerSpecTag.setVisibility(track == null || track.source.isEmpty() ? View.GONE : View.VISIBLE);
                ui.playerSpecFormat.setText(state == null || state.quality.isEmpty() ? "音频格式待确认" : state.quality);
                ui.playerSpecEngine.setVisibility(View.GONE);
                setLyricChrome(stagePage() != PAGE_COVER);
                ui.message.setVisibility(ui.message.length() == 0 ? View.GONE : View.VISIBLE);
            }
            return;
        }
        TidalClient.Track current = ui.playback.current();
        boolean playing = ui.playback.loading ? ui.playback.intendedPlay
                : ui.playback.player.getPlayWhenReady() && ui.playback.player.getPlaybackState() != Player.STATE_ENDED;
        ClassicalMeta.NowPlayingInfo npInfo = ClassicalMeta.nowPlayingInfo(current);
        if (ui.mini != null) {
            applyMiniVisibility();
            String miniHead = current == null ? "队列已就绪"
                    : npInfo.classical && !npInfo.movement.isEmpty() ? npInfo.movement + " · " + npInfo.primaryTitle
                    : UiKit.displayTitle(current);
            String miniSub = !ui.playback.error.isEmpty() ? ui.playback.error
                    : !ui.playback.netStatus.isEmpty() ? ui.playback.netStatus
                    : current == null ? "点击播放"
                    : npInfo.classical && !npInfo.performerLine.isEmpty() ? npInfo.performerLine : current.artist;
            ui.miniTitle.setText(miniHead);
            ui.miniArtist.setText(miniSub);
            ui.miniArtist.setVisibility(ui.miniArtist.getText().length() == 0 ? View.GONE : View.VISIBLE);
            ui.artwork.load(ui.miniArt, current, 160);
            playIcon(ui.miniPlay, playing);
        }
        if (ui.seek == null) return;
        if (ui.visibleTrack != (current == null ? Long.MIN_VALUE : current.id)) {
            ui.visibleTrack = current == null ? Long.MIN_VALUE : current.id;
            ui.artwork.load(ui.cover, current, 640);
            ui.title.setMaxLines(3);
            ui.title.setEllipsize(TextUtils.TruncateAt.END);
            if (movementLabel != null) {
                movementLabel.setMaxLines(2);
                movementLabel.setEllipsize(TextUtils.TruncateAt.END);
            }
        }
        if (composerLabel != null) {
            boolean showComp = npInfo.classical && !npInfo.composer.isEmpty();
            composerLabel.setText(showComp ? npInfo.composer : "");
            composerLabel.setVisibility(showComp ? View.VISIBLE : View.GONE);
        }
        if (movementLabel != null) {
            boolean showMov = npInfo.classical && !npInfo.movement.isEmpty();
            movementLabel.setText(showMov ? "▸ " + npInfo.movement : "");
            movementLabel.setVisibility(showMov ? View.VISIBLE : View.GONE);
        }
        ui.title.setText(current == null ? "尚未播放" : npInfo.classical ? npInfo.primaryTitle : UiKit.displayTitle(current));
        String artistLine = current == null ? "" : npInfo.classical && !npInfo.performerLine.isEmpty()
                ? npInfo.performerLine : current.artist;
        String byline = current == null ? "" : !artistLine.isEmpty() ? artistLine
                : !current.album.isEmpty() ? current.album : current.isLocal() ? "本地音频" : "";
        ui.subtitle.setText(byline);
        ui.remoteScreens.showPlayingAlbum(current == null ? "" : current.album, current != null && !current.artist.isEmpty());
        setLyricChrome(stagePage() != PAGE_COVER);
        if (current == null) {
            ui.playerHeading.setText("正在播放");
            ui.playerSubHeading.setVisibility(View.GONE);
        } else {
            int qIndex = ui.playback.index;
            int qTotal = ui.playback.queue.size();

            Format format = ui.playback.playingAudioFormat();
            AudioSpec spec = ui.playback.playingAudioSpec();
            String sourceName = sourceName(current);
            if (ui.playerHeading != null) {
                ui.playerHeading.setText(sourceName + (qTotal > 0 ? " · " + String.format(Locale.ROOT, "%02d / %02d", qIndex + 1, qTotal) : ""));
                ui.playerHeading.setTextColor(INK);
            }
            if (ui.playerSubHeading != null) {
                String year = current.payload.optString("year", "");
                String albumText = current.album;
                if (!year.isEmpty()) albumText += " (" + year + ")";
                int disc = current.payload.optInt("disc_number", 0);
                if (disc > 0) albumText += " · Disc " + disc;
                ui.playerSubHeading.setText(albumText);
                ui.playerSubHeading.setVisibility(albumText.isEmpty() ? View.GONE : View.VISIBLE);
            }

            showAudioSummary(spec, format);
        }
        int nextIndex = current == null ? -1 : ui.playback.nextIndex();
        TidalClient.Track next = nextIndex < 0 ? null : ui.playback.queue.get(nextIndex);
        updateQueueSummary(ui.playback.queue.size(), next == null ? null : next.title, next == null ? "" : next.artist);

        ui.playerLyrics.setVisibility(current == null ? View.GONE : View.VISIBLE);
        if (spectrumButton != null) {
            spectrumButton.setVisibility(current == null ? View.GONE : View.VISIBLE);
            paintSpectrumPill();
        }
        ui.playerComments.setVisibility(View.GONE);
        ui.favorite.setVisibility(View.VISIBLE);
        ui.favorite.setEnabled(current != null && !ui.favoriteBusy);
        boolean liked = current != null && (current.isLocal() || current.isWebdav() || current.isNetease()
                ? favoriteLibrary(current).liked(current.id) : ui.favoriteIds.contains(current.id));
        ui.favorite.setImageDrawable(new PlayerIcon(liked ? "heart-filled" : "heart", liked ? 0xffff7a90 : MUTED, ui.dp(18)));
        ui.favorite.setContentDescription(liked ? "取消收藏" : "收藏歌曲");
        playIcon(ui.play, playing);
        ui.shuffle.setImageDrawable(new PlayerIcon("shuffle", ui.playback.shuffle ? ACCENT : MUTED, ui.dp(22)));
        ui.shuffle.setContentDescription(ui.playback.shuffle ? "关闭随机播放" : "打开随机播放");
        ui.repeat.setImageDrawable(new PlayerIcon(ui.playback.repeat == Player.REPEAT_MODE_ONE ? "repeat-one" : "repeat",
                ui.playback.repeat == Player.REPEAT_MODE_OFF ? MUTED : ACCENT, ui.dp(22)));
        ui.repeat.setContentDescription(ui.playback.repeat == Player.REPEAT_MODE_ONE ? "单曲循环"
                : ui.playback.repeat == Player.REPEAT_MODE_ALL ? "队列循环" : "关闭循环");
        String loadingMessage = PureLocal.on(ui) ? "正在读取本机文件…" : "正在获取音频流…";
        boolean cloud = current != null && current.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, current.webdavUrl);
        String buffering = cloud && !ui.playback.playingCached
                ? (CloudOfflineCache.isOnline(ui) ? "信号弱 · 正在缓冲，会自动继续…" : "网络中断 · 等待信号，会自动继续…")
                : "正在缓冲…";
        ui.message.setText(!ui.playback.error.isEmpty() ? ui.playback.error
                : !ui.playback.netStatus.isEmpty() ? ui.playback.netStatus
                : ui.playback.loading ? loadingMessage
                : ui.playback.player.getPlaybackState() == Player.STATE_BUFFERING ? buffering
                : cloud && ui.playback.playingCached && !CloudOfflineCache.isOnline(ui) ? "无网络 · 正在播放手机里的离线缓存" : "");
        ui.message.setVisibility(ui.message.length() == 0 ? View.GONE : View.VISIBLE);
        updateOutputButton();
        updatePosition();
    }

    /** Updates the Now Playing "输出" button to reflect active USB DAC Bit-Perfect, pinned device, or remote target. */
    void updateOutputButton() {
        updateEqButton();
        if (outputButton == null) return;
        boolean remote = ui.remoteScreens.remoteMode();
        if (remote) {
            outputButton.setText(ui.devices.targetName());
            outputButton.setTextColor(ACCENT);
            ui.withIcon(outputButton, "devices", ACCENT);
            return;
        }
        DirectOutput direct = ui.playback == null ? null : ui.playback.directOutput;
        if (direct == null) {
            outputButton.setText("输出");
            outputButton.setTextColor(INK);
            ui.withIcon(outputButton, "devices", MUTED);
            return;
        }
        DirectOutput.Status st = direct.status();
        outputButton.setText(direct.outputButtonLabel());
        int tint = st.active ? GOLD : (direct.selectedDeviceId() != DirectOutput.AUTO_DEVICE_ID ? ACCENT : MUTED);
        outputButton.setTextColor(st.active ? GOLD : (direct.selectedDeviceId() != DirectOutput.AUTO_DEVICE_ID ? ACCENT : INK));
        ui.withIcon(outputButton, "devices", tint);
    }

    void updateEqButton() {
        if (eqButton == null) return;
        boolean bypassed = DirectOutput.shouldBypassDsp(ui);
        boolean active = !bypassed && (AudioPeq.isEnabled(ui) || AudioPeq.isAiMode(ui));
        eqButton.setText(AudioPeq.shortLabel(ui));
        int textColor = bypassed ? MUTED : (active ? GOLD : INK);
        int iconTint = bypassed ? MUTED : (active ? GOLD : MUTED);
        eqButton.setTextColor(textColor);
        ui.withIcon(eqButton, "eq", iconTint);
    }

    /**
     * Unified Output Device Picker directly accessible from the Now Playing screen:
     * switches local hardware outputs (USB DAC / Wired / Bluetooth / Speaker / Auto),
     * toggles USB DAC Bit-Perfect mode, and also lets users switch to LAN/Cloud remote players.
     */
    void showOutputDevicePicker() {
        PlaybackService svc = ui.playback;
        DirectOutput direct = svc == null ? null : svc.directOutput;
        boolean remote = ui.remoteScreens.remoteMode();

        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (direct != null) {
            int selectedId = direct.selectedDeviceId();
            DirectOutput.Status st = direct.status();

            // 1. Local auto routing
            boolean autoActive = !remote && selectedId == DirectOutput.AUTO_DEVICE_ID;
            String autoSub = st.active
                    ? "当前直通：" + st.deviceName + " · " + DirectOutput.formatRate(st.activeSampleRate)
                    : "跟随 Android 系统默认路由";
            labels.add((autoActive ? "●  " : "○  ") + "本机 · 自动路由\n      " + autoSub);
            actions.add(() -> {
                if (ui.remoteScreens.remoteMode()) ui.remoteScreens.selectDevice(null);
                svc.setPreferredOutputDevice(DirectOutput.AUTO_DEVICE_ID);
                ui.toast("已切换为自动路由输出");
                updateOutputButton();
                refreshInfo();
            });

            // 2. Local hardware audio outputs (USB DAC, 3.5mm, Bluetooth, HDMI, Speaker...)
            List<DirectOutput.OutputDeviceOption> hwDevices = direct.listOutputDevices();
            for (DirectOutput.OutputDeviceOption opt : hwDevices) {
                boolean isSelected = !remote && selectedId == opt.id;
                boolean isActiveBitPerfect = !remote && st.active && opt.isUsb
                        && (selectedId == opt.id || (selectedId == DirectOutput.AUTO_DEVICE_ID && opt.name.equals(st.deviceName)));
                StringBuilder sub = new StringBuilder(opt.typeLabel);
                if (opt.supportsBitPerfect) sub.append(" · 支持 Bit-Perfect");
                else if (opt.isUsb && android.os.Build.VERSION.SDK_INT >= 34) sub.append(" · USB 音频");
                if (!opt.ratesSummary.isEmpty()) sub.append(" · ").append(opt.ratesSummary);
                String prefix = isSelected ? "●  " : (isActiveBitPerfect ? "⚡  " : "○  ");
                labels.add(prefix + opt.name + "\n      " + sub);
                actions.add(() -> {
                    if (ui.remoteScreens.remoteMode()) ui.remoteScreens.selectDevice(null);
                    svc.setPreferredOutputDevice(opt.id);
                    DirectOutput.Status next = direct.status();
                    if (next.active) {
                        ui.toast("已输出至 " + opt.name + " · Bit-Perfect 源码直通");
                    } else if (opt.isUsb && opt.supportsBitPerfect && !direct.isEnabled()) {
                        ui.toast("已输出至 " + opt.name + "（可在下方一键开启 USB DAC 直通）");
                    } else {
                        ui.toast("已切换输出设备：" + opt.name);
                    }
                    updateOutputButton();
                    refreshInfo();
                });
            }

            // 3. Direct Output quick toggle + diagnostics
            boolean directOn = direct.isEnabled();
            labels.add((directOn ? "⚡  关闭 USB DAC 源码直通" : "⚡  开启 USB DAC 源码直通 (Bit-Perfect)")
                    + "\n      " + st.headline);
            actions.add(() -> {
                svc.setDirectOutput(!directOn);
                DirectOutput.Status next = direct.status();
                ui.toast(!directOn ? ("已开启源码直通 · " + next.headline) : "已关闭源码直通（恢复常规音轨与 PEQ）");
                updateOutputButton();
                refreshInfo();
            });

            labels.add("检测 USB DAC 与输出能力…");
            actions.add(ui.settingsScreens::showDirectOutputDiagnostics);
        }

        // 4. Remote multi-device targets (LAN / Cloud) when logged in
        if (ui.devices != null) {
            ui.devices.refreshSoon();
            RemoteDevices.Track remoteCurrent = remote && ui.devices.state != null ? ui.devices.state.current() : null;
            if (remoteCurrent != null && remoteCurrent.tidalId > 0) {
                labels.add("⇠  在本机继续播放");
                actions.add(ui.remoteScreens::transferHere);
            }
            for (RemoteDevices.Device device : ui.devices.devices) {
                if (device.self) continue;
                boolean selected = remote && device.id.equals(ui.devices.target);
                labels.add((selected ? "●  " : "○  ") + "遥控 · " + device.name + "\n      " + RemoteScreens.deviceStatus(device));
                actions.add(() -> {
                    if (device.online) ui.remoteScreens.selectDevice(device.id);
                    else ui.toast(device.name + " 离线");
                });
            }
            labels.add("管理跨端播放设备…");
            actions.add(() -> ui.open(Page.DEVICES));
        }

        if (labels.isEmpty()) {
            ui.toast("暂无可切换的输出设备");
            return;
        }
        ActionSheet.list(ui, "选择输出设备", labels.toArray(new String[0]), which -> {
            if (which >= 0 && which < actions.size()) actions.get(which).run();
        });
    }

    void applyMiniVisibility() {
        if (ui.mini != null) ui.mini.setVisibility(ui.keyboardHidden
                && (ui.remoteScreens.remoteMode() || ui.playback != null && !ui.playback.queue.isEmpty()) ? View.VISIBLE : View.GONE);
    }

    void playIcon(android.widget.ImageButton button, boolean playing) {
        int color = button == ui.play ? (ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : BG) : INK;
        int size = button == ui.play ? 24 : 18;
        button.setImageDrawable(new PlayerIcon(playing ? "pause" : "play", color, ui.dp(size)));
        button.setContentDescription(playing ? "暂停" : "播放");
    }

    private long applyPendingSeekHold(long reportedMs) {
        if (pendingSeekMs < 0L) return reportedMs;
        long now = android.os.SystemClock.uptimeMillis();
        if (now > pendingSeekUntilMs || Math.abs(reportedMs - pendingSeekMs) <= 1500L) {
            pendingSeekMs = -1L;
            return reportedMs;
        }
        return pendingSeekMs;
    }

    void updatePosition() {
        updateSleep();
        updateStageTabs();
        refreshInfo();
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            long duration = state == null ? 0 : state.durationMs;
            long elapsed = state == null ? 0 : applyPendingSeekHold(state.position());
            setMiniProgress(elapsed, duration);
            if (ui.seek == null) return;
            ui.seek.setEnabled(state != null && state.seekable && duration > 0);
            if (!ui.dragging) {
                ui.seek.setProgress(duration == 0 ? 0 : (int) (elapsed * 1000 / duration));
                String elapsedText = UiKit.formatTime(elapsed);
                if (!TextUtils.equals(time.getText(), elapsedText)) time.setText(elapsedText);
            }
            RemoteDevices.Track playing = state == null ? null : state.current();
            if (ui.lyrics != null && !ui.dragging) ui.lyrics.sync(playing == null ? Long.MIN_VALUE : playing.id, elapsed);
            String totalText = UiKit.formatTime(duration);
            if (!TextUtils.equals(ui.total.getText(), totalText)) ui.total.setText(totalText);
            return;
        }
        if (ui.playback == null) return;
        long duration = ui.playback.loading ? 0 : Math.max(0, ui.playback.player.getDuration());
        long elapsed = applyPendingSeekHold(ui.playback.playbackPosition());
        setMiniProgress(elapsed, duration);
        if (ui.lyrics != null && ui.playback.current() != null && !ui.dragging) {
            ui.lyrics.sync(ui.playback.current().id, elapsed);
        }
        if (ui.seek == null) return;
        ui.seek.setEnabled(duration > 0 && ui.playback.player.isCurrentMediaItemSeekable());
        if (!ui.dragging) {
            ui.seek.setProgress(duration == 0 ? 0 : (int) (elapsed * 1000 / duration));
            String elapsedText = UiKit.formatTime(elapsed);
            if (!TextUtils.equals(time.getText(), elapsedText)) time.setText(elapsedText);
        }
        String totalText = UiKit.formatTime(duration);
        if (!TextUtils.equals(ui.total.getText(), totalText)) ui.total.setText(totalText);
    }

    void setMiniProgress(long elapsed, long duration) {
        if (ui.miniProgress == null || ui.miniTrack == null || ui.miniTrack.getWidth() <= 0) return;
        int width = ui.miniTrack.getWidth();
        int fill = duration <= 0 ? 0 : (int) Math.min(width, width * (elapsed / (double) duration));
        ViewGroup.LayoutParams layout = ui.miniProgress.getLayoutParams();
        if (layout.width == fill) return;
        layout.width = fill;
        ui.miniProgress.setLayoutParams(layout);
    }

    void updateQueueSummary(int count, String nextTitle, String nextArtist) {
        if (ui.playerQueueBtn != null) {
            ui.playerQueueBtn.setText(count <= 0 ? "队列" : "队列 " + count);
            ui.playerQueueBtn.setContentDescription(count < 0 ? "播放队列" : "播放队列，" + count + " 首歌曲");
        }
        if (ui.playerNextTrack != null) {
            String label = nextTitle == null ? "" : "下一首 · " + nextTitle
                    + (nextArtist.isEmpty() ? "" : " · " + nextArtist);
            ui.playerNextTrack.setText(label);
            // Keep the weighted space between the time labels at the end of the queue.
            ui.playerNextTrack.setVisibility(label.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        }
    }

    private LocalLibrary favoriteLibrary(TidalClient.Track track) {
        if (track.isLocal()) return ui.playback.localLibrary;
        if (track.isWebdav() && track.webdavUrl.contains("/api/stream/")) return ui.playback.mediaServerLibrary;
        return ui.activeLibrary();
    }
}
