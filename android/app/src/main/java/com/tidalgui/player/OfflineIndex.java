package com.tidalgui.player;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Immutable after publication. File names use absolute ids, library ids may be negative. */
final class OfflineIndex {
    final Map<Long, Long> saved = new HashMap<>();
    final Map<Long, Long> temporary = new HashMap<>();
    long savedBytes, temporaryBytes;

    OfflineIndex(File dir, Set<Long> auto) {
        this(new File[]{dir}, auto);
    }

    OfflineIndex(File[] dirs, Set<Long> auto) {
        for (File dir : dirs) scan(dir, auto);
    }

    private void scan(File dir, Set<Long> auto) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            int dot = name.indexOf('.');
            if (dot <= 2 || !name.startsWith("t_") || name.endsWith(".lrc") || name.endsWith(".tmp")) continue;
            long id;
            try { id = Long.parseLong(name.substring(2, dot)); }
            catch (NumberFormatException ignored) { continue; }
            long size = file.length();
            if (size <= 4096 || !file.isFile()) continue;
            if (saved.containsKey(id) || temporary.containsKey(id)) continue;
            if (auto.contains(id) || auto.contains(-id)) {
                temporary.put(id, size);
                temporaryBytes += size;
            } else {
                saved.put(id, size);
                savedBytes += size;
            }
        }
    }

    OfflineIndex(OfflineIndex previous, long trackId, long length) {
        saved.putAll(previous.saved);
        temporary.putAll(previous.temporary);
        long id = Math.abs(trackId);
        Long prior = saved.put(id, length);
        Long prefetched = temporary.remove(id);
        savedBytes = previous.savedBytes + length - (prior == null ? 0 : prior);
        temporaryBytes = previous.temporaryBytes - (prefetched == null ? 0 : prefetched);
    }

    boolean fits(long limit, long extra) {
        return limit <= 0 || extra <= limit - savedBytes;
    }
}
