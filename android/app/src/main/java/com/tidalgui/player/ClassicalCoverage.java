package com.tidalgui.player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A catalogue check on one performance. Disc and track positions are never movement numbers. */
final class ClassicalCoverage {
    enum Status { COMPLETE, PARTIAL, UNKNOWN, REHEARSAL }
    final Status status;
    final String label;
    private final int[] numbers;

    private ClassicalCoverage(Status status, String label, int[] numbers) {
        this.status = status;
        this.label = label;
        this.numbers = numbers;
    }

    static ClassicalCoverage inspect(ClassicalMeta.PerformanceEntry take, int expected) {
        if (take.rehearsal()) return new ClassicalCoverage(Status.REHEARSAL, "排练", null);
        int size = take.tracks.size();
        ClassicalCoverage unknown = new ClassicalCoverage(Status.UNKNOWN, size + " 轨 · 分轨待核", null);
        if (size == 0 || size > expected || take.movementLabels.size() != size) return unknown;
        Set<Long> ids = new HashSet<>();
        int[] numbers = new int[size];
        List<String> included = new ArrayList<>(), missing = new ArrayList<>();
        int previous = 0;
        for (int i = 0; i < size; i++) {
            TidalClient.Track track = take.tracks.get(i);
            int n = ClassicalMeta.explicitMovementNumber(track, take.movementLabels.get(i));
            if (track.id == 0 || !ids.add(track.id) || n <= previous || n > expected) return unknown;
            for (int k = previous + 1; k < n; k++) missing.add(String.valueOf(k));
            numbers[i] = previous = n;
            included.add(String.valueOf(n));
        }
        if (size == expected) return new ClassicalCoverage(Status.COMPLETE, expected + " 个乐章齐全", numbers);
        for (int k = previous + 1; k <= expected; k++) missing.add(String.valueOf(k));
        String label = included.size() < missing.size() ? "收录第 " + String.join("、", included)
                : "未见第 " + String.join("、", missing);
        return new ClassicalCoverage(Status.PARTIAL, label + " 乐章", numbers);
    }

    int numberAt(int index) {
        return numbers == null ? index + 1 : numbers[index];
    }

    static String action(ClassicalCoverage check) {
        if (check == null) return "播放录音";
        switch (check.status) {
            case COMPLETE: return "整曲连播";
            case PARTIAL: return "播放选段";
            case REHEARSAL: return "播放排练";
            default: return "播放录音";
        }
    }
}
