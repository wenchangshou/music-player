package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Offline, the relay connection retries ever more slowly, so a phone without network sleeps. */
public class RelayBackoffTest {
    @Test public void retriesDoubleUpToAMinute() {
        assertEquals(4_500, CentralRelay.retryDelay(1));
        assertEquals(9_000, CentralRelay.retryDelay(2));
        assertEquals(18_000, CentralRelay.retryDelay(3));
        assertEquals(36_000, CentralRelay.retryDelay(4));
        assertEquals(60_000, CentralRelay.retryDelay(5));
        assertEquals(60_000, CentralRelay.retryDelay(500));
    }
}
