package com.tidalgui.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class DsdTagsTest {
    private static final int DSD128 = 5_644_800;
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xff, 0, 1, 2, (byte) 0xd9};

    @Test public void readsDsfHeaderAndTrailingId3() throws Exception {
        byte[] id3 = id3(4);
        long samples = DSD128 * 185L; // 3:05
        int data = 4096 * 2;
        ByteBuffer b = ByteBuffer.allocate(92 + data + id3.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("DSD ".getBytes()).putLong(28).putLong(b.capacity()).putLong(92 + data);
        b.put("fmt ".getBytes()).putLong(52).putInt(1).putInt(0).putInt(2).putInt(2).putInt(DSD128).putInt(1)
                .putLong(samples).putInt(4096).putInt(0);
        b.put("data".getBytes()).putLong(12 + data);
        b.position(92 + data);
        b.put(id3);
        DsdTags tags = DsdTags.parse(source(b.array()), true);
        assertNotNull(tags);
        assertEquals(DSD128, tags.dsdRate);
        assertEquals(2, tags.channels);
        assertEquals(185, tags.durationSeconds());
        assertTags(tags);
        assertArrayEquals(JPEG, tags.cover);
        assertEquals("某作曲家", tags.notes.optString("composer"));

        DsdTags noCover = DsdTags.parse(source(b.array()), false);
        assertNull(noCover.cover);
        assertEquals("夜曲", noCover.title);
    }

    @Test public void readsDffPropertiesAndId3Chunk() throws Exception {
        byte[] id3 = id3(3);
        ByteBuffer prop = ByteBuffer.allocate(4 + 12 + 4 + 12 + 10).order(ByteOrder.BIG_ENDIAN);
        prop.put("SND ".getBytes());
        prop.put("FS  ".getBytes()).putLong(4).putInt(DSD128);
        prop.put("CHNL".getBytes()).putLong(10).putShort((short) 2).put("SLFTSRGT".getBytes());
        int bytes = DSD128 / 8 * 2 * 3; // 3 seconds of stereo
        int id3Pad = id3.length & 1;
        ByteBuffer b = ByteBuffer.allocate(16 + 12 + prop.capacity() + 12 + bytes + 12 + id3.length + id3Pad)
                .order(ByteOrder.BIG_ENDIAN);
        b.put("FRM8".getBytes()).putLong(b.capacity() - 12).put("DSD ".getBytes());
        b.put("PROP".getBytes()).putLong(prop.capacity()).put(prop.array());
        b.put("DSD ".getBytes()).putLong(bytes);
        b.position(b.position() + bytes);
        b.put("ID3 ".getBytes()).putLong(id3.length).put(id3);
        DsdTags tags = DsdTags.parse(source(b.array()), true);
        assertNotNull(tags);
        assertEquals(DSD128, tags.dsdRate);
        assertEquals(3, tags.durationSeconds());
        assertTags(tags);
        assertArrayEquals(JPEG, tags.cover);
    }

    @Test public void untaggedDsfAndOtherFiles() throws Exception {
        ByteBuffer b = ByteBuffer.allocate(92 + 4096).order(ByteOrder.LITTLE_ENDIAN);
        b.put("DSD ".getBytes()).putLong(28).putLong(b.capacity()).putLong(0);
        b.put("fmt ".getBytes()).putLong(52).putInt(1).putInt(0).putInt(2).putInt(1).putInt(2_822_400).putInt(1)
                .putLong(2_822_400L * 2).putInt(4096).putInt(0);
        DsdTags tags = DsdTags.parse(source(b.array()), true);
        assertEquals(2, tags.durationSeconds());
        assertEquals("", tags.title);
        assertNull(DsdTags.parse(source(new byte[200]), true));
        assertEquals(true, DsdTags.isDsdName("primary%3AMusic%2FA%2F01.DSF"));
        assertEquals(false, DsdTags.isDsdName("01.flac"));
    }

    private static void assertTags(DsdTags tags) {
        assertEquals("夜曲", tags.title);
        assertEquals("某歌手", tags.artist);
        assertEquals("某专辑", tags.album);
        assertEquals("群星", tags.albumArtist);
        assertEquals("Jazz", tags.genre);
        assertEquals("2003", tags.year);
        assertEquals("3/12", tags.track);
        assertEquals("1/2", tags.disc);
    }

    /** An ID3v2.3 or 2.4 tag with text frames and a front cover. */
    private static byte[] id3(int version) throws Exception {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        frame(frames, version, "TIT2", text("夜曲"));
        frame(frames, version, "TPE1", text("某歌手"));
        frame(frames, version, "TALB", text("某专辑"));
        frame(frames, version, "TPE2", text("群星"));
        frame(frames, version, "TCON", text("(8)Jazz"));
        frame(frames, version, "TRCK", text("3/12"));
        frame(frames, version, "TPOS", text("1/2"));
        frame(frames, version, version == 4 ? "TDRC" : "TYER", text("2003-05-01"));
        frame(frames, version, "TCOM", text("某作曲家"));
        ByteArrayOutputStream pic = new ByteArrayOutputStream();
        pic.write(0);
        pic.write("image/jpeg".getBytes(StandardCharsets.ISO_8859_1));
        pic.write(0);
        pic.write(3);
        pic.write(0); // empty description
        pic.write(JPEG);
        frame(frames, version, "APIC", pic.toByteArray());
        byte[] body = frames.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'I', 'D', '3', (byte) version, 0, 0});
        out.write(syncsafe(body.length));
        out.write(body);
        return out.toByteArray();
    }

    private static byte[] text(String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[utf8.length + 1];
        out[0] = 3;
        System.arraycopy(utf8, 0, out, 1, utf8.length);
        return out;
    }

    private static void frame(ByteArrayOutputStream out, int version, String id, byte[] body) throws Exception {
        out.write(id.getBytes(StandardCharsets.US_ASCII));
        out.write(version == 4 ? syncsafe(body.length) : ByteBuffer.allocate(4).putInt(body.length).array());
        out.write(new byte[2]);
        out.write(body);
    }

    private static byte[] syncsafe(int n) {
        return new byte[]{(byte) (n >> 21 & 0x7f), (byte) (n >> 14 & 0x7f), (byte) (n >> 7 & 0x7f), (byte) (n & 0x7f)};
    }

    private static DsdTags.Source source(byte[] file) {
        return new DsdTags.Source() {
            @Override public long size() { return file.length; }

            @Override public int read(long position, byte[] target, int offset, int length) {
                int n = (int) Math.max(0, Math.min(length, file.length - position));
                System.arraycopy(file, (int) position, target, offset, n);
                return n;
            }
        };
    }
}
