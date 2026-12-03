package com.tidalgui.player;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Spectrum of the PCM the player is about to output. The system visualizer effect is missing on
 * some players, including Shanling, so the bars are measured here instead.
 */
@UnstableApi
final class SpectrumTap implements TeeAudioProcessor.AudioBufferSink {
    static final int BARS = 56;
    private static final int FFT = 2048;

    private final float[] window = new float[FFT];
    private final float[] real = new float[FFT];
    private final float[] imag = new float[FFT];
    private final float[] hann = new float[FFT];
    private final float[] bands = new float[BARS];
    private final float[] sum = new float[BARS];
    private final int[] count = new int[BARS];

    private volatile boolean listening;
    private volatile long lastPcmMs;
    private volatile float vuLeft;
    private volatile float vuRight;
    private int sampleRate = 44100;
    private int channels = 2;
    private int encoding = C.ENCODING_PCM_16BIT;
    private int bytesPerFrame = 4;
    private int cursor;
    private int since;
    private int hop = FFT;
    private float gain = 0.05f;

    SpectrumTap() {
        for (int i = 0; i < FFT; i++) {
            hann[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (FFT - 1)));
        }
    }

    void setListening(boolean on) {
        listening = on;
        if (!on) {
            vuLeft = 0f;
            vuRight = 0f;
            synchronized (bands) {
                Arrays.fill(bands, 0);
            }
        }
    }

    boolean heardRecently() {
        long heard = lastPcmMs;
        return heard != 0 && android.os.SystemClock.uptimeMillis() - heard < 700;
    }

    void copyInto(float[] dest) {
        synchronized (bands) {
            System.arraycopy(bands, 0, dest, 0, BARS);
        }
    }

    /** Copies real-time stereo L/R RMS VU levels in [0, 1] into {@code outLR[0..1]}. */
    void copyVuInto(float[] outLR) {
        if (outLR == null || outLR.length < 2) return;
        outLR[0] = vuLeft;
        outLR[1] = vuRight;
    }

    @Override public void flush(int sampleRateHz, int channelCount, int encoding) {
        this.sampleRate = sampleRateHz > 0 ? sampleRateHz : 44100;
        channels = channelCount > 0 ? channelCount : 1;
        this.encoding = encoding;
        int bytes = bytesPerSample(encoding);
        bytesPerFrame = bytes > 0 ? bytes * channels : 0;
        cursor = 0;
        since = 0;
        hop = Math.max(FFT, this.sampleRate / 15);
    }

    @Override public void handleBuffer(ByteBuffer buffer) {
        if (!listening || bytesPerFrame <= 0) return;
        double leftSq = 0.0;
        double rightSq = 0.0;
        int frames = 0;
        while (buffer.remaining() >= bytesPerFrame) {
            float mono = 0;
            float l = 0f;
            float r = 0f;
            for (int channel = 0; channel < channels; channel++) {
                float s = readSample(buffer);
                mono += s;
                if (channel == 0) l = s;
                if (channel == 1) r = s;
            }
            if (channels == 1) r = l;
            leftSq += l * l;
            rightSq += r * r;
            frames++;
            window[cursor] = mono / channels;
            cursor = (cursor + 1) % FFT;
            if (++since >= hop) {
                since = 0;
                analyze();
            }
        }
        if (frames > 0) {
            float lRms = (float) Math.sqrt(leftSq / frames);
            float rRms = (float) Math.sqrt(rightSq / frames);
            vuLeft = rmsToVu(lRms);
            vuRight = rmsToVu(rRms);
        }
        lastPcmMs = android.os.SystemClock.uptimeMillis();
    }

    private static float rmsToVu(float rms) {
        if (rms <= 1e-5f) return 0f;
        // Map -36 dBFS .. -2 dBFS cleanly onto [0, 1] for musical analog VU needle swing.
        double db = 20.0 * Math.log10(rms);
        double norm = (db + 36.0) / 34.0;
        return (float) Math.max(0.0, Math.min(1.0, norm));
    }

    private void analyze() {
        int pos = cursor;
        for (int i = 0; i < FFT; i++) {
            real[i] = window[pos] * hann[i];
            imag[i] = 0;
            pos++;
            if (pos == FFT) pos = 0;
        }
        transform(real, imag);
        float nyquist = sampleRate / 2f;
        double low = Math.log(40);
        double span = Math.log(nyquist) - low;
        if (span <= 0) return;
        Arrays.fill(sum, 0);
        Arrays.fill(count, 0);
        int bins = FFT / 2;
        for (int bin = 1; bin < bins; bin++) {
            float freq = nyquist * bin / bins;
            if (freq < 40f) continue;
            int band = (int) ((Math.log(freq) - low) / span * BARS);
            if (band < 0) continue;
            if (band >= BARS) band = BARS - 1;
            sum[band] += (float) Math.hypot(real[bin], imag[bin]);
            count[band]++;
        }
        float loudest = 0;
        for (int i = 0; i < BARS; i++) {
            sum[i] = count[i] == 0 ? 0 : sum[i] / count[i] / (FFT / 2f);
            if (sum[i] > loudest) loudest = sum[i];
        }
        gain = Math.max(loudest, gain * 0.92f);
        if (gain < 0.0008f) gain = 0.0008f;
        synchronized (bands) {
            for (int i = 0; i < BARS; i++) {
                bands[i] = (float) Math.pow(Math.min(1f, sum[i] / gain), 0.55);
            }
        }
    }

    private static void transform(float[] re, float[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float swap = re[i];
                re[i] = re[j];
                re[j] = swap;
                swap = im[i];
                im[i] = im[j];
                im[j] = swap;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2 * Math.PI / len;
            float stepRe = (float) Math.cos(angle);
            float stepIm = (float) Math.sin(angle);
            for (int i = 0; i < n; i += len) {
                float wRe = 1;
                float wIm = 0;
                int half = len / 2;
                for (int k = 0; k < half; k++) {
                    int even = i + k;
                    int odd = even + half;
                    float tRe = re[odd] * wRe - im[odd] * wIm;
                    float tIm = re[odd] * wIm + im[odd] * wRe;
                    re[odd] = re[even] - tRe;
                    im[odd] = im[even] - tIm;
                    re[even] += tRe;
                    im[even] += tIm;
                    float nextRe = wRe * stepRe - wIm * stepIm;
                    wIm = wRe * stepIm + wIm * stepRe;
                    wRe = nextRe;
                }
            }
        }
    }

    private float readSample(ByteBuffer buffer) {
        switch (encoding) {
            case C.ENCODING_PCM_8BIT:
                return ((buffer.get() & 0xff) - 128) / 128f;
            case C.ENCODING_PCM_FLOAT:
                return buffer.getFloat();
            case C.ENCODING_PCM_24BIT: {
                int sample = (buffer.get() & 0xff) | ((buffer.get() & 0xff) << 8) | ((buffer.get() & 0xff) << 16);
                if ((sample & 0x800000) != 0) sample |= 0xff000000;
                return sample / 8388608f;
            }
            case C.ENCODING_PCM_32BIT:
                return buffer.getInt() / 2147483648f;
            case C.ENCODING_PCM_16BIT:
            default:
                return buffer.getShort() / 32768f;
        }
    }

    private static int bytesPerSample(int encoding) {
        switch (encoding) {
            case C.ENCODING_PCM_8BIT: return 1;
            case C.ENCODING_PCM_16BIT: return 2;
            case C.ENCODING_PCM_24BIT: return 3;
            case C.ENCODING_PCM_32BIT:
            case C.ENCODING_PCM_FLOAT: return 4;
            default: return 0;
        }
    }
}
