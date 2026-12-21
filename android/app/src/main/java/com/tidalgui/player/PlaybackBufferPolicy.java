package com.tidalgui.player;

/** Milliseconds of audible playback, after accounting for playback speed. */
final class PlaybackBufferPolicy {
    enum Link { OFFLINE, METERED, LAN, UNKNOWN }
    static final int BYTE_LIMIT = 32 * 1024 * 1024;
    static final long RECOVERY_MS = 30_000;

    static int startMs(Link link, boolean recovering, boolean rebuffering) {
        if (rebuffering) return link == Link.LAN && !recovering ? 3_000 : 6_000;
        if (recovering) return 2_500;
        if (link == Link.LAN) return 750;
        if (link == Link.METERED) return 1_500;
        return 2_500;
    }

    static int aheadMs(Link link, boolean recovering) {
        if (link == Link.METERED) return recovering ? 180_000 : 90_000;
        return 600_000;
    }

    static boolean canPrefetch(Link link, boolean recovering, long bufferedMs, int bytes, boolean complete) {
        if (link == Link.OFFLINE || recovering) return false;
        // High bitrate PCM can fill the allocator before reaching a time-only threshold.
        return complete || bufferedMs >= (link == Link.LAN ? 20_000 : 45_000)
                || (bufferedMs >= 4_000 && bytes >= BYTE_LIMIT * 3 / 4);
    }

    /** Large masters or a metered link only need a short start, not a background file download. */
    static boolean preferWholeTrack(Link link, boolean dsd, long durationSeconds, int bitsPerSecond) {
        if (link != Link.LAN || dsd) return false;
        long budgetBits = 128L * 1024 * 1024 * 8;
        return bitsPerSecond <= 0 || durationSeconds <= budgetBits / bitsPerSecond;
    }

    static long retryMs(int failures, int status, boolean limited, long retryAfterMs) {
        long backoff = Math.min(15_000L, 1_000L << Math.min(failures, 4));
        if (limited || status == 502 || status == 503 || status == 429) backoff = Math.max(backoff, 18_000);
        return Math.max(backoff, Math.min(retryAfterMs, 3_600_000L));
    }

    private PlaybackBufferPolicy() {}
}
