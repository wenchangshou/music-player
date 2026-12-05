package com.tidalgui.player;

/**
 * Turns one channel of 1-bit DSD into PCM on the phone: a linear-phase low-pass FIR (Kaiser
 * window) applied at the DSD rate and kept only every {@code ratio} bits, done a byte at a time
 * with lookup tables (one table of 256 partial sums per byte of the filter).
 *
 * <p>DSD64/128/256/512 all come out at 176.4 kHz (192 kHz for the 48 kHz family), with the
 * ultrasonic noise of the DSD modulator filtered off above the audio band.
 */
final class DsdDecimator {
    /** PCM sample rate for a DSD rate: DSD64 2.8224 MHz → 176.4 kHz. */
    static int outputRate(int dsdRate) {
        return dsdRate % 48000 == 0 && dsdRate % 44100 != 0 ? 192000 : 176400;
    }

    /** DSD bits per PCM sample, a multiple of 8 (16 for DSD64), or 0 for a rate we cannot use. */
    static int ratio(int dsdRate) {
        int out = outputRate(dsdRate);
        if (dsdRate <= 0 || dsdRate % out != 0) return 0;
        int ratio = dsdRate / out;
        return ratio >= 8 && ratio % 8 == 0 ? ratio : 0;
    }

    private final int stepBytes;
    private final int tapBytes;
    /** tables[j * 256 + b]: contribution of byte value b when it is the j-th newest byte. */
    private final float[] tables;
    private final byte[] history;
    private int head;
    private int pending;

    /**
     * @param ratio DSD bits per output sample (see {@link #ratio})
     * @param lsbFirst DSF stores the earliest bit in the lowest bit; DFF in the highest
     */
    DsdDecimator(int ratio, boolean lsbFirst) {
        this(ratio, lsbFirst, designFilter(ratio));
    }

    private DsdDecimator(int ratio, boolean lsbFirst, float[] coefficients) {
        stepBytes = ratio / 8;
        tapBytes = coefficients.length / 8;
        tables = new float[tapBytes * 256];
        for (int j = 0; j < tapBytes; j++) {
            for (int b = 0; b < 256; b++) {
                float sum = 0;
                for (int t = 0; t < 8; t++) {
                    // t counts bits in time order within the byte; the newest bit meets coefficient 0.
                    int bit = lsbFirst ? (b >> t) & 1 : (b >> (7 - t)) & 1;
                    sum += coefficients[8 * j + (7 - t)] * (bit == 1 ? 1f : -1f);
                }
                tables[j * 256 + b] = sum;
            }
        }
        history = new byte[tapBytes];
        reset();
    }

    /** Silence (alternating bits) in the history, e.g. after a seek. */
    void reset() {
        java.util.Arrays.fill(history, (byte) 0x69);
        head = 0;
        pending = 0;
    }

    /**
     * Feeds {@code length} DSD bytes of this channel, read {@code stride} bytes apart, and writes one
     * PCM value (nominally -1..1) to {@code out} every {@code ratio} bits. Returns how many it wrote.
     */
    int process(byte[] in, int offset, int length, int stride, float[] out, int outOffset) {
        int written = 0;
        for (int i = 0; i < length; i++) {
            head = head + 1 == tapBytes ? 0 : head + 1;
            history[head] = in[offset + i * stride];
            if (++pending < stepBytes) continue;
            pending = 0;
            float sum = 0;
            int at = head;
            for (int j = 0; j < tapBytes; j++) {
                sum += tables[(j << 8) | (history[at] & 0xff)];
                at = at == 0 ? tapBytes - 1 : at - 1;
            }
            out[outOffset + written++] = sum;
        }
        return written;
    }

    /**
     * Low-pass taps for this ratio: passband flat to 20 kHz, about 80 dB down before the output
     * Nyquist frequency. Longer filters at higher DSD rates keep the same transition width.
     */
    static float[] designFilter(int ratio) {
        int taps = ratio <= 16 ? 512 : ratio <= 64 ? 1024 : 2048;
        double fs = ratio * 176400.0;
        double beta = 7.857; // Kaiser window for ~80 dB stopband
        double width = (80 - 8) / (14.36 * taps) * fs;
        double cutoff = Math.min(20000 + width / 2 + 2000, 176400.0 / 2 - width / 2);
        double wc = cutoff / fs; // cycles per sample
        double[] h = new double[taps];
        double center = (taps - 1) / 2.0;
        double sum = 0;
        double i0beta = besselI0(beta);
        for (int n = 0; n < taps; n++) {
            double x = n - center;
            double sinc = x == 0 ? 2 * wc : Math.sin(2 * Math.PI * wc * x) / (Math.PI * x);
            double r = x / center;
            double window = besselI0(beta * Math.sqrt(Math.max(0, 1 - r * r))) / i0beta;
            h[n] = sinc * window;
            sum += h[n];
        }
        float[] out = new float[taps];
        for (int n = 0; n < taps; n++) out[n] = (float) (h[n] / sum); // unity gain at DC
        return out;
    }

    private static double besselI0(double x) {
        double sum = 1, term = 1, half = x / 2;
        for (int k = 1; k < 50; k++) {
            term *= (half / k) * (half / k);
            sum += term;
            if (term < sum * 1e-12) break;
        }
        return sum;
    }
}
