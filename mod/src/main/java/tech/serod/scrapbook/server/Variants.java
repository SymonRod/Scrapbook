package tech.serod.scrapbook.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * low-priority job started with the service rebuilds the missing variants one screenshot
 * at a time (uploads interleave with it on the same thread) and deletes the old
 * {@code .webp} files. A request for a variant that is still missing builds it on the spot.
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

    private final Store store;
    private final Storage storage;
    private final ServerConfig config;
    private final ThreadPoolExecutor images;
    private final Map<String, CompletableFuture<Boolean>> pending = new HashMap<>();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();
    private volatile boolean stopped;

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

    /** Runs an image job on the image thread and waits for it. */
    <T> T run(java.util.concurrent.Callable<T> job, long timeoutSeconds) throws Exception {
        CompletableFuture<T> f = new CompletableFuture<>();
        images.execute(() -> {
            try {
                f.complete(job.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        try {
            return f.get(timeoutSeconds, TimeUnit.SECONDS);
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
        if (failed.contains(id)) {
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
                images.execute(() -> task.complete(rebuild(id)));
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

    /** On the image thread: builds the missing variants of one screenshot. */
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
                    failed.add(id);
                    return false;
                }
                copy = Files.createTempFile(config.tmpDir(), "original-", ".png");
                try (var in = storage.open(id + "/original.png")) {
                    Files.copy(in, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                original = copy;
            }
            // Images already accepted once: only the absolute pixel limit applies.
            v = Images.makeVariants(original, config.tmpDir(), Math.max(config.maxImagePixels(), 40_000_000L));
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
            LOG.warn("Scrapbook: variants of {} not built: {}", id, e.getMessage());
            failed.add(id);
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Scrapbook: variants of {} not built: {}", id, e.toString());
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

    /** Starts the background job over every screenshot (one image task at a time). */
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
                String id = all.get(index).id();
                boolean needed = !stopped && store.get(id) != null && (missing(id) || hasLegacy(id));
                boolean ok = needed && rebuild(id);
                next(all, index + 1, rebuilt + (ok ? 1 : 0));
            });
        } catch (RejectedExecutionException e) {
            // Queue full or shutting down: the rest is built lazily on request.
            if (!stopped) {
                LOG.info("Scrapbook: variant job paused, the remaining variants are built on request");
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
