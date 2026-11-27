package tech.serod.scrapbook.server;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Scrapbook service: HTTP API, media, web gallery and on-disk store. Plain Java (JDK,
 * Gson, SLF4J): it knows nothing about Minecraft.
 *
 * <p>Threads, all daemon: a small HTTP pool with a bounded queue (when it is full the
 * request gets 503), one image thread (every decode and encode, so CPU use is at most one
 * core and heap use is bounded, see {@link Images}), two threads for outgoing avatar
 * fetches, one for listener events and one HTTP watchdog (see {@link Watchdog}). Thread
 * priorities are set but not relied on: HotSpot ignores them on Linux by default. What
 * keeps the game unaffected is that nothing runs on its thread, heavy work is confined to
 * the single image thread, and background rebuilds are throttled (see {@link Variants}).
 * {@link #stop} returns within its deadline.
 */
public final class ScrapbookServer {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");

    private final ServerConfig config;
    private final Events events = new Events();
    private volatile Store store;
    private Variants variants;
    private Api api;
    private HttpServer http;
    private ThreadPoolExecutor httpPool;
    private ThreadPoolExecutor overflowPool;
    private ThreadPoolExecutor imagePool;
    private ThreadPoolExecutor netPool;
    private Watchdog watchdog;
    private Watchdog.Settings watchdogSettings = Watchdog.Settings.defaults();
    private Variants.Maker variantMaker;
    private volatile boolean running;
    private volatile boolean stopped;
    private volatile Map<String, String> blueMapMaps = Map.of();

    public ScrapbookServer(ServerConfig config) {
        this.config = config;
    }

    public ServerConfig config() {
        return config;
    }

    /**
     * Loads the store and starts listening. Blocking (disk reads, socket bind): call it from
     * a service thread, never from the Minecraft server thread.
     *
     * @throws IOException          if the store cannot be read or the port cannot be bound
     * @throws IllegalStateException if the data folder still holds the Python service's
     *                               database without a migrated store
     */
    public synchronized void start() throws IOException {
        if (running || stopped) {
            throw new IllegalStateException("already started or stopped");
        }
        try {
            doStart();
        } catch (IOException | RuntimeException e) {
            stop(Duration.ofSeconds(2));
            throw e;
        }
    }

    private void doStart() throws IOException {
        Path data = config.dataDir();
        if (Files.exists(data.resolve("db.sqlite3")) && !Files.exists(config.storeDir().resolve("format.json"))) {
            throw new IllegalStateException("The data folder " + data.toAbsolutePath()
                    + " holds a database of the old Python service: migrate it first with"
                    + " tools/migrate_from_python_service.py (see the mod README)");
        }
        Files.createDirectories(config.mediaDir());
        Files.createDirectories(config.tmpDir());
        cleanTmp();
        store = new Store(config.storeDir(), Clock.systemUTC());
        store.load();
        Storage storage = new FilesystemStorage(config.mediaDir());
        logOrphans();

        imagePool = Threads.pool("Scrapbook-Images", 1, 64, Thread.MIN_PRIORITY, new ThreadPoolExecutor.AbortPolicy());
        netPool = Threads.pool("Scrapbook-Net", 2, 32, Thread.NORM_PRIORITY - 1, new ThreadPoolExecutor.AbortPolicy());
        variants = new Variants(store, storage, config, imagePool);
        if (variantMaker != null) {
            variants.maker(variantMaker);
        }
        Avatars avatars = new Avatars(store, storage, config, netPool);
        api = new Api(config, store, storage, avatars, variants, events, () -> blueMapMaps);

        overflowPool = Threads.pool(1, 16, Threads.factory("Scrapbook-HTTP-busy", Thread.NORM_PRIORITY - 1,
                Api.OverflowThread::new), new ThreadPoolExecutor.AbortPolicy());
        // Saturated pool: the request goes to the overflow thread, which only answers 503; if
        // that is saturated too, the JDK server closes the connection.
        httpPool = Threads.pool("Scrapbook-HTTP", config.httpThreads(), config.httpQueue(), Thread.NORM_PRIORITY - 1,
                (r, pool) -> overflowPool.execute(r));

        InetSocketAddress address = new InetSocketAddress(InetAddress.getByName(config.bindAddress()), config.port());
        watchdog = new Watchdog(watchdogSettings);
        http = HttpServer.create(address, 64);
        http.createContext("/", api);
        // Every exchange, the 503 ones on the overflow thread included, runs under the watchdog.
        http.setExecutor(watchdog.wrap(httpPool));
        // The JDK server's dispatcher thread inherits daemon status from here.
        http.start();
        running = true;

        if (config.authInsecure()) {
            String banner = "!".repeat(72);
            LOG.warn("\n{}\n!!  Scrapbook authInsecure = true: DEVELOPMENT MODE IS ON\n"
                    + "!!  Mojang is NOT consulted: anyone can authenticate with any\n"
                    + "!!  name. Never use this in production.\n{}", banner, banner);
        }
        if (config.usercache() != null) {
            LOG.info("Scrapbook: allowed players read from {}", config.usercache());
        } else {
            LOG.info("Scrapbook: anyone with a Minecraft account may sign in (no usercache restriction)");
        }
        LOG.info("Scrapbook service listening on {}:{}", config.bindAddress(), port());
        variants.startBackgroundJob();
    }

    private void cleanTmp() throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(config.tmpDir())) {
            for (Path f : files) {
                if (Files.isRegularFile(f)) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    /** Media folders without a record (a crash in the middle of an upload): logged, never deleted. */
    private void logOrphans() {
        int orphans = 0;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(config.mediaDir())) {
            for (Path d : dirs) {
                String name = d.getFileName().toString();
                if (Files.isDirectory(d) && Store.ID.matcher(name).matches() && store.get(name) == null) {
                    orphans++;
                }
            }
        } catch (IOException e) {
            LOG.warn("Scrapbook: cannot scan {}: {}", config.mediaDir(), e.toString());
        }
        if (orphans > 0) {
            LOG.warn("Scrapbook: {} media folders in {} have no screenshot record (left untouched)", orphans,
                    config.mediaDir());
        }
    }

    /** The port actually bound (useful with port 0). */
    public int port() {
        HttpServer h = http;
        return h == null ? -1 : h.getAddress().getPort();
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Stops listening and ends every service thread, waiting at most {@code deadline}
     * overall. Safe to call more than once and before {@link #start}.
     */
    public void stop(Duration deadline) {
        long end = System.nanoTime() + deadline.toNanos();
        HttpServer h;
        synchronized (this) {
            if (stopped) {
                return;
            }
            stopped = true;
            running = false;
            h = http;
        }
        if (api != null) {
            api.stopping();
        }
        if (variants != null) {
            variants.stop();
        }
        if (h != null) {
            // HttpServer.stop waits for exchanges to end and joins its dispatcher: do it on
            // a helper thread so that nothing can block us past the deadline.
            Thread stopper = Threads.factory("Scrapbook-Stop", Thread.NORM_PRIORITY).newThread(() -> h.stop(0));
            stopper.start();
            try {
                stopper.join(Math.max(1, remainingMillis(end) / 2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (watchdog != null) {
            watchdog.stop();
        }
        List<ExecutorService> pools = new ArrayList<>();
        for (ExecutorService p : new ExecutorService[] {httpPool, overflowPool, imagePool, netPool, events.executor()}) {
            if (p != null) {
                p.shutdownNow();
                pools.add(p);
            }
        }
        for (ExecutorService p : pools) {
            try {
                if (!p.awaitTermination(Math.max(1, remainingMillis(end)), TimeUnit.MILLISECONDS)) {
                    LOG.warn("Scrapbook: some service threads did not end in time (daemon threads, left behind)");
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        LOG.info("Scrapbook service stopped");
    }

    private static long remainingMillis(long end) {
        return Math.max(0, (end - System.nanoTime()) / 1_000_000);
    }

    // ------------------------------------------------------------------ integration API

    /** Registers a listener (see {@link ScreenshotListener} for the threading rules). */
    public void addListener(ScreenshotListener listener) {
        events.add(listener);
    }

    public void removeListener(ScreenshotListener listener) {
        events.remove(listener);
    }

    /**
     * Tells the web gallery which BlueMap map shows which dimension (dimension resource id to
     * BlueMap map id), for its "Show on map" link. The map integration sets it when BlueMap
     * is enabled and clears it (empty map) when BlueMap goes away. Any thread.
     */
    public void setBlueMapMaps(Map<String, String> mapIdByDimension) {
        blueMapMaps = Map.copyOf(mapIdByDimension);
    }

    /**
     * Every public screenshot that has a world position, newest first (immutable). Never
     * blocks: it returns a snapshot the store replaces after each change, without taking
     * any lock, so it is safe from any thread (map plugin threads, the server thread).
     * Empty before {@link #start}.
     */
    public List<ScreenshotInfo> publicScreenshotsWithWorld() {
        Store s = store;
        return s == null ? List.of() : s.publicWithWorld();
    }

    /** For tests in this package. */
    Store store() {
        return store;
    }

    /** For tests in this package: call before {@link #start}. */
    void watchdogSettings(Watchdog.Settings settings) {
        watchdogSettings = settings;
    }

    /** For tests in this package: call before {@link #start}. */
    void variantMaker(Variants.Maker maker) {
        variantMaker = maker;
    }

    /** For tests in this package. */
    Watchdog watchdog() {
        return watchdog;
    }

    /** For tests in this package. */
    Variants variants() {
        return variants;
    }
}
