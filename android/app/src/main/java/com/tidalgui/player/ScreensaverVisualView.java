package com.tidalgui.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;
import androidx.media3.common.util.UnstableApi;
import java.util.Calendar;
import java.util.Locale;

/**
 * Custom Canvas visualizer for the 4th screensaver page ("仪表").
 * Renders three selectable audiophile modes driven by real-time PCM data from {@link SpectrumTap}:
 * <ul>
 *   <li>{@link ScreensaverModel#VISUAL_VU}: Dual backlit vintage stereo analog VU meters.</li>
 *   <li>{@link ScreensaverModel#VISUAL_VINYL}: Spinning 12-inch vinyl record with album center label and tonearm.</li>
 *   <li>{@link ScreensaverModel#VISUAL_SPECTRUM}: Luminous 36-bar ambient FFT spectrum with mirror reflection.</li>
 * </ul>
 */
@UnstableApi
final class ScreensaverVisualView extends View {
    private static final int SPEC_BARS = 36;
    private static final float VU_MIN_DEG = -44f;
    private static final float VU_MAX_DEG = 44f;

    private int mode = ScreensaverModel.VISUAL_VU;
    private int accentColor = ScreensaverModel.DEFAULT_AMBIENT_ACCENT;
    private boolean playing;
    private String statusNote = "";

    private final float[] rawBands = new float[SpectrumTap.BARS];
    private final float[] rawVu = new float[2];
    private final float[] barLevel = new float[SPEC_BARS];
    private final float[] barPeak = new float[SPEC_BARS];
    private float smoothVuL;
    private float smoothVuR;
    private float vinylAngleDeg;
    private float vinylSpeedDegPerSec;
    private float tonearmProgress;
    private long lastFrameMs;

    private Bitmap labelBitmap;
    private final Matrix labelMatrix = new Matrix();
    private final Path clipPath = new Path();
    private final RectF rect = new RectF();
    private final RectF arcRect = new RectF();

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Calendar calendar = Calendar.getInstance();
    private static final String[] CN_WEEKDAYS = {"", "星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"};
    private static final float[] VU_TICK_DEGS = {-44f, -31f, -19f, -8f, 5f, 18f, 31f, 44f};
    private static final String[] VU_TICK_LABELS = {"-20", "-10", "-7", "-5", "-3", "0", "+2", "+3"};

    private final Typeface tfSansNormal = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface tfSansBold = Typeface.create("sans-serif", Typeface.BOLD);
    private final Typeface tfSansLightBold = Typeface.create("sans-serif-light", Typeface.BOLD);
    private final Typeface tfSerifBold = Typeface.create("serif", Typeface.BOLD);

    // Cached shaders rebuilt only when view dimensions or accent color change (zero per-frame GC).
    private int cachedW = -1, cachedH = -1, cachedAccent = 0;
    private RadialGradient cachedVinylGlow;
    private SweepGradient cachedVinylSheen;
    private LinearGradient cachedSpecMainGrad;
    private LinearGradient cachedSpecMirrorGrad;
    private RadialGradient cachedClockGlow;
    private final RadialGradient[] cachedVuGlow = new RadialGradient[2];
    private final float[] cachedVuKey = new float[8];

    private float density;

    ScreensaverVisualView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        needlePaint.setStyle(Paint.Style.STROKE);
        needlePaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    private float dp(float v) {
        return v * density;
    }

    void setMode(int newMode) {
        mode = ScreensaverModel.normalizeVisualMode(newMode);
        invalidate();
    }

    int mode() {
        return mode;
    }

    void setAccentColor(int color) {
        accentColor = color;
        invalidate();
    }

    void setCoverDrawable(Drawable drawable) {
        if (drawable instanceof BitmapDrawable && ((BitmapDrawable) drawable).getBitmap() != null) {
            Bitmap src = ((BitmapDrawable) drawable).getBitmap();
            if (!src.isRecycled()) {
                labelBitmap = src;
                invalidate();
                return;
            }
        }
        labelBitmap = null;
        invalidate();
    }

    void resetMotion() {
        lastFrameMs = SystemClock.uptimeMillis();
    }

    void step(boolean isPlaying, SpectrumTap tap, boolean remoteMode, String noteOverride) {
        long now = SystemClock.uptimeMillis();
        float dt = lastFrameMs == 0L ? 0.032f : Math.min(0.1f, Math.max(0.008f, (now - lastFrameMs) / 1000f));
        lastFrameMs = now;
        playing = isPlaying;

        // Vinyl rotational momentum & tonearm tracking
        float targetSpeed = isPlaying ? 42f : 0f;
        vinylSpeedDegPerSec += (targetSpeed - vinylSpeedDegPerSec) * Math.min(1f, dt * 4.5f);
        vinylAngleDeg = (vinylAngleDeg + vinylSpeedDegPerSec * dt) % 360f;
        float targetArm = isPlaying ? 1f : 0f;
        tonearmProgress += (targetArm - tonearmProgress) * Math.min(1f, dt * 5.2f);

        if (mode == ScreensaverModel.VISUAL_VINYL || mode == ScreensaverModel.VISUAL_CLOCK) {
            statusNote = "";
            invalidate();
            return;
        }

        if (remoteMode) {
            statusNote = "遥控播放模式下暂不采集本机频谱，可切到「黑胶」模式";
            decayMeters();
            invalidate();
            return;
        }

        if (tap != null && isPlaying && tap.heardRecently()) {
            statusNote = "";
            tap.copyInto(rawBands);
            tap.copyVuInto(rawVu);

            float targetL = rawVu[0];
            float targetR = rawVu[1];
            smoothVuL += (targetL - smoothVuL) * (targetL > smoothVuL ? 0.42f : 0.14f);
            smoothVuR += (targetR - smoothVuR) * (targetR > smoothVuR ? 0.42f : 0.14f);

            for (int i = 0; i < SPEC_BARS; i++) {
                float srcPos = i * (SpectrumTap.BARS - 1f) / (SPEC_BARS - 1f);
                int idx = Math.min(SpectrumTap.BARS - 1, Math.round(srcPos));
                float val = rawBands[idx];
                float follow = val > barLevel[i] ? 0.60f : 0.18f;
                barLevel[i] += (val - barLevel[i]) * follow;
                if (barLevel[i] >= barPeak[i]) barPeak[i] = barLevel[i];
                else barPeak[i] *= 0.962f;
            }
        } else {
            statusNote = noteOverride == null ? "" : noteOverride;
            decayMeters();
        }
        invalidate();
    }

    private void decayMeters() {
        smoothVuL *= 0.84f;
        smoothVuR *= 0.84f;
        if (smoothVuL < 0.002f) smoothVuL = 0f;
        if (smoothVuR < 0.002f) smoothVuR = 0f;
        for (int i = 0; i < SPEC_BARS; i++) {
            barLevel[i] *= 0.82f;
            barPeak[i] *= 0.91f;
            if (barLevel[i] < 0.002f) barLevel[i] = 0f;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        switch (mode) {
            case ScreensaverModel.VISUAL_VINYL:
                drawVinyl(canvas, w, h);
                break;
            case ScreensaverModel.VISUAL_SPECTRUM:
                drawSpectrum(canvas, w, h);
                break;
            case ScreensaverModel.VISUAL_CLOCK:
                drawDesktopClock(canvas, w, h);
                break;
            default:
                drawDualVuMeters(canvas, w, h);
                break;
        }

        if (!statusNote.isEmpty()) {
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(dp(11.5f));
            textPaint.setColor(0x90e4eaf2);
            canvas.drawText(statusNote, w / 2f, h - dp(8), textPaint);
        }
    }

    // ───────────── Mode 0: Dual Vintage Analog VU Meters ─────────────

    private void ensureStaticShaders(int w, int h) {
        if (w == cachedW && h == cachedH && accentColor == cachedAccent) return;
        cachedW = w;
        cachedH = h;
        cachedAccent = accentColor;
        cachedVuGlow[0] = null;
        cachedVuGlow[1] = null;

        float vcx = w * 0.47f, vcy = h * 0.50f;
        float maxR = Math.min(w * 0.41f, h * 0.44f);
        if (maxR >= dp(48)) {
            cachedVinylGlow = new RadialGradient(vcx, vcy, maxR * 1.18f,
                    new int[]{(0x48 << 24) | (accentColor & 0x00ffffff), 0x00000000},
                    new float[]{0.55f, 1f}, Shader.TileMode.CLAMP);
            cachedVinylSheen = new SweepGradient(vcx, vcy,
                    new int[]{0x06ffffff, 0x22ffffff, 0x05ffffff, 0x04ffffff, 0x1effffff, 0x06ffffff},
                    new float[]{0f, 0.14f, 0.30f, 0.50f, 0.64f, 1f});
        } else {
            cachedVinylGlow = null;
            cachedVinylSheen = null;
        }

        float top = dp(16);
        float horizon = h * 0.72f;
        float mirrorH = Math.max(dp(18), (h - horizon - dp(26)) * 0.78f);
        int barBottom = (0x88 << 24) | (accentColor & 0x00ffffff);
        cachedSpecMainGrad = new LinearGradient(0f, top, 0f, horizon,
                new int[]{0xfffcfaf5, accentColor, barBottom},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        cachedSpecMirrorGrad = new LinearGradient(0f, horizon, 0f, horizon + mirrorH,
                new int[]{(0x42 << 24) | (accentColor & 0x00ffffff), 0x00000000},
                null, Shader.TileMode.CLAMP);

        float ccx = w / 2f, ccy = h * 0.48f;
        float glowR = Math.max(1f, Math.min(w, h) * 0.56f);
        cachedClockGlow = new RadialGradient(ccx, ccy, glowR,
                new int[]{(0x36 << 24) | (accentColor & 0x00ffffff), 0x00000000},
                new float[]{0.15f, 1f}, Shader.TileMode.CLAMP);
    }

    private RadialGradient vuGlowShader(int slot, float cx, float glowY, float radius) {
        int base = slot * 4;
        if (cachedVuGlow[slot] == null
                || cachedVuKey[base] != cx
                || cachedVuKey[base + 1] != glowY
                || cachedVuKey[base + 2] != radius
                || cachedVuKey[base + 3] != accentColor) {
            int glowCenter = (0x38 << 24) | (accentColor & 0x00ffffff);
            cachedVuGlow[slot] = new RadialGradient(cx, glowY, Math.max(1f, radius),
                    new int[]{glowCenter, 0x26261d12, 0x5206080c}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
            cachedVuKey[base] = cx;
            cachedVuKey[base + 1] = glowY;
            cachedVuKey[base + 2] = radius;
            cachedVuKey[base + 3] = accentColor;
        }
        return cachedVuGlow[slot];
    }

    private void drawDualVuMeters(Canvas canvas, int w, int h) {
        ensureStaticShaders(w, h);
        float padH = dp(4);
        float padV = dp(8);
        float availW = w - padH * 2;
        float availH = h - padV * 2 - (statusNote.isEmpty() ? 0 : dp(22));
        if (availW < dp(120) || availH < dp(100)) return;

        boolean sideBySide = availW > availH * 1.45f;
        if (sideBySide) {
            float gap = dp(14);
            float cardW = (availW - gap) / 2f;
            float cardH = Math.min(availH, cardW * 0.72f);
            float top = padV + (availH - cardH) / 2f;
            drawSingleVuMeter(canvas, 0, padH, top, cardW, cardH, smoothVuL, "LEFT CH");
            drawSingleVuMeter(canvas, 1, padH + cardW + gap, top, cardW, cardH, smoothVuR, "RIGHT CH");
        } else {
            float gap = dp(12);
            float cardH = Math.min((availH - gap) / 2f, availW * 0.56f);
            float totalH = cardH * 2 + gap;
            float top = padV + (availH - totalH) / 2f;
            drawSingleVuMeter(canvas, 0, padH, top, availW, cardH, smoothVuL, "LEFT CH");
            drawSingleVuMeter(canvas, 1, padH, top + cardH + gap, availW, cardH, smoothVuR, "RIGHT CH");
        }
    }

    private void drawSingleVuMeter(Canvas canvas, int slot, float left, float top, float width, float height,
            float level, String channelLabel) {
        float corner = dp(18);
        rect.set(left, top, left + width, top + height);

        // Warm backlit dark glass window (cached shader)
        float cx = left + width / 2f;
        float glowY = top + height * 0.88f;
        fillPaint.setShader(vuGlowShader(slot, cx, glowY, Math.max(width, height) * 0.72f));
        canvas.drawRoundRect(rect, corner, corner, fillPaint);
        fillPaint.setShader(null);

        // Glass specular border
        strokePaint.setShader(null);
        strokePaint.setStrokeWidth(dp(1));
        strokePaint.setColor(0x30ffffff);
        canvas.drawRoundRect(rect, corner, corner, strokePaint);

        // Clip interior for scale & needle
        canvas.save();
        clipPath.reset();
        clipPath.addRoundRect(rect, corner, corner, Path.Direction.CW);
        canvas.clipPath(clipPath);

        float pivotX = cx;
        float pivotY = top + height * 1.14f;
        float scaleR = Math.min(width * 0.56f, height * 0.90f);

        // Curved VU scale arc: normal (-44°..+18°) + crimson overload (+18°..+44°)
        arcRect.set(pivotX - scaleR, pivotY - scaleR, pivotX + scaleR, pivotY + scaleR);
        strokePaint.setStrokeWidth(dp(2));
        strokePaint.setColor(0x9ceef2f7);
        canvas.drawArc(arcRect, -90f + VU_MIN_DEG, 18f - VU_MIN_DEG, false, strokePaint);

        strokePaint.setStrokeWidth(dp(3));
        strokePaint.setColor(0xffe04848);
        canvas.drawArc(arcRect, -90f + 18f, VU_MAX_DEG - 18f, false, strokePaint);

        // Calibrated ticks & dB markings
        textPaint.setTypeface(tfSansBold);
        textPaint.setTextSize(dp(9.5f));
        for (int i = 0; i < VU_TICK_DEGS.length; i++) {
            float deg = VU_TICK_DEGS[i];
            boolean red = deg > 18f;
            double rad = Math.toRadians(deg - 90f);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            float innerR = scaleR - dp(6);
            float outerR = scaleR + dp(3);
            strokePaint.setStrokeWidth(dp(i == 5 ? 1.8f : 1.2f));
            strokePaint.setColor(red ? 0xffe85656 : 0xbceef2f7);
            canvas.drawLine(pivotX + cos * innerR, pivotY + sin * innerR,
                    pivotX + cos * outerR, pivotY + sin * outerR, strokePaint);

            float labelR = scaleR + dp(13);
            textPaint.setColor(red ? 0xfff06464 : 0xaceef2f7);
            canvas.drawText(VU_TICK_LABELS[i], pivotX + cos * labelR, pivotY + sin * labelR + dp(3), textPaint);
        }

        // Minor intermediate ticks
        strokePaint.setStrokeWidth(dp(0.9f));
        for (float d = VU_MIN_DEG + 4f; d < VU_MAX_DEG; d += 6.5f) {
            double rad = Math.toRadians(d - 90f);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            strokePaint.setColor(d > 18f ? 0x88e85656 : 0x58eef2f7);
            canvas.drawLine(pivotX + cos * (scaleR - dp(3.5f)), pivotY + sin * (scaleR - dp(3.5f)),
                    pivotX + cos * scaleR, pivotY + sin * scaleR, strokePaint);
        }

        // Watermark & Channel Label
        textPaint.setTypeface(tfSerifBold);
        textPaint.setTextSize(dp(15));
        textPaint.setColor((0xa0 << 24) | (accentColor & 0x00ffffff));
        canvas.drawText("VU", cx, top + height * 0.62f, textPaint);

        textPaint.setTypeface(tfSansBold);
        textPaint.setTextSize(dp(9.5f));
        textPaint.setColor(0x88dce4f0);
        textPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(channelLabel, left + dp(14), top + dp(19), textPaint);

        // Peak LED indicator on top-right
        boolean peakHot = level > 0.82f;
        fillPaint.setColor(peakHot ? 0xffff4d4d : 0x26ffffff);
        canvas.drawCircle(left + width - dp(16), top + dp(15), dp(3.5f), fillPaint);
        if (peakHot) {
            fillPaint.setColor(0x55ff4d4d);
            canvas.drawCircle(left + width - dp(16), top + dp(15), dp(7.5f), fillPaint);
        }
        textPaint.setTextAlign(Paint.Align.CENTER);

        // Analog Needle (shadow + crisp glowing pointer)
        float angleDeg = ScreensaverModel.vuNeedleAngle(level, VU_MIN_DEG, VU_MAX_DEG);
        double nRad = Math.toRadians(angleDeg - 90f);
        float tipR = scaleR + dp(2);
        float tipX = pivotX + (float) Math.cos(nRad) * tipR;
        float tipY = pivotY + (float) Math.sin(nRad) * tipR;

        needlePaint.setStrokeWidth(dp(2.6f));
        needlePaint.setColor(0x55000000);
        canvas.drawLine(pivotX + dp(2), pivotY + dp(2), tipX + dp(2), tipY + dp(2), needlePaint);

        needlePaint.setStrokeWidth(dp(2.0f));
        needlePaint.setColor(level > 0.82f ? 0xffff6a5e : 0xfff8f5ee);
        canvas.drawLine(pivotX, pivotY, tipX, tipY, needlePaint);

        // Machined pivot cap
        fillPaint.setColor(0x66000000);
        canvas.drawCircle(pivotX, top + height - dp(2), dp(14), fillPaint);
        fillPaint.setColor((0x90 << 24) | (accentColor & 0x00ffffff));
        canvas.drawCircle(pivotX, top + height - dp(2), dp(5), fillPaint);

        canvas.restore();
    }

    // ───────────── Mode 1: Spinning Hi-Fi Vinyl Record ─────────────

    private void drawVinyl(Canvas canvas, int w, int h) {
        ensureStaticShaders(w, h);
        float cx = w * 0.47f;
        float cy = h * 0.50f;
        float maxR = Math.min(w * 0.41f, h * 0.44f);
        if (maxR < dp(48)) return;

        // Soft ambient glow behind the vinyl disc (cached shader)
        fillPaint.setShader(cachedVinylGlow);
        canvas.drawCircle(cx, cy, maxR * 1.18f, fillPaint);
        fillPaint.setShader(null);

        // Platter shadow
        fillPaint.setColor(0x66000000);
        canvas.drawCircle(cx, cy + dp(6), maxR * 1.01f, fillPaint);

        // Vinyl disc body
        fillPaint.setColor(0xff0d0f13);
        canvas.drawCircle(cx, cy, maxR, fillPaint);

        // Anisotropic vinyl sheen (cached shader)
        fillPaint.setShader(cachedVinylSheen);
        canvas.drawCircle(cx, cy, maxR * 0.985f, fillPaint);
        fillPaint.setShader(null);

        // Concentric micro-grooves
        strokePaint.setStrokeWidth(dp(0.75f));
        float labelR = maxR * 0.40f;
        for (float r = labelR + dp(8); r < maxR - dp(5); r += dp(4.2f)) {
            strokePaint.setColor(((int) (r) % 3 == 0) ? 0x1cffffff : 0x0effffff);
            canvas.drawCircle(cx, cy, r, strokePaint);
        }

        // Outer vinyl bevel rim
        strokePaint.setStrokeWidth(dp(1.2f));
        strokePaint.setColor(0x32ffffff);
        canvas.drawCircle(cx, cy, maxR - dp(0.6f), strokePaint);

        // Rotating circular center album label
        canvas.save();
        canvas.rotate(vinylAngleDeg, cx, cy);

        fillPaint.setColor(accentColor);
        canvas.drawCircle(cx, cy, labelR, fillPaint);

        if (labelBitmap != null && !labelBitmap.isRecycled()) {
            canvas.save();
            clipPath.reset();
            clipPath.addCircle(cx, cy, labelR - dp(1), Path.Direction.CW);
            canvas.clipPath(clipPath);
            float bw = labelBitmap.getWidth();
            float bh = labelBitmap.getHeight();
            float scale = (labelR * 2f) / Math.min(bw, bh);
            labelMatrix.reset();
            labelMatrix.postScale(scale, scale);
            labelMatrix.postTranslate(cx - bw * scale / 2f, cy - bh * scale / 2f);
            canvas.drawBitmap(labelBitmap, labelMatrix, bitmapPaint);
            canvas.restore();
        }

        // Label ring + center spindle hole
        strokePaint.setStrokeWidth(dp(1.2f));
        strokePaint.setColor(0x44ffffff);
        canvas.drawCircle(cx, cy, labelR, strokePaint);

        fillPaint.setColor(0xff0b0d11);
        canvas.drawCircle(cx, cy, dp(7), fillPaint);
        strokePaint.setStrokeWidth(dp(1.5f));
        strokePaint.setColor(0x88e6ecf5);
        canvas.drawCircle(cx, cy, dp(7), strokePaint);
        canvas.restore();

        // Brushed-aluminum Tonearm (upper-right pivot, smoothly tracks onto record while playing)
        float armPivotX = Math.min(w - dp(22), cx + maxR * 0.98f);
        float armPivotY = Math.max(dp(24), cy - maxR * 0.78f);
        float armLen = maxR * 1.12f;

        // Gimbal base
        fillPaint.setColor(0x40ffffff);
        canvas.drawCircle(armPivotX, armPivotY, dp(14), fillPaint);
        fillPaint.setColor(0xff1c222d);
        canvas.drawCircle(armPivotX, armPivotY, dp(10.5f), fillPaint);
        strokePaint.setStrokeWidth(dp(1.2f));
        strokePaint.setColor(0x70ffffff);
        canvas.drawCircle(armPivotX, armPivotY, dp(10.5f), strokePaint);

        // Arm sweep: parked = 5 deg, playing = 24 deg inward over the groove
        float armAngleDeg = 5f + 19f * tonearmProgress;
        canvas.save();
        canvas.translate(armPivotX, armPivotY);
        canvas.rotate(armAngleDeg);

        // Shadow
        needlePaint.setStrokeWidth(dp(3.4f));
        needlePaint.setColor(0x44000000);
        canvas.drawLine(dp(2), dp(2), dp(2), armLen + dp(2), needlePaint);

        // Counterweight tail
        needlePaint.setStrokeWidth(dp(5.5f));
        needlePaint.setColor(0xff8e99aa);
        canvas.drawLine(0f, -dp(14), 0f, -dp(6), needlePaint);

        // Main tube
        needlePaint.setStrokeWidth(dp(3.0f));
        needlePaint.setColor(0xffd9e1ec);
        canvas.drawLine(0f, -dp(8), 0f, armLen * 0.84f, needlePaint);

        // Angled headshell
        canvas.translate(0f, armLen * 0.84f);
        canvas.rotate(20f);
        needlePaint.setStrokeWidth(dp(3.0f));
        needlePaint.setColor(0xffd9e1ec);
        canvas.drawLine(0f, 0f, 0f, armLen * 0.16f, needlePaint);

        fillPaint.setColor(accentColor);
        rect.set(-dp(4.5f), armLen * 0.10f, dp(4.5f), armLen * 0.22f);
        canvas.drawRoundRect(rect, dp(2), dp(2), fillPaint);
        canvas.restore();
    }

    // ───────────── Mode 2: Luminous Ambient Hi-Fi Spectrum ─────────────

    private void drawSpectrum(Canvas canvas, int w, int h) {
        ensureStaticShaders(w, h);
        float padH = dp(10);
        float top = dp(16);
        float horizon = h * 0.72f;
        float maxBarH = Math.max(dp(40), horizon - top);
        float mirrorH = Math.max(dp(18), (h - horizon - dp(26)) * 0.78f);

        float gap = dp(3.5f);
        float availW = w - padH * 2;
        float barW = (availW - gap * (SPEC_BARS - 1)) / SPEC_BARS;
        if (barW < dp(1.5f)) return;
        float radius = Math.min(barW / 2f, dp(3));

        // Horizon hairline
        fillPaint.setShader(null);
        fillPaint.setColor(0x28ffffff);
        canvas.drawRect(padH, horizon, w - padH, horizon + dp(1), fillPaint);

        LinearGradient mainGrad = cachedSpecMainGrad;
        LinearGradient mirrorGrad = cachedSpecMirrorGrad;

        for (int i = 0; i < SPEC_BARS; i++) {
            float x = padH + i * (barW + gap);
            float mag = Math.max(barLevel[i], 0.025f);
            float bh = mag * maxBarH;

            fillPaint.setShader(mainGrad);
            rect.set(x, horizon - bh, x + barW, horizon);
            canvas.drawRoundRect(rect, radius, radius, fillPaint);

            // Mirror reflection
            fillPaint.setShader(mirrorGrad);
            float mh = mag * mirrorH;
            rect.set(x, horizon + dp(2), x + barW, horizon + dp(2) + mh);
            canvas.drawRoundRect(rect, radius, radius, fillPaint);

            // Floating peak cap
            fillPaint.setShader(null);
            float peakMag = Math.max(barPeak[i], mag);
            float capY = horizon - peakMag * maxBarH - dp(4);
            fillPaint.setColor(0xeefcfaf5);
            rect.set(x, capY, x + barW, capY + dp(2.2f));
            canvas.drawRoundRect(rect, dp(1.1f), dp(1.1f), fillPaint);
        }
    }

    // ───────────── Mode 3: Minimalist Hi-Fi Desktop Clock ─────────────

    private void drawDesktopClock(Canvas canvas, int w, int h) {
        ensureStaticShaders(w, h);
        calendar.setTimeInMillis(System.currentTimeMillis());
        int hour = calendar.get(Calendar.HOUR_OF_DAY);
        int minute = calendar.get(Calendar.MINUTE);
        int second = calendar.get(Calendar.SECOND);
        int millis = calendar.get(Calendar.MILLISECOND);
        int month = calendar.get(Calendar.MONTH) + 1;
        int day = calendar.get(Calendar.DAY_OF_MONTH);
        int dow = calendar.get(Calendar.DAY_OF_WEEK);

        float cx = w / 2f;
        float cy = h * 0.48f;

        // Soft ambient glow halo behind the timepiece (cached shader)
        float glowR = Math.min(w, h) * 0.56f;
        fillPaint.setShader(cachedClockGlow);
        canvas.drawCircle(cx, cy, glowR, fillPaint);
        fillPaint.setShader(null);

        // Date + Chinese weekday above the clock
        String weekday = (dow >= 1 && dow < CN_WEEKDAYS.length) ? CN_WEEKDAYS[dow] : "";
        String dateLine = String.format(Locale.ROOT, "%d 月 %d 日  ·  %s", month, day, weekday);
        textPaint.setTypeface(tfSansNormal);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setLetterSpacing(0.14f);
        textPaint.setTextSize(dp(13));
        textPaint.setColor(0xbce4eaf2);
        canvas.drawText(dateLine, cx, cy - dp(60), textPaint);

        // Giant tabular digital clock (HH : mm) with softly pulsing luminous accent colon
        float digitSize = Math.min(w * 0.25f, Math.min(h * 0.36f, dp(96)));
        textPaint.setTypeface(tfSansLightBold);
        textPaint.setFontFeatureSettings("tnum");
        textPaint.setLetterSpacing(0.02f);
        textPaint.setTextSize(digitSize);

        String hh = String.format(Locale.ROOT, "%02d", hour);
        String mm = String.format(Locale.ROOT, "%02d", minute);
        float colonW = textPaint.measureText(":");
        float hhW = textPaint.measureText(hh);
        float mmW = textPaint.measureText(mm);
        float gap = dp(4);
        float totalW = hhW + colonW + mmW + gap * 2f;
        float startX = cx - totalW / 2f;
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baselineY = cy - (fm.ascent + fm.descent) / 2f;

        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setColor(0xfffaf8f4);
        textPaint.setShadowLayer(dp(10), 0f, dp(3), 0x55000000);
        canvas.drawText(hh, startX, baselineY, textPaint);

        // Gentle breathing pulse on colon synced to wall-clock milliseconds
        double phase = (millis / 1000.0) * Math.PI * 2.0;
        int colonAlpha = (int) Math.round(140 + 115 * (0.5 + 0.5 * Math.cos(phase)));
        textPaint.setColor((colonAlpha << 24) | (accentColor & 0x00ffffff));
        canvas.drawText(":", startX + hhW + gap, baselineY - digitSize * 0.05f, textPaint);

        textPaint.setColor(0xfffaf8f4);
        canvas.drawText(mm, startX + hhW + gap + colonW + gap, baselineY, textPaint);
        textPaint.clearShadowLayer();

        // Smooth continuous 60-second sweep bar below digits
        float barW = Math.min(w * 0.56f, dp(200));
        float barH = dp(3);
        float barY = baselineY + dp(24);
        float barLeft = cx - barW / 2f;
        fillPaint.setColor(0x28ffffff);
        rect.set(barLeft, barY, barLeft + barW, barY + barH);
        canvas.drawRoundRect(rect, dp(2), dp(2), fillPaint);

        float secFrac = (second + millis / 1000f) / 60f;
        float fillW = Math.max(dp(4), barW * secFrac);
        fillPaint.setShader(new LinearGradient(barLeft, barY, barLeft + fillW, barY,
                new int[]{(0x99 << 24) | (accentColor & 0x00ffffff), 0xfffaf8f4},
                null, Shader.TileMode.CLAMP));
        rect.set(barLeft, barY, barLeft + fillW, barY + barH);
        canvas.drawRoundRect(rect, dp(2), dp(2), fillPaint);
        fillPaint.setShader(null);

        // Seconds readout & subtle live playback indicator
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(tfSansBold);
        textPaint.setLetterSpacing(0.14f);
        textPaint.setTextSize(dp(11.5f));
        textPaint.setColor(playing ? ((0xd0 << 24) | (accentColor & 0x00ffffff)) : 0x7ae4eaf2);
        String subStatus = String.format(Locale.ROOT, "%02d s  ·  %s", second, playing ? "LISTENING" : "STANDBY");
        canvas.drawText(subStatus, cx, barY + dp(22), textPaint);
        textPaint.setLetterSpacing(0f);
    }
}
