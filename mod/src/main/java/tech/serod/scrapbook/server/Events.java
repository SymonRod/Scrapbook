package tech.serod.scrapbook.server;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers {@link ScreenshotListener} calls in order on one dedicated thread.
 *
 * <p>The queue is bounded: if a listener is so slow that it fills up, new events are
 * dropped (logged, at most once a minute). The listeners are then told with
 * {@link ScreenshotListener#eventsLost} once the queue has drained, so they can rebuild
 * their state from {@link ScrapbookServer#publicScreenshotsWithWorld}.
 */
final class Events {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    static final int QUEUE = 10_000;
    private final List<ScreenshotListener> listeners = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean lost = new AtomicBoolean();
    private final AtomicLong dropped = new AtomicLong();
    private volatile long lastLog;

    Events() {
        this(QUEUE);
    }

    Events(int queue) {
        executor = Threads.pool("Scrapbook-Events", 1, queue, Thread.NORM_PRIORITY - 1, new ThreadPoolExecutor.AbortPolicy());
    }

    /** Events dropped so far (tests). */
    long dropped() {
        return dropped.get();
    }

    void add(ScreenshotListener l) {
        listeners.add(l);
    }

    void remove(ScreenshotListener l) {
        listeners.remove(l);
    }

    /** Fires the events implied by a change from {@code before} to {@code after} (either may be null). */
    void changed(Store store, Store.Shot before, Store.Shot after) {
        if (listeners.isEmpty()) {
            return;
        }
        if (after == null) {
            if (before != null) {
                fire(store.info(before), ScreenshotListener::deleted);
            }
            return;
        }
        ScreenshotInfo info = store.info(after);
        boolean wasPublic = before != null && before.isPublic();
        if (after.isPublic() && !wasPublic) {
            fire(info, ScreenshotListener::published);
        } else if (!after.isPublic() && wasPublic) {
            fire(info, ScreenshotListener::unpublished);
        } else if (after.isPublic() && before != null && !java.util.Objects.equals(before.caption(), after.caption())) {
            fire(info, ScreenshotListener::captionChanged);
        }
    }

    private void fire(ScreenshotInfo info, BiConsumer<ScreenshotListener, ScreenshotInfo> call) {
        try {
            executor.execute(() -> {
                for (ScreenshotListener l : listeners) {
                    try {
                        call.accept(l, info);
                    } catch (RuntimeException e) {
                        LOG.error("Scrapbook: screenshot listener failed", e);
                    }
                }
                resyncIfDrained();
            });
        } catch (RejectedExecutionException e) {
            if (executor.isShutdown()) {
                return;
            }
            long n = dropped.incrementAndGet();
            long now = System.nanoTime();
            if (now - lastLog > TimeUnit.MINUTES.toNanos(1)) {
                lastLog = now;
                LOG.warn("Scrapbook: screenshot listeners are not keeping up, {} event(s) dropped so far;"
                        + " they will resynchronise", n);
            }
            // Set before trying to queue the check: either the check runs, or the queue is
            // full and a task still queued will see the flag when it runs.
            lost.set(true);
            try {
                executor.execute(this::resyncIfDrained);
            } catch (RejectedExecutionException ignored) {
                // full: see above
            }
        }
    }

    /** On the events thread: after drops, once nothing older is queued, every listener resyncs. */
    private void resyncIfDrained() {
        if (!executor.getQueue().isEmpty() || !lost.compareAndSet(true, false)) {
            return;
        }
        for (ScreenshotListener l : listeners) {
            try {
                l.eventsLost();
            } catch (RuntimeException e) {
                LOG.error("Scrapbook: screenshot listener failed", e);
            }
        }
    }

    ThreadPoolExecutor executor() {
        return executor;
    }
}
