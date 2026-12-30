package com.tidalgui.player;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Audiophile 64-bit double-precision True Parametric Equalizer + ReplayGain processor running
 * directly inside ExoPlayer's PCM pipeline.
 *
 * <ul>
 *   <li>Supports 1–20 arbitrary bands ({@code peaking}, {@code lowshelf}, {@code highshelf},
 *       {@code lowpass}, {@code highpass}) with arbitrary frequency (Hz) and Q factor, fully
 *       compatible with both 10-band presets and AutoEQ / EqualizerAPO parametric curves.</li>
 *   <li>Click-free 15 ms per-sample coefficient and gain ramping on toggles, live slider drags,
 *       AI refinements, and track ReplayGain transitions (zero abrupt delay-line resets).</li>
 *   <li>64-bit ReplayGain stage with true-peak headroom guard (automatically bypassed when USB
 *       DAC Bit-Perfect mode is engaged).</li>
 *   <li>Exact cascaded frequency-response peak evaluation for anti-clipping auto-preamp, plus a
 *       transparent soft-clipping limiter above &minus;0.3 dBFS.</li>
 *   <li>Symmetric full-scale integer conversion with TPDF dither before 16-bit and 24-bit output,
 *       and bit-exact pass-through when bypassed or unity.</li>
 * </ul>
 */
@UnstableApi
final class PeqAudioProcessor extends BaseAudioProcessor {

    static final int[] FREQS = AudioPeq.FREQS;
    static final int MAX_BANDS = 20;
    static final double DEFAULT_Q = 1.41;
    private static final double SHELF_DEFAULT_Q = 0.7071067811865476;
    /** Soft-clipping threshold: -0.3 dBFS. Audio below this passes with 0% harmonic distortion. */
    static final double LIMITER_THRESHOLD = Math.pow(10.0, -0.3 / 20.0);
    private static final double LIMITER_HEADROOM = 1.0 - LIMITER_THRESHOLD;
    /** Smooth coefficient/gain ramp duration (15 ms) to eliminate clicks and zipper noise. */
    private static final double RAMP_SECONDS = 0.015;

    static final int TYPE_PEAKING = 0;
    static final int TYPE_LOW_SHELF = 1;
    static final int TYPE_HIGH_SHELF = 2;
    static final int TYPE_LOW_PASS = 3;
    static final int TYPE_HIGH_PASS = 4;

    static final class Band {
        final int type;
        final double freq;
        final double q;
        final double gainDb;

        Band(int type, double freq, double q, double gainDb) {
            this.type = type;
            this.freq = Math.max(20.0, Math.min(20000.0, freq));
            this.q = Math.max(0.1, Math.min(20.0, q));
            this.gainDb = Math.max(-18.0, Math.min(18.0, gainDb));
        }

        boolean isActive() {
            if (type == TYPE_LOW_PASS || type == TYPE_HIGH_PASS) return true;
            return Math.abs(gainDb) >= 0.01;
        }

        static int defaultType(int index, int total) {
            if (index == 0 && total > 1) return TYPE_LOW_SHELF;
            if (index == total - 1 && total > 1) return TYPE_HIGH_SHELF;
            return TYPE_PEAKING;
        }

        static int parseType(String raw, int index, int total) {
            if (raw == null || raw.trim().isEmpty()) return defaultType(index, total);
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "lowshelf": case "ls": case "lsc": case "lsq": return TYPE_LOW_SHELF;
                case "highshelf": case "hs": case "hsc": case "hsq": return TYPE_HIGH_SHELF;
                case "lowpass": case "lp": case "lpq": return TYPE_LOW_PASS;
                case "highpass": case "hp": case "hpq": return TYPE_HIGH_PASS;
                case "peaking": case "pk": case "peak": return TYPE_PEAKING;
                default: return defaultType(index, total);
            }
        }

        static String typeName(int type) {
            switch (type) {
                case TYPE_LOW_SHELF: return "lowshelf";
                case TYPE_HIGH_SHELF: return "highshelf";
                case TYPE_LOW_PASS: return "lowpass";
                case TYPE_HIGH_PASS: return "highpass";
                default: return "peaking";
            }
        }
    }

    static final class Config {
        final long version;
        final boolean bypassAll;
        final boolean eqEnabled;
        final float preampDb;
        final Band[] bands;
        final double replayGainDb;
        final double replayGainPeak;

        Config(long version, boolean bypassAll, boolean eqEnabled, float preampDb,
               Band[] bands, double replayGainDb, double replayGainPeak) {
            this.version = version;
            this.bypassAll = bypassAll;
            this.eqEnabled = eqEnabled;
            this.preampDb = preampDb;
            this.bands = bands;
            this.replayGainDb = replayGainDb;
            this.replayGainPeak = replayGainPeak;
        }

        boolean hasActiveEq() {
            if (bypassAll || !eqEnabled) return false;
            if (Math.abs(preampDb) > 0.01f) return true;
            for (Band b : bands) {
                if (b != null && b.isActive()) return true;
            }
            return false;
        }

        boolean hasActiveReplayGain() {
            if (bypassAll) return false;
            return Math.abs(replayGainDb) > 0.01;
        }

        boolean isPassThrough() {
            return !hasActiveEq() && !hasActiveReplayGain();
        }
    }

    private final Object configLock = new Object();
    private volatile Config config = new Config(0, false, false, 0f, new Band[0], 0.0, 0.0);

    // Audio-thread-only filter state, current coefficients, and ramp targets
    private long appliedVersion = -1;
    private int appliedSampleRate = 0;
    private int appliedChannels = 0;
    private boolean bypassActive = true;
    private boolean snapOnNextApply = true;

    private double curTotalGain = 1.0;
    private double tgtTotalGain = 1.0;
    private double stepTotalGain = 0.0;

    private int activeBandCount = 0;
    private final double[] curB0 = new double[MAX_BANDS];
    private final double[] curB1 = new double[MAX_BANDS];
    private final double[] curB2 = new double[MAX_BANDS];
    private final double[] curA1 = new double[MAX_BANDS];
    private final double[] curA2 = new double[MAX_BANDS];

    private final double[] tgtB0 = new double[MAX_BANDS];
    private final double[] tgtB1 = new double[MAX_BANDS];
    private final double[] tgtB2 = new double[MAX_BANDS];
    private final double[] tgtA1 = new double[MAX_BANDS];
    private final double[] tgtA2 = new double[MAX_BANDS];

    private final double[] stepB0 = new double[MAX_BANDS];
    private final double[] stepB1 = new double[MAX_BANDS];
    private final double[] stepB2 = new double[MAX_BANDS];
    private final double[] stepA1 = new double[MAX_BANDS];
    private final double[] stepA2 = new double[MAX_BANDS];

    private final boolean[] bandRunning = new boolean[MAX_BANDS];
    private final boolean[] tgtBandActive = new boolean[MAX_BANDS];
    private int rampRemaining = 0;

    // Delay lines indexed as [band * channels + ch]
    private double[] z1 = new double[0];
    private double[] z2 = new double[0];

    // Fast lock-free audio-thread xorshift64* PRNG for TPDF dither
    private long prngState = 0x9E3779B97F4A7C15L;

    PeqAudioProcessor() {
        resetCoefficientsToIdentity();
    }

    /** Backwards-compatible 10-band graphic/parametric update. */
    void updateConfig(boolean enabled, float preampDb, float[] gains) {
        List<Band> bands = bandsFromFixedGains(gains);
        updateParametricConfig(enabled, preampDb, bands);
    }

    /** Updates True PEQ configuration (1–20 arbitrary bands) while preserving current ReplayGain state. */
    void updateParametricConfig(boolean enabled, float preampDb, List<Band> bands) {
        Band[] copy = sanitizeBands(bands);
        synchronized (configLock) {
            Config prev = this.config;
            this.config = new Config(
                    prev.version + 1, prev.bypassAll, enabled, preampDb, copy,
                    prev.replayGainDb, prev.replayGainPeak);
        }
    }

    /** Updates the 64-bit ReplayGain stage &amp; Bit-Perfect master bypass without disturbing PEQ bands. */
    void updateReplayGain(double replayGainDb, double replayGainPeak, boolean bypassAll) {
        double clampedDb = Double.isFinite(replayGainDb) ? Math.max(-24.0, Math.min(24.0, replayGainDb)) : 0.0;
        double clampedPeak = (Double.isFinite(replayGainPeak) && replayGainPeak > 0.0) ? replayGainPeak : 0.0;
        synchronized (configLock) {
            Config prev = this.config;
            this.config = new Config(
                    prev.version + 1, bypassAll, prev.eqEnabled, prev.preampDb, prev.bands,
                    clampedDb, clampedPeak);
        }
    }

    /** Updates both PEQ and master bypass atomically. */
    void updateAll(boolean bypassAll, boolean eqEnabled, float preampDb, List<Band> bands,
                   double replayGainDb, double replayGainPeak) {
        Band[] copy = sanitizeBands(bands);
        double clampedDb = Double.isFinite(replayGainDb) ? Math.max(-24.0, Math.min(24.0, replayGainDb)) : 0.0;
        double clampedPeak = (Double.isFinite(replayGainPeak) && replayGainPeak > 0.0) ? replayGainPeak : 0.0;
        synchronized (configLock) {
            Config prev = this.config;
            this.config = new Config(
                    prev.version + 1, bypassAll, eqEnabled, preampDb, copy, clampedDb, clampedPeak);
        }
    }

    static List<Band> bandsFromFixedGains(float[] gains) {
        List<Band> list = new ArrayList<>(FREQS.length);
        for (int i = 0; i < FREQS.length; i++) {
            float g = (gains != null && i < gains.length) ? gains[i] : 0f;
            int type = Band.defaultType(i, FREQS.length);
            double q = (type == TYPE_LOW_SHELF || type == TYPE_HIGH_SHELF) ? SHELF_DEFAULT_Q : DEFAULT_Q;
            list.add(new Band(type, FREQS[i], q, g));
        }
        return list;
    }

    private static Band[] sanitizeBands(List<Band> bands) {
        if (bands == null || bands.isEmpty()) return new Band[0];
        int count = Math.min(MAX_BANDS, bands.size());
        Band[] arr = new Band[count];
        for (int i = 0; i < count; i++) {
            Band b = bands.get(i);
            arr[i] = b == null ? new Band(TYPE_PEAKING, 1000.0, DEFAULT_Q, 0.0) : b;
        }
        return arr;
    }

    /** Computes linear ReplayGain multiplier with true-peak headroom guard (capped at 0.99 FS). */
    static double computeReplayGainLinear(double gainDb, double peak) {
        if (!Double.isFinite(gainDb) || Math.abs(gainDb) < 0.01) return 1.0;
        double lin = Math.pow(10.0, Math.max(-24.0, Math.min(24.0, gainDb)) / 20.0);
        if (Double.isFinite(peak) && peak > 0.0 && lin * peak > 0.99) {
            lin = 0.99 / peak;
        }
        return lin;
    }

    /**
     * Evaluates exact worst-case cascaded biquad magnitude peak (in dB) across 20 Hz–20 kHz
     * so adjacent boosted bands never cause summation clipping.
     */
    static double computePeakGainDb(List<Band> bands) {
        if (bands == null || bands.isEmpty()) return 0.0;
        double fs = 48000.0;
        double[][] coeffs = new double[bands.size()][5];
        boolean[] active = new boolean[bands.size()];
        for (int i = 0; i < bands.size(); i++) {
            Band b = bands.get(i);
            if (b != null && b.isActive()) {
                active[i] = computeBiquad(b, fs, coeffs[i]);
            }
        }
        double maxDb = 0.0;
        int steps = 200;
        double logMin = Math.log(20.0);
        double logMax = Math.log(20000.0);
        for (int s = 0; s <= steps; s++) {
            double freq = Math.exp(logMin + (logMax - logMin) * (s / (double) steps));
            double w = 2.0 * Math.PI * freq / fs;
            double cw = Math.cos(w);
            double sw = Math.sin(w);
            double c2w = Math.cos(2.0 * w);
            double s2w = Math.sin(2.0 * w);
            double sumDb = 0.0;
            for (int i = 0; i < bands.size(); i++) {
                if (!active[i]) continue;
                double[] c = coeffs[i];
                double numRe = c[0] + c[1] * cw + c[2] * c2w;
                double numIm = -(c[1] * sw + c[2] * s2w);
                double denRe = 1.0 + c[3] * cw + c[4] * c2w;
                double denIm = -(c[3] * sw + c[4] * s2w);
                double mag2 = (numRe * numRe + numIm * numIm) / Math.max(1e-18, denRe * denRe + denIm * denIm);
                sumDb += 10.0 * Math.log10(Math.max(1e-18, mag2));
            }
            if (sumDb > maxDb) maxDb = sumDb;
        }
        return Math.round(maxDb * 10.0) / 10.0;
    }

    /** Recommended anti-clipping preamp in dB (negative, with 0.2 dB safety margin). */
    static float recommendedAutoPreampDb(List<Band> bands) {
        double peak = computePeakGainDb(bands);
        if (peak <= 0.0) return 0f;
        double pre = Math.max(-18.0, Math.min(0.0, -(peak + 0.2)));
        return (float) (Math.round(pre * 10.0) / 10.0);
    }

    /** Transparent soft-clipping limiter above -0.3 dBFS, bounded strictly inside (-1, +1). */
    static double softLimit(double y) {
        double ay = Math.abs(y);
        if (ay <= LIMITER_THRESHOLD) return y;
        double out = LIMITER_THRESHOLD + LIMITER_HEADROOM * Math.tanh((ay - LIMITER_THRESHOLD) / LIMITER_HEADROOM);
        return y < 0.0 ? -out : out;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        int enc = inputAudioFormat.encoding;
        if (enc != C.ENCODING_PCM_16BIT
                && enc != C.ENCODING_PCM_24BIT
                && enc != C.ENCODING_PCM_32BIT
                && enc != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET;
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioFormat.NOT_SET;
        }
        return inputAudioFormat;
    }

    @Override
    protected void onFlush() {
        Arrays.fill(z1, 0.0);
        Arrays.fill(z2, 0.0);
        snapOnNextApply = true;
        rampRemaining = 0;
    }

    @Override
    protected void onReset() {
        z1 = new double[0];
        z2 = new double[0];
        appliedVersion = -1;
        appliedSampleRate = 0;
        appliedChannels = 0;
        bypassActive = true;
        snapOnNextApply = true;
        rampRemaining = 0;
        resetCoefficientsToIdentity();
    }

    private void resetCoefficientsToIdentity() {
        curTotalGain = 1.0;
        tgtTotalGain = 1.0;
        stepTotalGain = 0.0;
        activeBandCount = 0;
        for (int i = 0; i < MAX_BANDS; i++) {
            curB0[i] = tgtB0[i] = 1.0;
            curB1[i] = tgtB1[i] = 0.0;
            curB2[i] = tgtB2[i] = 0.0;
            curA1[i] = tgtA1[i] = 0.0;
            curA2[i] = tgtA2[i] = 0.0;
            stepB0[i] = stepB1[i] = stepB2[i] = stepA1[i] = stepA2[i] = 0.0;
            bandRunning[i] = false;
            tgtBandActive[i] = false;
        }
    }

    /** Computes normalized RBJ biquad coefficients [b0, b1, b2, a1, a2] for {@code band}. */
    static boolean computeBiquad(Band band, double sampleRate, double[] out) {
        if (band == null || !band.isActive()) return false;
        double nyquistLimit = sampleRate * 0.48;
        if (band.freq >= nyquistLimit) return false;

        double w0 = 2.0 * Math.PI * band.freq / sampleRate;
        double cosW0 = Math.cos(w0);
        double sinW0 = Math.sin(w0);
        double q = band.q;
        double cb0, cb1, cb2, ca0, ca1, ca2;

        switch (band.type) {
            case TYPE_LOW_SHELF: {
                double A = Math.pow(10.0, band.gainDb / 40.0);
                double alpha = sinW0 / (2.0 * q);
                double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                cb0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha);
                cb1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0);
                cb2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha);
                ca0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha;
                ca1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0);
                ca2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha;
                break;
            }
            case TYPE_HIGH_SHELF: {
                double A = Math.pow(10.0, band.gainDb / 40.0);
                double alpha = sinW0 / (2.0 * q);
                double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                cb0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha);
                cb1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0);
                cb2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha);
                ca0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
                ca1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0);
                ca2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha;
                break;
            }
            case TYPE_LOW_PASS: {
                double alpha = sinW0 / (2.0 * q);
                cb0 = (1.0 - cosW0) * 0.5;
                cb1 = 1.0 - cosW0;
                cb2 = cb0;
                ca0 = 1.0 + alpha;
                ca1 = -2.0 * cosW0;
                ca2 = 1.0 - alpha;
                break;
            }
            case TYPE_HIGH_PASS: {
                double alpha = sinW0 / (2.0 * q);
                cb0 = (1.0 + cosW0) * 0.5;
                cb1 = -(1.0 + cosW0);
                cb2 = cb0;
                ca0 = 1.0 + alpha;
                ca1 = -2.0 * cosW0;
                ca2 = 1.0 - alpha;
                break;
            }
            case TYPE_PEAKING:
            default: {
                double A = Math.pow(10.0, band.gainDb / 40.0);
                double alpha = sinW0 / (2.0 * q);
                cb0 = 1.0 + alpha * A;
                cb1 = -2.0 * cosW0;
                cb2 = 1.0 - alpha * A;
                ca0 = 1.0 + alpha / A;
                ca1 = -2.0 * cosW0;
                ca2 = 1.0 - alpha / A;
                break;
            }
        }

        if (Math.abs(ca0) < 1e-12) return false;
        out[0] = cb0 / ca0;
        out[1] = cb1 / ca0;
        out[2] = cb2 / ca0;
        out[3] = ca1 / ca0;
        out[4] = ca2 / ca0;
        return true;
    }

    private void ensureCoefficients(Config cfg, int sampleRate, int channels) {
        boolean channelsChanged = channels != appliedChannels;
        boolean rateChanged = sampleRate != appliedSampleRate;
        if (channelsChanged) {
            z1 = new double[MAX_BANDS * channels];
            z2 = new double[MAX_BANDS * channels];
            appliedChannels = channels;
            snapOnNextApply = true;
        }
        if (rateChanged) {
            appliedSampleRate = sampleRate;
            snapOnNextApply = true;
        }
        if (cfg.version == appliedVersion && !channelsChanged && !rateChanged) {
            return;
        }
        appliedVersion = cfg.version;

        // If coming out of bit-exact bypass (where filters weren't running), start smoothly from unity.
        if (bypassActive && !snapOnNextApply) {
            Arrays.fill(z1, 0.0);
            Arrays.fill(z2, 0.0);
            resetCoefficientsToIdentity();
        }

        double preampLinear = (!cfg.bypassAll && cfg.eqEnabled)
                ? Math.pow(10.0, cfg.preampDb / 20.0) : 1.0;
        double rgLinear = cfg.bypassAll ? 1.0 : computeReplayGainLinear(cfg.replayGainDb, cfg.replayGainPeak);
        tgtTotalGain = preampLinear * rgLinear;

        double[] scratch = new double[5];
        int count = (!cfg.bypassAll && cfg.eqEnabled) ? Math.min(MAX_BANDS, cfg.bands.length) : 0;
        int highestBand = 0;
        for (int i = 0; i < MAX_BANDS; i++) {
            boolean ok = i < count && computeBiquad(cfg.bands[i], sampleRate, scratch);
            tgtBandActive[i] = ok;
            if (ok) {
                tgtB0[i] = scratch[0];
                tgtB1[i] = scratch[1];
                tgtB2[i] = scratch[2];
                tgtA1[i] = scratch[3];
                tgtA2[i] = scratch[4];
                bandRunning[i] = true;
                highestBand = i + 1;
            } else {
                tgtB0[i] = 1.0;
                tgtB1[i] = 0.0;
                tgtB2[i] = 0.0;
                tgtA1[i] = 0.0;
                tgtA2[i] = 0.0;
                if (bandRunning[i]) highestBand = i + 1;
            }
        }
        activeBandCount = highestBand;

        if (snapOnNextApply) {
            snapOnNextApply = false;
            curTotalGain = tgtTotalGain;
            stepTotalGain = 0.0;
            for (int i = 0; i < MAX_BANDS; i++) {
                curB0[i] = tgtB0[i];
                curB1[i] = tgtB1[i];
                curB2[i] = tgtB2[i];
                curA1[i] = tgtA1[i];
                curA2[i] = tgtA2[i];
                stepB0[i] = stepB1[i] = stepB2[i] = stepA1[i] = stepA2[i] = 0.0;
                bandRunning[i] = tgtBandActive[i];
            }
            rampRemaining = 0;
            recomputeActiveBandCount();
        } else {
            int rampFrames = Math.max(1, (int) Math.round(sampleRate * RAMP_SECONDS));
            double inv = 1.0 / rampFrames;
            stepTotalGain = (tgtTotalGain - curTotalGain) * inv;
            for (int i = 0; i < activeBandCount; i++) {
                if (!bandRunning[i]) continue;
                stepB0[i] = (tgtB0[i] - curB0[i]) * inv;
                stepB1[i] = (tgtB1[i] - curB1[i]) * inv;
                stepB2[i] = (tgtB2[i] - curB2[i]) * inv;
                stepA1[i] = (tgtA1[i] - curA1[i]) * inv;
                stepA2[i] = (tgtA2[i] - curA2[i]) * inv;
            }
            rampRemaining = rampFrames;
        }
    }

    private void recomputeActiveBandCount() {
        int highest = 0;
        for (int i = 0; i < MAX_BANDS; i++) {
            if (bandRunning[i]) highest = i + 1;
        }
        activeBandCount = highest;
    }

    private void advanceRampOneFrame() {
        if (rampRemaining <= 0) return;
        rampRemaining--;
        if (rampRemaining == 0) {
            curTotalGain = tgtTotalGain;
            for (int i = 0; i < activeBandCount; i++) {
                curB0[i] = tgtB0[i];
                curB1[i] = tgtB1[i];
                curB2[i] = tgtB2[i];
                curA1[i] = tgtA1[i];
                curA2[i] = tgtA2[i];
                if (!tgtBandActive[i] && bandRunning[i]) {
                    bandRunning[i] = false;
                    // Band finished ramping to identity; clear its zero-effect delay slots cleanly.
                    int base = i * appliedChannels;
                    for (int c = 0; c < appliedChannels; c++) {
                        z1[base + c] = 0.0;
                        z2[base + c] = 0.0;
                    }
                }
            }
            recomputeActiveBandCount();
        } else {
            curTotalGain += stepTotalGain;
            for (int i = 0; i < activeBandCount; i++) {
                if (!bandRunning[i]) continue;
                curB0[i] += stepB0[i];
                curB1[i] += stepB1[i];
                curB2[i] += stepB2[i];
                curA1[i] += stepA1[i];
                curA2[i] += stepA2[i];
            }
        }
    }

    private double processSample(double x, int ch, int channels) {
        double y = x * curTotalGain;
        for (int b = 0; b < activeBandCount; b++) {
            if (!bandRunning[b]) continue;
            int idx = b * channels + ch;
            double out = curB0[b] * y + z1[idx];
            z1[idx] = curB1[b] * y - curA1[b] * out + z2[idx];
            z2[idx] = curB2[b] * y - curA2[b] * out;
            y = out;
        }
        return softLimit(y);
    }

    private double nextTpdfDither() {
        double u1 = nextUniform01();
        double u2 = nextUniform01();
        return u1 - u2;
    }

    private double nextUniform01() {
        long x = prngState;
        x ^= (x >>> 12);
        x ^= (x << 25);
        x ^= (x >>> 27);
        prngState = x;
        return ((x * 0x2545F4914F6CDD1DL) >>> 11) * 0x1.0p-53;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining == 0) return;

        int channels = inputAudioFormat.channelCount;
        int sampleRate = inputAudioFormat.sampleRate;
        int encoding = inputAudioFormat.encoding;
        Config cfg = this.config;

        // Immediately enter bit-exact bypass if already bypassed and target is pass-through,
        // or if Bit-Perfect master bypass is active (never alter USB DAC Bit-Perfect samples).
        if (cfg.bypassAll || (cfg.isPassThrough() && (bypassActive || snapOnNextApply))) {
            ensureCoefficients(cfg, sampleRate, channels);
            bypassActive = true;
            ByteBuffer output = replaceOutputBuffer(remaining);
            output.put(inputBuffer);
            output.flip();
            return;
        }

        ensureCoefficients(cfg, sampleRate, channels);
        if (cfg.isPassThrough() && rampRemaining == 0) {
            bypassActive = true;
            ByteBuffer output = replaceOutputBuffer(remaining);
            output.put(inputBuffer);
            output.flip();
            return;
        }
        bypassActive = false;

        ByteBuffer output = replaceOutputBuffer(remaining);
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN);
        output.order(ByteOrder.LITTLE_ENDIAN);

        switch (encoding) {
            case C.ENCODING_PCM_16BIT: {
                int frames = remaining / (2 * channels);
                for (int f = 0; f < frames; f++) {
                    if (rampRemaining > 0) advanceRampOneFrame();
                    for (int ch = 0; ch < channels; ch++) {
                        double s = inputBuffer.getShort() / 32768.0;
                        double out = processSample(s, ch, channels);
                        long pcm = Math.round(out * 32768.0 + nextTpdfDither());
                        if (pcm > 32767) pcm = 32767;
                        else if (pcm < -32768) pcm = -32768;
                        output.putShort((short) pcm);
                    }
                }
                break;
            }
            case C.ENCODING_PCM_24BIT: {
                int frames = remaining / (3 * channels);
                for (int f = 0; f < frames; f++) {
                    if (rampRemaining > 0) advanceRampOneFrame();
                    for (int ch = 0; ch < channels; ch++) {
                        int lo = inputBuffer.get() & 0xFF;
                        int mid = inputBuffer.get() & 0xFF;
                        int hi = inputBuffer.get(); // sign-extended
                        int raw = (hi << 16) | (mid << 8) | lo;
                        double s = raw / 8388608.0;
                        double out = processSample(s, ch, channels);
                        long pcm = Math.round(out * 8388608.0 + nextTpdfDither());
                        if (pcm > 8388607) pcm = 8388607;
                        else if (pcm < -8388608) pcm = -8388608;
                        int v = (int) pcm;
                        output.put((byte) (v & 0xFF));
                        output.put((byte) ((v >> 8) & 0xFF));
                        output.put((byte) ((v >> 16) & 0xFF));
                    }
                }
                break;
            }
            case C.ENCODING_PCM_32BIT: {
                int frames = remaining / (4 * channels);
                for (int f = 0; f < frames; f++) {
                    if (rampRemaining > 0) advanceRampOneFrame();
                    for (int ch = 0; ch < channels; ch++) {
                        double s = inputBuffer.getInt() / 2147483648.0;
                        double out = processSample(s, ch, channels);
                        long pcm = Math.round(out * 2147483648.0);
                        if (pcm > Integer.MAX_VALUE) pcm = Integer.MAX_VALUE;
                        else if (pcm < Integer.MIN_VALUE) pcm = Integer.MIN_VALUE;
                        output.putInt((int) pcm);
                    }
                }
                break;
            }
            case C.ENCODING_PCM_FLOAT: {
                int frames = remaining / (4 * channels);
                for (int f = 0; f < frames; f++) {
                    if (rampRemaining > 0) advanceRampOneFrame();
                    for (int ch = 0; ch < channels; ch++) {
                        double s = inputBuffer.getFloat();
                        double out = processSample(s, ch, channels);
                        output.putFloat((float) out);
                    }
                }
                break;
            }
            default:
                output.put(inputBuffer);
                break;
        }
        if (cfg.isPassThrough() && rampRemaining == 0) {
            bypassActive = true;
        }
        output.flip();
    }
}
