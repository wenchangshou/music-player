package com.tidalgui.player;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.*;

public class PeqAudioProcessorTest {

    private static double measureSineGainDb(int sampleRate, int encoding, double testFreqHz, float[] gains, float preampDb, boolean enabled) throws Exception {
        PeqAudioProcessor proc = new PeqAudioProcessor();
        proc.updateConfig(enabled, preampDb, gains);
        proc.configure(new AudioProcessor.AudioFormat(sampleRate, 2, encoding));
        proc.flush();

        int frames = sampleRate / 2; // 0.5 seconds for steady-state biquad response
        int skip = frames / 2;       // measure second half after transient settles
        int bytesPerSample = encoding == C.ENCODING_PCM_16BIT ? 2 : (encoding == C.ENCODING_PCM_24BIT ? 3 : 4);
        ByteBuffer in = ByteBuffer.allocate(frames * 2 * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN);
        double amp = 0.25;
        for (int i = 0; i < frames; i++) {
            double s = amp * Math.sin(2.0 * Math.PI * testFreqHz * i / sampleRate);
            for (int ch = 0; ch < 2; ch++) {
                if (encoding == C.ENCODING_PCM_16BIT) {
                    in.putShort((short) Math.round(s * 32767.0));
                } else if (encoding == C.ENCODING_PCM_24BIT) {
                    int pcm = (int) Math.round(s * 8388607.0);
                    in.put((byte) (pcm & 0xFF));
                    in.put((byte) ((pcm >> 8) & 0xFF));
                    in.put((byte) ((pcm >> 16) & 0xFF));
                } else if (encoding == C.ENCODING_PCM_32BIT) {
                    in.putInt((int) Math.round(s * 2147483647.0));
                } else {
                    in.putFloat((float) s);
                }
            }
        }
        in.flip();
        proc.queueInput(in);
        ByteBuffer out = proc.getOutput();
        out.order(ByteOrder.LITTLE_ENDIAN);

        double sumSqIn = 0.0;
        double sumSqOut = 0.0;
        for (int i = 0; i < frames; i++) {
            double orig = amp * Math.sin(2.0 * Math.PI * testFreqHz * i / sampleRate);
            double o0 = 0.0;
            for (int ch = 0; ch < 2; ch++) {
                double v;
                if (encoding == C.ENCODING_PCM_16BIT) {
                    v = out.getShort() / 32768.0;
                } else if (encoding == C.ENCODING_PCM_24BIT) {
                    int lo = out.get() & 0xFF;
                    int mid = out.get() & 0xFF;
                    int hi = out.get();
                    v = ((hi << 16) | (mid << 8) | lo) / 8388608.0;
                } else if (encoding == C.ENCODING_PCM_32BIT) {
                    v = out.getInt() / 2147483648.0;
                } else {
                    v = out.getFloat();
                }
                if (ch == 0) o0 = v;
            }
            if (i >= skip) {
                sumSqIn += orig * orig;
                sumSqOut += o0 * o0;
            }
        }
        return 10.0 * Math.log10(sumSqOut / sumSqIn);
    }

    @Test
    public void flatOrDisabledIsBitExactZeroDb() throws Exception {
        float[] boost = new float[]{6f, 6f, 6f, 6f, 6f, 6f, 6f, 6f, 6f, 6f};
        double dbDisabled = measureSineGainDb(48000, C.ENCODING_PCM_16BIT, 1000.0, boost, -3f, false);
        assertEquals(0.0, dbDisabled, 0.02);

        float[] flat = new float[10];
        double dbFlat = measureSineGainDb(96000, C.ENCODING_PCM_24BIT, 1000.0, flat, 0f, true);
        assertEquals(0.0, dbFlat, 0.02);
    }

    @Test
    public void peakingAndShelfBandsProduceAccurateAcousticGainAcrossPcmFormats() throws Exception {
        // Boost 1 kHz (band 5) by +6 dB, cut 8 kHz (band 8) by -6 dB
        float[] curve = new float[]{0f, 0f, 0f, 0f, 0f, 6.0f, 0f, 0f, -6.0f, 0f};

        // 16-bit 44.1 kHz
        double g1k = measureSineGainDb(44100, C.ENCODING_PCM_16BIT, 1000.0, curve, 0f, true);
        double g8k = measureSineGainDb(44100, C.ENCODING_PCM_16BIT, 8000.0, curve, 0f, true);
        double g62 = measureSineGainDb(44100, C.ENCODING_PCM_16BIT, 62.0, curve, 0f, true);
        assertEquals(6.0, g1k, 0.25);
        assertEquals(-6.0, g8k, 0.25);
        assertEquals(0.0, g62, 0.25);

        // 24-bit 192 kHz Hi-Res
        double g1kHiRes = measureSineGainDb(192000, C.ENCODING_PCM_24BIT, 1000.0, curve, -2.0f, true);
        assertEquals(4.0, g1kHiRes, 0.25);

        // 32-bit float 96 kHz
        double g8kFloat = measureSineGainDb(96000, C.ENCODING_PCM_FLOAT, 8000.0, curve, 0f, true);
        assertEquals(-6.0, g8kFloat, 0.25);
    }
}
