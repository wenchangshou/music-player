package com.tidalgui.player;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checks for app-owned audio copies. Never modify the user's originals or exported files. */
final class OfflineAudio {
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)", Pattern.CASE_INSENSITIVE);

    static long responseSize(int status, String range, long offset, long length) throws IOException {
        if (status == 200) return length;
        Matcher m = RANGE.matcher(range == null ? "" : range.trim());
        if (status == 206 && m.matches()) {
            try {
                long start = Long.parseLong(m.group(1)), end = Long.parseLong(m.group(2)), total = Long.parseLong(m.group(3));
                if (start == offset && end >= start && end < total && (length < 0 || end - start + 1 == length)) return total;
            } catch (NumberFormatException ignored) {}
        }
        throw new IOException("下载分段不匹配");
    }

    static void checkType(String type) throws IOException {
        String mime = type == null ? "" : type.toLowerCase(Locale.ROOT);
        if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.startsWith("image/"))
            throw new IOException("直链返回的内容不是音频");
    }

    static void check(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() <= 4096) throw new IOException("离线文件不完整");
            byte[] buf = new byte[256];
            in.readFully(buf);
            String prefix = new String(buf, StandardCharsets.ISO_8859_1).trim().toLowerCase(Locale.ROOT);
            if (prefix.startsWith("<") || prefix.startsWith("{") || prefix.startsWith("[{"))
                throw new IOException("直链返回了错误页面");
            if (buf[0] != 'f' || buf[1] != 'L' || buf[2] != 'a' || buf[3] != 'C') return;
            // Same malformed extra 1 KiB padding block handled by server/src/audio.rs.
            // Direct downloads bypass the server's playback-time FLAC correction.
            long pos = 4;
            for (int block = 0; block < 128; block++) {
                in.seek(pos);
                int header = in.readInt();
                long next = pos + 4 + (header & 0xffffff);
                if (next >= in.length()) throw new IOException("FLAC 元数据不完整");
                if (header < 0) {
                    if (next + 1030 > in.length()) return;
                    in.seek(next);
                    if (in.readInt() != 0x81000400) return;
                    byte[] padding = new byte[1024];
                    in.readFully(padding);
                    for (byte b : padding) if (b != 0) return;
                    int first = in.readUnsignedByte();
                    int tag = (header >>> 24) & 127;
                    if ((first != 255 && first != tag) || (in.readUnsignedByte() & 252) != 248) return;
                    try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                        if (first != 255) {
                            out.seek(next + 1028);
                            out.write(255);
                        }
                        out.seek(pos);
                        out.write(tag);
                    }
                    return;
                }
                pos = next;
            }
        }
    }
}
