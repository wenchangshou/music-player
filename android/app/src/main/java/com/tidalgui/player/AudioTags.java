package com.tidalgui.player;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Tags for downloaded songs, so players and the system media library know the title, artist,
 * album, track and disc numbers, year and cover. TIDAL and NetEase serve their audio untagged.
 *
 * Tags are written while the file is saved: {@link #wrap} returns a stream that replaces the
 * tag section of the FLAC (Vorbis comment + picture) or MP3 (ID3v2.3) passing through it.
 */
final class AudioTags {
    final String title;
    final String artist;
    final String album;
    final String albumArtist;
    final String date;
    final int track;
    final int totalTracks;
    final int disc;
    final int totalDiscs;
    /** Front cover as a 1000×1000 JPEG, or null. */
    final byte[] cover;
    final String description;
    final String label;
    final String copyright;
    final String upc;
    final String composer;
    final String lyricist;
    final String producer;
    final String work;
    final String part;
    final String conductor;
    final String ensemble;
    final String discSubtitle;

    AudioTags(DownloadTasks.Job job, byte[] cover) {
        title = job.title;
        artist = job.artist;
        album = job.albumTitle;
        albumArtist = job.albumArtist;
        date = job.date;
        track = job.number;
        totalTracks = job.totalTracks;
        disc = job.disc;
        totalDiscs = job.volumes;
        this.cover = cover;
        description = job.description;
        label = job.label;
        copyright = job.copyright;
        upc = job.upc;
        composer = job.composer;
        lyricist = job.lyricist;
        producer = job.producer;
        work = job.work;
        part = job.part;
        conductor = job.conductor;
        ensemble = job.ensemble;
        discSubtitle = job.discSubtitle;
    }

    /** A stream that writes {@code target} with these tags; other formats pass through untouched. */
    OutputStream wrap(OutputStream target, String extension) {
        if ("flac".equals(extension)) return new Rewriter(target, true);
        if ("mp3".equals(extension)) return new Rewriter(target, false);
        return target;
    }

    // ───────────── FLAC: Vorbis comment and picture blocks ─────────────

    private byte[] flacBlocks() throws IOException {
        ByteArrayOutputStream comment = new ByteArrayOutputStream();
        byte[] vendor = "听音室".getBytes(StandardCharsets.UTF_8);
        littleEndian(comment, vendor.length);
        comment.write(vendor);
        java.util.List<byte[]> fields = new java.util.ArrayList<>();
        field(fields, "TITLE", title);
        field(fields, "ARTIST", artist);
        field(fields, "ALBUM", album);
        field(fields, "ALBUMARTIST", albumArtist);
        field(fields, "DATE", date);
        if (track > 0) field(fields, "TRACKNUMBER", Integer.toString(track));
        if (totalTracks > 0) {
            field(fields, "TOTALTRACKS", Integer.toString(totalTracks));
            field(fields, "TRACKTOTAL", Integer.toString(totalTracks));
        }
        if (disc > 0) field(fields, "DISCNUMBER", Integer.toString(disc));
        if (totalDiscs > 0) {
            field(fields, "TOTALDISCS", Integer.toString(totalDiscs));
            field(fields, "DISCTOTAL", Integer.toString(totalDiscs));
        }
        field(fields, "DESCRIPTION", description);
        field(fields, "COPYRIGHT", copyright);
        field(fields, "LABEL", label);
        field(fields, "ORGANIZATION", label);
        field(fields, "UPC", upc);
        field(fields, "COMPOSER", composer);
        field(fields, "LYRICIST", lyricist);
        field(fields, "PRODUCER", producer);
        field(fields, "WORK", work);
        field(fields, "PART", part);
        field(fields, "MOVEMENTNAME", part);
        field(fields, "CONDUCTOR", conductor);
        field(fields, "ENSEMBLE", ensemble);
        field(fields, "DISCSUBTITLE", discSubtitle);
        littleEndian(comment, fields.size());
        for (byte[] entry : fields) {
            littleEndian(comment, entry.length);
            comment.write(entry);
        }
        ByteArrayOutputStream blocks = new ByteArrayOutputStream();
        block(blocks, 4, comment.toByteArray(), false);
        if (cover != null) {
            ByteArrayOutputStream picture = new ByteArrayOutputStream();
            byte[] mime = "image/jpeg".getBytes(StandardCharsets.US_ASCII);
            bigEndian(picture, 3); // front cover
            bigEndian(picture, mime.length);
            picture.write(mime);
            bigEndian(picture, 0); // no description
            bigEndian(picture, 1000);
            bigEndian(picture, 1000);
            bigEndian(picture, 24);
            bigEndian(picture, 0);
            bigEndian(picture, cover.length);
            picture.write(cover);
            block(blocks, 6, picture.toByteArray(), false);
        }
        block(blocks, 1, new byte[1024], true); // padding, so tag edits need no rewrite
        return blocks.toByteArray();
    }

    private static void field(java.util.List<byte[]> fields, String key, String value) {
        if (value != null && !value.trim().isEmpty()) fields.add((key + "=" + value.trim()).getBytes(StandardCharsets.UTF_8));
    }

    private static void block(ByteArrayOutputStream out, int type, byte[] body, boolean last) throws IOException {
        if (body.length >= 1 << 24) throw new IOException("标签数据过大");
        out.write((last ? 0x80 : 0) | type);
        out.write(body.length >>> 16);
        out.write(body.length >>> 8);
        out.write(body.length);
        out.write(body);
    }

    // ───────────── MP3: ID3v2.3 ─────────────

    private byte[] id3() throws IOException {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        text(frames, "TIT2", title);
        text(frames, "TPE1", artist);
        text(frames, "TALB", album);
        text(frames, "TPE2", albumArtist);
        if (track > 0) text(frames, "TRCK", track + (totalTracks > 0 ? "/" + totalTracks : ""));
        if (disc > 0) text(frames, "TPOS", disc + (totalDiscs > 0 ? "/" + totalDiscs : ""));
        if (date != null && date.length() >= 4) text(frames, "TYER", date.substring(0, 4));
        text(frames, "TCOM", composer);
        text(frames, "TEXT", lyricist);
        text(frames, "TPE3", conductor);
        text(frames, "TIT1", work);
        text(frames, "TSST", discSubtitle);
        text(frames, "TCOP", copyright);
        text(frames, "TPUB", label);
        comment(frames, description);
        named(frames, "UPC", upc);
        named(frames, "PRODUCER", producer);
        named(frames, "WORK", work);
        named(frames, "PART", part);
        named(frames, "ENSEMBLE", ensemble);
        if (cover != null) {
            ByteArrayOutputStream picture = new ByteArrayOutputStream();
            picture.write(0);
            picture.write("image/jpeg".getBytes(StandardCharsets.US_ASCII));
            picture.write(0);
            picture.write(3); // front cover
            picture.write(0); // empty description
            picture.write(cover);
            frame(frames, "APIC", picture.toByteArray());
        }
        frames.write(new byte[1024]); // padding
        int size = frames.size();
        ByteArrayOutputStream tag = new ByteArrayOutputStream();
        tag.write(new byte[]{'I', 'D', '3', 3, 0, 0});
        tag.write((size >>> 21) & 0x7f);
        tag.write((size >>> 14) & 0x7f);
        tag.write((size >>> 7) & 0x7f);
        tag.write(size & 0x7f);
        tag.write(frames.toByteArray());
        return tag.toByteArray();
    }

    private static void comment(ByteArrayOutputStream frames, String value) throws IOException {
        if (value == null || value.trim().isEmpty()) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(1);
        body.write("eng".getBytes(StandardCharsets.US_ASCII));
        body.write(0);
        body.write(0);
        body.write(0xff);
        body.write(0xfe);
        body.write(value.trim().getBytes(StandardCharsets.UTF_16LE));
        frame(frames, "COMM", body.toByteArray());
    }

    private static void named(ByteArrayOutputStream frames, String name, String value) throws IOException {
        if (value == null || value.trim().isEmpty()) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(1);
        body.write(0xff);
        body.write(0xfe);
        body.write(name.getBytes(StandardCharsets.UTF_16LE));
        body.write(0);
        body.write(0);
        body.write(0xff);
        body.write(0xfe);
        body.write(value.trim().getBytes(StandardCharsets.UTF_16LE));
        frame(frames, "TXXX", body.toByteArray());
    }

    private static void text(ByteArrayOutputStream frames, String id, String value) throws IOException {
        if (value == null || value.trim().isEmpty()) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(1); // UTF-16 with byte order mark, for Chinese titles
        body.write(0xff);
        body.write(0xfe);
        body.write(value.trim().getBytes(StandardCharsets.UTF_16LE));
        frame(frames, id, body.toByteArray());
    }

    private static void frame(ByteArrayOutputStream frames, String id, byte[] body) throws IOException {
        frames.write(id.getBytes(StandardCharsets.US_ASCII));
        bigEndian(frames, body.length);
        frames.write(0);
        frames.write(0);
        frames.write(body);
    }

    private static void littleEndian(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }

    private static void bigEndian(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    /**
     * Holds back the start of the file until its tag section has passed, drops the old tags and
     * writes ours in their place; the audio then streams straight through.
     */
    private final class Rewriter extends OutputStream {
        private static final int LIMIT = 32 * 1024 * 1024;
        private final OutputStream out;
        private final boolean flac;
        private ByteArrayOutputStream head = new ByteArrayOutputStream();

        Rewriter(OutputStream out, boolean flac) {
            this.out = out;
            this.flac = flac;
        }

        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            if (head == null) {
                out.write(data, offset, length);
                return;
            }
            head.write(data, offset, length);
            if (head.size() > LIMIT) throw new IOException("音频文件头过大");
            byte[] start = head.toByteArray();
            int end = flac ? flacEnd(start) : id3End(start);
            if (end == NEED_MORE) return;
            head = null;
            if (end == NOT_TAGGABLE) {
                out.write(start);
                return;
            }
            if (flac) {
                out.write(new byte[]{'f', 'L', 'a', 'C'});
                out.write(keptFlacBlocks(start, end));
                out.write(flacBlocks());
            } else {
                out.write(id3());
            }
            out.write(start, end, start.length - end);
        }

        @Override public void flush() throws IOException {
            if (head == null) out.flush();
        }

        @Override public void close() throws IOException {
            if (head != null) {
                out.write(head.toByteArray());
                head = null;
            }
            out.close();
        }
    }

    private static final int NEED_MORE = -1;
    private static final int NOT_TAGGABLE = -2;

    /** End of the FLAC metadata blocks, once all of them have arrived. */
    private static int flacEnd(byte[] data) {
        if (data.length < 4) return NEED_MORE;
        if (data[0] != 'f' || data[1] != 'L' || data[2] != 'a' || data[3] != 'C') return NOT_TAGGABLE;
        int position = 4;
        while (true) {
            if (data.length < position + 4) return NEED_MORE;
            int flags = data[position] & 0xff;
            int length = ((data[position + 1] & 0xff) << 16) | ((data[position + 2] & 0xff) << 8) | (data[position + 3] & 0xff);
            if (data.length < position + 4 + length) return NEED_MORE;
            position += 4 + length;
            if ((flags & 0x80) != 0) return position;
        }
    }

    /** STREAMINFO, seek table, application and cue sheet blocks; old tags, pictures and padding go. */
    private static byte[] keptFlacBlocks(byte[] data, int end) {
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        int position = 4;
        while (position < end) {
            int type = data[position] & 0x7f;
            int length = ((data[position + 1] & 0xff) << 16) | ((data[position + 2] & 0xff) << 8) | (data[position + 3] & 0xff);
            if (type == 0 || type == 2 || type == 3 || type == 5) {
                kept.write(type); // not last: our blocks follow
                kept.write(data, position + 1, 3 + length);
            }
            position += 4 + length;
        }
        return kept.toByteArray();
    }

    /** End of an existing ID3v2 tag (0 when the file has none), once it has arrived. */
    private static int id3End(byte[] data) {
        if (data.length < 10) return NEED_MORE;
        if (data[0] != 'I' || data[1] != 'D' || data[2] != '3') return 0;
        int size = ((data[6] & 0x7f) << 21) | ((data[7] & 0x7f) << 14) | ((data[8] & 0x7f) << 7) | (data[9] & 0x7f);
        int end = 10 + size + ((data[5] & 0x10) != 0 ? 10 : 0);
        return data.length < end ? NEED_MORE : end;
    }

    /**
     * Whether a saved song already carries an album tag and an embedded cover, read from the start
     * of the file. Unknown formats count as tagged, so they are never downloaded again for this.
     */
    static boolean complete(InputStream input) throws IOException {
        byte[] start = readUpTo(input, 4);
        if (start.length < 4) return false;
        if (start[0] == 'f' && start[1] == 'L' && start[2] == 'a' && start[3] == 'C') {
            boolean album = false;
            boolean picture = false;
            while (true) {
                byte[] header = readUpTo(input, 4);
                if (header.length < 4) return false;
                int type = header[0] & 0x7f;
                int length = ((header[1] & 0xff) << 16) | ((header[2] & 0xff) << 8) | (header[3] & 0xff);
                if (type == 4) {
                    String comments = new String(readUpTo(input, length), StandardCharsets.UTF_8).toUpperCase(java.util.Locale.ROOT);
                    album = comments.contains("ALBUM=");
                } else {
                    if (type == 6) picture = true;
                    skip(input, length);
                }
                if ((header[0] & 0x80) != 0) return album && picture;
            }
        }
        if (start[0] == 'I' && start[1] == 'D' && start[2] == '3') {
            byte[] rest = readUpTo(input, 6);
            if (rest.length < 6) return false;
            int size = ((rest[2] & 0x7f) << 21) | ((rest[3] & 0x7f) << 14) | ((rest[4] & 0x7f) << 7) | (rest[5] & 0x7f);
            String frames = new String(readUpTo(input, Math.min(size, LIMIT_READ)), StandardCharsets.ISO_8859_1);
            return frames.contains("TALB") && frames.contains("APIC");
        }
        // An MP3 without an ID3 tag starts with a frame sync; other formats are left alone.
        return !((start[0] & 0xff) == 0xff && (start[1] & 0xe0) == 0xe0);
    }

    private static final int LIMIT_READ = 32 * 1024 * 1024;

    private static byte[] readUpTo(InputStream input, int count) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (out.size() < count) {
            int read = input.read(buffer, 0, Math.min(buffer.length, count - out.size()));
            if (read < 0) break;
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void skip(InputStream input, long count) throws IOException {
        while (count > 0) {
            long skipped = input.skip(count);
            if (skipped <= 0) {
                if (input.read() < 0) return;
                skipped = 1;
            }
            count -= skipped;
        }
    }

    /** Catalogue text with tags and line breaks kept, and HTML removed. */
    static String plain(String html) {
        if (html == null) return "";
        return html.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</p>", "\n")
                .replaceAll("<[^>]+>", "")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replaceAll("[\\t\\x0B\\f ]*\\n[\\t\\x0B\\f ]*", "\n")
                .replaceAll("\\n{3,}", "\n\n").trim();
    }

    static String clip(String text, int max) {
        if (text == null) return "";
        String value = text.trim();
        return value.length() <= max ? value : value.substring(0, max).trim();
    }

    /**
     * Description, label, copyright, UPC and personnel written by this class.
     * Empty when the file has none, or when the header cannot be read.
     */
    static JSONObject read(InputStream input) {
        JSONObject notes = new JSONObject();
        try {
            byte[] start = readUpTo(input, 4);
            if (start.length < 4) return notes;
            if (start[0] == 'f' && start[1] == 'L' && start[2] == 'a' && start[3] == 'C') {
                while (true) {
                    byte[] header = readUpTo(input, 4);
                    if (header.length < 4) return notes;
                    int type = header[0] & 0x7f;
                    int length = ((header[1] & 0xff) << 16) | ((header[2] & 0xff) << 8) | (header[3] & 0xff);
                    if (type == 0 && length == 34) {
                        byte[] info = readUpTo(input, length);
                        if (info.length != length) return notes;
                        int rate = (info[10] & 0xff) << 12 | (info[11] & 0xff) << 4 | (info[12] & 0xf0) >> 4;
                        int depth = (((info[12] & 1) << 4) | (info[13] & 0xf0) >> 4) + 1;
                        if (rate > 0 && depth >= 4) {
                            notes.put("codec", "audio/flac").put("sampleRate", rate).put("bitDepth", depth);
                        }
                    } else if (type == 4) parseVorbis(readUpTo(input, length), notes);
                    else skip(input, length);
                    if ((header[0] & 0x80) != 0) return notes;
                }
            }
            if (start[0] == 'I' && start[1] == 'D' && start[2] == '3') {
                byte[] rest = readUpTo(input, 6);
                if (rest.length < 6) return notes;
                int size = ((rest[2] & 0x7f) << 21) | ((rest[3] & 0x7f) << 14) | ((rest[4] & 0x7f) << 7) | (rest[5] & 0x7f);
                parseId3(readUpTo(input, Math.min(size, 2 * 1024 * 1024)), (start[3] & 0xff) >= 4, notes);
            }
        } catch (Exception ignored) {}
        return notes;
    }

    private static void parseVorbis(byte[] body, JSONObject notes) {
        if (body.length < 8) return;
        int vendor = little(body, 0);
        int position = 4 + vendor;
        if (vendor < 0 || position + 4 > body.length) return;
        int count = little(body, position);
        position += 4;
        for (int i = 0; i < count && position + 4 <= body.length; i++) {
            int length = little(body, position);
            position += 4;
            if (length < 0 || position + length > body.length) return;
            String entry = new String(body, position, length, StandardCharsets.UTF_8);
            position += length;
            int split = entry.indexOf('=');
            if (split <= 0) continue;
            remember(notes, entry.substring(0, split).trim().toUpperCase(java.util.Locale.ROOT), entry.substring(split + 1));
        }
    }

    private static void parseId3(byte[] tag, boolean syncsafe, JSONObject notes) {
        int position = 0;
        while (position + 10 <= tag.length) {
            if (tag[position] == 0) return;
            String id = new String(tag, position, 4, StandardCharsets.US_ASCII);
            int size = syncsafe
                    ? ((tag[position + 4] & 0x7f) << 21) | ((tag[position + 5] & 0x7f) << 14)
                    | ((tag[position + 6] & 0x7f) << 7) | (tag[position + 7] & 0x7f)
                    : ((tag[position + 4] & 0xff) << 24) | ((tag[position + 5] & 0xff) << 16)
                    | ((tag[position + 6] & 0xff) << 8) | (tag[position + 7] & 0xff);
            if (size < 0 || position + 10 + size > tag.length) return;
            byte[] body = new byte[size];
            System.arraycopy(tag, position + 10, body, 0, size);
            position += 10 + size;
            if ("TCOM".equals(id)) remember(notes, "COMPOSER", textValue(body));
            else if ("TEXT".equals(id)) remember(notes, "LYRICIST", textValue(body));
            else if ("TPE3".equals(id)) remember(notes, "CONDUCTOR", textValue(body));
            else if ("TIT1".equals(id) || "GRP1".equals(id)) remember(notes, "WORK", textValue(body));
            else if ("MVNM".equals(id)) remember(notes, "PART", textValue(body));
            else if ("TSST".equals(id)) remember(notes, "DISCSUBTITLE", textValue(body));
            else if ("TCOP".equals(id)) remember(notes, "COPYRIGHT", textValue(body));
            else if ("TPUB".equals(id)) remember(notes, "LABEL", textValue(body));
            else if ("COMM".equals(id)) remember(notes, "DESCRIPTION", commentValue(body));
            else if ("TXXX".equals(id)) rememberNamed(notes, body);
        }
    }

    private static void rememberNamed(JSONObject notes, byte[] body) {
        if (body.length < 2) return;
        int encoding = body[0] & 0xff;
        int end = terminated(body, 1, encoding);
        String name = decode(encoding, body, 1, end).trim();
        int step = encoding == 1 || encoding == 2 ? 2 : 1;
        String value = decode(encoding, body, Math.min(body.length, end + step), body.length);
        if ("UPC".equalsIgnoreCase(name)) remember(notes, "UPC", value);
        else if ("PRODUCER".equalsIgnoreCase(name)) remember(notes, "PRODUCER", value);
        else if ("WORK".equalsIgnoreCase(name)) remember(notes, "WORK", value);
        else if ("PART".equalsIgnoreCase(name) || "MOVEMENTNAME".equalsIgnoreCase(name) || "MOVEMENT".equalsIgnoreCase(name)) {
            remember(notes, "PART", value);
        } else if ("CONDUCTOR".equalsIgnoreCase(name)) remember(notes, "CONDUCTOR", value);
        else if ("ENSEMBLE".equalsIgnoreCase(name) || "ORCHESTRA".equalsIgnoreCase(name)) remember(notes, "ENSEMBLE", value);
        else if ("DISCSUBTITLE".equalsIgnoreCase(name)) remember(notes, "DISCSUBTITLE", value);
        else if ("REPLAYGAIN_TRACK_GAIN".equalsIgnoreCase(name)) remember(notes, "REPLAYGAIN_TRACK_GAIN", value);
        else if ("REPLAYGAIN_ALBUM_GAIN".equalsIgnoreCase(name)) remember(notes, "REPLAYGAIN_ALBUM_GAIN", value);
        else if ("REPLAYGAIN_TRACK_PEAK".equalsIgnoreCase(name)) remember(notes, "REPLAYGAIN_TRACK_PEAK", value);
        else if ("REPLAYGAIN_ALBUM_PEAK".equalsIgnoreCase(name)) remember(notes, "REPLAYGAIN_ALBUM_PEAK", value);
        else if ("R128_TRACK_GAIN".equalsIgnoreCase(name)) remember(notes, "R128_TRACK_GAIN", value);
        else if ("R128_ALBUM_GAIN".equalsIgnoreCase(name)) remember(notes, "R128_ALBUM_GAIN", value);
    }

    /** Parses ReplayGain dB values such as "-6.42 dB", "+1.2 dB", or "-4.5". Returns NaN if invalid. */
    static double parseReplayGainDb(String raw) {
        if (raw == null) return Double.NaN;
        String clean = raw.trim().replaceAll("(?i)\\s*db\\s*$", "").trim();
        if (clean.isEmpty()) return Double.NaN;
        try {
            double v = Double.parseDouble(clean);
            return (Double.isFinite(v) && v >= -36.0 && v <= 36.0) ? v : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    /** Parses EBU R128 Q7.8 integer gain tag (-23 LUFS ref) into ReplayGain dB (-18 LUFS ref). */
    static double parseR128GainDb(String raw) {
        if (raw == null) return Double.NaN;
        try {
            double q78 = Double.parseDouble(raw.trim());
            if (!Double.isFinite(q78)) return Double.NaN;
            double db = (q78 / 256.0) + 5.0;
            return (db >= -36.0 && db <= 36.0) ? Math.round(db * 100.0) / 100.0 : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    static double parseReplayGainPeak(String raw) {
        if (raw == null) return Double.NaN;
        try {
            double v = Double.parseDouble(raw.trim());
            return (Double.isFinite(v) && v > 0.0 && v <= 4.0) ? v : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    private static void remember(JSONObject notes, String key, String value) {
        if (value == null) return;
        value = value.trim();
        if (value.isEmpty()) return;
        try {
            if ("REPLAYGAIN_TRACK_GAIN".equals(key)) {
                double db = parseReplayGainDb(value);
                if (!Double.isNaN(db)) notes.put("rgTrackGain", db);
                return;
            }
            if ("REPLAYGAIN_ALBUM_GAIN".equals(key)) {
                double db = parseReplayGainDb(value);
                if (!Double.isNaN(db)) notes.put("rgAlbumGain", db);
                return;
            }
            if ("REPLAYGAIN_TRACK_PEAK".equals(key)) {
                double pk = parseReplayGainPeak(value);
                if (!Double.isNaN(pk)) notes.put("rgTrackPeak", pk);
                return;
            }
            if ("REPLAYGAIN_ALBUM_PEAK".equals(key)) {
                double pk = parseReplayGainPeak(value);
                if (!Double.isNaN(pk)) notes.put("rgAlbumPeak", pk);
                return;
            }
            if ("R128_TRACK_GAIN".equals(key) && !notes.has("rgTrackGain")) {
                double db = parseR128GainDb(value);
                if (!Double.isNaN(db)) notes.put("rgTrackGain", db);
                return;
            }
            if ("R128_ALBUM_GAIN".equals(key) && !notes.has("rgAlbumGain")) {
                double db = parseR128GainDb(value);
                if (!Double.isNaN(db)) notes.put("rgAlbumGain", db);
                return;
            }
        } catch (org.json.JSONException ignored) {}
        String stored = key.equals("DESCRIPTION") ? "description"
                : key.equals("COPYRIGHT") ? "copyright"
                : key.equals("LABEL") || key.equals("ORGANIZATION") ? "label"
                : key.equals("UPC") ? "upc"
                : key.equals("COMPOSER") ? "composer"
                : key.equals("LYRICIST") ? "lyricist"
                : key.equals("PRODUCER") ? "producer"
                : key.equals("WORK") || key.equals("CONTENTGROUP") ? "work"
                : key.equals("PART") || key.equals("MOVEMENTNAME") || key.equals("MOVEMENT") ? "part"
                : key.equals("CONDUCTOR") ? "conductor"
                : key.equals("ENSEMBLE") || key.equals("ORCHESTRA") ? "ensemble"
                : key.equals("DISCSUBTITLE") || key.equals("SETSUBTITLE") ? "disc_subtitle" : "";
        if (stored.isEmpty()) return;
        try {
            String have = notes.optString(stored);
            if (!have.isEmpty() && ("description".equals(stored) || "label".equals(stored)
                    || "work".equals(stored) || "part".equals(stored) || "disc_subtitle".equals(stored)
                    || have.equals(value))) return;
            notes.put(stored, have.isEmpty() ? value : have + "、" + value);
        } catch (org.json.JSONException ignored) {}
    }

    private static String textValue(byte[] body) {
        return body.length == 0 ? "" : decode(body[0] & 0xff, body, 1, body.length);
    }

    private static String commentValue(byte[] body) {
        if (body.length < 5) return "";
        int encoding = body[0] & 0xff;
        int end = terminated(body, 4, encoding);
        int step = encoding == 1 || encoding == 2 ? 2 : 1;
        return decode(encoding, body, Math.min(body.length, end + step), body.length);
    }

    private static int terminated(byte[] data, int offset, int encoding) {
        if (encoding == 1 || encoding == 2) {
            for (int i = offset; i + 1 < data.length; i += 2) {
                if (data[i] == 0 && data[i + 1] == 0) return i;
            }
        } else {
            for (int i = offset; i < data.length; i++) if (data[i] == 0) return i;
        }
        return data.length;
    }

    private static String decode(int encoding, byte[] data, int start, int end) {
        if (start < 0 || start >= end || end > data.length) return "";
        if (end - start >= 2 && (data[start] & 0xff) == 0xff && (data[start + 1] & 0xff) == 0xfe) {
            start += 2;
            encoding = 1;
        } else if (encoding == 1 && end - start >= 2 && (data[start] & 0xff) == 0xfe && (data[start + 1] & 0xff) == 0xff) {
            return new String(data, start + 2, end - start - 2, StandardCharsets.UTF_16BE).replace("\u0000", "").trim();
        }
        java.nio.charset.Charset charset = encoding == 1 ? StandardCharsets.UTF_16LE
                : encoding == 2 ? StandardCharsets.UTF_16BE
                : encoding == 3 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
        return new String(data, start, end - start, charset).replace("\u0000", "").trim();
    }

    private static int little(byte[] data, int offset) {
        if (offset < 0 || offset + 4 > data.length) return -1;
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }
}
