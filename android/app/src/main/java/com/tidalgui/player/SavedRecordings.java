package com.tidalgui.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Match downloaded movements against each recording in the full catalogue. */
final class SavedRecordings {
    static final class Recording {
        final String title;
        final List<TidalClient.Track> saved = new ArrayList<>();
        final List<TidalClient.Track> missing = new ArrayList<>();

        Recording(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry performance, Set<Long> ids) {
            title = work.composer + " · " + work.title + "\n" + performance.album
                    + (performance.performerLine.isEmpty() ? "" : " · " + performance.performerLine);
            for (TidalClient.Track t : performance.tracks) {
                (ids.contains(Math.abs(t.id)) ? saved : missing).add(t);
            }
        }
    }

    final List<Recording> versions = new ArrayList<>();
    final Map<String, List<Recording>> byComposer = new LinkedHashMap<>();
    final Map<String, List<Recording>> byPerformer = new LinkedHashMap<>();
    int works;
    int complete;

    SavedRecordings(ClassicalMeta.Catalogue catalogue, Set<Long> ids) {
        for (ClassicalMeta.WorkEntry work : catalogue.works) {
            int count = versions.size();
            for (ClassicalMeta.PerformanceEntry perf : work.performances) {
                Recording recording = new Recording(work, perf, ids);
                if (recording.saved.isEmpty()) continue;
                if (recording.missing.isEmpty()) complete++;
                versions.add(recording);
                byComposer.computeIfAbsent(work.composer, k -> new ArrayList<>()).add(recording);
                for (ClassicalMeta.PerformerEntry p : perf.contributors) {
                    byPerformer.computeIfAbsent(p.role + " · " + p.name, k -> new ArrayList<>()).add(recording);
                }
            }
            if (count != versions.size()) works++;
        }
    }
}
