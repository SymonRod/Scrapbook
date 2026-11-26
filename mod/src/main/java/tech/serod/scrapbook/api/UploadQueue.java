package tech.serod.scrapbook.api;

import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.UploadMeta;
import tech.serod.scrapbook.api.model.UploadResult;
import tech.serod.scrapbook.api.model.WorldInfo;

/**
 * Upload queue, saved to disk on every change so it survives a game restart. A single
 * background thread uploads one file at a time, oldest first:
 * <ul>
 *   <li>attempts are at least {@code minInterval} apart, which keeps the queue under the
 *       service's uploads-per-minute limit;</li>
 *   <li>an entry is dropped only when {@code POST /screenshots} itself answers 400, 413 or
 *       415, or the local file is gone ({@link ApiException#isPermanentUploadFailure()});</li>
 *   <li>a 429 pauses the whole queue for {@code Retry-After}, then it resumes by itself;</li>
 *   <li>anything else (handshake failures, 401, 403, 404, 405, 5xx, network) pauses the
 *       whole queue with growing delays; after each pause a single attempt is made, not one
 *       per entry, so a player who is not allowed or has no valid session does not hit the
 *       service and Mojang once per screenshot;</li>
 *   <li>at most {@code capacity} entries (500): beyond that the oldest are dropped.</li>
 * </ul>
 * While {@code enabled} is false (no usable service configured) the thread makes no network
 * access at all. Local files are only read.
 */
public final class UploadQueue implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    /** How often a disabled queue checks whether it has been enabled. */
    private static final Duration DISABLED_RECHECK = Duration.ofSeconds(30);

    /** Where an entry comes from: decides how the player is notified. */
    public enum Source {
        /** Automatic upload after F2. */
        AUTO,
        /** Requested by hand for a single screenshot. */
        MANUAL,
        /** "Upload old screenshots". */
        BULK
    }

    /** A queue entry. Public fields for serialisation. */
    public static final class Entry {
        public String file;
        public Instant takenAt;
        public boolean isPublic;
        public String caption;
        public WorldInfo world;
        public Source source;
        public int attempts;
        /** When the queue will try again after a failure of this entry (informational). */
        public Instant nextAttemptAt;
        public String lastError;

        public Entry() {
        }

        public Entry(Path file, Instant takenAt, boolean isPublic, String caption, WorldInfo world, Source source) {
            this.file = file.toAbsolutePath().normalize().toString();
            this.takenAt = takenAt;
            this.isPublic = isPublic;
            this.caption = caption;
            this.world = world;
            this.source = source;
        }

        public Path path() {
            return Paths.get(file);
        }

        Entry copy() {
            Entry e = new Entry();
            e.file = file;
            e.takenAt = takenAt;
            e.isPublic = isPublic;
            e.caption = caption;
            e.world = world;
            e.source = source;
            e.attempts = attempts;
            e.nextAttemptAt = nextAttemptAt;
            e.lastError = lastError;
            return e;
        }
    }

    /** The side that performs the upload ({@link ScrapbookApi#upload} in game). */
    @FunctionalInterface
    public interface Uploader {
        UploadResult upload(Path file, UploadMeta meta) throws ApiException;
    }

    /** Outcome notifications. Called on the queue thread: receivers must hop to their own thread. */
    public interface Listener {
        default void onUploaded(Entry entry, UploadResult result) {
        }

        /** Temporary error: the entry stays queued and the whole queue pauses until {@code nextAttemptAt}. */
        default void onRetryScheduled(Entry entry, ApiException error) {
        }

        /** Permanent error: the entry has been removed from the queue. */
        default void onDropped(Entry entry, ApiException error) {
        }

        /**
         * The service answered 429: the queue stops until {@code until}, then resumes by
         * itself. Not an error to show to the player.
         */
        default void onRateLimited(Entry entry, Instant until) {
        }
    }

    /** Default maximum number of entries. */
    public static final int DEFAULT_CAPACITY = 500;

    private final Path stateFile;
    private final Uploader uploader;
    private final Listener listener;
    private final Duration baseDelay;
    private final Duration maxDelay;
    private final Duration minInterval;
    private final BooleanSupplier enabled;
    private final int capacity;
    private final Clock clock;
    private final List<Entry> entries = new ArrayList<>();
    private final ScheduledExecutorService worker;
    /** Start of the last attempt, to honour {@code minInterval}. */
    private Instant lastAttemptAt;
    /** Queue-wide pause (after a 429 or a failure). */
    private Instant pausedUntil;
    /** Consecutive failed pauses: the delay doubles with each one. */
    private int pauseLevel;
    private ScheduledFuture<?> scheduled;
    private boolean closed;
    /** Number of writes of the state file (for tests). */
    private int saveCount;

    /**
     * @param minInterval minimum distance between two attempts, to stay under the service's
     *                    uploads-per-minute limit (30/min: 2.5 s gives 24)
     * @param enabled     false while no usable service is configured: the queue then makes no requests
     */
    public UploadQueue(Path stateFile, Uploader uploader, Listener listener, Duration baseDelay, Duration maxDelay,
                       Duration minInterval, BooleanSupplier enabled) {
        this(stateFile, uploader, listener, baseDelay, maxDelay, minInterval, enabled, DEFAULT_CAPACITY);
    }

    UploadQueue(Path stateFile, Uploader uploader, Listener listener, Duration baseDelay, Duration maxDelay,
                Duration minInterval, BooleanSupplier enabled, int capacity) {
        this.stateFile = stateFile;
        this.uploader = uploader;
        this.listener = listener;
        this.baseDelay = baseDelay;
        this.maxDelay = maxDelay;
        this.minInterval = minInterval;
        this.enabled = enabled;
        this.capacity = capacity;
        this.clock = Clock.systemUTC();
        this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Scrapbook-queue");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        load();
    }

    /** Starts processing after {@code initialDelay} (at game start, let loading breathe first). */
    public synchronized void start(Duration initialDelay) {
        schedule(initialDelay);
    }

    /** Adds a file; does nothing if it is already queued. Returns true if it was added. */
    public boolean enqueue(Entry entry) {
        return enqueueAll(List.of(entry)) == 1;
    }

    /**
     * Adds several files, writing the state file only once. Files already queued are
     * skipped. If the queue goes over its capacity the oldest entries are dropped.
     *
     * @return how many entries were added
     */
    public int enqueueAll(List<Entry> newEntries) {
        synchronized (this) {
            if (closed || newEntries.isEmpty()) {
                return 0;
            }
            Set<String> known = new HashSet<>();
            for (Entry e : entries) {
                known.add(e.file);
            }
            int added = 0;
            for (Entry entry : newEntries) {
                if (known.add(entry.file)) {
                    entry.attempts = 0;
                    entry.nextAttemptAt = null;
                    entries.add(entry);
                    added++;
                }
            }
            int excess = entries.size() - capacity;
            if (excess > 0) {
                entries.subList(0, excess).clear();
                LOGGER.warn("Scrapbook: upload queue full, dropped the {} oldest entries", excess);
            }
            if (added > 0) {
                save();
                schedule(Duration.ZERO);
            }
            return added;
        }
    }

    /** True if the file is already queued. */
    public synchronized boolean contains(Path file) {
        String key = file.toAbsolutePath().normalize().toString();
        return entries.stream().anyMatch(e -> e.file.equals(key));
    }

    /**
     * Allows one attempt right away (for example when the player joins a server) without
     * resetting the growing delay: if it fails, the next pause is longer than the last.
     */
    public synchronized void retryNow() {
        if (closed) {
            return;
        }
        Instant now = clock.instant();
        if (pausedUntil != null && pausedUntil.isAfter(now)) {
            pausedUntil = now;
        }
        schedule(Duration.ZERO);
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized int capacity() {
        return capacity;
    }

    public synchronized int count(Source source) {
        return (int) entries.stream().filter(e -> e.source == source).count();
    }

    /** Copy of the queued entries. */
    public synchronized List<Entry> snapshot() {
        return entries.stream().map(Entry::copy).toList();
    }

    synchronized int saveCount() {
        return saveCount;
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }
        worker.shutdownNow();
    }

    // ------------------------------------------------------------------ processing

    private void schedule(Duration delay) {
        if (closed) {
            return;
        }
        if (scheduled != null && !scheduled.isDone()) {
            long remaining = scheduled.getDelay(TimeUnit.MILLISECONDS);
            if (remaining <= delay.toMillis()) {
                return;
            }
            scheduled.cancel(false);
        }
        scheduled = worker.schedule(this::process, Math.max(0, delay.toMillis()), TimeUnit.MILLISECONDS);
    }

    private void process() {
        try {
            while (true) {
                Entry next;
                synchronized (this) {
                    if (closed) {
                        return;
                    }
                    if (entries.isEmpty()) {
                        // From here on an enqueue must schedule a new run.
                        scheduled = null;
                        return;
                    }
                    if (!enabled.getAsBoolean()) {
                        // No usable service: no requests, just look again later.
                        scheduled = null;
                        schedule(DISABLED_RECHECK);
                        return;
                    }
                    Instant now = clock.instant();
                    Instant due = now;
                    if (lastAttemptAt != null && lastAttemptAt.plus(minInterval).isAfter(due)) {
                        due = lastAttemptAt.plus(minInterval);
                    }
                    if (pausedUntil != null && pausedUntil.isAfter(due)) {
                        due = pausedUntil;
                    }
                    if (due.isAfter(now)) {
                        scheduled = null;
                        schedule(Duration.between(now, due));
                        return;
                    }
                    lastAttemptAt = now;
                    next = entries.get(0);
                }
                attempt(next);
            }
        } catch (Throwable t) {
            // No exception may kill the queue thread.
            LOGGER.error("Scrapbook: unexpected error in the upload queue", t);
            synchronized (this) {
                scheduled = null;
                schedule(maxDelay);
            }
        }
    }

    private void attempt(Entry entry) {
        Path path = entry.path();
        UploadMeta meta = new UploadMeta(entry.takenAt, entry.isPublic, entry.caption, entry.world);
        UploadResult result = null;
        ApiException error = null;
        try {
            if (!Files.isRegularFile(path)) {
                throw ApiException.localFile("The file no longer exists", null);
            }
            result = uploader.upload(path, meta);
        } catch (ApiException e) {
            error = e;
        } catch (RuntimeException e) {
            error = ApiException.network(e);
        }

        Entry snapshot;
        Instant resumeAt = null;
        boolean dropped = false;
        synchronized (this) {
            Instant now = clock.instant();
            if (result != null) {
                entries.remove(entry);
                pauseLevel = 0;
                pausedUntil = null;
            } else if (error.kind() == ApiException.Kind.HTTP && error.status() == 429) {
                // Rate limit: not a failure, the queue just waits as asked.
                Duration wait = error.retryAfter() != null ? error.retryAfter() : Duration.ofSeconds(60);
                if (wait.compareTo(maxDelay) > 0) {
                    wait = maxDelay;
                }
                pausedUntil = now.plus(wait).plusMillis(250);
                resumeAt = pausedUntil;
                entry.lastError = error.getMessage();
            } else if (error.isPermanentUploadFailure()) {
                entries.remove(entry);
                dropped = true;
                if (error.kind() == ApiException.Kind.HTTP) {
                    // The service answered the upload itself: it is working.
                    pauseLevel = 0;
                }
            } else {
                // Service, configuration or session problem: pause everything.
                entry.attempts++;
                entry.lastError = error.getMessage();
                pauseLevel++;
                pausedUntil = now.plus(delayFor(pauseLevel, error.retryAfter()));
                entry.nextAttemptAt = pausedUntil;
            }
            save();
            snapshot = entry.copy();
        }

        try {
            if (result != null) {
                LOGGER.info("Scrapbook: uploaded {} as {}", path.getFileName(), result.screenshot().id());
                listener.onUploaded(snapshot, result);
            } else if (resumeAt != null) {
                LOGGER.info("Scrapbook: upload rate limit reached, resuming at {}", resumeAt);
                listener.onRateLimited(snapshot, resumeAt);
            } else if (dropped) {
                LOGGER.warn("Scrapbook: giving up on {}: {}", path.getFileName(), error.getMessage());
                listener.onDropped(snapshot, error);
            } else {
                LOGGER.info("Scrapbook: upload of {} failed ({}), queue paused until {}",
                        path.getFileName(), error.getMessage(), snapshot.nextAttemptAt);
                listener.onRetryScheduled(snapshot, error);
            }
        } catch (RuntimeException e) {
            LOGGER.error("Scrapbook: error while reporting an upload outcome", e);
        }
    }

    /** Length of pause number {@code level}: base, 2×base, 4×base... up to the maximum. */
    Duration delayFor(int level, Duration retryAfter) {
        int shift = Math.min(Math.max(level - 1, 0), 20);
        Duration d = baseDelay.multipliedBy(1L << shift);
        if (d.compareTo(maxDelay) > 0) {
            d = maxDelay;
        }
        if (retryAfter != null && retryAfter.compareTo(d) > 0) {
            d = retryAfter.compareTo(maxDelay) > 0 ? maxDelay : retryAfter;
        }
        return d;
    }

    // ------------------------------------------------------------------ persistence

    private void load() {
        if (stateFile == null || !Files.isRegularFile(stateFile)) {
            return;
        }
        try {
            String text = Files.readString(stateFile, StandardCharsets.UTF_8);
            List<Entry> loaded = Json.GSON.fromJson(text, new TypeToken<List<Entry>>() {
            }.getType());
            if (loaded != null) {
                for (Entry e : loaded) {
                    if (e == null || e.file == null || e.takenAt == null) {
                        continue;
                    }
                    if (e.source == null) {
                        e.source = Source.MANUAL;
                    }
                    entries.add(e);
                }
                if (entries.size() > capacity) {
                    entries.subList(0, entries.size() - capacity).clear();
                }
            }
            LOGGER.info("Scrapbook: {} screenshot(s) queued from the previous session", entries.size());
        } catch (IOException | JsonParseException e) {
            LOGGER.warn("Scrapbook: unreadable queue file, moving it aside: {}", e.toString());
            try {
                Files.move(stateFile, stateFile.resolveSibling(stateFile.getFileName() + ".broken"),
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // It will be overwritten by the next save.
            }
        }
    }

    private void save() {
        saveCount++;
        if (stateFile == null) {
            return;
        }
        try {
            Files.createDirectories(stateFile.getParent());
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.writeString(tmp, Json.GSON.toJson(entries), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Scrapbook: cannot save the queue: {}", e.toString());
        }
    }
}
