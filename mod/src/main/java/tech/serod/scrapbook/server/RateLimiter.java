package tech.serod.scrapbook.server;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Sliding-window rate limiter kept in memory (per player or per IP address): at most
 * {@code perWindow} hits per key within the window. Memory is bounded: at most
 * {@code maxKeys} keys are tracked; idle keys are purged and, when the table is full,
 * the least recently used key is evicted (which only makes the limiter more lenient).
 */
final class RateLimiter {
    private final int perWindow;
    private final long windowNanos;
    private final LongSupplier clock;
    private final int maxKeys;
    private final LinkedHashMap<String, ArrayDeque<Long>> hits = new LinkedHashMap<>(16, 0.75f, true);

    RateLimiter(int perMinute) {
        this(perMinute, 60_000_000_000L, System::nanoTime, 10_000);
    }

    RateLimiter(int perWindow, long windowNanos, LongSupplier clock, int maxKeys) {
        this.perWindow = perWindow;
        this.windowNanos = windowNanos;
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    synchronized int size() {
        return hits.size();
    }

    /** Records an attempt: 0 if allowed, otherwise the seconds to wait ({@code Retry-After}). */
    synchronized int hit(String key) {
        long now = clock.getAsLong();
        ArrayDeque<Long> q = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!q.isEmpty() && q.peekFirst() <= now - windowNanos) {
            q.pollFirst();
        }
        if (q.size() >= perWindow) {
            long wait = q.peekFirst() + windowNanos - now;
            return (int) Math.max(1, (wait + 999_999_999L) / 1_000_000_000L);
        }
        q.addLast(now);
        trim(now);
        return 0;
    }

    private void trim(long now) {
        if (hits.size() <= maxKeys) {
            return;
        }
        // Least recently used first: drop idle keys, then evict until under the cap.
        Iterator<Map.Entry<String, ArrayDeque<Long>>> it = hits.entrySet().iterator();
        while (it.hasNext() && hits.size() > maxKeys / 2) {
            ArrayDeque<Long> v = it.next().getValue();
            if (v.isEmpty() || v.peekLast() <= now - windowNanos) {
                it.remove();
            }
        }
        it = hits.entrySet().iterator();
        while (hits.size() > maxKeys && it.hasNext()) {
            it.next();
            it.remove();
        }
    }
}
