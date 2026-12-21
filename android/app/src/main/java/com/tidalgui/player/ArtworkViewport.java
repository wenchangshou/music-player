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
        ViewTreeObserver.OnScrollChangedListener, View.OnAttachStateChangeListener {
    private final Handler handler;
    private final ArtworkLoader loader;
    private ViewGroup root;
    private RecyclerView recyclerRoot;
    private ViewTreeObserver observer;
    private Set<ImageView> shown = new HashSet<>(), next = new HashSet<>();
    private final ArrayList<ImageView> near = new ArrayList<>();
    private boolean scheduled, moving, fast, active = true;
    private int lastY;

    private final RecyclerView.OnScrollListener recyclerScroll = new RecyclerView.OnScrollListener() {
        @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
            if (!active || root != rv) return;
            if (dy == 0 && dx == 0) {
                schedule();
                return;
            }
            if (!fast && Math.abs(dy) > Math.max(24, rv.getHeight() / 24)) {
                fast = true;
                for (ImageView image : shown) loader.cancelRow(image);
            }
            moving = true;
            handler.removeCallbacks(idle);
            handler.postDelayed(idle, 110);
            schedule();
        }

        @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
            if (!active || root != rv) return;
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                handler.removeCallbacks(idle);
                moving = fast = false;
                schedule();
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
        if (!(view instanceof RecyclerView)) {
            observer.addOnScrollChangedListener(this);
        }
        schedule();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        if (observer != null && observer.isAlive()) {
            observer.removeOnGlobalLayoutListener(this);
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

    private void reset() {
        handler.removeCallbacks(idle);
        handler.removeCallbacks(draw);
        fast = moving = scheduled = false;
        for (ImageView image : shown) loader.leaveRow(image);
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

    @Override public void onGlobalLayout() { schedule(); }

    @Override public void onScrollChanged() {
        if (!active || root == null) return;
        int y = root.getScrollY();
        // A fling or a programmatic jump: don't fill network/decode queues with passing rows.
        if (!fast && Math.abs(y - lastY) > Math.max(24, root.getHeight() / 24)) {
            fast = true;
            for (ImageView image : shown) loader.cancelRow(image);
        }
        lastY = y;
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
        if (scheduled || !active || root == null || fast) return;
        scheduled = true;
        handler.postDelayed(draw, moving ? 48 : 0);
    }

    private final Runnable draw = this::redraw;

    private void redraw() {
        scheduled = false;
        if (root == null || !active || fast || !root.isShown() || root.getHeight() <= 0) return;
        int margin = root.getHeight() / 3;
        scan(root, 0, 0, margin);
        for (ImageView image : shown) if (!next.contains(image)) loader.leaveRow(image);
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
                next.add(image);
                if (bottom > 0 && top < height && right > 0 && left < width) loader.request(image);
                else if (!moving) near.add(image);
            }
        }
    }
}
