package com.tidalgui.player;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Song facts of a DSF or DSDIFF (.dff) file, which Android's own media scanner and
 * MediaMetadataRetriever do not read: the DSD rate, channels and length from the header, and the
 * title, artist, album, numbers, year and cover from the ID3v2 tag (at the end of a DSF file, or
 * in an "ID3 " chunk of a DFF file).
 */
final class DsdTags {
    /** Reads bytes at an offset of a file. */
    interface Source {
        long size() throws IOException;

        /** Reads up to {@code length} bytes at {@code position}; fewer only at the end of the file. */
        int read(long position, byte[] target, int offset, int length) throws IOException;
    }

    /** The largest tag read (covers are often 1–3 MB). */
    private static final int MAX_TAG = 16 * 1024 * 1024;

    int dsdRate;
    int channels;
    long sampleCount;
    String title = "";
    String artist = "";
    String album = "";
    String albumArtist = "";
    String genre = "";
    String year = "";
    String track = "";
    String disc = "";
    byte[] cover;
    /** Composer, lyricist, label and other notes, as {@link AudioTags#read} gives them. */
    final JSONObject notes = new JSONObject();

    long durationSeconds() {
        return dsdRate <= 0 ? 0 : Math.round(sampleCount / (double) dsdRate);
    }

    /** True for a file name or URI ending in .dsf or .dff. */
    static boolean isDsdName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".dsf") || lower.endsWith(".dff");
    }

    /** The facts of a DSD document, or null when it is not a DSF/DFF file. */
    static DsdTags read(Context context, Uri uri, boolean withCover) {
        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (descriptor == null) return null;
            try (FileInputStream stream = new FileInputStream(descriptor.getFileDescriptor())) {
                FileChannel channel = stream.getChannel();
                return parse(new Source() {
                    @Override public long size() throws IOException {
                        long statSize = descriptor.getStatSize();
                        return statSize > 0 ? statSize : channel.size();
                    }

                    @Override public int read(long position, byte[] target, int offset, int length) throws IOException {
                        ByteBuffer buffer = ByteBuffer.wrap(target, offset, length);
                        while (buffer.hasRemaining()) {
                            int n = channel.read(buffer, position + buffer.position() - offset);
                            if (n < 0) break;
                        }
                        return buffer.position() - offset;
                    }
                }, withCover);
            }
        } catch (Exception unreadable) {
            return null;
        }
    }

    static DsdTags parse(Source source, boolean withCover) throws IOException {
        byte[] head = new byte[512];
        int got = source.read(0, head, 0, head.length);
        if (got < 92) return null;
        if (is(head, 0, "DSD ")) return parseDsf(source, head, withCover);
        if (is(head, 0, "FRM8") && is(head, 12, "DSD ")) return parseDff(source, withCover);
        return null;
    }

    private static DsdTags parseDsf(Source source, byte[] head, boolean withCover) throws IOException {
        if (!is(head, 28, "fmt ")) return null;
        DsdTags tags = new DsdTags();
        tags.channels = le32(head, 28 + 24);
        tags.dsdRate = le32(head, 28 + 28);
        tags.sampleCount = le64(head, 28 + 36);
        long metadata = le64(head, 20);
        long size = source.size();
        if (metadata >= 92 && metadata + 10 <= size) {
            byte[] header = new byte[10];
            if (source.read(metadata, header, 0, 10) == 10 && is(header, 0, "ID3")) {
                int length = syncsafe(header, 6);
                if (length > 0 && length <= MAX_TAG && metadata + 10 + length <= size + 1024) {
                    byte[] body = new byte[(int) Math.min(length, size - metadata - 10)];
                    int n = source.read(metadata + 10, body, 0, body.length);
                    tags.readId3(header, n == body.length ? body : java.util.Arrays.copyOf(body, Math.max(0, n)), withCover);
                }
            }
        }
        return tags;
    }

    /** DSDIFF: big-endian chunks; FS and CHNL inside PROP, the length from the DSD chunk. */
    private static DsdTags parseDff(Source source, boolean withCover) throws IOException {
        DsdTags tags = new DsdTags();
        long size = source.size();
        long at = 16;
        byte[] chunk = new byte[12];
        int bytesPerFrame = 0;
        long dataBytes = 0;
        while (at + 12 <= size) {
            if (source.read(at, chunk, 0, 12) < 12) break;
            String id = new String(chunk, 0, 4, StandardCharsets.US_ASCII);
            long length = be64(chunk, 4);
            if (length < 0) break;
            long body = at + 12;
            if ("PROP".equals(id) && length <= 1 << 20) {
                byte[] prop = new byte[(int) length];
                source.read(body, prop, 0, prop.length);
                int p = 4; // "SND "
                while (p + 12 <= prop.length) {
                    String sub = new String(prop, p, 4, StandardCharsets.US_ASCII);
                    long subLength = be64(prop, p + 4);
                    if (subLength < 0 || p + 12 + subLength > prop.length) break;
                    if ("FS  ".equals(sub) && subLength >= 4) tags.dsdRate = be32(prop, p + 12);
                    if ("CHNL".equals(sub) && subLength >= 2) tags.channels = ((prop[p + 12] & 0xff) << 8) | (prop[p + 13] & 0xff);
                    p += 12 + (int) subLength + (int) (subLength & 1);
                }
                bytesPerFrame = tags.channels;
            } else if ("DSD ".equals(id)) {
                dataBytes = length;
            } else if (("ID3 ".equals(id) || "id3 ".equals(id)) && length >= 10 && length <= MAX_TAG) {
                byte[] tag = new byte[(int) length];
                if (source.read(body, tag, 0, tag.length) == tag.length && is(tag, 0, "ID3")) {
                    byte[] header = java.util.Arrays.copyOf(tag, 10);
                    tags.readId3(header, java.util.Arrays.copyOfRange(tag, 10, tag.length), withCover);
                }
            }
            at = body + length + (length & 1);
        }
        if (bytesPerFrame > 0) tags.sampleCount = dataBytes / bytesPerFrame * 8;
        return tags.dsdRate > 0 ? tags : null;
    }

    /** ID3v2.2–2.4 text frames and the front cover. */
    private void readId3(byte[] header, byte[] tag, boolean withCover) {
        int version = header[3] & 0xff;
        if ((header[5] & 0x80) != 0) tag = unsynchronise(tag);
        int bodyStart = 0;
        if (version >= 3 && (header[5] & 0x40) != 0 && tag.length >= 4) { // extended header
            bodyStart = version == 4 ? syncsafe(tag, 0) : be32(tag, 0) + 4;
            if (bodyStart < 0 || bodyStart > tag.length) bodyStart = 0;
        }
        int position = bodyStart;
        int idLength = version == 2 ? 3 : 4;
        int frameHeader = version == 2 ? 6 : 10;
        while (position + frameHeader <= tag.length) {
            if (tag[position] == 0) break;
            String id = new String(tag, position, idLength, StandardCharsets.US_ASCII);
            int size = version == 2 ? ((tag[position + 3] & 0xff) << 16) | ((tag[position + 4] & 0xff) << 8) | (tag[position + 5] & 0xff)
                    : version == 4 ? syncsafe(tag, position + 4) : be32(tag, position + 4);
            if (size <= 0 || position + frameHeader + size > tag.length) break;
            int start = position + frameHeader;
            position = start + size;
            switch (id) {
                case "TIT2": case "TT2": title = text(tag, start, size); break;
                case "TPE1": case "TP1": artist = text(tag, start, size); break;
                case "TALB": case "TAL": album = text(tag, start, size); break;
                case "TPE2": case "TP2": albumArtist = text(tag, start, size); break;
                case "TCON": case "TCO": genre = cleanGenre(text(tag, start, size)); break;
                case "TRCK": case "TRK": track = text(tag, start, size); break;
                case "TPOS": case "TPA": disc = text(tag, start, size); break;
                case "TYER": case "TYE": case "TDRC":
                    String date = text(tag, start, size);
                    if (year.isEmpty() && date.matches("[0-9]{4}.*")) year = date.substring(0, 4);
                    break;
                case "APIC": case "PIC":
                    if (withCover) picture(tag, start, size, version == 2);
                    break;
                default: break;
            }
        }
        // Composer, lyricist, label, comments, ReplayGain and the like, read the same way as for MP3 files.
        if (version >= 3 && bodyStart < tag.length) {
            int bodyLen = tag.length - bodyStart;
            byte[] whole = new byte[10 + bodyLen];
            System.arraycopy(header, 0, whole, 0, 10);
            whole[5] = 0; // already unsynchronised, extended header stripped
            whole[6] = (byte) ((bodyLen >>> 21) & 0x7f);
            whole[7] = (byte) ((bodyLen >>> 14) & 0x7f);
            whole[8] = (byte) ((bodyLen >>> 7) & 0x7f);
            whole[9] = (byte) (bodyLen & 0x7f);
            System.arraycopy(tag, bodyStart, whole, 10, bodyLen);
            JSONObject read = AudioTags.read(new java.io.ByteArrayInputStream(whole));
            java.util.Iterator<String> keys = read.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try { notes.put(key, read.get(key)); } catch (org.json.JSONException ignored) { }
            }
        }
    }

    private void picture(byte[] tag, int start, int size, boolean v22) {
        int end = start + size;
        int encoding = tag[start] & 0xff;
        int p = start + 1;
        if (v22) p += 3;
        else {
            while (p < end && tag[p] != 0) p++; // MIME type
            p++;
        }
        if (p >= end) return;
        int type = tag[p++] & 0xff;
        // Description, terminated by one or two zero bytes.
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end && !(tag[p] == 0 && tag[p + 1] == 0)) p += 2;
            p += 2;
        } else {
            while (p < end && tag[p] != 0) p++;
            p++;
        }
        if (p >= end) return;
        if (cover != null && type != 3) return; // keep the front cover over other pictures
        cover = java.util.Arrays.copyOfRange(tag, p, end);
    }

    private static String text(byte[] tag, int start, int size) {
        byte[] body = java.util.Arrays.copyOfRange(tag, start, start + size);
        if (body.length == 0) return "";
        int encoding = body[0] & 0xff;
        java.nio.charset.Charset charset = encoding == 1 ? StandardCharsets.UTF_16
                : encoding == 2 ? StandardCharsets.UTF_16BE
                : encoding == 3 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
        String value = new String(body, 1, body.length - 1, charset);
        int zero = value.indexOf('\u0000');
        // ID3v2.4 separates several values with a zero; show them joined.
        return (zero < 0 ? value : value.replaceAll("\u0000+$", "").replace("\u0000", "/")).trim();
    }

    /** "(17)Rock" and "(17)" as written by old taggers. */
    private static String cleanGenre(String genre) {
        String value = genre.replaceFirst("^\\(\\d+\\)", "").trim();
        return value.isEmpty() ? genre.replaceAll("[()]", "") : value;
    }

    private static byte[] unsynchronise(byte[] tag) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(tag.length);
        for (int i = 0; i < tag.length; i++) {
            out.write(tag[i]);
            if ((tag[i] & 0xff) == 0xff && i + 1 < tag.length && tag[i + 1] == 0) i++;
        }
        return out.toByteArray();
    }

    private static boolean is(byte[] data, int at, String tag) {
        if (at + tag.length() > data.length) return false;
        for (int i = 0; i < tag.length(); i++) if (data[at + i] != tag.charAt(i)) return false;
        return true;
    }

    private static int syncsafe(byte[] b, int at) {
        return ((b[at] & 0x7f) << 21) | ((b[at + 1] & 0x7f) << 14) | ((b[at + 2] & 0x7f) << 7) | (b[at + 3] & 0x7f);
    }

    private static int le32(byte[] b, int at) {
        return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8 | (b[at + 2] & 0xff) << 16 | (b[at + 3] & 0xff) << 24;
    }

    private static long le64(byte[] b, int at) {
        return (le32(b, at) & 0xffffffffL) | (long) le32(b, at + 4) << 32;
    }

    private static int be32(byte[] b, int at) {
        return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | (b[at + 3] & 0xff);
    }

    private static long be64(byte[] b, int at) {
        return (long) be32(b, at) << 32 | (be32(b, at + 4) & 0xffffffffL);
    }
}
