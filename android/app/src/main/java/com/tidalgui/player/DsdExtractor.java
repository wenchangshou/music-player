package com.tidalgui.player;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;

import java.io.IOException;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * Plays DSD files (Sony DSF and Philips DSDIFF / .dff, uncompressed) on the phone: reads the
 * 1-bit stream, from a local file or straight from the cloud drive's link, and hands the player
 * 24-bit PCM at 176.4 kHz made by {@link DsdDecimator}. Seeks restore the filter history
 * from the preceding DSD bytes before delivering the requested PCM frame.
 */
@UnstableApi
final class DsdExtractor implements Extractor {

    /** The usual extractors with this one first, for every kind of media source of the player. */
    static final ExtractorsFactory FACTORY = new ExtractorsFactory() {
        private final DefaultExtractorsFactory defaults = new DefaultExtractorsFactory();

        @Override public Extractor[] createExtractors() {
            return withDsd(defaults.createExtractors());
        }

        @Override public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
            return withDsd(defaults.createExtractors(uri, responseHeaders));
        }

        private Extractor[] withDsd(Extractor[] others) {
            Extractor[] all = new Extractor[others.length + 1];
            all[0] = new DsdExtractor();
            System.arraycopy(others, 0, all, 1, others.length);
            return all;
        }
    };

    /** Output samples per read: enough to keep the player fed, small enough for the heap. */
    private static final int DFF_CHUNK_FRAMES = 8192;
    private static final int DFF_FIRST_CHUNK_FRAMES = 1024;
    /** Upper bound on the FIR length in DsdDecimator.designFilter, per channel. */
    private static final int FILTER_BITS = 2048;
    /** Soft-clip threshold (-0.3 dBFS) used when optional +6 dB SACD gain is enabled. */
    private static final double SOFT_CLIP_THRESH = 0.9660508789898134;
    private static final double SOFT_CLIP_HEAD = 1.0 - SOFT_CLIP_THRESH;
    /** Linear gain factor for +6.0 dB SACD level compensation (10^(6/20)). */
    private static final double SACD_GAIN_LINEAR = 1.9952623149688795;

    /** Optional +6 dB SACD gain compensation (off by default to preserve bit-accurate 0 dB SACD level). */
    static volatile boolean sacdGainPlus6Db = false;

    static void setSacdGainPlus6Db(android.content.Context context, boolean enabled) {
        sacdGainPlus6Db = enabled;
        if (context != null) {
            context.getApplicationContext().getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("dsd_sacd_gain_6db", enabled).apply();
        }
    }

    static boolean loadSacdGainPlus6Db(android.content.Context context) {
        boolean on = context != null && context.getApplicationContext()
                .getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE)
                .getBoolean("dsd_sacd_gain_6db", false);
        sacdGainPlus6Db = on;
        return on;
    }

    private ExtractorOutput output;
    private TrackOutput track;
    private boolean parsed;

    private boolean dff;
    /** Earliest bit in the highest bit of each byte: always for DFF, rarely for DSF. */
    private boolean msbFirst;
    private int channels;
    private int dsdRate;
    private int ratio;
    private int outRate;
    /** DSF: bytes per channel per block (4096); DFF: channels are interleaved byte by byte. */
    private int blockSize;
    private long dataStart;
    private long dataEnd;
    /** Output frames the file holds (the last DSF block is padded). */
    private long totalFrames;

    private DsdDecimator[] decimators;
    private byte[] in;
    private double[][] pcm;
    private byte[] out;
    private long framesOut;
    private long discardUntilFrame;

    // ─── Extractor ───────────────────────────────────────────────────────────

    @Override public boolean sniff(ExtractorInput input) throws IOException {
        byte[] head = new byte[16];
        if (!input.peekFully(head, 0, 16, true)) return false;
        if (head[0] == 'D' && head[1] == 'S' && head[2] == 'D' && head[3] == ' ') return true;
        return head[0] == 'F' && head[1] == 'R' && head[2] == 'M' && head[3] == '8'
                && head[12] == 'D' && head[13] == 'S' && head[14] == 'D' && head[15] == ' ';
    }

    @Override public void init(ExtractorOutput output) {
        this.output = output;
        track = output.track(0, C.TRACK_TYPE_AUDIO);
        output.endTracks();
    }

    @Override public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        if (!parsed) {
            if (input.getPosition() != 0) {
                seekPosition.position = 0;
                return RESULT_SEEK;
            }
            parseHeader(input);
            parsed = true;
            setUpDecoding();
            track.format(new Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setChannelCount(channels)
                    .setSampleRate(outRate)
                    .setPcmEncoding(C.ENCODING_PCM_24BIT)
                    .setAverageBitrate(outRate * channels * 24)
                    .setMaxInputSize(out.length)
                    .build());
            output.seekMap(new DsdSeekMap());
        }
        // Back at the start (seek to 0): the header is known, go straight to the audio.
        if (input.getPosition() < dataStart) input.skipFully((int) (dataStart - input.getPosition()));
        long position = input.getPosition();
        if (position >= dataEnd || framesOut >= totalFrames) return RESULT_END_OF_INPUT;
        int want = (int) Math.min(in.length, dataEnd - position);
        // Don't wait for a full 8192-frame DFF packet on startup or after a network seek.
        if (dff && framesOut <= discardUntilFrame) {
            want = Math.min(want, DFF_FIRST_CHUNK_FRAMES * channels * (ratio / 8));
        }
        int got = 0;
        while (got < want) {
            int n = input.read(in, got, want - got);
            if (n == C.RESULT_END_OF_INPUT) break;
            got += n;
        }
        // Whole frames of all channels only; a cut-off tail of the file is dropped.
        int unit = dff ? channels * (ratio / 8) : blockSize * channels;
        int usable = got - got % unit;
        if (usable > 0) emit(usable);
        return got < want ? RESULT_END_OF_INPUT : RESULT_CONTINUE;
    }

    @Override public void seek(long position, long timeUs) {
        if (decimators != null) for (DsdDecimator d : decimators) d.reset();
        if (!parsed || position < dataStart) {
            framesOut = 0;
            discardUntilFrame = 0;
            return;
        }
        framesOut = (position - dataStart) / channels / (ratio / 8);
        discardUntilFrame = seekFrame(timeUs);
    }

    @Override public void release() {}

    // ─── Decoding ────────────────────────────────────────────────────────────

    private void setUpDecoding() throws ParserException {
        ratio = DsdDecimator.ratio(dsdRate);
        if (ratio == 0 || channels <= 0 || channels > 8) {
            throw ParserException.createForUnsupportedContainerFeature(
                    "DSD " + dsdRate + " Hz, " + channels + " ch");
        }
        outRate = DsdDecimator.outputRate(dsdRate);
        // A truncated download can be shorter than the declared sample count. Only DSF
        // blocks containing all channels can be decoded, including the final padded block.
        long available = Math.max(0, dataEnd - dataStart) / channels;
        if (!dff) available -= available % blockSize;
        long completeFrames = available / (ratio / 8);
        totalFrames = dff ? completeFrames : Math.max(0, Math.min(totalFrames, completeFrames));
        int bytesPerChannel = dff ? DFF_CHUNK_FRAMES * (ratio / 8) : blockSize;
        in = new byte[bytesPerChannel * channels];
        int frames = bytesPerChannel * 8 / ratio;
        pcm = new double[channels][frames];
        out = new byte[frames * channels * 3];
        decimators = new DsdDecimator[channels];
        for (int c = 0; c < channels; c++) decimators[c] = new DsdDecimator(ratio, !msbFirst);
    }

    private void emit(int length) {
        int frames = 0;
        if (dff) {
            int perChannel = length / channels;
            for (int c = 0; c < channels; c++) frames = decimators[c].process(in, c, perChannel, channels, pcm[c], 0);
        } else {
            // DSF: [block of ch0][block of ch1]… repeated.
            for (int group = 0; group < length; group += blockSize * channels) {
                int n = 0;
                for (int c = 0; c < channels; c++) {
                    n = decimators[c].process(in, group + c * blockSize, blockSize, 1, pcm[c], frames);
                }
                frames += n;
            }
        }
        long left = totalFrames - framesOut;
        if (frames > left) frames = (int) Math.max(0, left);
        int skip = (int) Math.min(frames, Math.max(0, discardUntilFrame - framesOut));
        long firstFrame = framesOut + skip;
        long baseFrame = framesOut;
        framesOut += frames;
        if (skip == frames) return;
        boolean boost = sacdGainPlus6Db;
        int o = 0;
        for (int f = skip; f < frames; f++) {
            long frameIdx = baseFrame + f;
            for (int c = 0; c < channels; c++) {
                double v = pcm[c][f];
                if (boost) {
                    v = softClip(v * SACD_GAIN_LINEAR);
                } else if (v > 1.0 || v < -1.0) {
                    v = softClip(v);
                }
                double dither = tpdfDither(frameIdx, c);
                long q = Math.round(v * 8388608.0 + dither);
                int s = q > 0x7fffff ? 0x7fffff : q < -0x800000 ? -0x800000 : (int) q;
                out[o++] = (byte) s;
                out[o++] = (byte) (s >> 8);
                out[o++] = (byte) (s >> 16);
            }
        }
        long timeUs = Util.sampleCountToDurationUs(firstFrame, outRate);
        track.sampleData(new ParsableByteArray(out, o), o);
        track.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, o, 0, null);
    }

    /** Soft-clip limiter above -0.3 dBFS so hot SACD peaks never hard-clip. */
    static double softClip(double x) {
        double ax = Math.abs(x);
        if (ax <= SOFT_CLIP_THRESH) return x;
        double limited = SOFT_CLIP_THRESH + SOFT_CLIP_HEAD * Math.tanh((ax - SOFT_CLIP_THRESH) / SOFT_CLIP_HEAD);
        return x < 0.0 ? -limited : limited;
    }

    /**
     * Stateless, seek-deterministic TPDF dither in (-1, +1) LSB using SplitMix64 on
     * {@code (frameIndex, channel)} so seeks remain bit-identical to continuous playback.
     */
    static double tpdfDither(long frameIndex, int channel) {
        long z1 = splitMix64((frameIndex << 4) ^ (channel & 0xFL) ^ 0x9E3779B97F4A7C15L);
        long z2 = splitMix64(z1 ^ 0xBF58476D1CE4E5B9L);
        double u1 = ((z1 >>> 11) * 0x1.0p-53);
        double u2 = ((z2 >>> 11) * 0x1.0p-53);
        return u1 - u2;
    }

    private static long splitMix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    // ─── Headers ─────────────────────────────────────────────────────────────

    private void parseHeader(ExtractorInput input) throws IOException {
        byte[] id = new byte[4];
        input.readFully(id, 0, 4);
        if (id[0] == 'D' && id[1] == 'S' && id[2] == 'D' && id[3] == ' ') parseDsf(input);
        else parseDff(input);
    }

    /** Sony DSF: 'DSD ' (28 bytes), 'fmt ' (52), then 'data'. Little-endian. */
    private void parseDsf(ExtractorInput input) throws IOException {
        byte[] b = new byte[24];
        input.readFully(b, 0, 24); // rest of 'DSD ': size, file size, metadata pointer
        long headerSize = le64(b, 0);
        if (headerSize < 28 || headerSize > 16L * 1024 * 1024) {
            throw ParserException.createForMalformedContainer("DSF: invalid header size " + headerSize, null);
        }
        if (headerSize > 28) input.skipFully((int) (headerSize - 28));
        byte[] fmt = new byte[12];
        input.readFully(fmt, 0, 12);
        if (!tag(fmt, 0, "fmt ")) throw ParserException.createForMalformedContainer("DSF: no fmt chunk", null);
        long fmtSize = le64(fmt, 4);
        if (fmtSize < 52 || fmtSize > 16L * 1024 * 1024) {
            throw ParserException.createForMalformedContainer("DSF: invalid fmt chunk size " + fmtSize, null);
        }
        byte[] f = new byte[(int) (fmtSize - 12)];
        input.readFully(f, 0, f.length);
        int formatId = (int) le32(f, 4);
        channels = (int) le32(f, 12);
        dsdRate = (int) le32(f, 16);
        int bitsPerSample = (int) le32(f, 20);
        long sampleCount = le64(f, 24);
        blockSize = (int) le32(f, 32);
        if (formatId != 0) throw ParserException.createForUnsupportedContainerFeature("DSF format " + formatId);
        if (blockSize <= 0 || blockSize > 1 << 16) blockSize = 4096;
        // bitsPerSample 8 means MSB first; nearly all files use 1 (LSB first).
        dff = false;
        msbFirst = bitsPerSample == 8;
        byte[] data = new byte[12];
        input.readFully(data, 0, 12);
        if (!tag(data, 0, "data")) throw ParserException.createForMalformedContainer("DSF: no data chunk", null);
        dataStart = input.getPosition();
        long length = le64(data, 4) - 12;
        dataEnd = dataStart + length;
        long streamLength = input.getLength();
        if (streamLength != C.LENGTH_UNSET && dataEnd > streamLength) dataEnd = streamLength;
        int r = DsdDecimator.ratio(dsdRate);
        totalFrames = r == 0 ? 0 : sampleCount / r;
    }

    /** DSDIFF: 'FRM8' form of type 'DSD ' with 'PROP'/'SND ' properties and a 'DSD ' data chunk. Big-endian. */
    private void parseDff(ExtractorInput input) throws IOException {
        byte[] b = new byte[12];
        input.readFully(b, 0, 12); // size and form type
        dff = true;
        msbFirst = true;
        byte[] head = new byte[12];
        while (true) {
            input.readFully(head, 0, 12);
            long size = be64(head, 4);
            if (size < 0) throw ParserException.createForMalformedContainer("DFF negative chunk size", null);
            if (tag(head, 0, "PROP")) {
                if (size > 16L * 1024 * 1024) throw ParserException.createForMalformedContainer("DFF PROP too large", null);
                byte[] prop = new byte[(int) size];
                input.readFully(prop, 0, prop.length);
                parseDffProperties(prop);
            } else if (tag(head, 0, "DSD ")) {
                dataStart = input.getPosition();
                dataEnd = dataStart + size;
                long streamLength = input.getLength();
                if (streamLength != C.LENGTH_UNSET && dataEnd > streamLength) dataEnd = streamLength;
                return;
            } else if (tag(head, 0, "DST ")) {
                throw ParserException.createForUnsupportedContainerFeature("DST-compressed DSDIFF");
            } else {
                if (size > Integer.MAX_VALUE - 1) throw ParserException.createForMalformedContainer("DFF chunk", null);
                input.skipFully((int) (size + (size & 1)));
            }
            if ((size & 1) == 1 && tag(head, 0, "PROP")) input.skipFully(1);
        }
    }

    private void parseDffProperties(byte[] p) throws ParserException {
        int at = 4; // 'SND '
        while (at + 12 <= p.length) {
            long size = be64(p, at + 4);
            int body = at + 12;
            if (size < 0 || size > p.length - body) {
                throw ParserException.createForMalformedContainer("DFF property chunk overflow", null);
            }
            if (tag(p, at, "FS  ") && body + 4 <= p.length) dsdRate = (int) be32(p, body);
            else if (tag(p, at, "CHNL") && body + 2 <= p.length) channels = ((p[body] & 0xff) << 8) | (p[body + 1] & 0xff);
            else if (tag(p, at, "CMPR") && body + 4 <= p.length && !tag(p, body, "DSD ")) {
                throw ParserException.createForUnsupportedContainerFeature("DST-compressed DSDIFF");
            }
            long next = body + size + (size & 1);
            if (next <= at || next > p.length) break;
            at = (int) next;
        }
    }

    // ─── Seeking ─────────────────────────────────────────────────────────────

    private long seekFrame(long timeUs) {
        if (timeUs <= 0 || totalFrames == 0) return 0;
        // The audio queue may drop a whole PCM packet if its timestamp precedes the request.
        long frame = Util.scaleLargeValue(timeUs, outRate, C.MICROS_PER_SECOND, RoundingMode.CEILING);
        return Math.min(totalFrames - 1, frame);
    }

    private final class DsdSeekMap implements SeekMap {
        @Override public boolean isSeekable() {
            return totalFrames > 0;
        }

        @Override public long getDurationUs() {
            return Util.sampleCountToDurationUs(totalFrames, outRate);
        }

        @Override public SeekPoints getSeekPoints(long timeUs) {
            long frame = seekFrame(timeUs);
            int historyFrames = (FILTER_BITS + ratio - 1) / ratio;
            long byteInChannel = Math.max(0, frame - historyFrames) * (ratio / 8);
            if (!dff) byteInChannel -= byteInChannel % blockSize;
            long position = dataStart + byteInChannel * channels;
            return new SeekPoints(new SeekPoint(Util.sampleCountToDurationUs(frame, outRate), position));
        }
    }

    // ─── Bytes ───────────────────────────────────────────────────────────────

    private static boolean tag(byte[] b, int at, String name) {
        for (int i = 0; i < 4; i++) if (b[at + i] != name.charAt(i)) return false;
        return true;
    }

    private static long le32(byte[] b, int at) {
        return (b[at] & 0xffL) | (b[at + 1] & 0xffL) << 8 | (b[at + 2] & 0xffL) << 16 | (b[at + 3] & 0xffL) << 24;
    }

    private static long le64(byte[] b, int at) {
        return le32(b, at) | le32(b, at + 4) << 32;
    }

    private static long be32(byte[] b, int at) {
        return (b[at] & 0xffL) << 24 | (b[at + 1] & 0xffL) << 16 | (b[at + 2] & 0xffL) << 8 | (b[at + 3] & 0xffL);
    }

    private static long be64(byte[] b, int at) {
        return be32(b, at) << 32 | be32(b, at + 4);
    }
}
