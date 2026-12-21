package com.tidalgui.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class ArtworkPolicyTest {
    @Test public void decodedBudgetScalesDownForSmallHeaps() {
        assertEquals(24 << 20, ArtworkBudget.memoryBytes(512L << 20));
        assertEquals(8 << 20, ArtworkBudget.memoryBytes(96L << 20));
        assertEquals(2 << 20, ArtworkBudget.memoryBytes(16L << 20));
    }

    @Test public void normalizeRowAndGridRequestsAndPreserveZoom() {
        for (int requested : new int[]{120, 128, 160}) assertEquals(160, ArtworkBudget.tier(requested));
        for (int requested : new int[]{180, 200, 240, 260, 300, 320}) assertEquals(320, ArtworkBudget.tier(requested));
        assertEquals(640, ArtworkBudget.tier(640));
        assertEquals(1280, ArtworkBudget.tier(1280));
    }
}
