package com.tidalgui.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure state, timing, brightness, palette extraction, blur and LRC sync rules for {@link Screensaver}.
 * Kept free of Android UI classes so every rule is covered by fast JVM unit tests.
 */
final class ScreensaverModel {
    static final String PREF_KEY = "screensaver_seconds";
    static final int DEFAULT_SECONDS = 60;
    static final int[] OPTION_SECONDS = {0, 30, 60, 180, 300, 600};
    static final String[] OPTION_LABELS = {"关闭", "30 秒", "1 分钟", "3 分钟", "5 分钟", "10 分钟"};

    /** Warm museum cotton-paper base color ("The Frame" matte gallery paper). */
    static final int PAPER_BG = 0xfff4f1ea;
    /** Default Braun/editorial bronze-terracotta accent for pure black-and-white covers. */
    static final int DEFAULT_POSTER_ACCENT = 0xffb56924;

    /** Matches standard LRC timestamps as well as NetEase suffixes such as "[00:12.34-1]". */
    private static final Pattern TIME = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:](\\d{1,3}))?[^\\]\\[]{0,6}]");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\s*\\[offset:([+-]?\\d{1,8})]");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "^(纯音乐|请欣赏|纯音乐[，,\\s]*请欣赏|没有填词|暂无歌词|instrumental)\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDIT = Pattern.compile(
            "^(作词|作曲|编曲|制作人|制作|监制|演奏|演唱|指挥|录音|混音|母带|乐团|钢琴|小提琴|大提琴|出品|发行|和声|吉他|"
                    + "OP|SP|Composer|Composed|Lyricist|Lyrics|Arranger|Producer|Conductor|Performer|Orchestra|Written)\\s*(by)?\\s*[:：]",
            Pattern.CASE_INSENSITIVE);

    /** Gentle 8-step orbit within ±3dp to protect displays without disturbing poster alignment. */
    private static final int[][] PIXEL_SHIFT_DP = {
            {0, 0}, {2, -2}, {3, 1}, {1, 3},
            {-1, 3}, {-3, 1}, {-2, -2}, {0, -2}
    };

    static final class TimedLine {
        final long atMs;
        final String text;
        final String translation;

        TimedLine(long atMs, String text) {
            this(atMs, text, "");
        }

        TimedLine(long atMs, String text, String translation) {
            this.atMs = atMs;
            this.text = text == null ? "" : text;
            this.translation = translation == null ? "" : translation;
        }
    }

    /** Harmonized gallery poster palette extracted from an album cover. */
    static final class PosterPalette {
        /** Deep pigment accent guaranteed legible against {@link #PAPER_BG}. */
        final int accentInk;
        /** Soft 14% translucent tint of {@link #accentInk} for badges and pills. */
        final int accentSoftBg;
        /** Soft top-of-poster watercolor wash blended with {@link #PAPER_BG}. */
        final int topWash;

        PosterPalette(int accentInk, int accentSoftBg, int topWash) {
            this.accentInk = accentInk;
            this.accentSoftBg = accentSoftBg;
            this.topWash = topWash;
        }
    }

    private ScreensaverModel() {}

    static int normalizeSeconds(int seconds) {
        for (int allowed : OPTION_SECONDS) {
            if (allowed == seconds) return seconds;
        }
        return DEFAULT_SECONDS;
    }

    static int indexForSeconds(int seconds) {
        int normalized = normalizeSeconds(seconds);
        for (int i = 0; i < OPTION_SECONDS.length; i++) {
            if (OPTION_SECONDS[i] == normalized) return i;
        }
        return 2;
    }

    static String labelForSeconds(int seconds) {
        return OPTION_LABELS[indexForSeconds(seconds)];
    }

    static boolean shouldKeepScreenOn(boolean started, boolean playing, boolean showing) {
        return started && (playing || showing);
    }

    static boolean canAccumulateIdle(int timeoutSeconds, boolean started, boolean windowFocused,
            boolean keyboardHidden, boolean playing) {
        return timeoutSeconds > 0 && started && windowFocused && keyboardHidden && playing;
    }

    static boolean shouldEnter(int timeoutSeconds, boolean started, boolean windowFocused,
            boolean keyboardHidden, boolean playing, boolean showing, long idleMs) {
        if (showing || !canAccumulateIdle(timeoutSeconds, started, windowFocused, keyboardHidden, playing)) {
            return false;
        }
        return idleMs >= timeoutSeconds * 1000L;
    }

    static boolean shouldDismissOnSwipeUp(float deltaY, float velocityY, int minSwipePx, int minFlingVelocityPx) {
        if (deltaY >= 0f) return false;
        if (-deltaY >= minSwipePx) return true;
        return -deltaY >= minSwipePx * 0.35f && -velocityY >= minFlingVelocityPx;
    }

    /**
     * Softly lowers backlight (~62% of normal, clamped to [0.08, 0.48]) so the warm gallery-paper
     * poster feels like matte fine-art print / E-Ink rather than a glaring or gloomy screen.
     */
    static float dimmedBrightness(int systemBrightnessRaw) {
        float normalized;
        if (systemBrightnessRaw <= 0) {
            normalized = 0.55f;
        } else if (systemBrightnessRaw <= 255) {
            normalized = systemBrightnessRaw / 255f;
        } else if (systemBrightnessRaw <= 1024) {
            normalized = systemBrightnessRaw / 1024f;
        } else {
            normalized = Math.min(1f, systemBrightnessRaw / 4095f);
        }
        float softened = normalized * 0.62f;
        float clamped = Math.max(0.08f, Math.min(0.48f, softened));
        return Math.min(clamped, Math.max(0.03f, normalized));
    }

    static int[] pixelShiftDp(int step) {
        int index = Math.floorMod(step, PIXEL_SHIFT_DP.length);
        return new int[] {PIXEL_SHIFT_DP[index][0], PIXEL_SHIFT_DP[index][1]};
    }

    /**
     * Extracts a vivid yet editorial pigment accent and soft paper wash from cover pixels.
     * Even a tiny splash of color (such as a red poppy on a monochrome sleeve) is captured cleanly
     * and clamped for crisp contrast against warm gallery paper.
     */
    static PosterPalette extractPosterPalette(int[] pixels) {
        int baseAccent = DEFAULT_POSTER_ACCENT;
        if (pixels != null && pixels.length > 0) {
            double rW = 0, gW = 0, bW = 0, wSum = 0;
            for (int px : pixels) {
                int r = (px >>> 16) & 0xff;
                int g = (px >>> 8) & 0xff;
                int b = px & 0xff;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                if (max < 32) continue;
                float sat = (max - min) / (float) max;
                float val = max / 255f;
                if (sat < 0.16f) continue;
                // Strongly favor saturated focal colors over desaturated background greys.
                double w = Math.pow(sat, 2.4) * (0.35 + 0.65 * val);
                rW += r * w;
                gW += g * w;
                bW += b * w;
                wSum += w;
            }
            if (wSum > 0.20) {
                int rawR = (int) Math.round(rW / wSum);
                int rawG = (int) Math.round(gW / wSum);
                int rawB = (int) Math.round(bW / wSum);
                baseAccent = clampPigmentForLightPaper(rawR, rawG, rawB);
            }
        }
        int ar = (baseAccent >>> 16) & 0xff;
        int ag = (baseAccent >>> 8) & 0xff;
        int ab = baseAccent & 0xff;
        int softBg = (0x1f << 24) | (ar << 16) | (ag << 8) | ab;

        // Blend 84% warm paper (#F4F1EA) + 16% lifted accent for an airy watercolor top wash.
        int pr = (PAPER_BG >>> 16) & 0xff;
        int pg = (PAPER_BG >>> 8) & 0xff;
        int pb = PAPER_BG & 0xff;
        int wr = Math.min(255, (pr * 84 + Math.min(255, ar + 45) * 16) / 100);
        int wg = Math.min(255, (pg * 84 + Math.min(255, ag + 45) * 16) / 100);
        int wb = Math.min(255, (pb * 84 + Math.min(255, ab + 45) * 16) / 100);
        int topWash = 0xff000000 | (wr << 16) | (wg << 8) | wb;
        return new PosterPalette(baseAccent, softBg, topWash);
    }

    /** Ensures extracted RGB has rich saturation and dark-enough luminance for crisp ink legibility. */
    private static int clampPigmentForLightPaper(int r, int g, int b) {
        float[] hsv = rgbToHsv(r, g, b);
        hsv[1] = Math.max(0.55f, Math.min(0.86f, hsv[1] * 1.2f));
        hsv[2] = Math.max(0.42f, Math.min(0.68f, hsv[2]));
        int rgb = hsvToRgb(hsv[0], hsv[1], hsv[2]);
        // Yellow/lime/cyan hues have high perceived luminance even at V=0.68; darken until crisp.
        for (int step = 0; step < 6 && perceivedLuma(rgb) > 138; step++) {
            hsv[2] *= 0.88f;
            rgb = hsvToRgb(hsv[0], hsv[1], hsv[2]);
        }
        return rgb;
    }

    private static int perceivedLuma(int rgb) {
        int r = (rgb >>> 16) & 0xff;
        int g = (rgb >>> 8) & 0xff;
        int b = rgb & 0xff;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    private static float[] rgbToHsv(int r, int g, int b) {
        float rf = r / 255f, gf = g / 255f, bf = b / 255f;
        float max = Math.max(rf, Math.max(gf, bf));
        float min = Math.min(rf, Math.min(gf, bf));
        float delta = max - min;
        float h = 0f;
        if (delta > 0.0001f) {
            if (max == rf) h = 60f * (((gf - bf) / delta) % 6f);
            else if (max == gf) h = 60f * (((bf - rf) / delta) + 2f);
            else h = 60f * (((rf - gf) / delta) + 4f);
            if (h < 0f) h += 360f;
        }
        float s = max <= 0.0001f ? 0f : delta / max;
        return new float[]{h, s, max};
    }

    private static int hsvToRgb(float h, float s, float v) {
        float c = v * s;
        float x = c * (1f - Math.abs(((h / 60f) % 2f) - 1f));
        float m = v - c;
        float rf, gf, bf;
        if (h < 60f) { rf = c; gf = x; bf = 0; }
        else if (h < 120f) { rf = x; gf = c; bf = 0; }
        else if (h < 180f) { rf = 0; gf = c; bf = x; }
        else if (h < 240f) { rf = 0; gf = x; bf = c; }
        else if (h < 300f) { rf = x; gf = 0; bf = c; }
        else { rf = c; gf = 0; bf = x; }
        int r = Math.max(0, Math.min(255, Math.round((rf + m) * 255f)));
        int g = Math.max(0, Math.min(255, Math.round((gf + m) * 255f)));
        int b = Math.max(0, Math.min(255, Math.round((bf + m) * 255f)));
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    static List<TimedLine> parseSyncedLyrics(String subtitles) {
        if (subtitles == null || subtitles.trim().isEmpty()) return Collections.emptyList();
        Matcher shift = OFFSET.matcher(subtitles);
        long adjustment = 0;
        if (shift.find()) {
            try {
                adjustment = Long.parseLong(shift.group(1));
            } catch (NumberFormatException ignored) {}
        }
        List<TimedLine> parsed = new ArrayList<>();
        int sungLines = 0;
        for (String raw : subtitles.split("\\r?\\n")) {
            String row = raw.trim();
            if (row.isEmpty()) continue;
            Matcher matcher = TIME.matcher(row);
            List<Long> timestamps = new ArrayList<>();
            int offset = 0;
            while (matcher.find() && matcher.start() == offset) {
                long minutes = Long.parseLong(matcher.group(1));
                long seconds = Long.parseLong(matcher.group(2));
                String fraction = matcher.group(3);
                long millis = minutes * 60_000L + seconds * 1_000L;
                if (fraction != null) {
                    millis += Long.parseLong((fraction + "00").substring(0, 3));
                }
                timestamps.add(Math.max(0L, millis + adjustment));
                offset = matcher.end();
            }
            if (timestamps.isEmpty()) continue;
            String value = row.substring(offset).trim();
            if (PLACEHOLDER.matcher(value).matches()) continue;
            boolean credit = !value.isEmpty() && CREDIT.matcher(value).find();
            if (!value.isEmpty() && !credit) sungLines++;
            String clean = credit ? "" : value;
            for (long stamp : timestamps) {
                parsed.add(new TimedLine(stamp, clean));
            }
        }
        if (sungLines == 0) return Collections.emptyList();
        Collections.sort(parsed, (a, b) -> Long.compare(a.atMs, b.atMs));
        List<TimedLine> deduplicated = new ArrayList<>(parsed.size());
        for (TimedLine line : parsed) {
            if (!deduplicated.isEmpty()) {
                TimedLine prev = deduplicated.get(deduplicated.size() - 1);
                if (prev.atMs == line.atMs) {
                    if (prev.text.isEmpty() && !line.text.isEmpty()) {
                        deduplicated.set(deduplicated.size() - 1, line);
                    } else if (!prev.text.isEmpty() && !line.text.isEmpty()
                            && prev.translation.isEmpty() && !prev.text.equals(line.text)) {
                        deduplicated.set(deduplicated.size() - 1,
                                new TimedLine(prev.atMs, prev.text, line.text));
                    }
                    continue;
                }
            }
            deduplicated.add(line);
        }
        return deduplicated;
    }

    static int activeLineIndex(List<TimedLine> lines, int currentActive, long positionMs) {
        if (lines == null || lines.isEmpty()) return -1;
        int next = -1;
        while (next + 1 < lines.size() && lines.get(next + 1).atMs <= positionMs) {
            next++;
        }
        if (currentActive >= 0 && next < currentActive && currentActive < lines.size()) {
            long activeAt = lines.get(currentActive).atMs;
            if (positionMs >= activeAt - 450L) {
                return currentActive;
            }
        }
        return next;
    }

    static String activeLyricText(List<TimedLine> lines, int activeIndex) {
        if (lines == null || activeIndex < 0 || activeIndex >= lines.size()) return "";
        return lines.get(activeIndex).text;
    }

    static String activeLyricTranslation(List<TimedLine> lines, int activeIndex) {
        if (lines == null || activeIndex < 0 || activeIndex >= lines.size()) return "";
        return lines.get(activeIndex).translation;
    }

    static void blurArgb(int[] pixels, int width, int height, int radius) {
        if (pixels == null || width <= 1 || height <= 1 || radius <= 0 || pixels.length < width * height) {
            return;
        }
        int[] temp = new int[width * height];
        for (int pass = 0; pass < 3; pass++) {
            blurHorizontal(pixels, temp, width, height, radius);
            blurVertical(temp, pixels, width, height, radius);
        }
    }

    private static void blurHorizontal(int[] src, int[] dst, int width, int height, int radius) {
        int window = radius * 2 + 1;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int rSum = 0, gSum = 0, bSum = 0;
            for (int i = -radius; i <= radius; i++) {
                int px = src[row + Math.max(0, Math.min(width - 1, i))];
                rSum += (px >>> 16) & 0xff;
                gSum += (px >>> 8) & 0xff;
                bSum += px & 0xff;
            }
            for (int x = 0; x < width; x++) {
                dst[row + x] = 0xff000000
                        | ((rSum / window) << 16)
                        | ((gSum / window) << 8)
                        | (bSum / window);
                int removeIdx = Math.max(0, x - radius);
                int addIdx = Math.min(width - 1, x + radius + 1);
                int outPx = src[row + removeIdx];
                int inPx = src[row + addIdx];
                rSum += ((inPx >>> 16) & 0xff) - ((outPx >>> 16) & 0xff);
                gSum += ((inPx >>> 8) & 0xff) - ((outPx >>> 8) & 0xff);
                bSum += (inPx & 0xff) - (outPx & 0xff);
            }
        }
    }

    private static void blurVertical(int[] src, int[] dst, int width, int height, int radius) {
        int window = radius * 2 + 1;
        for (int x = 0; x < width; x++) {
            int rSum = 0, gSum = 0, bSum = 0;
            for (int i = -radius; i <= radius; i++) {
                int px = src[Math.max(0, Math.min(height - 1, i)) * width + x];
                rSum += (px >>> 16) & 0xff;
                gSum += (px >>> 8) & 0xff;
                bSum += px & 0xff;
            }
            for (int y = 0; y < height; y++) {
                dst[y * width + x] = 0xff000000
                        | ((rSum / window) << 16)
                        | ((gSum / window) << 8)
                        | (bSum / window);
                int removeIdx = Math.max(0, y - radius);
                int addIdx = Math.min(height - 1, y + radius + 1);
                int outPx = src[removeIdx * width + x];
                int inPx = src[addIdx * width + x];
                rSum += ((inPx >>> 16) & 0xff) - ((outPx >>> 16) & 0xff);
                gSum += ((inPx >>> 8) & 0xff) - ((outPx >>> 8) & 0xff);
                bSum += (inPx & 0xff) - (outPx & 0xff);
            }
        }
    }
}
