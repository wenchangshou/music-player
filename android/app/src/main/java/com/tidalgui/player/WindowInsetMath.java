package com.tidalgui.player;

/**
 * Pure safe-inset geometry used by {@link MainActivity} to prevent double top/bottom blank gaps
 * whenever Android's {@code DecorView} (or an OEM window mode) already offsets the content tree.
 */
final class WindowInsetMath {
    private WindowInsetMath() {}

    /**
     * Returns the remaining padding {@code root} still needs along one edge so that
     * {@code alreadyOffset + residual == max(alreadyOffset, systemInset)}.
     */
    static int residual(int systemInset, int alreadyOffset) {
        return Math.max(0, Math.max(0, systemInset) - Math.max(0, alreadyOffset));
    }

    /**
     * Resolves {@code [left, top, right, bottom]} padding for {@code root} given the window's
     * safe insets and {@code root}'s laid-out bounds inside {@code DecorView}.
     * When {@code decor} or {@code root} has not been laid out yet, the full safe insets are kept.
     */
    static int[] resolvePadding(
            int safeLeft, int safeTop, int safeRight, int safeBottom,
            int rootLeftInDecor, int rootTopInDecor, int rootWidth, int rootHeight,
            int decorWidth, int decorHeight) {
        int offsetLeft = 0;
        int offsetTop = 0;
        int offsetRight = 0;
        int offsetBottom = 0;
        if (decorWidth > 0 && decorHeight > 0 && rootWidth > 0 && rootHeight > 0) {
            offsetLeft = Math.max(0, rootLeftInDecor);
            offsetTop = Math.max(0, rootTopInDecor);
            offsetRight = Math.max(0, decorWidth - (rootLeftInDecor + rootWidth));
            offsetBottom = Math.max(0, decorHeight - (rootTopInDecor + rootHeight));
        }
        return new int[] {
                residual(safeLeft, offsetLeft),
                residual(safeTop, offsetTop),
                residual(safeRight, offsetRight),
                residual(safeBottom, offsetBottom)
        };
    }
}
