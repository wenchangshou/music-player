package com.tidalgui.player;

import static com.tidalgui.player.PlaybackBufferPolicy.*;
import static com.tidalgui.player.PlaybackBufferPolicy.Link.*;
import static org.junit.Assert.*;
import org.junit.Test;

public class PlaybackBufferPolicyTest {
    @Test public void quickStartYieldsToAHealthyBufferOnRepeatedInterruptions() {
        assertTrue(startMs(LAN, false, false) < startMs(METERED, false, false));
        assertTrue(startMs(METERED, false, false) < startMs(UNKNOWN, false, false));
        assertTrue(startMs(LAN, true, false) > startMs(LAN, false, false));
        assertTrue(startMs(METERED, true, true) > startMs(METERED, true, false));
        assertTrue(aheadMs(METERED, false) < aheadMs(METERED, true));
        assertTrue(aheadMs(METERED, true) < aheadMs(LAN, false));
    }

    @Test public void highRateAudioCanWarmWithoutNinetySecondsOfPcm() {
        assertTrue(canPrefetch(LAN, false, 8_000, BYTE_LIMIT, false));
        assertFalse(canPrefetch(LAN, false, 8_000, BYTE_LIMIT / 2, false));
        assertFalse(canPrefetch(LAN, false, 500, BYTE_LIMIT, false));
        assertTrue(canPrefetch(LAN, false, 20_000, 1024, false));
        assertFalse(canPrefetch(METERED, false, 20_000, 1024, false));
    }

    @Test public void fullyBufferedShortSongCanWarmUnlessOfflineOrRecovering() {
        assertTrue(canPrefetch(LAN, false, 500, 0, true));
        assertFalse(canPrefetch(OFFLINE, false, 90_000, BYTE_LIMIT, true));
        assertFalse(canPrefetch(METERED, true, 90_000, BYTE_LIMIT, true));
    }

    @Test public void avoidPullingWholeMastersOrDownloadingOnMeteredNetworks() {
        assertTrue(preferWholeTrack(LAN, false, 240, 1_400_000));
        assertFalse(preferWholeTrack(LAN, true, 240, 0));
        assertFalse(preferWholeTrack(LAN, false, 500, 5_600_000));
        assertFalse(preferWholeTrack(METERED, false, 100, 192_000));
        assertFalse(preferWholeTrack(UNKNOWN, false, 240, 0));
    }

    @Test public void transientFailuresAreBoundedAndRespectServerCooldown() {
        assertEquals(1000, retryMs(0, 0, false, 0));
        assertEquals(4000, retryMs(2, 500, false, 0));
        assertEquals(15000, retryMs(11, 0, false, 0));
        assertEquals(18000, retryMs(0, 502, false, 0));
        assertEquals(18000, retryMs(1, 503, false, 0));
        assertEquals(90000, retryMs(0, 429, true, 90000));
        assertEquals(45000, retryMs(0, 403, true, 45000));
        assertEquals(3600000, retryMs(0, 429, true, Long.MAX_VALUE));
    }
}
