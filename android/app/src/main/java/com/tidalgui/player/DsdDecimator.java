package com.tidalgui.player;

/**
 * Turns one channel of 1-bit DSD into PCM on the phone: a 64-bit double-precision linear-phase
 * low-pass FIR (Kaiser window, beta = 11.5, &ge; 110 dB stopband attenuation) applied at the DSD
 * rate and kept only every {@code ratio} bits, done a byte at a time with lookup tables (one table
 * of 256 partial sums per byte of the filter).
 *
 * <p>DSD64/128/256/512 all come out at 176.4 kHz (192 kHz for the 48 kHz family), with ultrasonic
 * delta-sigma modulator noise suppressed below &minus;110 dB before the PCM Nyquist frequency.
 */
final class DsdDecimator {
    /** Kaiser beta targeting &ge; 110 dB stopband attenuation for audiophile DSD-to-PCM filtering. */
    static final double KAISER_BETA = 11.5;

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
    /** tables[j * 256 + b]: 64-bit contribution of byte value b when it is the j-th newest byte. */
    private final double[] tables;
    private final byte[] history;
    private int head;
    private int pending;

    /**
     * @param ratio DSD bits per output sample (see {@link #ratio})
     * @param lsbFirst DSF stores the earliest bit in the lowest bit; DFF in the highest
     */
    DsdDecimator(int ratio, boolean lsbFirst) {
        this(ratio, lsbFirst, designFilterDouble(ratio));
    }

    private DsdDecimator(int ratio, boolean lsbFirst, double[] coefficients) {
        stepBytes = ratio / 8;
        tapBytes = coefficients.length / 8;
        tables = new double[tapBytes * 256];
        for (int j = 0; j < tapBytes; j++) {
            for (int b = 0; b < 256; b++) {
                double sum = 0.0;
                for (int t = 0; t < 8; t++) {
                    // t counts bits in time order within the byte; the newest bit meets coefficient 0.
                    int bit = lsbFirst ? (b >> t) & 1 : (b >> (7 - t)) & 1;
                    sum += coefficients[8 * j + (7 - t)] * (bit == 1 ? 1.0 : -1.0);
                }
                tables[(j << 8) | b] = sum;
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
     * Feeds {@code length} DSD bytes of this channel, read {@code stride} bytes apart, and writes
     * 64-bit PCM samples (nominally -1..1) to {@code out} every {@code ratio} bits.
     */
    int process(byte[] in, int offset, int length, int stride, double[] out, int outOffset) {
        int written = 0;
        for (int i = 0; i < length; i++) {
            head = head + 1 == tapBytes ? 0 : head + 1;
            history[head] = in[offset + i * stride];
            if (++pending < stepBytes) continue;
            pending = 0;
            double sum = 0.0;
            int at = head;
            for (int j = 0; j < tapBytes; j++) {
                sum += tables[(j << 8) | (history[at] & 0xff)];
                at = at == 0 ? tapBytes - 1 : at - 1;
            }
            out[outOffset + written++] = sum;
        }
        return written;
    }

    /** Float-output overload kept for callers and tests expecting {@code float[]}. */
    int process(byte[] in, int offset, int length, int stride, float[] out, int outOffset) {
        int written = 0;
        for (int i = 0; i < length; i++) {
            head = head + 1 == tapBytes ? 0 : head + 1;
            history[head] = in[offset + i * stride];
            if (++pending < stepBytes) continue;
            pending = 0;
            double sum = 0.0;
            int at = head;
            for (int j = 0; j < tapBytes; j++) {
                sum += tables[(j << 8) | (history[at] & 0xff)];
                at = at == 0 ? tapBytes - 1 : at - 1;
            }
            out[outOffset + written++] = (float) sum;
        }
        return written;
    }

    /**
     * 64-bit double-precision Kaiser low-pass taps for this ratio: passband flat past 20 kHz,
     * with &ge; 110 dB stopband attenuation (beta = 11.5) well before the output Nyquist frequency.
     */
    static double[] designFilterDouble(int ratio) {
        int taps = ratio <= 16 ? 512 : ratio <= 32 ? 1024 : 2048;
        double fs = ratio * 176400.0;
        double beta = KAISER_BETA;
        double stopbandDb = 110.0;
        double width = (stopbandDb - 8.0) / (14.36 * taps) * fs;
        double cutoff = Math.min(20000.0 + width / 2.0 + 2000.0, 176400.0 / 2.0 - width / 2.0);
        cutoff = Math.max(22000.0, cutoff);
        double wc = cutoff / fs; // cycles per sample
        double[] h = new double[taps];
        double center = (taps - 1) / 2.0;
        double sum = 0.0;
        double i0beta = besselI0(beta);
        for (int n = 0; n < taps; n++) {
            double x = n - center;
            double sinc = x == 0.0 ? 2.0 * wc : Math.sin(2.0 * Math.PI * wc * x) / (Math.PI * x);
            double r = x / center;
            double window = besselI0(beta * Math.sqrt(Math.max(0.0, 1.0 - r * r))) / i0beta;
            h[n] = sinc * window;
            sum += h[n];
        }
        for (int n = 0; n < taps; n++) h[n] /= sum; // exact unity gain at DC
        return h;
    }

    /** Float view of {@link #designFilterDouble(int)} for diagnostics and compatibility. */
    static float[] designFilter(int ratio) {
        double[] d = designFilterDouble(ratio);
        float[] out = new float[d.length];
        for (int n = 0; n < d.length; n++) out[n] = (float) d[n];
        return out;
    }

    private static double besselI0(double x) {
        double sum = 1.0, term = 1.0, half = x / 2.0;
        for (int k = 1; k < 64; k++) {
            term *= (half / k) * (half / k);
            sum += term;
            if (term < sum * 1e-15) break;
        }
        return sum;
    }
}
