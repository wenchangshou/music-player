package com.tidalgui.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class WindowInsetMathTest {
    @Test
    public void keepsFullSafeInsetsWhenEdgeToEdgeFillsDecor() {
        int[] pad = WindowInsetMath.resolvePadding(
                0, 112, 0, 64,
                0, 0, 1200, 2670,
                1200, 2670);
        assertArrayEquals(new int[] {0, 112, 0, 64}, pad);
    }

    @Test
    public void eliminatesDoubleTopBlankWhenDecorAlreadyOffsetsContent() {
        // DecorView fitted 112px status bar at top and 64px nav bar at bottom, while insets
        // still report the same system bar / cutout values.
        int[] pad = WindowInsetMath.resolvePadding(
                0, 112, 0, 64,
                0, 112, 1200, 2494,
                1200, 2670);
        assertArrayEquals(new int[] {0, 0, 0, 0}, pad);
    }

    @Test
    public void appliesOnlyExtraImeOrCutoutBeyondDecorOffset() {
        // DecorView already offsets 112px top and 64px bottom, while cutout is 128px and IME is 820px.
        int[] pad = WindowInsetMath.resolvePadding(
                0, 128, 0, 820,
                0, 112, 1200, 2494,
                1200, 2670);
        assertArrayEquals(new int[] {0, 16, 0, 756}, pad);
    }

    @Test
    public void keepsFullSafeInsetsBeforeInitialLayoutPass() {
        int[] pad = WindowInsetMath.resolvePadding(
                0, 112, 0, 64,
                0, 0, 0, 0,
                0, 0);
        assertArrayEquals(new int[] {0, 112, 0, 64}, pad);
    }

    @Test
    public void clampsNegativeInputsSafely() {
        assertEquals(0, WindowInsetMath.residual(-10, 20));
        assertEquals(80, WindowInsetMath.residual(80, -5));
    }
}
