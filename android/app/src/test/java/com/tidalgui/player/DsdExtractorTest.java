package com.tidalgui.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public class DsdExtractorTest {
    private static final int DSD64 = 2_822_400;

    // ─── Decimator ───────────────────────────────────────────────────────────

    @Test public void decimatorPassesDcAndSilence() {
        DsdDecimator ones = new DsdDecimator(16, true);
        float[] out = new float[1000];
        byte[] in = new byte[2000];
        java.util.Arrays.fill(in, (byte) 0xff);
        int n = ones.process(in, 0, in.length, 1, out, 0);
        assertEquals(1000, n);
        assertEquals(1.0, out[999], 1e-3);

        DsdDecimator idle = new DsdDecimator(16, true);
        java.util.Arrays.fill(in, (byte) 0x69);
        idle.process(in, 0, in.length, 1, out, 0);
        assertEquals(0.0, out[999], 1e-3);
    }

    @Test public void decimatorRecoversSineLevel() {
        int seconds100ms = DSD64 / 10;
        byte[] dsd = sigmaDelta(1000, 0.5, seconds100ms, true);
        DsdDecimator d = new DsdDecimator(16, true);
        float[] out = new float[dsd.length / 2];
        int n = d.process(dsd, 0, dsd.length, 1, out, 0);
        double sum = 0;
        int from = 1000; // skip the filter's start-up
        for (int i = from; i < n; i++) sum += out[i] * (double) out[i];
        double rms = Math.sqrt(sum / (n - from));
        assertEquals(0.5 / Math.sqrt(2), rms, 0.01);
    }

    // ─── Extractor ───────────────────────────────────────────────────────────

    @Test public void playsDsfFile() throws IOException {
        int samplesPerChannel = 4096 * 8 * 3 - 4096; // last block padded
        byte[] file = dsf(samplesPerChannel);
        Result r = extract(file, true);
        assertEquals(176_400, r.format.sampleRate);
        assertEquals(2, r.format.channelCount);
        assertEquals(C.ENCODING_PCM_24BIT, r.format.pcmEncoding);
        assertEquals(samplesPerChannel / 16, r.pcm.length / 6);
        assertTrue(r.seekMap.isSeekable());
        assertEquals((long) samplesPerChannel / 16 * 1_000_000 / 176_400, r.seekMap.getDurationUs());
        // Seek points land on block boundaries.
        SeekMap.SeekPoints p = r.seekMap.getSeekPoints(r.seekMap.getDurationUs() / 2);
        assertEquals(0, (p.first.position - 92) % (4096 * 2));
        assertSineOnLeft(r.pcm);
    }

    @Test public void playsDffFile() throws IOException {
        int samplesPerChannel = 8 * 40_000;
        Result r = extract(dff(samplesPerChannel), true);
        assertEquals(176_400, r.format.sampleRate);
        assertEquals(samplesPerChannel / 16, r.pcm.length / 6);
        assertSineOnLeft(r.pcm);
    }

    @Test public void dsfSeekRestoresFilterAcrossBlocksAndTrimsPadding() throws IOException {
        byte[] file = dsf(4096 * 8 * 4 - 4096);
        Result full = extract(file, true);
        // Just inside block 3, so the FIR needs bytes from block 2.
        long timeUs = 23_235;
        assertEquals(92 + 8192, full.seekMap.getSeekPoints(timeUs).first.position);
        assertMatchesContinuousPcm(file, full, timeUs);
        assertMatchesContinuousPcm(file, full, 123);
        assertMatchesContinuousPcm(file, full, 36_001);
        assertMatchesContinuousPcm(file, full, Long.MAX_VALUE);
    }

    @Test public void dffSeekMatchesContinuousPcmAndNeverRequestsEof() throws IOException {
        byte[] file = dff(8 * 40_000);
        Result full = extract(file, true);
        assertEquals(1024 * 6, full.firstPacketSize);
        Result seek = assertMatchesContinuousPcm(file, full, 50_001);
        assertTrue(seek.firstPacketSize <= 1024 * 6);
        assertMatchesContinuousPcm(file, full, 0);
        assertMatchesContinuousPcm(file, full, full.seekMap.getDurationUs());
        assertMatchesContinuousPcm(file, full, Long.MAX_VALUE);
    }

    @Test public void dsd512SeekRestoresLongestFilterInBothFormats() throws IOException {
        byte[] dsf = dsf(4096 * 8 * 6);
        ByteBuffer.wrap(dsf).order(ByteOrder.LITTLE_ENDIAN).putInt(56, DSD64 * 8);
        assertMatchesContinuousPcm(dsf, extract(dsf, true), 4_370);
        byte[] dff = dff(8 * 40_000);
        ByteBuffer.wrap(dff).putInt(44, 3_072_000 * 8);
        assertMatchesContinuousPcm(dff, extract(dff, true), 6_751);
    }

    @Test public void truncatedFilesSeekOnlyWithinCompleteAudio() throws IOException {
        byte[] dsf = dsf(4096 * 8 * 3);
        byte[] dff = dff(8 * 40_000);
        for (byte[] file : new byte[][] {Arrays.copyOf(dsf, dsf.length - 1),
                Arrays.copyOf(dff, dff.length - 5001)}) {
            Result full = extract(file, true);
            assertEquals(full.pcm.length / 6L * 1_000_000 / 176_400, full.seekMap.getDurationUs());
            assertMatchesContinuousPcm(file, full, Long.MAX_VALUE);
        }
    }

    @Test public void dsfSeekUsesLongOffsetsForMultiGigabyteAudio() throws IOException {
        byte[] headerAndBlock = dsf(4096 * 8);
        long dataSize = 8L << 30;
        ByteBuffer.wrap(headerAndBlock).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(12, dataSize + 92).putLong(64, dataSize * 4).putLong(84, dataSize + 12);
        Result full = extract(headerAndBlock, true, C.TIME_UNSET, dataSize + 92);
        SeekPoint end = full.seekMap.getSeekPoints(Long.MAX_VALUE).first;
        assertEquals(dataSize + 92 - 8192, end.position);
        assertEquals((dataSize / 4 - 1) * 1_000_000 / 176_400, end.timeUs);
    }

    private static Result assertMatchesContinuousPcm(byte[] file, Result full, long timeUs) throws IOException {
        int rate = full.format.sampleRate;
        long frame = timeUs >= full.seekMap.getDurationUs() ? full.pcm.length / 6 - 1
                : (timeUs * rate + 999_999) / 1_000_000;
        SeekPoint point = full.seekMap.getSeekPoints(timeUs).first;
        assertTrue(point.position < file.length);
        assertEquals(frame * 1_000_000 / rate, point.timeUs);
        Result seek = extract(file, false, timeUs, file.length);
        assertEquals(point.timeUs, seek.firstTimeUs);
        assertArrayEquals(Arrays.copyOfRange(full.pcm, (int) frame * 6, full.pcm.length), seek.pcm);
        return seek;
    }

    @Test public void ignoresOtherFiles() throws IOException {
        byte[] flac = "fLaC\0\0\0\0\0\0\0\0\0\0\0\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(!new DsdExtractor().sniff(new Input(flac)));
    }

    /** Left channel holds a 1 kHz sine at half scale, right is silent. */
    private static void assertSineOnLeft(byte[] pcm) {
        int frames = pcm.length / 6;
        double left = 0, right = 0;
        int from = 1000;
        for (int f = from; f < frames; f++) {
            double l = s24(pcm, f * 6) / 8388607.0, r = s24(pcm, f * 6 + 3) / 8388607.0;
            left += l * l;
            right += r * r;
        }
        assertEquals(0.5 / Math.sqrt(2), Math.sqrt(left / (frames - from)), 0.01);
        assertEquals(0, Math.sqrt(right / (frames - from)), 0.002);
    }

    private static int s24(byte[] b, int at) {
        return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8 | b[at + 2] << 16;
    }

    // ─── Test files ──────────────────────────────────────────────────────────

    /** Second-order sigma-delta of a sine, packed 8 bits a byte (LSB or MSB first). */
    private static byte[] sigmaDelta(double hz, double amp, int bits, boolean lsbFirst) {
        byte[] out = new byte[bits / 8];
        double i1 = 0, i2 = 0, y = 0;
        for (int n = 0; n < bits; n++) {
            double x = amp * Math.sin(2 * Math.PI * hz * n / DSD64);
            i1 += x - y;
            i2 += i1 - y;
            y = i2 >= 0 ? 1 : -1;
            if (y > 0) {
                int bit = n % 8;
                out[n / 8] |= (byte) (1 << (lsbFirst ? bit : 7 - bit));
            }
        }
        return out;
    }

    private static byte[] silence(int bytes) {
        byte[] b = new byte[bytes];
        java.util.Arrays.fill(b, (byte) 0x69);
        return b;
    }

    private static byte[] dsf(int samplesPerChannel) {
        int block = 4096;
        int bytes = samplesPerChannel / 8;
        int blocks = (bytes + block - 1) / block;
        byte[] left = java.util.Arrays.copyOf(sigmaDelta(1000, 0.5, samplesPerChannel, true), blocks * block);
        byte[] right = java.util.Arrays.copyOf(silence(bytes), blocks * block);
        ByteBuffer b = ByteBuffer.allocate(28 + 52 + 12 + blocks * block * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("DSD ".getBytes()).putLong(28).putLong(b.capacity()).putLong(0);
        b.put("fmt ".getBytes()).putLong(52).putInt(1).putInt(0).putInt(2).putInt(2).putInt(DSD64).putInt(1)
                .putLong(samplesPerChannel).putInt(block).putInt(0);
        b.put("data".getBytes()).putLong(12 + (long) blocks * block * 2);
        for (int i = 0; i < blocks; i++) {
            b.put(left, i * block, block).put(right, i * block, block);
        }
        return b.array();
    }

    private static byte[] dff(int samplesPerChannel) {
        int bytes = samplesPerChannel / 8;
        byte[] left = sigmaDelta(1000, 0.5, samplesPerChannel, false);
        byte[] right = silence(bytes);
        ByteBuffer prop = ByteBuffer.allocate(4 + 12 + 4 + 12 + 10 + 12 + 4 + 2).order(ByteOrder.BIG_ENDIAN);
        prop.put("SND ".getBytes());
        prop.put("FS  ".getBytes()).putLong(4).putInt(DSD64);
        prop.put("CHNL".getBytes()).putLong(10).putShort((short) 2).put("SLFTSRGT".getBytes());
        prop.put("CMPR".getBytes()).putLong(6).put("DSD ".getBytes()).put((byte) 0).put((byte) 0);
        ByteBuffer b = ByteBuffer.allocate(16 + 12 + prop.capacity() + 12 + bytes * 2).order(ByteOrder.BIG_ENDIAN);
        b.put("FRM8".getBytes()).putLong(b.capacity() - 12).put("DSD ".getBytes());
        b.put("PROP".getBytes()).putLong(prop.capacity()).put(prop.array());
        b.put("DSD ".getBytes()).putLong(bytes * 2L);
        for (int i = 0; i < bytes; i++) b.put(left[i]).put(right[i]);
        return b.array();
    }

    // ─── Fakes ───────────────────────────────────────────────────────────────

    private static final class Result {
        Format format;
        SeekMap seekMap;
        byte[] pcm;
        long firstTimeUs = C.TIME_UNSET;
        int firstPacketSize;
    }

    private static Result extract(byte[] file, boolean sniff) throws IOException {
        return extract(file, sniff, C.TIME_UNSET, file.length);
    }

    private static Result extract(byte[] file, boolean sniff, long seekUs, long inputLength) throws IOException {
        DsdExtractor extractor = new DsdExtractor();
        if (sniff) assertTrue(extractor.sniff(new Input(file)));
        Result result = new Result();
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        TrackOutput track = new TrackOutput() {
            @Override public void format(Format format) { result.format = format; }
            @Override public int sampleData(DataReader input, int length, boolean allowEnd, int part) {
                throw new UnsupportedOperationException();
            }
            @Override public void sampleData(ParsableByteArray data, int length, int part) {
                byte[] b = new byte[length];
                data.readBytes(b, 0, length);
                pcm.write(b, 0, length);
            }
            @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {
                if (result.firstTimeUs == C.TIME_UNSET) {
                    result.firstTimeUs = timeUs;
                    result.firstPacketSize = size;
                }
            }
        };
        extractor.init(new ExtractorOutput() {
            @Override public TrackOutput track(int id, int type) { return track; }
            @Override public void endTracks() {}
            @Override public void seekMap(SeekMap seekMap) { result.seekMap = seekMap; }
        });
        Input input = new Input(file);
        input.length = inputLength;
        PositionHolder holder = new PositionHolder();
        if (seekUs != C.TIME_UNSET) {
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(input, holder));
            SeekPoint point = result.seekMap.getSeekPoints(seekUs).first;
            input.position = input.peek = (int) point.position;
            extractor.seek(point.position, seekUs);
            pcm.reset();
            result.firstTimeUs = C.TIME_UNSET;
        }
        int guard = 0;
        while (extractor.read(input, holder) == Extractor.RESULT_CONTINUE) assertTrue(++guard < 100_000);
        assertNotNull(result.format);
        result.pcm = pcm.toByteArray();
        return result;
    }

    /** An ExtractorInput over a byte array. */
    private static final class Input implements ExtractorInput {
        private final byte[] data;
        private long length;
        private int position;
        private int peek;

        Input(byte[] data) { this.data = data; this.length = data.length; }

        @Override public int read(byte[] target, int offset, int length) {
            if (position >= data.length) return C.RESULT_END_OF_INPUT;
            int n = Math.min(length, data.length - position);
            System.arraycopy(data, position, target, offset, n);
            position += n;
            peek = position;
            return n;
        }

        @Override public boolean readFully(byte[] target, int offset, int length, boolean allowEnd) throws IOException {
            if (position + length > data.length) {
                if (allowEnd && position == data.length) return false;
                throw new EOFException();
            }
            System.arraycopy(data, position, target, offset, length);
            position += length;
            peek = position;
            return true;
        }

        @Override public void readFully(byte[] target, int offset, int length) throws IOException {
            readFully(target, offset, length, false);
        }

        @Override public int skip(int length) {
            int n = Math.min(length, data.length - position);
            position += n;
            peek = position;
            return n;
        }

        @Override public boolean skipFully(int length, boolean allowEnd) throws IOException {
            if (position + length > data.length) {
                if (allowEnd && position == data.length) return false;
                throw new EOFException();
            }
            position += length;
            peek = position;
            return true;
        }

        @Override public void skipFully(int length) throws IOException { skipFully(length, false); }

        @Override public int peek(byte[] target, int offset, int length) {
            int n = Math.min(length, data.length - peek);
            if (n <= 0) return C.RESULT_END_OF_INPUT;
            System.arraycopy(data, peek, target, offset, n);
            peek += n;
            return n;
        }

        @Override public boolean peekFully(byte[] target, int offset, int length, boolean allowEnd) throws IOException {
            if (peek + length > data.length) {
                if (allowEnd) return false;
                throw new EOFException();
            }
            System.arraycopy(data, peek, target, offset, length);
            peek += length;
            return true;
        }

        @Override public void peekFully(byte[] target, int offset, int length) throws IOException {
            peekFully(target, offset, length, false);
        }

        @Override public boolean advancePeekPosition(int length, boolean allowEnd) throws IOException {
            if (peek + length > data.length) {
                if (allowEnd) return false;
                throw new EOFException();
            }
            peek += length;
            return true;
        }

        @Override public void advancePeekPosition(int length) throws IOException { advancePeekPosition(length, false); }
        @Override public void resetPeekPosition() { peek = position; }
        @Override public long getPeekPosition() { return peek; }
        @Override public long getPosition() { return position; }
        @Override public long getLength() { return length; }
        @Override public <E extends Throwable> void setRetryPosition(long p, E e) throws E { throw e; }
    }
}
