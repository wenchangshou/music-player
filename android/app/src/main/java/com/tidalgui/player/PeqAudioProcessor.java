package com.tidalgui.player;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Real-time 64-bit double-precision 10-band Parametric Equalizer (RBJ biquad filters)
 * running directly inside ExoPlayer's PCM pipeline.
 *
 * <p>Unlike Android's legacy {@link android.media.audiofx.Equalizer} (5 coarse bands, often
 * silently bypassed on Hi-Res PCM, USB DACs, and vendor audio HALs), this processor works
 * deterministically at every sample rate (44.1 kHz – 384 kHz) and bit depth (16/24/32-bit
 * PCM & 32-bit float), with bit-exact pass-through when disabled or flat.
 */
@UnstableApi
final class PeqAudioProcessor extends BaseAudioProcessor {

    static final int[] FREQS = AudioPeq.FREQS;
    private static final double DEFAULT_Q = 1.41;
    private static final double SHELF_SLOPE = 1.0;

    static final class Config {
        final long version;
        final boolean enabled;
        final float preampDb;
        final float[] gains;

        Config(long version, boolean enabled, float preampDb, float[] gains) {
            this.version = version;
            this.enabled = enabled;
            this.preampDb = preampDb;
            this.gains = gains;
        }

        boolean isPassThrough() {
            if (!enabled) return true;
            if (Math.abs(preampDb) > 0.01f) return false;
            for (float g : gains) {
                if (Math.abs(g) > 0.01f) return false;
            }
            return true;
        }
    }

    private volatile Config config = new Config(0, false, 0f, new float[FREQS.length]);

    // Audio-thread-only filter state & cached coefficients
    private long appliedVersion = -1;
    private int appliedSampleRate = 0;
    private int appliedChannels = 0;
    private double preampLinear = 1.0;
    private boolean wasPassThrough = true;

    private final boolean[] bandActive = new boolean[FREQS.length];
    private final double[] b0 = new double[FREQS.length];
    private final double[] b1 = new double[FREQS.length];
    private final double[] b2 = new double[FREQS.length];
    private final double[] a1 = new double[FREQS.length];
    private final double[] a2 = new double[FREQS.length];

    // Delay lines indexed as [band * channels + ch]
    private double[] z1 = new double[0];
    private double[] z2 = new double[0];

    void updateConfig(boolean enabled, float preampDb, float[] gains) {
        float[] copy = new float[FREQS.length];
        if (gains != null) {
            System.arraycopy(gains, 0, copy, 0, Math.min(FREQS.length, gains.length));
        }
        long nextVer = this.config.version + 1;
        this.config = new Config(nextVer, enabled, preampDb, copy);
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
    }

    @Override
    protected void onReset() {
        z1 = new double[0];
        z2 = new double[0];
        appliedVersion = -1;
        appliedSampleRate = 0;
        appliedChannels = 0;
        wasPassThrough = true;
    }

    private void ensureCoefficients(Config cfg, int sampleRate, int channels) {
        boolean channelsChanged = channels != appliedChannels;
        if (channelsChanged) {
            z1 = new double[FREQS.length * channels];
            z2 = new double[FREQS.length * channels];
            appliedChannels = channels;
        }
        if (cfg.version == appliedVersion && sampleRate == appliedSampleRate && !channelsChanged) {
            return;
        }
        appliedVersion = cfg.version;
        appliedSampleRate = sampleRate;
        preampLinear = Math.pow(10.0, cfg.preampDb / 20.0);

        double nyquistLimit = sampleRate * 0.45;
        for (int i = 0; i < FREQS.length; i++) {
            double gainDb = cfg.gains[i];
            double freq = FREQS[i];
            if (Math.abs(gainDb) < 0.01 || freq >= nyquistLimit) {
                bandActive[i] = false;
                continue;
            }
            double A = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * freq / sampleRate;
            double cosW0 = Math.cos(w0);
            double sinW0 = Math.sin(w0);

            double cb0, cb1, cb2, ca0, ca1, ca2;
            if (i == 0) {
                // Low-shelf filter (RBJ Audio EQ Cookbook)
                double alpha = sinW0 / 2.0 * Math.sqrt((A + 1.0 / A) * (1.0 / SHELF_SLOPE - 1.0) + 2.0);
                double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                cb0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha);
                cb1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0);
                cb2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha);
                ca0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha;
                ca1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0);
                ca2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha;
            } else if (i == FREQS.length - 1) {
                // High-shelf filter (RBJ Audio EQ Cookbook)
                double alpha = sinW0 / 2.0 * Math.sqrt((A + 1.0 / A) * (1.0 / SHELF_SLOPE - 1.0) + 2.0);
                double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;
                cb0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha);
                cb1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0);
                cb2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha);
                ca0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
                ca1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0);
                ca2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha;
            } else {
                // Peaking EQ filter (RBJ Audio EQ Cookbook)
                double alpha = sinW0 / (2.0 * DEFAULT_Q);
                cb0 = 1.0 + alpha * A;
                cb1 = -2.0 * cosW0;
                cb2 = 1.0 - alpha * A;
                ca0 = 1.0 + alpha / A;
                ca1 = -2.0 * cosW0;
                ca2 = 1.0 - alpha / A;
            }
            if (Math.abs(ca0) < 1e-12) {
                bandActive[i] = false;
                continue;
            }
            b0[i] = cb0 / ca0;
            b1[i] = cb1 / ca0;
            b2[i] = cb2 / ca0;
            a1[i] = ca1 / ca0;
            a2[i] = ca2 / ca0;
            bandActive[i] = true;
        }
    }

    private double processSample(double x, int ch, int channels) {
        double y = x * preampLinear;
        for (int b = 0; b < FREQS.length; b++) {
            if (!bandActive[b]) continue;
            int idx = b * channels + ch;
            double out = b0[b] * y + z1[idx];
            z1[idx] = b1[b] * y - a1[b] * out + z2[idx];
            z2[idx] = b2[b] * y - a2[b] * out;
            y = out;
        }
        if (y > 1.0) return 1.0;
        if (y < -1.0) return -1.0;
        return y;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining == 0) return;

        ByteBuffer output = replaceOutputBuffer(remaining);
        Config cfg = this.config;
        if (cfg.isPassThrough()) {
            if (!wasPassThrough) {
                Arrays.fill(z1, 0.0);
                Arrays.fill(z2, 0.0);
                wasPassThrough = true;
            }
            output.put(inputBuffer);
            output.flip();
            return;
        }
        if (wasPassThrough) {
            Arrays.fill(z1, 0.0);
            Arrays.fill(z2, 0.0);
            wasPassThrough = false;
        }

        int channels = inputAudioFormat.channelCount;
        int sampleRate = inputAudioFormat.sampleRate;
        int encoding = inputAudioFormat.encoding;
        ensureCoefficients(cfg, sampleRate, channels);

        inputBuffer.order(ByteOrder.LITTLE_ENDIAN);
        output.order(ByteOrder.LITTLE_ENDIAN);

        switch (encoding) {
            case C.ENCODING_PCM_16BIT: {
                int frames = remaining / (2 * channels);
                for (int f = 0; f < frames; f++) {
                    for (int ch = 0; ch < channels; ch++) {
                        double s = inputBuffer.getShort() / 32768.0;
                        double out = processSample(s, ch, channels);
                        int pcm = (int) Math.round(out * 32767.0);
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
                    for (int ch = 0; ch < channels; ch++) {
                        int lo = inputBuffer.get() & 0xFF;
                        int mid = inputBuffer.get() & 0xFF;
                        int hi = inputBuffer.get(); // sign-extended
                        int raw = (hi << 16) | (mid << 8) | lo;
                        double s = raw / 8388608.0;
                        double out = processSample(s, ch, channels);
                        int pcm = (int) Math.round(out * 8388607.0);
                        if (pcm > 8388607) pcm = 8388607;
                        else if (pcm < -8388608) pcm = -8388608;
                        output.put((byte) (pcm & 0xFF));
                        output.put((byte) ((pcm >> 8) & 0xFF));
                        output.put((byte) ((pcm >> 16) & 0xFF));
                    }
                }
                break;
            }
            case C.ENCODING_PCM_32BIT: {
                int frames = remaining / (4 * channels);
                for (int f = 0; f < frames; f++) {
                    for (int ch = 0; ch < channels; ch++) {
                        double s = inputBuffer.getInt() / 2147483648.0;
                        double out = processSample(s, ch, channels);
                        long pcm = Math.round(out * 2147483647.0);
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
        output.flip();
    }
}
