package com.tidalgui.player;

import android.os.SystemClock;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

/** Updated by the service. The playback thread never queries the connectivity service. */
@UnstableApi
final class AdaptiveAudioLoadControl extends DefaultLoadControl {
    volatile PlaybackBufferPolicy.Link link = PlaybackBufferPolicy.Link.UNKNOWN;
    volatile boolean cloud;
    private volatile long weakUntil;

    AdaptiveAudioLoadControl() {
        super(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                60_000, 600_000, 2_500, 5_000, PlaybackBufferPolicy.BYTE_LIMIT, false, 0, false);
    }

    void signalStall() {
        weakUntil = SystemClock.elapsedRealtime() + PlaybackBufferPolicy.RECOVERY_MS;
    }

    boolean recovering() {
        return SystemClock.elapsedRealtime() < weakUntil;
    }

    @Override public boolean shouldStartPlayback(LoadControl.Parameters p) {
        if (!cloud) return super.shouldStartPlayback(p);
        return p.bufferedDurationUs >= PlaybackBufferPolicy.startMs(link, recovering(), p.rebuffering)
                * 1_000L * p.playbackSpeed || getAllocator().getTotalBytesAllocated() >= PlaybackBufferPolicy.BYTE_LIMIT;
    }

    @Override public boolean shouldContinueLoading(LoadControl.Parameters p) {
        if (cloud && p.bufferedDurationUs >= PlaybackBufferPolicy.aheadMs(link, recovering())
                * 1_000L * p.playbackSpeed) return false;
        return super.shouldContinueLoading(p);
    }
}
