package tech.serod.scrapbook.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Media variants and the single image thread they are built on.
 *
 * <p>Screenshots migrated from the Python service have WebP variants and no JPEG ones: a
 * throttled job started with the service rebuilds the missing variants one screenshot
 * at a time (uploads interleave with it on the same thread), pausing after each one for
 * twice as long as it took, so it never keeps a core busy for long, and deletes the old
 * {@code .webp} files. A request for a variant that is still missing builds it on the spot.
 *
 * <p>A screenshot whose variants cannot be built (unreadable original, or any error while
 * building them) is remembered: it is not retried on every request (an invalid image until
 * the next restart, other failures after {@link #RETRY_AFTER_MS}).
 */
final class Variants {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");

    /** Variant file name to Content-Type. */
    static final Map<String, String> TYPES = Map.of(
            "original.png", "image/png",
            "thumb.png", "image/png",
            "thumb.jpg", "image/jpeg",
            "view.jpg", "image/jpeg");
    static final List<String> DERIVED = List.of("thumb.png", "thumb.jpg", "view.jpg");
    /** Variants of the Python service, deleted once the JPEG ones exist. */
    static final List<String> LEGACY = List.of("thumb.webp", "view.webp");
    /** Every file a screenshot may have, for deletion. */
    static final List<String> ALL_FILES = List.of("original.png", "thumb.png", "thumb.jpg", "view.jpg", "thumb.webp", "view.webp");

    /** Builds the variants of one original (Images.makeVariants; replaceable in tests). */
    interface Maker {
        Images.Variants make(Path png, Path tmpDir, Images.Limits limits) throws Images.InvalidImage, IOException;
    }

    private final Store store;
    private final Storage storage;
    private final ServerConfig config;
    private final ThreadPoolExecutor images;
    /** Longest an HTTP worker waits for variants built on request. */
    static final long ON_DEMAND_WAIT_SECONDS = 15;
    /** A failure that may be transient (I/O) is retried after this long. */
    static final long RETRY_AFTER_MS = 10 * 60 * 1000;
    /** Background job: pause after each rebuild, as a multiple of the time it took ... */
    static final int PAUSE_FACTOR = 2;
    /** ... and at least this long. */
    static final long MIN_PAUSE_MS = 1000;

    private final Map<String, CompletableFuture<Boolean>> pending = new HashMap<>();
    /** Screenshots whose variants could not be built: id to when to try again (Long.MAX_VALUE: never). */
    private final Map<String, Long> failed = new ConcurrentHashMap<>();
    private volatile boolean stopped;
    private volatile long minPauseMs = MIN_PAUSE_MS;
    private volatile Maker maker = Images::makeVariants;

    Variants(Store store, Storage storage, ServerConfig config, ThreadPoolExecutor images) {
        this.store = store;
        this.storage = storage;
        this.config = config;
        this.images = images;
    }

    ThreadPoolExecutor executor() {
        return images;
    }

    void stop() {
        stopped = true;
    }

    /** For tests: replaces the variant builder. */
    void maker(Maker m) {
        maker = m;
    }

    /** For tests: shorter pauses in the background job. */
    void minPauseMs(long ms) {
        minPauseMs = ms;
    }

    /** True while variants of {@code id} are being built (or queued) on request. */
    boolean building(String id) {
        synchronized (pending) {
            return pending.containsKey(id);
        }
    }

    private boolean knownBad(String id) {
        Long until = failed.get(id);
        if (until == null) {
            return false;
        }
        if (System.currentTimeMillis() < until) {
            return true;
        }
        failed.remove(id, until);
        return false;
    }

    /**
     * Runs an image job on the image thread and waits for it at most {@code timeoutMillis}.
     * If the caller stops waiting (timeout, interrupt), the job is skipped if it has not
     * started yet, and its result is handed to {@code abandoned} when it finishes anyway
     * (so that its temporary files are deleted).
     */
    <T> T run(java.util.concurrent.Callable<T> job, long timeoutMillis, java.util.function.Consumer<T> abandoned)
            throws Exception {
        CompletableFuture<T> f = new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicBoolean gaveUp = new java.util.concurrent.atomic.AtomicBoolean();
        images.execute(() -> {
            if (gaveUp.get()) {
                f.cancel(false);
                return;
            }
            try {
                f.complete(job.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        try {
            return f.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException e) {
            gaveUp.set(true);
            f.thenAccept(r -> {
                if (r != null) {
                    abandoned.accept(r);
                }
            });
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    private boolean missing(String id) {
        for (String v : DERIVED) {
            if (!storage.exists(id + "/" + v)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Makes sure the derived variants of {@code id} exist, building the missing ones.
     *
     * @return false if they could not be built (original missing or unreadable)
     */
    boolean ensure(String id, long timeoutSeconds) {
        if (!missing(id)) {
            return true;
        }
        if (knownBad(id)) {
            return false;
        }
        CompletableFuture<Boolean> f;
        boolean submit = false;
        synchronized (pending) {
            f = pending.get(id);
            if (f == null) {
                f = new CompletableFuture<>();
                pending.put(id, f);
                submit = true;
            }
        }
        if (submit) {
            CompletableFuture<Boolean> task = f;
            try {
                images.execute(() -> {
                    try {
                        task.complete(rebuild(id));
                    } catch (Throwable t) {
                        task.completeExceptionally(t);
                    }
                });
            } catch (RejectedExecutionException e) {
                task.complete(false);
            }
            task.whenComplete((r, t) -> {
                synchronized (pending) {
                    pending.remove(id, task);
                }
            });
        }
        try {
            return f.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException e) {
            return false;
        }
    }

    /**
     * On the image thread: builds the missing variants of one screenshot. Never throws: any
     * failure, {@link Error}s included, is logged and remembered.
     */
    private boolean rebuild(String id) {
        if (stopped || store.get(id) == null) {
            return false;
        }
        if (!missing(id)) {
            deleteLegacy(id);
            return true;
        }
        Path original = storage.localPath(id + "/original.png");
        Path copy = null;
        Images.Variants v = null;
        try {
            if (original == null) {
                // Non-local backend: work on a temporary copy.
                if (!storage.exists(id + "/original.png")) {
                    LOG.warn("Scrapbook: screenshot {} has no original.png, variants not built", id);
                    failed.put(id, Long.MAX_VALUE);
                    return false;
                }
                copy = Files.createTempFile(config.tmpDir(), "original-", ".png");
                try (var in = storage.open(id + "/original.png")) {
                    Files.copy(in, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                original = copy;
            }
            // Images accepted in the past, possibly under looser rules: memory stays bounded
            // anyway (see Images), only absurd sizes are refused.
            v = maker.make(original, config.tmpDir(), Images.Limits.stored(config.maxImagePixels()));
            if (store.get(id) == null) {
                return false; // deleted meanwhile
            }
            if (!storage.exists(id + "/thumb.png")) {
                storage.saveFile(id + "/thumb.png", v.thumbPng());
            }
            if (!storage.exists(id + "/thumb.jpg")) {
                storage.saveFile(id + "/thumb.jpg", v.thumbJpeg());
            }
            if (!storage.exists(id + "/view.jpg")) {
                storage.saveFile(id + "/view.jpg", v.viewJpeg());
            }
            deleteLegacy(id);
            if (store.get(id) == null) {
                // Deleted while we were writing: remove what we added.
                for (String name : ALL_FILES) {
                    storage.delete(id + "/" + name);
                }
                return false;
            }
            return true;
        } catch (Images.InvalidImage e) {
            LOG.warn("Scrapbook: variants of {} not built, the original is served as is: {}", id, e.getMessage());
            failed.put(id, Long.MAX_VALUE);
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Scrapbook: variants of {} not built (retried in {} minutes): {}", id, RETRY_AFTER_MS / 60_000,
                    e.toString());
            failed.put(id, System.currentTimeMillis() + RETRY_AFTER_MS);
            return false;
        } catch (Throwable e) {
            // OutOfMemoryError, LinkageError...: never retried, never kills the image thread.
            LOG.error("Scrapbook: variants of {} not built, not retried until restart: {}", id, e.toString());
            failed.put(id, Long.MAX_VALUE);
            return false;
        } finally {
            if (v != null) {
                v.deleteQuietly();
            }
            if (copy != null) {
                try {
                    Files.deleteIfExists(copy);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    private void deleteLegacy(String id) {
        for (String name : LEGACY) {
            try {
                storage.delete(id + "/" + name);
            } catch (IOException e) {
                LOG.warn("Scrapbook: could not delete {}/{}: {}", id, name, e.toString());
            }
        }
    }

    /** Starts the background job over every screenshot (one image task at a time, throttled). */
    void startBackgroundJob() {
        List<Store.Shot> all = store.all();
        next(all, 0, 0);
    }

    private void next(List<Store.Shot> all, int index, int rebuilt) {
        if (stopped) {
            return;
        }
        if (index >= all.size()) {
            if (rebuilt > 0) {
                LOG.info("Scrapbook: rebuilt the variants of {} screenshots", rebuilt);
            }
            return;
        }
        try {
            images.execute(() -> {
                long start = System.nanoTime();
                boolean worked = false;
                boolean ok = false;
                try {
                    String id = all.get(index).id();
                    worked = !stopped && store.get(id) != null && (missing(id) || hasLegacy(id)) && !knownBad(id);
                    ok = worked && rebuild(id);
                } catch (Throwable t) {
                    LOG.error("Scrapbook: variant job error: {}", t.toString());
                } finally {
                    int done = rebuilt + (ok ? 1 : 0);
                    if (worked) {
                        // Leave the core alone for a while: at most a third of one core on average.
                        long took = (System.nanoTime() - start) / 1_000_000;
                        long pause = Math.max(minPauseMs, PAUSE_FACTOR * took);
                        CompletableFuture.delayedExecutor(pause, TimeUnit.MILLISECONDS, Runnable::run)
                                .execute(() -> next(all, index + 1, done));
                    } else {
                        next(all, index + 1, done);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            // Queue full (a burst of uploads) or shutting down: try again a little later.
            if (!stopped) {
                CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS, Runnable::run)
                        .execute(() -> next(all, index, rebuilt));
            }
        }
    }

    private boolean hasLegacy(String id) {
        for (String name : LEGACY) {
            if (storage.exists(id + "/" + name)) {
                return true;
            }
        }
        return false;
    }
}
