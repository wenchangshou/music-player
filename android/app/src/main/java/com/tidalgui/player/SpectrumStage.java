package com.tidalgui.player;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

/**
 * Spectrum drawn in place of the cover. Levels come from {@link SpectrumTap}, the PCM the player
 * is decoding, because Shanling does not expose Android's visualizer effect.
 */
@UnstableApi
final class SpectrumStage {
    private final MainActivity ui;
    private final float[] target = new float[SpectrumTap.BARS];
    private final float[] level = new float[SpectrumTap.BARS];
    private final float[] peak = new float[SpectrumTap.BARS];
    private final Runnable tick = this::tick;

    private FrameLayout view;
    private View bars;
    private TextView note;
    private long quietSince;
    private int gradientHeight;
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    SpectrumStage(MainActivity ui) {
        this.ui = ui;
    }

    void mount(FrameLayout stage) {
        barPaint.setColor(ListeningRoomColors.GOLD);
        peakPaint.setColor(ListeningRoomColors.SPECTRUM_PEAK);
        basePaint.setColor(ListeningRoomColors.TRACK_BG);
        gradientHeight = 0;
        view = new FrameLayout(ui);
        bars = new View(ui) {
            @Override protected void onDraw(Canvas canvas) {
                drawBars(canvas);
            }
        };
        note = ui.text("", 13, ListeningRoomColors.MUTED, false);
        note.setGravity(Gravity.CENTER);
        note.setVisibility(View.GONE);
        view.addView(bars, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams noteLayout = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        noteLayout.bottomMargin = ui.dp(16);
        noteLayout.leftMargin = ui.dp(24);
        noteLayout.rightMargin = ui.dp(24);
        view.addView(note, noteLayout);
        view.setVisibility(View.GONE);
        stage.addView(view, new FrameLayout.LayoutParams(-1, -1));
    }

    /** Start drawing. Safe to call again. */
    void start() {
        if (view != null) {
            view.setVisibility(View.VISIBLE);
            if (ui.cover != null) ui.cover.setVisibility(View.INVISIBLE);
            if (ui.lyricsPane != null) ui.lyricsPane.setVisibility(View.GONE);
        }
        ui.nowPlaying.setLyricChrome(true);
        quietSince = 0;
        if (ui.playback != null) ui.playback.spectrumTap.setListening(true);
        ui.handler.removeCallbacks(tick);
        ui.handler.post(tick);
    }

    /** Stop the draw loop. The mode flag stays, so the next player screen can start again. */
    void park() {
        ui.handler.removeCallbacks(tick);
        if (ui.playback != null) ui.playback.spectrumTap.setListening(false);
    }

    /** Leave the mode. {@code restoreCover} puts the artwork and the title row back. */
    void stop(boolean restoreCover) {
        park();
        for (int i = 0; i < target.length; i++) {
            target[i] = 0;
            level[i] = 0;
            peak[i] = 0;
        }
        if (note != null) note.setVisibility(View.GONE);
        if (view != null) view.setVisibility(View.GONE);
        if (restoreCover && ui.cover != null && !ui.lyricsMode) ui.cover.setVisibility(View.VISIBLE);
        if (restoreCover) ui.nowPlaying.setLyricChrome(ui.lyricsMode);
    }

    private void tick() {
        if (!ui.spectrumMode || ui.isDestroyed()) return;
        if (ui.remoteScreens.remoteMode()) {
            if (ui.playback != null) ui.playback.spectrumTap.setListening(false);
            showNote("这首歌在另一台设备上播放");
            fall();
        } else if (ui.playback == null) {
            showNote("播放服务正在启动");
            fall();
        } else {
            SpectrumTap tap = ui.playback.spectrumTap;
            tap.setListening(true);
            synchronized (level) {
                tap.copyInto(target);
            }
            ease();
            updateNote(tap);
        }
        if (bars != null) bars.invalidate();
        ui.handler.postDelayed(tick, 32);
    }

    private void ease() {
        synchronized (level) {
            for (int i = 0; i < level.length; i++) {
                float shaped = target[i];
                float follow = shaped > level[i] ? 0.62f : 0.2f;
                level[i] += (shaped - level[i]) * follow;
                if (level[i] >= peak[i]) peak[i] = level[i];
                else peak[i] *= 0.965f;
            }
        }
    }

    private void fall() {
        synchronized (level) {
            for (int i = 0; i < level.length; i++) {
                target[i] = 0;
                level[i] *= 0.8f;
                peak[i] *= 0.9f;
            }
        }
    }

    private void updateNote(SpectrumTap tap) {
        boolean playing = ui.playback != null && !ui.playback.loading && ui.playback.player.isPlaying();
        if (!playing || tap.heardRecently()) {
            quietSince = 0;
            if (note != null) note.setVisibility(View.GONE);
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (quietSince == 0) quietSince = now;
        else if (now - quietSince > 1600) {
            boolean offload = ui.playback.outputConfig != null && ui.playback.outputConfig.offload;
            showNote(offload ? "硬件直通时解码不经过频谱" : "这首歌没有解码成 PCM，看不到频谱");
        }
    }

    private void showNote(String text) {
        if (note == null) return;
        note.setText(text);
        note.setVisibility(View.VISIBLE);
    }

    private void drawBars(Canvas canvas) {
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        if (width <= 0 || height <= 0) return;
        float left = ui.dp(18);
        float right = width - ui.dp(18);
        float bottom = height - ui.dp(36);
        float top = ui.dp(20);
        if (bottom - top < ui.dp(40)) return;
        if (gradientHeight != height) {
            gradientHeight = height;
            barPaint.setShader(new LinearGradient(0, top, 0, bottom,
                    new int[] {ListeningRoomColors.SPECTRUM_TOP, ListeningRoomColors.GOLD, ListeningRoomColors.SPECTRUM_BOTTOM},
                    new float[] {0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        }
        float gap = ui.dp(3);
        float barWidth = (right - left - gap * (level.length - 1)) / level.length;
        if (barWidth < 1f) return;
        float radius = Math.min(barWidth / 2f, ui.dp(3));
        canvas.drawRect(left, bottom, right, bottom + ui.dp(1), basePaint);
        synchronized (level) {
            for (int i = 0; i < level.length; i++) {
                float x = left + i * (barWidth + gap);
                float magnitude = Math.max(level[i], 0.015f);
                float barTop = bottom - magnitude * (bottom - top);
                canvas.drawRoundRect(x, barTop, x + barWidth, bottom, radius, radius, barPaint);
                float cap = bottom - Math.max(peak[i], magnitude) * (bottom - top);
                canvas.drawRoundRect(x, cap, x + barWidth, cap + ui.dp(2), radius, radius, peakPaint);
            }
        }
    }
}
