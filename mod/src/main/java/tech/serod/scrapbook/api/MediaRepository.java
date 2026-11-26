package tech.serod.scrapbook.api;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import tech.serod.scrapbook.api.model.Screenshot;

/**
 * Downloads screenshot variants through the disk cache. Identical requests in flight are
 * merged. The content of an {@code id} never changes, so the cache never expires: it is
 * only trimmed when it goes over its cap.
 */
public final class MediaRepository {
    private final ScrapbookApi api;
    private final DiskCache thumbnails;
    private final DiskCache originals;
    private final Executor executor;
    private final Map<String, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();

    public MediaRepository(ScrapbookApi api, DiskCache thumbnails, DiskCache originals, Executor executor) {
        this.api = api;
        this.thumbnails = thumbnails;
        this.originals = originals;
        this.executor = executor;
    }

    /** The PNG thumbnail (at most 384×216). */
    public CompletableFuture<byte[]> thumbnail(Screenshot s) {
        String path = s.urls() != null ? s.urls().thumbPng() : null;
        return load(thumbnails, s.id() + ".thumb.png", path);
    }

    /** The original PNG, byte for byte. */
    public CompletableFuture<byte[]> original(Screenshot s) {
        String path = s.urls() != null ? s.urls().original() : null;
        return load(originals, s.id() + ".original.png", path);
    }

    private CompletableFuture<byte[]> load(DiskCache cache, String key, String path) {
        CompletableFuture<byte[]> existing = inFlight.get(key);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        CompletableFuture<byte[]> previous = inFlight.putIfAbsent(key, future);
        if (previous != null) {
            return previous;
        }
        try {
            executor.execute(() -> {
                byte[] result = null;
                Throwable error = null;
                try {
                    result = fetch(cache, key, path);
                } catch (Throwable t) {
                    error = t;
                }
                inFlight.remove(key, future);
                if (error != null) {
                    future.completeExceptionally(error);
                } else {
                    future.complete(result);
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.remove(key, future);
            future.completeExceptionally(e);
        }
        return future;
    }

    private byte[] fetch(DiskCache cache, String key, String path) throws ApiException {
        Optional<byte[]> cached = cache.get(key);
        if (cached.isPresent()) {
            return cached.get();
        }
        if (path == null) {
            throw ApiException.invalidResponse("Missing media path", null);
        }
        byte[] data = api.fetchMedia(path);
        cache.put(key, data);
        return data;
    }
}
