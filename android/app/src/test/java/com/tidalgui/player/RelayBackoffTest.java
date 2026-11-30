package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Offline, the relay connection retries ever more slowly, so a phone without network sleeps. */
public class RelayBackoffTest {
    @Test public void retriesDoubleUpToAMinute() {
        assertEquals(2_000, CentralRelay.retryDelay(1));
        assertEquals(4_000, CentralRelay.retryDelay(2));
        assertEquals(8_000, CentralRelay.retryDelay(3));
        assertEquals(16_000, CentralRelay.retryDelay(4));
        assertEquals(32_000, CentralRelay.retryDelay(5));
        assertEquals(60_000, CentralRelay.retryDelay(6));
        assertEquals(60_000, CentralRelay.retryDelay(500));
    }
}
