package tech.serod.scrapbook.server;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Delivers {@link ScreenshotListener} calls in order on one dedicated thread. */
final class Events {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private final List<ScreenshotListener> listeners = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor executor = Threads.pool("Scrapbook-Events", 1, 10_000, Thread.NORM_PRIORITY - 1,
            new ThreadPoolExecutor.DiscardPolicy());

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
            });
        } catch (RejectedExecutionException e) {
            // Shutting down.
        }
    }

    ThreadPoolExecutor executor() {
        return executor;
    }
}
