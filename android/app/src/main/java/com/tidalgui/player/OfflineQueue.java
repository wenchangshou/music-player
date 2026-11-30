package com.tidalgui.player;

import java.util.function.IntPredicate;

/** Visit each candidate at most once, including when repeat-all wraps at either end. */
final class OfflineQueue {
    private OfflineQueue() {}

    static int find(int size, int start, int step, boolean wrap, IntPredicate playable) {
        if (start < 0 || start >= size || (step != 1 && step != -1 && step != 0)) return -1;
        int index = start;
        for (int checked = 0; checked < size; checked++) {
            if (playable.test(index)) return index;
            if (step == 0) break;
            index += step;
            if (index < 0 || index >= size) {
                if (!wrap) break;
                index = step > 0 ? 0 : size - 1;
            }
        }
        return -1;
    }
}
