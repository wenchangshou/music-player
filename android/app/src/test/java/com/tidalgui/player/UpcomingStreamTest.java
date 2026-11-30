package com.tidalgui.player;

import static org.junit.Assert.*;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;

public class UpcomingStreamTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final UpcomingStream<String> upcoming = new UpcomingStream<>();

    @After public void stopWorker() { worker.shutdownNow(); }

    private void drain() throws Exception {
        worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
    }

    @Test public void lookupIsScheduledNearTheEndUnlessSleepStopsEarlier() {
        assertEquals(35_000, UpcomingStream.delayUntilLookup(120_000, 0, 2f, Long.MAX_VALUE));
        assertEquals(0, UpcomingStream.delayUntilLookup(120_000, 99_000, 1f, Long.MAX_VALUE));
        assertEquals(-1, UpcomingStream.delayUntilLookup(120_000, 99_000, 1f, 20_999));
        assertEquals(-1, UpcomingStream.delayUntilLookup(-1, 0, 1f, Long.MAX_VALUE));
    }

    @Test public void sameNextSongIsLookedUpOnceAndConsumedOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        upcoming.prepare("A", 0, worker, () -> "url" + calls.incrementAndGet());
        upcoming.prepare("A", 10, worker, () -> "url" + calls.incrementAndGet());
        drain();
        assertEquals("url1", upcoming.take("A", 20));
        assertNull(upcoming.take("A", 21));
        assertEquals(1, calls.get());
    }

    @Test public void changedContextAndExpiredAddressesFallBack() throws Exception {
        upcoming.prepare("old-account/quality/song", 1, worker, () -> "old url");
        drain();
        assertNull(upcoming.take("new-account/quality/song", 10));
        upcoming.prepare("B", 20, worker, () -> "old url");
        drain();
        assertNull(upcoming.take("B", 20 + UpcomingStream.MAX_AGE_MS));
    }

    @Test(timeout = 4000) public void failedAndUnfinishedLookupsNeverDelayPlayback() throws Exception {
        upcoming.prepare("failed", 0, worker, () -> { throw new IOException(); });
        drain();
        assertNull(upcoming.take("failed", 1));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        upcoming.prepare("slow", 10, worker, () -> {
            running.countDown();
            release.await();
            return "stale";
        });
        try {
            assertTrue(running.await(2, TimeUnit.SECONDS));
            assertNull(upcoming.take("slow", 11));
        } finally {
            release.countDown();
        }
        upcoming.prepare("new", 12, worker, () -> "fresh");
        drain();
        assertEquals("fresh", upcoming.take("new", 13));
    }

    @Test public void clearedOrReplacedRequestsCannotPublishLater() throws Exception {
        upcoming.prepare("A", 0, worker, () -> "old");
        upcoming.prepare("B", 1, worker, () -> "new");
        drain();
        assertEquals("new", upcoming.take("B", 2));
        upcoming.prepare("B", 3, worker, () -> "new");
        upcoming.clear();
        drain();
        assertNull(upcoming.take("B", 4));
    }
}
