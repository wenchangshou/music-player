package com.tidalgui.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Roon-inspired Classical Hall logic shared by Android native screens and unit tests:
 * <ul>
 *   <li>Non-destructive multi-edition sorting (default, duration, year, Hi-Res/DSD quality);</li>
 *   <li>Opera Act / Book / Disc movement section detection;</li>
 *   <li>Related Works Roaming ({@code sameComposer}, {@code samePerformer}, {@code samePeer});</li>
 *   <li>Value models for personal listening notes &amp; album PDF booklets.</li>
 * </ul>
 */
final class ClassicalRoonHelper {
    private ClassicalRoonHelper() {}

    enum EditionSort {
        DEFAULT("默认"),
        DURATION_ASC("时长 短→长"),
        DURATION_DESC("时长 长→短"),
        YEAR_ASC("年份 早→晚"),
        YEAR_DESC("年份 晚→早"),
        HIRES("音质优先");

        final String label;

        EditionSort(String label) {
            this.label = label;
        }
    }

    static final class RecordingNote {
        final String workKey;
        final String recordingKey;
        final String note;
        final int rating;
        final long updatedAt;
        final String workTitle;
        final String composer;
        final String performerLine;
        final String album;

        RecordingNote(String workKey, String recordingKey, String note, int rating, long updatedAt,
                      String workTitle, String composer, String performerLine, String album) {
            this.workKey = workKey == null ? "" : workKey;
            this.recordingKey = recordingKey == null ? "" : recordingKey;
            this.note = note == null ? "" : note;
            this.rating = Math.max(0, Math.min(5, rating));
            this.updatedAt = updatedAt;
            this.workTitle = workTitle == null ? "" : workTitle;
            this.composer = composer == null ? "" : composer;
            this.performerLine = performerLine == null ? "" : performerLine;
            this.album = album == null ? "" : album;
        }

        boolean isEmpty() {
            return note.trim().isEmpty() && rating <= 0;
        }
    }

    static final class BookletInfo {
        final long trackId;
        final String name;
        final String scope;
        final String url;
        final long size;

        BookletInfo(long trackId, String name, String scope, String url, long size) {
            this.trackId = trackId;
            this.name = name == null ? "" : name;
            this.scope = scope == null ? "dir" : scope;
            this.url = url == null ? "" : url;
            this.size = Math.max(0L, size);
        }
    }

    static final class RelatedWorks {
        final List<ClassicalMeta.WorkEntry> sameComposer;
        final String performerKey;
        final String performerName;
        final String performerRole;
        final List<ClassicalMeta.WorkEntry> samePerformer;
        final String samePeerTitle;
        final List<ClassicalMeta.WorkEntry> samePeer;

        RelatedWorks(List<ClassicalMeta.WorkEntry> sameComposer,
                     String performerKey, String performerName, String performerRole,
                     List<ClassicalMeta.WorkEntry> samePerformer,
                     String samePeerTitle, List<ClassicalMeta.WorkEntry> samePeer) {
            this.sameComposer = sameComposer;
            this.performerKey = performerKey == null ? "" : performerKey;
            this.performerName = performerName == null ? "" : performerName;
            this.performerRole = performerRole == null ? "" : performerRole;
            this.samePerformer = samePerformer;
            this.samePeerTitle = samePeerTitle == null ? "" : samePeerTitle;
            this.samePeer = samePeer;
        }

        boolean isEmpty() {
            return sameComposer.isEmpty() && samePerformer.isEmpty() && samePeer.isEmpty();
        }
    }

    private static final Pattern YEAR_RE = Pattern.compile("\\b(19\\d{2}|20\\d{2})\\b");
    private static final Pattern ACT_RE = Pattern.compile("\\b(?:Act|Akt|Atto|Tableau)\\s+([IVX]+|\\d+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CN_ACT_RE = Pattern.compile("第\\s*([一二三四五六七八九十\\d]+)\\s*幕");
    private static final Pattern BOOK_RE = Pattern.compile("\\b(?:Book|Part|Parte|Teil)\\s+([IVX]+|\\d+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROLOGUE_RE = Pattern.compile("\\b(?:Prologue|Prologo|Vorspiel)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern EPILOGUE_RE = Pattern.compile("\\b(?:Epilogue|Epilogo)\\b", Pattern.CASE_INSENSITIVE);

    static String noteStorageKey(String workKey, String recordingKey) {
        return (workKey == null ? "" : workKey.trim()) + "\0" + (recordingKey == null ? "" : recordingKey.trim());
    }

    static int yearNumber(ClassicalMeta.PerformanceEntry p) {
        if (p == null) return 0;
        Matcher m = YEAR_RE.matcher(p.year + " " + p.album);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    static int audioRank(ClassicalMeta.PerformanceEntry p) {
        if (p == null) return 0;
        TidalClient.Track t = p.sample();
        if (t == null) return 0;
        String codec = t.payload.optString("codec", "").toUpperCase(Locale.ROOT);
        String badge = t.payload.optString("audioBadge", "").toUpperCase(Locale.ROOT);
        String summary = (codec + " " + badge).toUpperCase(Locale.ROOT);
        if (summary.contains("DSD") || summary.contains("DSF") || summary.contains("DFF")) return 500_000;
        int bd = t.payload.optInt("bitDepth", t.payload.optInt("bit_depth", 0));
        int sr = t.payload.optInt("sampleRate", t.payload.optInt("sample_rate", 0));
        boolean lossless = t.payload.optBoolean("lossless", false);
        boolean hiRes = bd >= 24 || sr > 48000 || summary.contains("HI-RES") || summary.contains("24BIT") || summary.contains("24-BIT");
        return (hiRes ? 100_000 : 0) + Math.max(bd, lossless ? 16 : 8) * 1000 + (sr / 100);
    }

    static List<ClassicalMeta.PerformanceEntry> sortEditions(List<ClassicalMeta.PerformanceEntry> list, EditionSort mode) {
        List<ClassicalMeta.PerformanceEntry> out = new ArrayList<>(list == null ? Collections.emptyList() : list);
        if (mode == null || mode == EditionSort.DEFAULT || out.size() < 2) return out;
        switch (mode) {
            case DURATION_ASC:
                out.sort(Comparator.comparingLong(p -> p.totalDurationSeconds > 0 ? p.totalDurationSeconds : Long.MAX_VALUE));
                break;
            case DURATION_DESC:
                out.sort((a, b) -> Long.compare(b.totalDurationSeconds, a.totalDurationSeconds));
                break;
            case YEAR_ASC:
                out.sort(Comparator.comparingInt(p -> {
                    int y = yearNumber(p);
                    return y > 0 ? y : 9999;
                }));
                break;
            case YEAR_DESC:
                out.sort((a, b) -> Integer.compare(yearNumber(b), yearNumber(a)));
                break;
            case HIRES:
                out.sort((a, b) -> Integer.compare(audioRank(b), audioRank(a)));
                break;
            default:
                break;
        }
        return out;
    }

    static String extractSectionGroup(TidalClient.Track track, String movementLabel) {
        String[] texts = {
                track == null ? "" : track.title,
                track == null ? "" : track.payload.optString("part", ""),
                movementLabel == null ? "" : movementLabel
        };
        for (String txt : texts) {
            if (txt == null || txt.isEmpty()) continue;
            Matcher mAct = ACT_RE.matcher(txt);
            if (mAct.find()) return "Act " + mAct.group(1).toUpperCase(Locale.ROOT);
            Matcher mCn = CN_ACT_RE.matcher(txt);
            if (mCn.find()) return "第" + mCn.group(1) + "幕";
            Matcher mBook = BOOK_RE.matcher(txt);
            if (mBook.find()) return mBook.group(0).replaceAll("\\s+", " ");
            if (PROLOGUE_RE.matcher(txt).find()) return "序幕 · Prologue";
            if (EPILOGUE_RE.matcher(txt).find()) return "尾声 · Epilogue";
        }
        if (track != null) {
            int disc = track.payload.optInt("discNumber", track.payload.optInt("disc_number", 0));
            if (disc > 0) return "Disc " + disc;
        }
        return "";
    }

    static boolean hasDistinctSections(List<TidalClient.Track> tracks, List<String> movementLabels) {
        if (tracks == null || tracks.size() < 2) return false;
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < tracks.size(); i++) {
            String ml = movementLabels != null && i < movementLabels.size() ? movementLabels.get(i) : "";
            String g = extractSectionGroup(tracks.get(i), ml);
            if (!g.isEmpty()) {
                seen.add(g);
                if (seen.size() >= 2) return true;
            }
        }
        return false;
    }

    static RelatedWorks buildRelated(ClassicalMeta.Catalogue cat, ClassicalMeta.WorkEntry work) {
        if (cat == null || work == null) {
            return new RelatedWorks(Collections.emptyList(), "", "", "", Collections.emptyList(), "", Collections.emptyList());
        }
        // 1. Same composer other works
        List<ClassicalMeta.WorkEntry> sameComp = new ArrayList<>();
        if (work.composerKey != null && !work.composerKey.isEmpty() && !"other_classical".equals(work.composerKey)) {
            for (ClassicalMeta.WorkEntry ow : cat.works) {
                if (!ow.key.equals(work.key) && work.composerKey.equals(ow.composerKey)) {
                    sameComp.add(ow);
                }
            }
        }
        sameComp.sort((a, b) -> {
            int mv = Boolean.compare(b.performances.size() > 1, a.performances.size() > 1);
            if (mv != 0) return mv;
            int vc = Integer.compare(b.performances.size(), a.performances.size());
            if (vc != 0) return vc;
            return Integer.compare(b.totalTracks(), a.totalTracks());
        });
        if (sameComp.size() > 6) sameComp = new ArrayList<>(sameComp.subList(0, 6));

        // 2. Same lead conductor / soloist other works
        ClassicalMeta.PerformerEntry lead = null;
        if (!work.performances.isEmpty()) {
            ClassicalMeta.PerformanceEntry primary = work.performances.get(0);
            for (ClassicalMeta.PerformerEntry c : primary.contributors) {
                if ("指挥".equals(c.role)) { lead = c; break; }
            }
            if (lead == null) {
                for (ClassicalMeta.PerformerEntry c : primary.contributors) {
                    if ("演绎".equals(c.role) || "演奏家".equals(c.role) || "独奏".equals(c.role)) { lead = c; break; }
                }
            }
            if (lead == null && !primary.contributors.isEmpty()) {
                lead = primary.contributors.get(0);
            }
        }
        List<ClassicalMeta.WorkEntry> samePerf = new ArrayList<>();
        String perfKey = "";
        String perfName = "";
        String perfRole = "";
        if (lead != null) {
            perfKey = lead.key;
            perfName = lead.name;
            perfRole = lead.role;
            ClassicalMeta.PerformerEntry fullPerf = cat.performerByKey.get(lead.key);
            if (fullPerf != null) {
                for (ClassicalMeta.WorkEntry ow : fullPerf.works) {
                    if (!ow.key.equals(work.key)) samePerf.add(ow);
                }
            }
            samePerf.sort((a, b) -> {
                int sc = Boolean.compare(work.composerKey.equals(b.composerKey), work.composerKey.equals(a.composerKey));
                if (sc != 0) return sc;
                return Integer.compare(b.performances.size(), a.performances.size());
            });
            if (samePerf.size() > 6) samePerf = new ArrayList<>(samePerf.subList(0, 6));
        }

        // 3. Same label or same era other-composer works
        String leadLabel = work.performances.isEmpty() ? "" : work.performances.get(0).label;
        String workEra = ClassicalMeta.composerProfile(work.composerKey, work.composer).era;
        List<ClassicalMeta.WorkEntry> peer = new ArrayList<>();
        for (ClassicalMeta.WorkEntry ow : cat.works) {
            if (ow.key.equals(work.key) || work.composerKey.equals(ow.composerKey)) continue;
            boolean matchLabel = !leadLabel.isEmpty() && hasLabel(ow, leadLabel);
            boolean matchEra = !workEra.isEmpty() && workEra.equals(ClassicalMeta.composerProfile(ow.composerKey, ow.composer).era);
            if (matchLabel || matchEra) peer.add(ow);
        }
        final String fl = leadLabel;
        peer.sort((a, b) -> {
            int lb = Boolean.compare(!fl.isEmpty() && hasLabel(b, fl), !fl.isEmpty() && hasLabel(a, fl));
            if (lb != 0) return lb;
            return Integer.compare(b.performances.size(), a.performances.size());
        });
        if (peer.size() > 6) peer = new ArrayList<>(peer.subList(0, 6));
        String peerTitle = !leadLabel.isEmpty()
                ? leadLabel + " 厂牌与同期推荐"
                : (!workEra.isEmpty() ? "同为" + workEra + "时期推荐" : "馆藏同期延伸");

        return new RelatedWorks(sameComp, perfKey, perfName, perfRole, samePerf, peerTitle, peer);
    }

    private static boolean hasLabel(ClassicalMeta.WorkEntry w, String label) {
        for (ClassicalMeta.PerformanceEntry p : w.performances) {
            if (label.equalsIgnoreCase(p.label)) return true;
        }
        return false;
    }

    static String starsText(int rating) {
        int r = Math.max(0, Math.min(5, rating));
        if (r == 0) return "";
        StringBuilder sb = new StringBuilder(r);
        for (int i = 0; i < r; i++) sb.append('★');
        return sb.toString();
    }
}
