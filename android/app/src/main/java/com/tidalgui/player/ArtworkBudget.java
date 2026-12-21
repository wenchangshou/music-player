package com.tidalgui.player;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/** Confined to the artwork maintenance worker. */
final class ArtworkBudget {
    /** Bound decoded images separately from the configurable cache on disk. */
    static int memoryBytes(long heap) {
        return (int) Math.min(24L << 20, Math.max(2L << 20, heap / 12));
    }

    static int tier(int pixels) {
        if (pixels <= 160) return 160;
        if (pixels <= 320) return 320;
        return pixels <= 640 ? 640 : pixels;
    }

    static final int DEFAULT_MB = 192;
    static final int[] OPTIONS = {64, 192, 512, 1024, 2048, 4096, 8192, 16384};
    static String label(int mb) {
        return mb >= 1024 ? mb / 1024 + " GB" : mb + " MB";
    }

    private final File[] directories;
    private long bytes;
    private int count;
    private boolean measured;

    ArtworkBudget(File... directories) { this.directories = directories; }

    void written(long added, boolean created, int mb) {
        bytes += added;
        if (created) count++;
        if (!measured || bytes > limit(mb) || count > maxFiles(mb)) trim(mb);
    }

    private static long limit(int mb) { return mb * 1024L * 1024; }
    private static int maxFiles(int mb) { return mb * 8000 / DEFAULT_MB; }

    void trim(int mb) {
        java.util.List<File> files = new java.util.ArrayList<>();
        for (File directory : directories) {
            File[] entries = directory.listFiles((dir, name) -> name.endsWith(".art"));
            if (entries != null) for (File entry : entries) if (entry.isFile()) files.add(entry);
        }
        bytes = 0;
        count = files.size();
        for (File file : files) bytes += file.length();
        measured = true;
        if (bytes <= limit(mb) && count <= maxFiles(mb)) return;

        // Leave room for new covers so a full cache doesn't rescan on every write.
        Map<File, Long> modified = new HashMap<>();
        for (File file : files) modified.put(file, file.lastModified());
        files.sort((left, right) -> Long.compare(modified.get(left), modified.get(right)));
        for (File file : files) {
            if (bytes <= limit(mb) * 95 / 100 && count <= maxFiles(mb) * 95 / 100) break;
            long length = file.length();
            if (file.delete()) {
                bytes -= length;
                count--;
            }
        }
    }
}
