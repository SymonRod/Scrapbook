package tech.serod.scrapbook.client;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import tech.serod.scrapbook.api.ApiException;
import tech.serod.scrapbook.api.BulkFeeder;
import tech.serod.scrapbook.api.DiskCache;
import tech.serod.scrapbook.api.MediaRepository;
import tech.serod.scrapbook.api.ScrapbookApi;
import tech.serod.scrapbook.api.TokenStore;
import tech.serod.scrapbook.api.UploadQueue;
import tech.serod.scrapbook.api.UploadedRegistry;
import tech.serod.scrapbook.api.model.WorldInfo;

/**
 * Holds the pieces of the mod together: API client, queue, caches, background threads.
 * Created once when the client starts.
 */
public final class ScrapbookServices {
    private static final long THUMBNAIL_CACHE_BYTES = 128L * 1024 * 1024;
    private static final long ORIGINAL_CACHE_BYTES = 512L * 1024 * 1024;
    /** The service accepts 30 uploads per minute (attempts included): we make at most 24. */
    private static final Duration MIN_UPLOAD_INTERVAL = Duration.ofMillis(2500);

    /** Old screenshots are handed to the queue this many at a time. */
    private static final int BULK_CHUNK = 100;

    private static volatile ScrapbookServices instance;

    /** A screenshot just taken, remembered for the manual upload link in chat. */
    public record PendingShot(Path file, Instant takenAt, WorldInfo world) {
    }

    private final Path screenshotsDir;
    private final ScrapbookApi api;
    private final UploadQueue queue;
    private final UploadedRegistry registry;
    private final MediaRepository media;
    private final BulkFeeder bulkFeeder;
    private final ExecutorService network;
    private final ExecutorService watcher;
    private final Notifier notifier;
    private final Map<String, PendingShot> recentShots = new ConcurrentHashMap<>();

    private ScrapbookServices(Path gameDir, Path configDir) {
        this.screenshotsDir = gameDir.resolve("screenshots");
        Path dataDir = gameDir.resolve("scrapbook");

        // Network and decoding: a few low priority threads, unbounded queue.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                daemonFactory("Scrapbook-net"));
        pool.allowCoreThreadTimeOut(true);
        this.network = pool;
        this.watcher = Executors.newSingleThreadExecutor(daemonFactory("Scrapbook-file-wait"));
        ExecutorService httpExecutor = Executors.newCachedThreadPool(daemonFactory("Scrapbook-http"));

        TokenStore tokens = new TokenStore(configDir.resolve("scrapbook").resolve("token.json"));
        this.api = new ScrapbookApi(ClientConfig::baseUrl, new MinecraftSessionAuthenticator(), tokens, httpExecutor,
                ScrapbookApi.Timeouts.DEFAULT);
        this.registry = new UploadedRegistry(dataDir.resolve("uploaded.json"));
        this.notifier = new Notifier(this);
        this.queue = new UploadQueue(dataDir.resolve("queue.json"), api::upload, notifier,
                Duration.ofSeconds(30), Duration.ofHours(1), MIN_UPLOAD_INTERVAL, ClientConfig::isConfigured);
        this.bulkFeeder = new BulkFeeder(queue, BULK_CHUNK);
        this.media = new MediaRepository(api,
                new DiskCache(dataDir.resolve("cache").resolve("thumbnails"), THUMBNAIL_CACHE_BYTES),
                new DiskCache(dataDir.resolve("cache").resolve("originals"), ORIGINAL_CACHE_BYTES),
                network);
    }

    static synchronized void init(Path gameDir, Path configDir) {
        if (instance == null) {
            instance = new ScrapbookServices(gameDir, configDir);
        }
    }

    /** The services; {@code null} only if the mod was not initialised (never on the client). */
    public static ScrapbookServices get() {
        return instance;
    }

    void start() {
        queue.start(Duration.ofSeconds(15));
    }

    public ScrapbookApi api() {
        return api;
    }

    public UploadQueue queue() {
        return queue;
    }

    public UploadedRegistry registry() {
        return registry;
    }

    public MediaRepository media() {
        return media;
    }

    public BulkFeeder bulkFeeder() {
        return bulkFeeder;
    }

    public Notifier notifier() {
        return notifier;
    }

    public Path screenshotsDir() {
        return screenshotsDir;
    }

    public ExecutorService network() {
        return network;
    }

    ExecutorService watcher() {
        return watcher;
    }

    void rememberShot(PendingShot shot) {
        // Only a few are kept: they only serve the "Upload" link in chat.
        if (recentShots.size() > 64) {
            recentShots.clear();
        }
        recentShots.put(shot.file().getFileName().toString(), shot);
    }

    PendingShot recentShot(String fileName) {
        return recentShots.get(fileName);
    }

    /**
     * Runs {@code task} in the background and completes the future on Minecraft's main
     * thread. Exceptions stay in the future, they never escape. Without a configured
     * service the task is not run and the future fails with {@code NOT_CONFIGURED}.
     */
    public <T> CompletableFuture<T> async(Callable<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (!ClientConfig.isConfigured()) {
            result.completeExceptionally(ApiException.notConfigured("baseUrl is empty"));
            return result;
        }
        try {
            network.execute(() -> {
                try {
                    T value = task.call();
                    Minecraft.getInstance().execute(() -> result.complete(value));
                } catch (Throwable t) {
                    Minecraft.getInstance().execute(() -> result.completeExceptionally(t));
                }
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        };
    }
}
