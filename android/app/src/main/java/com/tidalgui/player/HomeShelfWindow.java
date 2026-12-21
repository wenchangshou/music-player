package com.tidalgui.player;

/** Keep one adjacent card ready on either side of a horizontally scrolling shelf. */
final class HomeShelfWindow {
    // The initial viewport can only be narrower than the screen once insets are
    // applied. If the shelf shrank, bind the entire right edge, even when x clamps to 0.
    static int initial(int saved, int screen, int stride, int count, int gap) {
        return Math.max(0, Math.min(saved, count * stride - gap - screen));
    }

    static int start(int x, int stride) {
        return Math.max(0, x / stride - 1);
    }

    static int end(int x, int viewport, int stride, int count) {
        return Math.min(count, (Math.max(0, x) + viewport + stride - 1) / stride + 1);
    }

    private HomeShelfWindow() {}
}
