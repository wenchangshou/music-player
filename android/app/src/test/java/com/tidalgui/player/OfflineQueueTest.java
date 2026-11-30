package com.tidalgui.player;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class OfflineQueueTest {
    @Test public void skipsUnavailableSongsInBothDirections() {
        // A local song, an unavailable online song, and another local song.
        assertEquals(2, OfflineQueue.find(3, 1, 1, false, i -> i != 1));
        assertEquals(0, OfflineQueue.find(3, 1, -1, false, i -> i != 1));
    }

    @Test public void repeatAllCanReturnToTheOnlyPlayableSong() {
        assertEquals(0, OfflineQueue.find(3, 1, 1, true, i -> i == 0));
        assertEquals(2, OfflineQueue.find(3, 1, -1, true, i -> i == 2));
        assertEquals(-1, OfflineQueue.find(3, 1, 1, false, i -> i == 0));
    }

    @Test public void explicitlySelectedUnavailableSongNeverFallsThroughToItsNeighbour() {
        int[] calls = {0};
        assertEquals(-1, OfflineQueue.find(3, 1, 0, true, i -> {
            assertEquals(1, i);
            calls[0]++;
            return i == 2;
        }));
        assertEquals(1, calls[0]);
        assertEquals(2, OfflineQueue.find(3, 2, 0, false, i -> i == 2));
    }

    @Test public void allUnavailableEndsAfterOnePassEvenInRepeatAll() {
        int[] calls = {0};
        assertEquals(-1, OfflineQueue.find(3, 1, 1, true, i -> {
            if (++calls[0] > 3) throw new AssertionError("Visited a queue entry twice");
            return false;
        }));
        assertEquals(3, calls[0]);
        assertEquals(-1, OfflineQueue.find(0, 0, 1, true, i -> {
            throw new AssertionError("Empty queue has no entries");
        }));
    }
}
