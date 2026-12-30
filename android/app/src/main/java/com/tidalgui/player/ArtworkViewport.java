package com.tidalgui.player;

import android.os.Handler;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Main-thread visibility controller. Walk only clipped-in branches of the current list. */
final class ArtworkViewport implements ViewTreeObserver.OnGlobalLayoutListener,
        ViewTreeObserver.OnScrollChangedListener, ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
    private final Handler handler;
    private final ArtworkLoader loader;
    private ViewGroup root;
    private RecyclerView recyclerRoot;
    private ViewTreeObserver observer;
    private Set<ImageView> shown = new HashSet<>(), next = new HashSet<>();
    private final ArrayList<ImageView> near = new ArrayList<>();
    private boolean scheduled, moving, fast, active = true;
    private int lastY, direction;

    private final RecyclerView.OnScrollListener recyclerScroll = new RecyclerView.OnScrollListener() {
        @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
            if (!active || root != rv) return;
            if (dy == 0 && dx == 0) {
                schedule();
                return;
            }
            scrolled(dy);
        }

        @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
            if (!active || root != rv) return;
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                handler.removeCallbacks(idle);
                idle.run();
            }
        }
    };

    ArtworkViewport(Handler handler, ArtworkLoader loader) {
        this.handler = handler;
        this.loader = loader;
    }

    void setRoot(ViewGroup view) {
        if (root == view) return;
        if (recyclerRoot != null) {
            recyclerRoot.removeOnScrollListener(recyclerScroll);
            recyclerRoot = null;
        }
        if (root != null) {
            root.removeOnAttachStateChangeListener(this);
            onViewDetachedFromWindow(root);
        }
        root = view;
        if (view == null) return;
        if (view instanceof RecyclerView) {
            recyclerRoot = (RecyclerView) view;
            recyclerRoot.addOnScrollListener(recyclerScroll);
        }
        view.addOnAttachStateChangeListener(this);
        if (view.isAttachedToWindow()) onViewAttachedToWindow(view);
    }

    @Override public void onViewAttachedToWindow(View view) {
        if (observer != null) return;
        lastY = view.getScrollY();
        observer = view.getViewTreeObserver();
        observer.addOnGlobalLayoutListener(this);
        observer.addOnPreDrawListener(this);
        if (!(view instanceof RecyclerView)) {
            observer.addOnScrollChangedListener(this);
        }
        schedule();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        if (observer != null && observer.isAlive()) {
            observer.removeOnGlobalLayoutListener(this);
            observer.removeOnPreDrawListener(this);
            observer.removeOnScrollChangedListener(this);
        }
        observer = null;
        reset();
    }

    void active(boolean enabled) {
        active = enabled;
        if (enabled) schedule();
        else reset();
    }

    boolean isRecycler() {
        return recyclerRoot != null;
    }

    private void reset() {
        handler.removeCallbacks(idle);
        direction = 0;
        fast = moving = scheduled = false;
        for (ImageView image : shown) {
            if (!active && recyclerRoot == null) loader.leaveRow(image);
            else loader.cancelRow(image);
        }
        shown.clear();
    }

    /** Outside the list (mini player, dialogs), load without waiting for a scroll. */
    boolean defer(ImageView image) {
        if (root == null) return false;
        for (ViewParent parent = image.getParent(); parent != null; parent = parent.getParent()) {
            if (parent == root) {
                schedule();
                return true;
            }
        }
        return false;
    }

    void forget(ImageView image) { shown.remove(image); }

    @Override public void onGlobalLayout() {
        // On a reattached window layout can precede previously registered pre-draw
        // observers. Restore warm static rows as soon as their bounds are known.
        if (!moving && recyclerRoot == null) redraw();
        else schedule();
    }

    @Override public void onScrollChanged() {
        if (!active || root == null) return;
        int y = root.getScrollY();
        int delta = y - lastY;
        lastY = y;
        scrolled(delta);
    }

    private void scrolled(int delta) {
        if (delta != 0) {
            direction = Integer.signum(delta);
            // A jump of several rows per frame can skip the whole prefetch strip.
            fast = Math.abs(delta) > Math.max(48, root.getHeight() / 6);
        }
        moving = true;
        handler.removeCallbacks(idle);
        handler.postDelayed(idle, 110);
        schedule();
    }

    private final Runnable idle = () -> {
        moving = fast = false;
        schedule();
    };

    private void schedule() {
        if (scheduled || !active || root == null) return;
        scheduled = true;
        root.postInvalidateOnAnimation();
    }

    // Scroll and layout callbacks can run several times in a frame. Resolve the final
    // visible rows once, before drawing so a warm cover never flashes its placeholder.
    @Override public boolean onPreDraw() {
        if (scheduled) redraw();
        return true;
    }

    private void redraw() {
        scheduled = false;
        if (root == null || !active || !root.isShown() || root.getHeight() <= 0) return;
        boolean rv = recyclerRoot != null;
        // Only the recycler has a bounded set of holders in the extra layout strip.
        int margin = fast ? 0 : root.getHeight() / (rv ? 2 : 3);
        scan(root, 0, 0, margin);
        for (ImageView image : shown) {
            if (!next.contains(image)) {
                if (rv) loader.cancelRow(image);
                else loader.leaveRow(image);
            }
        }
        shown.clear();
        Set<ImageView> old = shown;
        shown = next;
        next = old;
        // Ensure near-viewport requests queue behind all visible rows.
        for (ImageView image : near) loader.request(image);
        near.clear();
    }

    private void scan(ViewGroup group, int x, int y, int margin) {
        x -= group.getScrollX();
        y -= group.getScrollY();
        int width = root.getWidth(), height = root.getHeight();
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getWidth() == 0 || child.getHeight() == 0) continue;
            int left = x + child.getLeft(), top = y + child.getTop();
            int right = left + child.getWidth(), bottom = top + child.getHeight();
            if (bottom <= -margin || top >= height + margin || right <= -margin || left >= width + margin) continue;
            if (child instanceof ViewGroup) scan((ViewGroup) child, left, top, margin);
            else if (child instanceof ImageView && loader.row((ImageView) child)) {
                ImageView image = (ImageView) child;
                boolean visible = bottom > 0 && top < height && right > 0 && left < width;
                // Prefetch in the scroll direction, unless the viewport is jumping.
                if (visible) loader.request(image, fast);
                else if (!moving || (direction > 0 && top >= height) || (direction < 0 && bottom <= 0))
                    near.add(image);
                else continue;
                next.add(image);
            }
        }
    }
}
