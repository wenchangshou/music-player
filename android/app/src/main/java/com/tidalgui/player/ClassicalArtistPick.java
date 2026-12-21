package com.tidalgui.player;

import org.json.JSONObject;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A listening cue may name one catalogue work. Never substitute somebody else's performance. */
final class ClassicalArtistPick {
    final String workKey, title;
    final int movements;

    private ClassicalArtistPick(String workKey, String title, int movements) {
        this.workKey = workKey;
        this.title = title;
        this.movements = movements;
    }

    static ClassicalArtistPick parse(JSONObject json) {
        if (json == null) return null;
        String key = json.optString("workKey").trim();
        String title = json.optString("title").trim();
        int count = json.has("movements") ? json.optInt("movements", -1) : 0;
        if (title.isEmpty() || !key.matches("[a-z0-9_]+::(?:cat:[a-z]+[0-9][a-z0-9#]*|title:.+)")
                || (json.has("movements") && count < 1)) return null;
        return new ClassicalArtistPick(key, title, count);
    }

    ClassicalPerformerProfile.Recording select(ClassicalMeta.PerformerEntry artist,
                                               List<ClassicalPerformerProfile.Recording> visible) {
        for (ClassicalPerformerProfile.Recording recording : visible) {
            ClassicalMeta.WorkEntry work = recording.work;
            if (!workKey.equals(work.key) || !workKey.startsWith(work.composerKey + "::")) continue;
            ClassicalMeta.PerformanceEntry take = recording.performance;
            if (!work.performances.contains(take) || !artist.works.contains(work)) continue;
            boolean credited = false;
            for (ClassicalMeta.PerformerEntry contributor : take.contributors) {
                if (artist.key.equals(contributor.key)) {
                    credited = true;
                    break;
                }
            }
            if (credited && complete(workKey, take, movements)) return recording;
        }
        return null;
    }

    private static final Pattern REHEARSAL = Pattern.compile("(?i)\\brehearsals?\\b|排[练練]");

    static boolean complete(String workKey, ClassicalMeta.PerformanceEntry version, int movements) {
        if (version.key.trim().isEmpty() || version.rehearsal() || version.tracks.isEmpty()) return false;
        if (movements > 0 && version.tracks.size() != movements) return false;
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < version.tracks.size(); i++) {
            TidalClient.Track track = version.tracks.get(i);
            if (track.id == 0 || !ids.add(track.id) || track.payload.optBoolean("rehearsal")
                    || REHEARSAL.matcher(track.title).find() || REHEARSAL.matcher(track.rawOrigTitle()).find()
                    || conflictingCode(workKey, track)) return false;
            if (movements > 0) {
                String label = i < version.movementLabels.size() ? version.movementLabels.get(i) : "";
                int index = movementNumber(workKey, track, label);
                if (index != i + 1 && !(movements == 1 && index == 0)) return false;
            }
        }
        return true;
    }

    // An album may give the catalogue number once while tracks only name the movements.
    // Reject an explicitly different number in that catalogue, including opus subnumbers.
    private static boolean conflictingCode(String workKey, TidalClient.Track track) {
        int delimiter = workKey.indexOf("::cat:");
        if (delimiter < 0) return false;
        String expected = workKey.substring(delimiter + 6).replace("#", "");
        String main = expected.replaceFirst("no[0-9]+[a-z]?$", "");
        String family = main.replaceFirst("[0-9].*$", "");
        for (String text : new String[]{track.payload.optString("work"), track.title, track.rawOrigTitle()}) {
            if (text.isEmpty()) continue;
            for (String code : ClassicalGuide.catalogueCodes(text)) {
                if (!family.equals(code.replaceFirst("[0-9].*$", ""))) continue;
                if (!expected.equals(code) && !main.equals(code)) return true;
                if (main.equals(code) && !main.equals(expected) && workKey.contains("#no")) {
                    String derived = ClassicalMeta.buildWorkKey(workKey.substring(0, delimiter), text);
                    if (derived.contains("#no") && !derived.replace("#", "").equals(workKey.replace("#", ""))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // In Goldberg, variation 1 is track 2. The two Arias are different positions in the score.
    private static final Pattern GOLDBERG = Pattern.compile(
            "(?i)(?:^|:)\\s*(?:(?:variatio[n]?|var\\.?|变奏)\\s*(\\d{1,3})(?!\\d)"
                    + "|(aria\\b|咏叹调)(?:\\s*(da\\s+capo|\\(返始\\)))?)");

    static int movementNumber(String workKey, TidalClient.Track track, String label) {
        int number = ClassicalMeta.explicitMovementNumber(track, label);
        if (!"bach::cat:bwv988".equals(workKey) || number < 0) return number;
        for (String value : new String[]{track.payload.optString("part"), track.payload.optString("movementLabel"),
                label, track.title, track.rawOrigTitle()}) {
            Matcher marker = GOLDBERG.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC));
            if (!marker.find()) continue;
            int found;
            if (marker.group(1) != null) {
                int variation = Integer.parseInt(marker.group(1));
                if (variation < 1 || variation > 30) return -1;
                found = variation + 1;
            } else found = marker.group(3) == null ? 1 : 32;
            if (number != 0 && number != found) return -1;
            number = found;
        }
        return number;
    }
}
