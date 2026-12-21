package com.tidalgui.player;

import java.util.concurrent.Executor;

/** Coalesces first paint and library notifications on the main thread. */
final class HomeFrame {
    private final Executor nextFrame;
    private final Runnable refresh;
    private boolean pending;

    HomeFrame(Executor nextFrame, Runnable refresh) {
        this.nextFrame = nextFrame;
        this.refresh = refresh;
    }

    void request() {
        if (pending) return;
        pending = true;
        nextFrame.execute(() -> {
            pending = false;
            refresh.run();
        });
    }
}
