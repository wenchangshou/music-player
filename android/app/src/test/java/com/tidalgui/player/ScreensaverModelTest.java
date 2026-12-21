package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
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

    @Test public void dimsBrightnessSoftlyForDarkCanvas() {
        float mid = ScreensaverModel.dimmedBrightness(180);
        assertTrue(mid >= 0.32f && mid <= 0.85f);

        float low = ScreensaverModel.dimmedBrightness(8);
        assertTrue(low <= 0.0801f);
        assertTrue(low >= 0.02f);

        float highPrecision = ScreensaverModel.dimmedBrightness(2048);
        assertTrue(highPrecision >= 0.32f && highPrecision <= 0.85f);

        float floatScale = ScreensaverModel.brightnessForMode(ScreensaverModel.BRIGHTNESS_AUTO, 0.72f, 18);
        assertTrue(floatScale >= 0.55f && floatScale <= 0.70f);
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
        assertEquals("从南到北", ScreensaverModel.nextLyricText(lines, idx1));

        int idx2 = ScreensaverModel.activeLineIndex(lines, idx1, 16_000);
        assertEquals("从南到北", ScreensaverModel.activeLyricText(lines, idx2));
        assertEquals("", ScreensaverModel.activeLyricTranslation(lines, idx2));
        // Skips empty interlude line at 20.00 to preview the next real sung line.
        assertEquals("像是被五环路蒙住的双眼", ScreensaverModel.nextLyricText(lines, idx2));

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

    @Test public void extractsLuminousAmbientPaletteForDarkGlass() {
        // Deep royal blue cover should still yield a luminous, readable accent on dark glass.
        int[] deepBlue = new int[]{0xff0c1e6e, 0xff102685, 0xff0d1f73};
        ScreensaverModel.AmbientPalette bluePalette = ScreensaverModel.extractAmbientPalette(deepBlue);
        int r = (bluePalette.luminousAccent >>> 16) & 0xff;
        int g = (bluePalette.luminousAccent >>> 8) & 0xff;
        int b = bluePalette.luminousAccent & 0xff;
        int luma = (r * 299 + g * 587 + b * 114) / 1000;
        assertTrue("Expected luminous accent on dark glass, luma=" + luma, luma >= 158);
        assertTrue("Expected blue hue preserved", b > r && b > g);

        // Monochrome cover falls back cleanly to champagne gold.
        int[] monochrome = new int[]{0xff202020, 0xff808080, 0xffe0e0e0};
        ScreensaverModel.AmbientPalette monoPalette = ScreensaverModel.extractAmbientPalette(monochrome);
        assertEquals(ScreensaverModel.DEFAULT_AMBIENT_ACCENT, monoPalette.luminousAccent);
    }

    @Test public void scrubPositionClampsCleanlyAcrossTrackBounds() {
        assertEquals(0.0, ScreensaverModel.scrubFraction(50f, 100f, 200f), 0.0001);
        assertEquals(0.5, ScreensaverModel.scrubFraction(200f, 100f, 200f), 0.0001);
        assertEquals(1.0, ScreensaverModel.scrubFraction(360f, 100f, 200f), 0.0001);
        assertEquals(0.0, ScreensaverModel.scrubFraction(200f, 100f, 0f), 0.0001);

        assertEquals(0L, ScreensaverModel.scrubTargetMs(80f, 100f, 200f, 240_000L));
        assertEquals(120_000L, ScreensaverModel.scrubTargetMs(200f, 100f, 200f, 240_000L));
        assertEquals(240_000L, ScreensaverModel.scrubTargetMs(350f, 100f, 200f, 240_000L));
        assertEquals(0L, ScreensaverModel.scrubTargetMs(200f, 100f, 200f, 0L));
    }

    @Test public void resolvesHorizontalSwipeAcrossThreePages() {
        // Left swipe advances 0 -> 1 -> 2, clamped at last page
        assertEquals(1, ScreensaverModel.resolveHorizontalSwipe(0, 3, -180f, -100f, 150, 1200));
        assertEquals(2, ScreensaverModel.resolveHorizontalSwipe(1, 3, -60f, -1500f, 150, 1200));
        assertEquals(2, ScreensaverModel.resolveHorizontalSwipe(2, 3, -240f, -1600f, 150, 1200));
        // Right swipe goes 2 -> 1 -> 0, clamped at first page
        assertEquals(1, ScreensaverModel.resolveHorizontalSwipe(2, 3, 180f, 100f, 150, 1200));
        assertEquals(0, ScreensaverModel.resolveHorizontalSwipe(1, 3, 60f, 1500f, 150, 1200));
        assertEquals(0, ScreensaverModel.resolveHorizontalSwipe(0, 3, 240f, 1600f, 150, 1200));
        // Short slow drag stays on current page
        assertEquals(1, ScreensaverModel.resolveHorizontalSwipe(1, 3, -40f, -200f, 150, 1200));
    }

    @Test public void parsesNeteaseCommentsHotFirstWithDeduplication() throws Exception {
        JSONObject hot1 = new JSONObject()
                .put("commentId", 101L)
                .put("content", "好听到循环一整晚")
                .put("likedCount", 12500L)
                .put("time", 1700000000000L)
                .put("user", new JSONObject().put("nickname", "夜航船"));
        JSONObject dupLatest = new JSONObject()
                .put("commentId", 101L)
                .put("content", "好听到循环一整晚")
                .put("likedCount", 12500L)
                .put("user", new JSONObject().put("nickname", "夜航船"));
        JSONObject reply = new JSONObject()
                .put("commentId", 102L)
                .put("parentCommentId", 101L)
                .put("content", "楼中楼回复应被过滤");
        JSONObject latest1 = new JSONObject()
                .put("commentId", 103L)
                .put("content", "前奏一响就起鸡皮疙瘩")
                .put("likedCount", 42L)
                .put("user", new JSONObject().put("nickname", "听雨人"));
        JSONObject page = new JSONObject()
                .put("hotComments", new JSONArray().put(hot1))
                .put("comments", new JSONArray().put(dupLatest).put(reply).put(latest1));

        List<ScreensaverModel.CommentItem> items = ScreensaverModel.parseNeteaseComments(page, 10);
        assertEquals(2, items.size());
        assertTrue(items.get(0).hot);
        assertEquals("夜航船", items.get(0).author);
        assertEquals("1.3万", ScreensaverModel.compactLikeCount(items.get(0).likes));
        assertFalse(items.get(1).hot);
        assertEquals("42", ScreensaverModel.compactLikeCount(items.get(1).likes));
    }

    @Test public void computesBoundedQueueWindowCenteredAroundCurrent() {
        int[] full = ScreensaverModel.queueWindow(36, 5, 160);
        assertEquals(0, full[0]);
        assertEquals(36, full[1]);

        int[] mid = ScreensaverModel.queueWindow(500, 200, 120);
        assertEquals(160, mid[0]);
        assertEquals(280, mid[1]);

        int[] tail = ScreensaverModel.queueWindow(500, 490, 120);
        assertEquals(380, tail[0]);
        assertEquals(500, tail[1]);
    }

    @Test public void mapsVuLevelsAndVisualModesCleanly() {
        assertEquals(4, ScreensaverModel.PAGE_COUNT);
        assertEquals(4, ScreensaverModel.VISUAL_COUNT);
        assertEquals(ScreensaverModel.VISUAL_VU, ScreensaverModel.normalizeVisualMode(-1));
        assertEquals(ScreensaverModel.VISUAL_VINYL, ScreensaverModel.normalizeVisualMode(ScreensaverModel.VISUAL_VINYL));
        assertEquals(ScreensaverModel.VISUAL_CLOCK, ScreensaverModel.normalizeVisualMode(ScreensaverModel.VISUAL_CLOCK));
        assertEquals(ScreensaverModel.VISUAL_VU, ScreensaverModel.normalizeVisualMode(99));

        assertEquals(-44f, ScreensaverModel.vuNeedleAngle(-0.2f, -44f, 44f), 0.001f);
        assertEquals(0f, ScreensaverModel.vuNeedleAngle(0.5f, -44f, 44f), 0.001f);
        assertEquals(44f, ScreensaverModel.vuNeedleAngle(1.5f, -44f, 44f), 0.001f);
        assertEquals(-44f, ScreensaverModel.vuNeedleAngle(Float.NaN, -44f, 44f), 0.001f);
    }

    @Test public void computesBrightnessPresetsCorrectly() {
        assertEquals(ScreensaverModel.BRIGHTNESS_SYSTEM, ScreensaverModel.normalizeBrightnessMode(-1));
        assertEquals(ScreensaverModel.BRIGHTNESS_NIGHT, ScreensaverModel.normalizeBrightnessMode(2));
        assertEquals("夜间极暗", ScreensaverModel.brightnessLabel(ScreensaverModel.BRIGHTNESS_NIGHT));

        float autoB = ScreensaverModel.brightnessForMode(ScreensaverModel.BRIGHTNESS_AUTO, 180);
        float softB = ScreensaverModel.brightnessForMode(ScreensaverModel.BRIGHTNESS_SOFT, 180);
        float nightB = ScreensaverModel.brightnessForMode(ScreensaverModel.BRIGHTNESS_NIGHT, 180);
        float sysB = ScreensaverModel.brightnessForMode(ScreensaverModel.BRIGHTNESS_SYSTEM, 180);

        assertTrue(softB > autoB);
        assertTrue(autoB > nightB);
        assertEquals(0.10f, nightB, 0.0001f);
        assertEquals(-1f, sysB, 0.0001f);
    }
}
