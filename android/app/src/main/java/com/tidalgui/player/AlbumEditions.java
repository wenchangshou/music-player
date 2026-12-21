package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Collapses duplicate audio-quality editions of the same online album release (e.g. TIDAL
 * Low / High / Max / Dolby Atmos, or Qobuz 16/44.1 vs 24/96 vs 24/192) into a single album
 * entry while preserving genuinely distinct releases (Deluxe, Live, Remastered, Explicit vs
 * Clean, different years or track counts). Each collapsed album carries all selectable specs
 * in {@link TidalClient.Collection#editions} so users pick the desired edition when downloading.
 */
final class AlbumEditions {
    static final int STRATEGY_MAX = 0;
    static final int STRATEGY_HIGH = 1;
    static final int STRATEGY_LOW = 2;

    static final String[] STRATEGY_LABELS = {
            "优先最高规格（Max / Hi-Res 无损）",
            "优先 CD 无损（High / 16-bit FLAC）",
            "优先标准音质（Low / 省流量）"
    };

    private static final Pattern PURE_AUDIO_TAG = Pattern.compile(
            "^(?:dolby\\s*atmos|atmos|sony\\s*360(?:\\s*reality\\s*audio)?|360\\s*reality\\s*audio|360\\s*audio|"
                    + "hi[\\s-]?res(?:\\s*audio|\\s*lossless)?|mqa|master|lossless|flac|spatial\\s*audio|"
                    + "\\d{2}\\s*bit(?:\\s*/\\s*\\d+(?:\\.\\d+)?\\s*k?hz)?)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TRAILING_AUDIO_PAREN = Pattern.compile(
            "\\s*[\\(\\[]\\s*(?:dolby\\s*atmos|atmos|sony\\s*360(?:\\s*reality\\s*audio)?|360\\s*reality\\s*audio|360\\s*audio|"
                    + "hi[\\s-]?res(?:\\s*audio|\\s*lossless)?|mqa|master|lossless|flac|spatial\\s*audio|"
                    + "\\d{2}\\s*bit(?:\\s*/\\s*\\d+(?:\\.\\d+)?\\s*k?hz)?)\\s*[\\)\\]]\\s*$",
            Pattern.CASE_INSENSITIVE);

    static final class Edition {
        final String id;
        final String qualityLabel;
        final String qualityTier;
        final String audioMode;
        final int bitDepth;
        final int sampleRate;
        final int trackCount;
        final boolean explicit;
        final String year;
        final String cover;

        Edition(String id, String qualityLabel, String qualityTier, String audioMode,
                int bitDepth, int sampleRate, int trackCount, boolean explicit, String year, String cover) {
            this.id = id == null ? "" : id;
            this.qualityLabel = qualityLabel == null ? "" : qualityLabel;
            this.qualityTier = qualityTier == null ? "" : qualityTier;
            this.audioMode = audioMode == null || audioMode.isEmpty() ? "STEREO" : audioMode;
            this.bitDepth = Math.max(0, bitDepth);
            this.sampleRate = Math.max(0, sampleRate);
            this.trackCount = Math.max(0, trackCount);
            this.explicit = explicit;
            this.year = year == null ? "" : year;
            this.cover = cover == null ? "" : cover;
        }

        static Edition fromCollection(TidalClient.Collection c) {
            String label = c.qualityLabel;
            if (label.isEmpty()) {
                label = c.isQobuz() ? "CD" : c.isNetease() ? "默认" : "标准";
            }
            return new Edition(c.id, label, c.qualityTier, c.audioMode,
                    c.bitDepth, c.sampleRate, c.trackCount, c.explicit, c.year, c.cover);
        }

        String displayLabel() {
            if ("DOLBY_ATMOS".equalsIgnoreCase(audioMode) || qualityLabel.toLowerCase(Locale.ROOT).contains("atmos")) {
                return "Dolby Atmos（空间音频）";
            }
            if ("SONY_360RA".equalsIgnoreCase(audioMode) || qualityLabel.contains("360")) {
                return "360 Reality Audio";
            }
            if ("Max".equalsIgnoreCase(qualityLabel)) return "Max（Hi-Res 无损 FLAC）";
            if ("High".equalsIgnoreCase(qualityLabel)) return "High（CD 16-bit 无损 FLAC）";
            if ("Low".equalsIgnoreCase(qualityLabel)) return "Low（高品 AAC）";
            return qualityLabel.isEmpty() ? "默认规格" : qualityLabel;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("qualityLabel", qualityLabel)
                    .put("qualityTier", qualityTier)
                    .put("audioMode", audioMode)
                    .put("bitDepth", bitDepth)
                    .put("sampleRate", sampleRate)
                    .put("trackCount", trackCount)
                    .put("explicit", explicit)
                    .put("year", year);
        }
    }

    static boolean isPureAudioSpecTag(String raw) {
        return raw != null && PURE_AUDIO_TAG.matcher(raw.trim()).matches();
    }

    static String cleanTitleForGrouping(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (true) {
            String next = TRAILING_AUDIO_PAREN.matcher(s).replaceFirst("").trim();
            if (next.length() == s.length() || next.isEmpty()) break;
            s = next;
        }
        return s;
    }

    private static String norm(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String sourceOf(TidalClient.Collection c) {
        if (c.isQobuz()) return "qobuz";
        if (c.isNetease()) return "netease";
        return "tidal";
    }

    static int baseRank(Edition e) {
        String label = e.qualityLabel.toLowerCase(Locale.ROOT);
        String tier = e.qualityTier.toUpperCase(Locale.ROOT);
        String mode = e.audioMode.toUpperCase(Locale.ROOT);
        if ("DOLBY_ATMOS".equals(mode) || "DOLBY_ATMOS".equals(tier) || label.contains("atmos")) return 15;
        if ("SONY_360RA".equals(mode) || "SONY_360RA".equals(tier) || label.contains("360")) return 10;
        if ("HI_RES_LOSSLESS".equals(tier) || "27".equals(tier) || "max".equals(label) || label.startsWith("hi-res")) {
            return e.sampleRate > 96000 ? 55 : 50;
        }
        if ("7".equals(tier)) return 50;
        if ("LOSSLESS".equals(tier) || "6".equals(tier) || "high".equals(label) || label.startsWith("cd") || "sq".equals(label)) {
            return 40;
        }
        if ("HIGH".equals(tier) || "LOW".equals(tier) || "5".equals(tier) || "low".equals(label) || label.contains("mp3")) {
            return 20;
        }
        return 25;
    }

    private static int compareRankDesc(TidalClient.Collection a, TidalClient.Collection b) {
        Edition ea = Edition.fromCollection(a);
        Edition eb = Edition.fromCollection(b);
        int cmp = Integer.compare(baseRank(eb), baseRank(ea));
        if (cmp != 0) return cmp;
        cmp = Integer.compare(eb.bitDepth, ea.bitDepth);
        if (cmp != 0) return cmp;
        cmp = Integer.compare(eb.sampleRate, ea.sampleRate);
        if (cmp != 0) return cmp;
        return Integer.compare(b.cover.isEmpty() ? 0 : 1, a.cover.isEmpty() ? 0 : 1);
    }

    private static boolean compatible(TidalClient.Collection a, TidalClient.Collection b) {
        int ya = parseYear(a.year);
        int yb = parseYear(b.year);
        if (ya > 0 && yb > 0 && Math.abs(ya - yb) > 1) return false;
        if (a.trackCount > 0 && b.trackCount > 0 && Math.abs(a.trackCount - b.trackCount) > 1) return false;
        return true;
    }

    private static int parseYear(String y) {
        if (y == null || y.length() < 4) return 0;
        try {
            return Integer.parseInt(y.substring(0, 4));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static List<TidalClient.Collection> collapse(List<TidalClient.Collection> items) {
        if (items == null || items.isEmpty()) return items == null ? Collections.emptyList() : items;
        List<List<TidalClient.Collection>> clusters = new ArrayList<>();
        Map<String, List<Integer>> buckets = new HashMap<>();

        for (TidalClient.Collection item : items) {
            if (item == null) continue;
            if (item.kind != TidalClient.Collection.Kind.ALBUM) {
                clusters.add(Collections.singletonList(item));
                continue;
            }
            String cleanTitle = cleanTitleForGrouping(item.title);
            String normTitle = norm(cleanTitle);
            if (normTitle.isEmpty()) {
                clusters.add(Collections.singletonList(item));
                continue;
            }
            String key = sourceOf(item) + "\u0000" + normTitle + "\u0000" + norm(item.albumArtist) + "\u0000" + item.explicit;
            List<Integer> cands = buckets.get(key);
            int target = -1;
            if (cands != null) {
                for (int ci : cands) {
                    boolean ok = true;
                    for (TidalClient.Collection existing : clusters.get(ci)) {
                        if (!compatible(existing, item)) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        target = ci;
                        break;
                    }
                }
            }
            if (target >= 0) {
                clusters.get(target).add(item);
            } else {
                List<TidalClient.Collection> g = new ArrayList<>();
                g.add(item);
                int ci = clusters.size();
                clusters.add(g);
                buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(ci);
            }
        }

        List<TidalClient.Collection> out = new ArrayList<>(clusters.size());
        for (List<TidalClient.Collection> group : clusters) {
            if (group.size() == 1 && group.get(0).kind != TidalClient.Collection.Kind.ALBUM) {
                out.add(group.get(0));
                continue;
            }
            // Flatten any previously collapsed editions so repeated collapse() calls are idempotent.
            Map<String, TidalClient.Collection> byId = new LinkedHashMap<>();
            for (TidalClient.Collection c : group) {
                if (!byId.containsKey(c.id)) byId.put(c.id, c);
            }
            List<TidalClient.Collection> sorted = new ArrayList<>(byId.values());
            sorted.sort(AlbumEditions::compareRankDesc);

            List<Edition> uniqueEditions = new ArrayList<>();
            Map<String, Boolean> seenSpec = new HashMap<>();
            String fallbackCover = "";
            String fallbackYear = "";
            for (TidalClient.Collection c : sorted) {
                if (fallbackCover.isEmpty() && !c.cover.isEmpty()) fallbackCover = c.cover;
                if (fallbackYear.isEmpty() && !c.year.isEmpty()) fallbackYear = c.year;
                List<Edition> sourceEds = c.editions.isEmpty()
                        ? Collections.singletonList(Edition.fromCollection(c)) : c.editions;
                for (Edition ed : sourceEds) {
                    String skey = ed.qualityLabel.toLowerCase(Locale.ROOT) + "|" + ed.audioMode.toUpperCase(Locale.ROOT)
                            + "|" + ed.bitDepth + "|" + ed.sampleRate;
                    if (!seenSpec.containsKey(skey)) {
                        seenSpec.put(skey, Boolean.TRUE);
                        uniqueEditions.add(ed);
                    }
                }
            }
            uniqueEditions.sort((a, b) -> {
                int cmp = Integer.compare(baseRank(b), baseRank(a));
                if (cmp != 0) return cmp;
                cmp = Integer.compare(b.bitDepth, a.bitDepth);
                if (cmp != 0) return cmp;
                return Integer.compare(b.sampleRate, a.sampleRate);
            });

            TidalClient.Collection primary = sorted.get(0);
            String cleanTitle = cleanTitleForGrouping(primary.title);
            List<String> labels = new ArrayList<>();
            for (Edition ed : uniqueEditions) {
                if (!ed.qualityLabel.isEmpty() && !labels.contains(ed.qualityLabel)) {
                    labels.add(ed.qualityLabel);
                }
            }
            String specSummary = String.join(" / ", labels);
            out.add(primary.withEditions(
                    cleanTitle.isEmpty() ? primary.title : cleanTitle,
                    primary.cover.isEmpty() ? fallbackCover : primary.cover,
                    primary.year.isEmpty() ? fallbackYear : primary.year,
                    uniqueEditions,
                    specSummary));
        }
        return out;
    }

    /** Pick the edition matching a batch priority strategy (Max / High / Low). */
    static Edition pickForStrategy(TidalClient.Collection album, int strategy) {
        List<Edition> list = album.editions.isEmpty()
                ? Collections.singletonList(Edition.fromCollection(album)) : album.editions;
        if (list.size() == 1 || strategy == STRATEGY_MAX) {
            return list.get(0);
        }
        if (strategy == STRATEGY_HIGH) {
            for (Edition ed : list) {
                if (baseRank(ed) == 40) return ed;
            }
            for (Edition ed : list) {
                if (baseRank(ed) >= 40) return ed;
            }
            return list.get(0);
        }
        // STRATEGY_LOW
        for (Edition ed : list) {
            if (baseRank(ed) == 20) return ed;
        }
        // Fallback to lowest stereo edition
        Edition best = list.get(list.size() - 1);
        for (int i = list.size() - 1; i >= 0; i--) {
            Edition ed = list.get(i);
            if ("STEREO".equalsIgnoreCase(ed.audioMode)) return ed;
        }
        return best;
    }

    /** Map an edition to Android's DownloadTasks quality index (3=Max, 0=High, 1=Low, 4=Highest). */
    static int downloadQualityFor(Edition ed) {
        if (ed == null) return DownloadTasks.HIGHEST;
        int r = baseRank(ed);
        if (r >= 50) return 3;
        if (r == 40) return 0;
        if (r == 20) return 1;
        return DownloadTasks.HIGHEST;
    }

    /** Map an edition to the server/remote quality protocol token. */
    static String remoteQualityToken(Edition ed) {
        if (ed == null) return "BEST";
        if (!ed.qualityTier.isEmpty()) return ed.qualityTier;
        int r = baseRank(ed);
        if (r >= 50) return "HI_RES_LOSSLESS";
        if (r == 40) return "LOSSLESS";
        if (r == 20) return "HIGH";
        return "BEST";
    }

    static String formatQobuzQuality(int bitDepth, int sampleRate, boolean hires, boolean streamable) {
        if (hires || bitDepth > 16 || sampleRate > 48000) {
            if (bitDepth > 0 && sampleRate > 0) {
                return "Hi-Res " + bitDepth + "/" + formatKhz(sampleRate) + "k";
            }
            return "Hi-Res";
        }
        if (bitDepth >= 16 && sampleRate > 0) {
            return "CD " + bitDepth + "/" + formatKhz(sampleRate) + "k";
        }
        if (bitDepth >= 16 || streamable) return "CD";
        return "";
    }

    private static String formatKhz(int sampleRate) {
        if (sampleRate % 1000 == 0) return String.valueOf(sampleRate / 1000);
        double khz = sampleRate / 1000.0;
        return String.format(Locale.ROOT, "%.1f", khz).replaceAll("\\.0$", "");
    }
}
