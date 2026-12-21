package com.tidalgui.player;

import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;

import androidx.media3.common.util.UnstableApi;

import java.util.function.IntFunction;

/**
 * A fixed-pitch section inside the existing page ScrollView. Headers and toolbars
 * keep their natural heights. Only the intersecting rows and a small margin are
 * attached, even when restoring a position or jumping by letter.
 */
@UnstableApi
final class LibraryRows extends ViewGroup {
    static final int THRESHOLD = 60;
    enum Style { SONG, ENTRY, ALBUM, GRID, ARTIST }

    private final MainActivity ui;
    private final ScrollView viewport;
    private final Style style;
    private final int count;
    private final IntFunction<View> create;
    private final android.view.ViewTreeObserver.OnScrollChangedListener listener = this::scrolled;
    private int first;
    private int pitch;
    private int target = -1;
    private int margin;

    LibraryRows(MainActivity ui, int count, Style style, IntFunction<View> create) {
        super(ui);
        this.ui = ui;
        this.viewport = ui.listScroll;
        this.count = count;
        this.style = style;
        this.create = create;
        setFocusable(false);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnScrollChangedListener(listener);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnScrollChangedListener(listener);
        super.onDetachedFromWindow();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        // Reserve the maximum title/byline lines. Stable geometry means no
        // need to measure thousands of predecessors to reach the desired row.
        float scale = Math.max(1f, getResources().getConfiguration().fontScale);
        margin = ui.dp(style == Style.GRID || style == Style.ARTIST ? 8 : 4);
        switch (style) {
            case GRID: pitch = width / 3 + ui.dp(Math.round(13 + 51 * scale)); break;
            case ARTIST: pitch = ui.dp(Math.round(97 + 32 * scale)); break;
            case ALBUM: pitch = ui.dp(Math.round(23 + 91 * scale)); break;
            case SONG: pitch = ui.dp(Math.round(18 + 65 * scale)); break;
            default: pitch = ui.dp(Math.round(18 + 71 * scale)); break;
        }
        setMeasuredDimension(width, resolveSize(safeTotalHeight(pitch, count), heightSpec));
    }

    /** Android View.MEASURED_SIZE_MASK is 24 bits (16,777,215 px); avoid wrap-around on huge libraries. */
    static final int MAX_MEASURED_HEIGHT = 0x00ffffff;

    static int safeTotalHeight(int pitchPx, int rowCount) {
        if (pitchPx <= 0 || rowCount <= 0) return 0;
        long total = (long) pitchPx * (long) rowCount;
        return total > MAX_MEASURED_HEIGHT ? MAX_MEASURED_HEIGHT : (int) total;
    }

    int firstRow() { return first; }
    int offsetOf(int row) { return getTop() + pitch * row; }

    void jumpTo(int row) {
        if (row < 0 || row >= count) return;
        ui.pendingScroll = -1;
        target = row;
        requestLayout();
    }

    private int visibleStart() {
        return Math.max(0, (viewport.getScrollY() - getTop()) / pitch);
    }

    private int visibleEnd() {
        int bottom = viewport.getScrollY() + viewport.getHeight() - getTop();
        return Math.min(count, (bottom + pitch - 1) / pitch);
    }

    private void scrolled() {
        if (pitch == 0 || ui.listScroll != viewport) return;
        int start = visibleStart(), end = visibleEnd();
        if ((start < first + 2 && first > 0) || (end > first + getChildCount() - 2 && first + getChildCount() < count)
                || (getChildCount() > 0 && (start > count + 4 || end < -4))) {
            requestLayout();
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (ui.listScroll != viewport) return;
        if (target >= 0) {
            int row = target;
            target = -1;
            post(() -> {
                if (ui.listScroll == viewport && isAttachedToWindow()) viewport.scrollTo(0, offsetOf(row));
            });
        }
        int from = Math.min(count, Math.max(0, visibleStart() - 4));
        int to = Math.max(from, Math.min(count, visibleEnd() + 4));
        int drop = Math.min(getChildCount(), Math.max(0, from - first));
        if (drop > 0) {
            removeViewsInLayout(0, drop);
            first += drop;
        }
        int keep = Math.max(0, to - first);
        if (keep < getChildCount()) removeViewsInLayout(keep, getChildCount() - keep);
        if (getChildCount() == 0) first = from;
        while (first > from) attach(--first, 0);
        while (first + getChildCount() < to) attach(first + getChildCount(), -1);
        int width = right - left, height = pitch - margin;
        for (int i = 0; i < getChildCount(); i++) {
            View row = getChildAt(i);
            int y = (first + i) * pitch;
            row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            row.layout(0, y, width, y + height);
        }
    }

    private void attach(int index, int where) {
        View row = create.apply(index);
        addViewInLayout(row, where, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT), true);
    }
}
