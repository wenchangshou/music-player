package com.tidalgui.player;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/** One speculative stream lookup. The playback thread never waits for it. */
final class UpcomingStream<T> {
    static final long LEAD_MS = 25_000;
    static final long MAX_AGE_MS = 45_000;
    private String key;
    private long started;
    private Future<T> lookup;

    /** -1 if the sleep timer wins, zero if inside the lead window, otherwise a real-time delay. */
    static long delayUntilLookup(long duration, long position, float speed, long sleepRemaining) {
        if (duration <= 0 || speed <= 0) return -1;
        long remaining = Math.max(0, (long) ((duration - position) / (double) speed));
        if (remaining >= sleepRemaining) return -1;
        return Math.max(0, remaining - LEAD_MS);
    }

    void prepare(String candidate, long now, ExecutorService worker, Callable<T> resolve) {
        if (candidate.equals(key)) return;
        clear();
        key = candidate;
        started = now;
        lookup = worker.submit(resolve);
    }

    long expiresAt() { return started + MAX_AGE_MS; }

    T take(String candidate, long now) {
        try {
            if (lookup != null && key.equals(candidate) && now < expiresAt() && lookup.isDone()) {
                return lookup.get();
            }
        } catch (ExecutionException | java.util.concurrent.CancellationException ignored) {
            // A speculative failure leaves the ordinary foreground lookup available.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            clear();
        }
        return null;
    }

    void clear() {
        if (lookup != null) lookup.cancel(true);
        lookup = null;
        key = null;
    }
}
