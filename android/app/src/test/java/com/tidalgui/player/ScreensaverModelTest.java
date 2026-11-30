package com.tidalgui.player;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ScreensaverModelTest {

    @Test public void keepScreenOnWhilePlayingOrShowingScreensaver() {
        assertTrue(ScreensaverModel.shouldKeepScreenOn(true, true, false));
        assertTrue(ScreensaverModel.shouldKeepScreenOn(true, false, true));
        assertTrue(ScreensaverModel.shouldKeepScreenOn(true, true, true));
        assertFalse(ScreensaverModel.shouldKeepScreenOn(true, false, false));
        assertFalse(ScreensaverModel.shouldKeepScreenOn(false, true, true));
    }

    @Test public void entersAfterConfiguredIdleOnlyWhenEligible() {
        assertFalse(ScreensaverModel.shouldEnter(60, true, true, true, true, false, 59_999L));
        assertTrue(ScreensaverModel.shouldEnter(60, true, true, true, true, false, 60_000L));

        assertFalse(ScreensaverModel.shouldEnter(0, true, true, true, true, false, 120_000L));
        assertFalse(ScreensaverModel.shouldEnter(60, true, true, true, false, false, 120_000L));
        assertFalse(ScreensaverModel.shouldEnter(60, true, false, true, true, false, 120_000L));
        assertFalse(ScreensaverModel.shouldEnter(60, true, true, false, true, false, 120_000L));
        assertFalse(ScreensaverModel.shouldEnter(60, true, true, true, true, true, 120_000L));
    }

    @Test public void swipeUpDismissRequiresUpwardDistanceOrFling() {
        assertFalse(ScreensaverModel.shouldDismissOnSwipeUp(0f, 0f, 200, 1200));
        assertFalse(ScreensaverModel.shouldDismissOnSwipeUp(250f, 2000f, 200, 1200));
        assertFalse(ScreensaverModel.shouldDismissOnSwipeUp(-80f, -300f, 200, 1200));
        assertTrue(ScreensaverModel.shouldDismissOnSwipeUp(-210f, -100f, 200, 1200));
        assertTrue(ScreensaverModel.shouldDismissOnSwipeUp(-80f, -1500f, 200, 1200));
    }

    @Test public void normalizesOptionsAndLabels() {
        assertEquals(60, ScreensaverModel.normalizeSeconds(999));
        assertEquals(0, ScreensaverModel.normalizeSeconds(0));
        assertEquals(180, ScreensaverModel.normalizeSeconds(180));
        assertEquals("关闭", ScreensaverModel.labelForSeconds(0));
        assertEquals("1 分钟", ScreensaverModel.labelForSeconds(60));
        assertEquals("3 分钟", ScreensaverModel.labelForSeconds(180));
    }

    @Test public void dimsBrightnessSoftlyForPaperPoster() {
        float mid = ScreensaverModel.dimmedBrightness(180);
        assertTrue(mid >= 0.08f && mid <= 0.48f);

        float low = ScreensaverModel.dimmedBrightness(8);
        assertTrue(low <= 8 / 255f + 0.0001f);
        assertTrue(low >= 0.02f);

        float highPrecision = ScreensaverModel.dimmedBrightness(2048);
        assertTrue(highPrecision >= 0.08f && highPrecision <= 0.48f);
    }

    @Test public void extractsFocalPigmentFromCoverIncludingMonochromeWithRedSplash() {
        int[] monochromeWithPoppy = new int[100];
        for (int i = 0; i < 92; i++) {
            monochromeWithPoppy[i] = (i % 2 == 0) ? 0xfff0f0f0 : 0xff141414;
        }
        for (int i = 92; i < 100; i++) {
            monochromeWithPoppy[i] = 0xffc8242c;
        }
        ScreensaverModel.PosterPalette palette = ScreensaverModel.extractPosterPalette(monochromeWithPoppy);
        int r = (palette.accentInk >>> 16) & 0xff;
        int g = (palette.accentInk >>> 8) & 0xff;
        int b = palette.accentInk & 0xff;
        assertTrue("Expected dominant crimson red accent", r > g + 50 && r > b + 50);

        // Bright yellow cover is darkened enough to stay crisp against light paper.
        int[] brightYellow = new int[]{0xfffff020, 0xfffff020, 0xfffff020};
        ScreensaverModel.PosterPalette yellowPalette = ScreensaverModel.extractPosterPalette(brightYellow);
        int yr = (yellowPalette.accentInk >>> 16) & 0xff;
        int yg = (yellowPalette.accentInk >>> 8) & 0xff;
        int yb = yellowPalette.accentInk & 0xff;
        int luma = (yr * 299 + yg * 587 + yb * 114) / 1000;
        assertTrue("Accent luma must stay dark enough for light paper", luma <= 140);
    }

    @Test public void parsesSyncedLyricsWithTranslationInterludesAndHysteresis() {
        String lrc = "[offset:500]\n"
                + "[00:00.00] 作词 : 宋冬野\n"
                + "[00:10.00]让我再看你一遍\n"
                + "[00:10.00]Let me look at you once more\n"
                + "[00:15.20]从南到北\n"
                + "[00:20.00]\n"
                + "[00:28.00][00:40.00]像是被五环路蒙住的双眼\n";

        List<ScreensaverModel.TimedLine> lines = ScreensaverModel.parseSyncedLyrics(lrc);
        assertFalse(lines.isEmpty());

        int idx0 = ScreensaverModel.activeLineIndex(lines, -1, 600);
        assertEquals("", ScreensaverModel.activeLyricText(lines, idx0));

        int idx1 = ScreensaverModel.activeLineIndex(lines, idx0, 10_600);
        assertEquals("让我再看你一遍", ScreensaverModel.activeLyricText(lines, idx1));
        assertEquals("Let me look at you once more", ScreensaverModel.activeLyricTranslation(lines, idx1));

        int idx2 = ScreensaverModel.activeLineIndex(lines, idx1, 16_000);
        assertEquals("从南到北", ScreensaverModel.activeLyricText(lines, idx2));
        assertEquals("", ScreensaverModel.activeLyricTranslation(lines, idx2));

        int jitter = ScreensaverModel.activeLineIndex(lines, idx2, 15_550);
        assertEquals(idx2, jitter);

        int solo = ScreensaverModel.activeLineIndex(lines, idx2, 22_000);
        assertEquals("", ScreensaverModel.activeLyricText(lines, solo));

        int chorus = ScreensaverModel.activeLineIndex(lines, solo, 41_000);
        assertEquals("像是被五环路蒙住的双眼", ScreensaverModel.activeLyricText(lines, chorus));
    }

    @Test public void suppressesPureInstrumentalPlaceholders() {
        String instrumental = "[00:00.00] 作曲 : 坂本龙一\n[00:05.00] 纯音乐，请欣赏\n";
        assertTrue(ScreensaverModel.parseSyncedLyrics(instrumental).isEmpty());
    }

    @Test public void blurSmoothsContrastCleanly() {
        int[] px = new int[16 * 16];
        for (int i = 0; i < px.length; i++) {
            px[i] = (i % 16) < 8 ? 0xffff0000 : 0xff0000ff;
        }
        ScreensaverModel.blurArgb(px, 16, 16, 3);
        int center = px[8 * 16 + 8];
        int r = (center >>> 16) & 0xff;
        int b = center & 0xff;
        assertTrue(r > 40 && b > 40);
    }

    @Test public void pixelShiftStaysWithinSubtleBounds() {
        for (int step = 0; step < 16; step++) {
            int[] shift = ScreensaverModel.pixelShiftDp(step);
            assertTrue(Math.abs(shift[0]) <= 5);
            assertTrue(Math.abs(shift[1]) <= 5);
        }
    }
}
