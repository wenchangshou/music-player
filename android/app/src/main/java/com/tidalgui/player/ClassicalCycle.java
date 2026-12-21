package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Ordered programmes from the guide. Never fill a missing part from a different release. */
final class ClassicalCycle {
    final String title;
    final ClassicalGuide.Composer composer;
    final List<ClassicalGuide.Work> parts = new ArrayList<>();
    final List<String> labels = new ArrayList<>();
    final List<Integer> counts = new ArrayList<>();

    ClassicalCycle(JSONObject json, ClassicalGuide guide) throws JSONException {
        title = json.getString("title");
        composer = guide.composers.get(json.getString("composerKey"));
        if (composer == null) return;
        JSONArray items = json.getJSONArray("parts");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String code = item.getString("code");
            int movements = item.getInt("movements");
            ClassicalGuide.Work part = null;
            for (ClassicalGuide.Work work : composer.works) if (work.code.equals(code)) part = work;
            if (part == null || part.codes.isEmpty() || parts.contains(part) || movements <= 0) {
                parts.clear();
                return;
            }
            parts.add(part);
            labels.add(item.getString("label"));
            counts.add(movements);
        }
    }

    static final class Edition {
        final ClassicalMeta.PerformanceEntry first;
        final List<TidalClient.Track> tracks = new ArrayList<>();
        final Set<Long> ids = new HashSet<>();
        long duration;

        Edition(ClassicalMeta.PerformanceEntry first) {
            this.first = first;
        }
    }

    List<Edition> completeEditions(ClassicalGuide.Index library) {
        if (parts.isEmpty()) return Collections.emptyList();
        Map<String, Edition> releases = new LinkedHashMap<>();
        for (int i = 0; i < parts.size(); i++) {
            ClassicalGuide.Work part = parts.get(i);
            Map<String, ClassicalMeta.PerformanceEntry> candidates = new LinkedHashMap<>();
            Set<String> ambiguous = new HashSet<>();
            for (ClassicalMeta.WorkEntry entry : library.recordings(part)) {
                for (ClassicalMeta.PerformanceEntry recording : entry.performances) {
                    String key = releaseKey(recording, part, counts.get(i));
                    if (key == null) continue;
                    ClassicalMeta.PerformanceEntry previous = candidates.put(key, recording);
                    if (previous != null && !sameTracks(previous, recording)) ambiguous.add(key);
                }
            }
            candidates.keySet().removeAll(ambiguous);
            if (i == 0) {
                for (String key : candidates.keySet()) releases.put(key, new Edition(candidates.get(key)));
            } else {
                releases.keySet().retainAll(candidates.keySet());
            }
            for (String key : new ArrayList<>(releases.keySet())) {
                Edition edition = releases.get(key);
                ClassicalMeta.PerformanceEntry partRecording = candidates.get(key);
                for (TidalClient.Track track : partRecording.tracks) {
                    if (!edition.ids.add(track.id)) {
                        releases.remove(key);
                        break;
                    }
                    edition.tracks.add(track);
                }
                if (partRecording.totalDurationSeconds <= 0) edition.duration = -1;
                else if (edition.duration >= 0) edition.duration += partRecording.totalDurationSeconds;
            }
            if (releases.isEmpty()) break;
        }
        List<Edition> unique = new ArrayList<>();
        Set<Set<Long>> seen = new HashSet<>();
        for (Edition edition : releases.values()) if (seen.add(edition.ids)) unique.add(edition);
        return unique;
    }

    private static boolean sameTracks(ClassicalMeta.PerformanceEntry a, ClassicalMeta.PerformanceEntry b) {
        for (int i = 0; i < a.tracks.size(); i++) {
            if (a.tracks.get(i).id != b.tracks.get(i).id) return false;
        }
        return true;
    }

    private static String releaseKey(ClassicalMeta.PerformanceEntry performance, ClassicalGuide.Work part, int count) {
        if (performance.rehearsal() || performance.tracks.size() != count || performance.movementLabels.size() != count
                || performance.performerLine.trim().isEmpty()) return null;
        String key = null;
        for (int i = 0; i < count; i++) {
            TidalClient.Track track = performance.tracks.get(i);
            if (track.id == 0 || !hasWorkNumber(track, part)) return null;
            int movement = ClassicalMeta.explicitMovementNumber(track, performance.movementLabels.get(i));
            if (movement != i + 1) return null;

            String album = track.origAlbum().trim();
            String albumKey = track.payload.optString("albumKey", track.payload.optString("album_key"));
            String recordingKey = track.payload.optString("recordingKey", track.payload.optString("recording_key"));
            if (track.albumId == 0 && albumKey.isEmpty() && recordingKey.isEmpty() && album.isEmpty()) return null;
            String artist = track.payload.optString("album_artist", track.payload.optString("albumArtist"));
            String current = String.join("\0", performance.key, recordingKey, albumKey, String.valueOf(track.albumId),
                    album, track.payload.optString("cloud_folder"), performance.year, performance.label,
                    artist, track.origArtist(), performance.performerLine).toLowerCase(Locale.ROOT);
            if (key != null && !current.equals(key)) return null;
            key = current;
        }
        return key;
    }

    static boolean hasWorkNumber(TidalClient.Track track, ClassicalGuide.Work part) {
        Set<String> explicit = new HashSet<>();
        for (String source : new String[]{track.payload.optString("work"), track.title, track.rawOrigTitle()}) {
            explicit.addAll(ClassicalGuide.catalogueCodes(source));
        }
        return !explicit.isEmpty() && part.codes.containsAll(explicit);
    }
}
