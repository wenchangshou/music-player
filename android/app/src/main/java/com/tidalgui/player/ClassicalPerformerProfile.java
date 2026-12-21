package com.tidalgui.player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A projection of the selected artist's credited recordings, before any work display grouping. */
final class ClassicalPerformerProfile {
    static final class Recording {
        final ClassicalMeta.WorkEntry work;
        final ClassicalMeta.PerformanceEntry performance;

        Recording(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry performance) {
            this.work = work;
            this.performance = performance;
        }
    }

    static final class Group {
        final String key, name;
        final ClassicalMeta.PerformerEntry partner; // null for a composer
        final List<Recording> recordings = new ArrayList<>();

        Group(String key, String name, ClassicalMeta.PerformerEntry partner) {
            this.key = key;
            this.name = name;
            this.partner = partner;
        }

        String summary() {
            return partner == null ? recordings.size() + " 个录音"
                    : partner.role + " · " + recordings.size() + " 个共同录音";
        }
    }

    final ClassicalMeta.PerformerEntry artist;
    final List<Group> partners;
    final List<Group> composers;
    final List<Recording> recordings = new ArrayList<>();
    final int recordingCount;

    ClassicalPerformerProfile(ClassicalMeta.PerformerEntry artist) {
        this.artist = artist;
        Map<String, Group> byPartner = new LinkedHashMap<>();
        Map<String, Group> byComposer = new LinkedHashMap<>();
        Set<Set<Long>> seenTracks = new HashSet<>();
        for (ClassicalMeta.WorkEntry work : artist.works) {
            for (ClassicalMeta.PerformanceEntry version : work.performances) {
                if (version.tracks.isEmpty() || !credited(version, artist.key)) continue;
                Set<Long> ids = new HashSet<>();
                for (TidalClient.Track track : version.tracks) ids.add(track.id);
                if (!ids.contains(0L) && !seenTracks.add(ids)) continue;
                Recording recording = new Recording(work, version);
                recordings.add(recording);
                Set<String> credits = new HashSet<>();
                credits.add(artist.key);
                for (ClassicalMeta.PerformerEntry other : version.contributors) {
                    if (other.key.isEmpty() || !credits.add(other.key)) continue;
                    byPartner.computeIfAbsent(other.key, key -> new Group(key, other.name, other))
                            .recordings.add(recording);
                }
                if (!work.composerKey.isEmpty() && !work.composer.isEmpty()
                        && !"other_classical".equals(work.composerKey) && !"unknown".equals(work.composerKey)) {
                    byComposer.computeIfAbsent(work.composerKey, key -> new Group(key,
                            ClassicalMeta.composerProfile(key, work.composer).primaryName, null))
                            .recordings.add(recording);
                }
            }
        }
        recordingCount = recordings.size();
        partners = ranked(byPartner);
        composers = ranked(byComposer);
    }

    private static List<Group> ranked(Map<String, Group> groups) {
        List<Group> list = new ArrayList<>(groups.values());
        list.sort((a, b) -> {
            int count = Integer.compare(b.recordings.size(), a.recordings.size());
            return count != 0 ? count : a.name.compareToIgnoreCase(b.name);
        });
        return list;
    }

    private static boolean credited(ClassicalMeta.PerformanceEntry recording, String performerKey) {
        for (ClassicalMeta.PerformerEntry credit : recording.contributors) {
            if (credit.key.equals(performerKey)) return true;
        }
        return false;
    }

    /** Keep the exact edition in first position when an artist has recorded the work more than once. */
    static ClassicalMeta.PerformanceEntry selected(ClassicalMeta.WorkEntry work, String performerKey, Long sampleId) {
        if (performerKey == null) return null;
        if (sampleId != null && sampleId != 0) {
            for (ClassicalMeta.PerformanceEntry version : work.performances) {
                if (version.sample() != null && version.sample().id == sampleId && credited(version, performerKey)) {
                    return version;
                }
            }
        }
        return work.recordingBy(performerKey);
    }
}
