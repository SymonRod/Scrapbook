package tech.serod.scrapbook.server;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Settings of the embedded service (see the configuration table in CONTRACT.md). Plain
 * values only: the NeoForge glue fills it from {@code config/scrapbook-server.toml}, tests
 * build it directly.
 *
 * @param dataDir           storage folder: {@code store/} (JSON metadata) and {@code media/}
 * @param bindAddress       address the HTTP server listens on
 * @param port              TCP port, {@code 0} for an ephemeral one (tests)
 * @param title             title shown by the web gallery
 * @param usercache         the Minecraft server's {@code usercache.json}, or {@code null}: when
 *                          set, only players listed there (or who authenticated before) may sign in
 * @param adminUuids        dashed lowercase UUIDs that may delete any screenshot
 * @param trustedProxies    addresses or CIDR ranges whose {@code X-Forwarded-For} is trusted
 * @param publicUrl         external base URL of the gallery (integrations), or empty
 * @param blueMapUrl        BlueMap's external URL (reserved), or empty
 * @param challengeTtl      lifetime of an authentication challenge
 * @param avatarRefresh     an avatar is refreshed at most this often
 * @param avatarRetry       after a failed avatar fetch, no new attempt for this long
 * @param avatarWait        how long a request waits for a missing avatar before the placeholder
 * @param sessionTimeout    connect and read timeout towards the session server
 * @param maxJsonBytes      largest body accepted on every route except the upload
 * @param maxImagePixels    largest accepted pixel count (decompression bombs)
 * @param httpThreads       HTTP worker threads
 * @param httpQueue         requests waiting for a worker before the service answers 503
 */
public record ServerConfig(
        Path dataDir,
        String bindAddress,
        int port,
        String title,
        Path usercache,
        Set<String> adminUuids,
        long maxUploadBytes,
        long quotaBytes,
        int ratePerMinute,
        int authRatePerMinute,
        int tokenDays,
        String sessionUrl,
        boolean authInsecure,
        List<String> trustedProxies,
        String publicUrl,
        String blueMapUrl,
        Duration challengeTtl,
        Duration avatarRefresh,
        Duration avatarRetry,
        Duration avatarWait,
        Duration sessionTimeout,
        int maxJsonBytes,
        long maxImagePixels,
        int httpThreads,
        int httpQueue) {

    public static final long MB = 1024L * 1024L;
    public static final String DEFAULT_SESSION_URL = "https://sessionserver.mojang.com";

    public ServerConfig {
        Objects.requireNonNull(dataDir, "dataDir");
        bindAddress = bindAddress == null || bindAddress.isBlank() ? "0.0.0.0" : bindAddress.strip();
        title = title == null || title.isBlank() ? "Scrapbook" : title.strip();
        if (title.length() > 100) {
            title = title.substring(0, 100);
        }
        adminUuids = Set.copyOf(adminUuids == null ? Set.of() : adminUuids);
        sessionUrl = stripSlash(sessionUrl == null || sessionUrl.isBlank() ? DEFAULT_SESSION_URL : sessionUrl.strip());
        trustedProxies = List.copyOf(trustedProxies == null ? List.of() : trustedProxies);
        publicUrl = publicUrl == null ? "" : stripSlash(publicUrl.strip());
        blueMapUrl = blueMapUrl == null ? "" : stripSlash(blueMapUrl.strip());
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        positive("maxUploadBytes", maxUploadBytes);
        positive("quotaBytes", quotaBytes);
        positive("ratePerMinute", ratePerMinute);
        positive("authRatePerMinute", authRatePerMinute);
        positive("tokenDays", tokenDays);
        positive("maxJsonBytes", maxJsonBytes);
        positive("maxImagePixels", maxImagePixels);
        positive("httpThreads", httpThreads);
        positive("httpQueue", httpQueue);
    }

    private static void positive(String name, long value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be at least 1, got " + value);
        }
    }

    private static String stripSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** Metadata folder (JSON files). */
    public Path storeDir() {
        return dataDir.resolve("store");
    }

    /** Media folder, same layout as the Python service: {@code media/<id>/<variant>}. */
    public Path mediaDir() {
        return dataDir.resolve("media");
    }

    /** Uploads in progress and other temporary files. */
    public Path tmpDir() {
        return dataDir.resolve("tmp");
    }

    public static Builder builder(Path dataDir) {
        return new Builder(dataDir);
    }

    public Builder toBuilder() {
        Builder b = new Builder(dataDir);
        b.bindAddress = bindAddress;
        b.port = port;
        b.title = title;
        b.usercache = usercache;
        b.adminUuids = adminUuids;
        b.maxUploadBytes = maxUploadBytes;
        b.quotaBytes = quotaBytes;
        b.ratePerMinute = ratePerMinute;
        b.authRatePerMinute = authRatePerMinute;
        b.tokenDays = tokenDays;
        b.sessionUrl = sessionUrl;
        b.authInsecure = authInsecure;
        b.trustedProxies = trustedProxies;
        b.publicUrl = publicUrl;
        b.blueMapUrl = blueMapUrl;
        b.challengeTtl = challengeTtl;
        b.avatarRefresh = avatarRefresh;
        b.avatarRetry = avatarRetry;
        b.avatarWait = avatarWait;
        b.sessionTimeout = sessionTimeout;
        b.maxJsonBytes = maxJsonBytes;
        b.maxImagePixels = maxImagePixels;
        b.httpThreads = httpThreads;
        b.httpQueue = httpQueue;
        return b;
    }

    /** Builder with the defaults of the contract. */
    public static final class Builder {
        private Path dataDir;
        private String bindAddress = "0.0.0.0";
        private int port = 8102;
        private String title = "Scrapbook";
        private Path usercache;
        private Set<String> adminUuids = Set.of();
        private long maxUploadBytes = 25 * MB;
        private long quotaBytes = 5120 * MB;
        private int ratePerMinute = 30;
        private int authRatePerMinute = 20;
        private int tokenDays = 30;
        private String sessionUrl = DEFAULT_SESSION_URL;
        private boolean authInsecure;
        private List<String> trustedProxies = List.of("127.0.0.1", "::1");
        private String publicUrl = "";
        private String blueMapUrl = "";
        private Duration challengeTtl = Duration.ofSeconds(60);
        private Duration avatarRefresh = Duration.ofDays(1);
        private Duration avatarRetry = Duration.ofMinutes(5);
        private Duration avatarWait = Duration.ofSeconds(2);
        private Duration sessionTimeout = Duration.ofSeconds(5);
        private int maxJsonBytes = 64 * 1024;
        // 8K is 33 million pixels; same limit as the Python service.
        private long maxImagePixels = 40_000_000L;
        private int httpThreads = 6;
        private int httpQueue = 32;

        private Builder(Path dataDir) {
            this.dataDir = dataDir;
        }

        public Builder dataDir(Path v) { dataDir = v; return this; }
        public Builder bindAddress(String v) { bindAddress = v; return this; }
        public Builder port(int v) { port = v; return this; }
        public Builder title(String v) { title = v; return this; }
        public Builder usercache(Path v) { usercache = v; return this; }
        public Builder adminUuids(Set<String> v) { adminUuids = v; return this; }
        public Builder maxUploadBytes(long v) { maxUploadBytes = v; return this; }
        public Builder quotaBytes(long v) { quotaBytes = v; return this; }
        public Builder ratePerMinute(int v) { ratePerMinute = v; return this; }
        public Builder authRatePerMinute(int v) { authRatePerMinute = v; return this; }
        public Builder tokenDays(int v) { tokenDays = v; return this; }
        public Builder sessionUrl(String v) { sessionUrl = v; return this; }
        public Builder authInsecure(boolean v) { authInsecure = v; return this; }
        public Builder trustedProxies(List<String> v) { trustedProxies = v; return this; }
        public Builder publicUrl(String v) { publicUrl = v; return this; }
        public Builder blueMapUrl(String v) { blueMapUrl = v; return this; }
        public Builder challengeTtl(Duration v) { challengeTtl = v; return this; }
        public Builder avatarRefresh(Duration v) { avatarRefresh = v; return this; }
        public Builder avatarRetry(Duration v) { avatarRetry = v; return this; }
        public Builder avatarWait(Duration v) { avatarWait = v; return this; }
        public Builder sessionTimeout(Duration v) { sessionTimeout = v; return this; }
        public Builder maxJsonBytes(int v) { maxJsonBytes = v; return this; }
        public Builder maxImagePixels(long v) { maxImagePixels = v; return this; }
        public Builder httpThreads(int v) { httpThreads = v; return this; }
        public Builder httpQueue(int v) { httpQueue = v; return this; }

        public ServerConfig build() {
            return new ServerConfig(dataDir, bindAddress, port, title, usercache, adminUuids, maxUploadBytes,
                    quotaBytes, ratePerMinute, authRatePerMinute, tokenDays, sessionUrl, authInsecure,
                    trustedProxies, publicUrl, blueMapUrl, challengeTtl, avatarRefresh, avatarRetry, avatarWait,
                    sessionTimeout, maxJsonBytes, maxImagePixels, httpThreads, httpQueue);
        }
    }

    /**
     * Dashed lowercase form of a UUID; the undashed form is accepted too.
     *
     * @throws IllegalArgumentException if it is not a UUID
     */
    public static String normalizeUuid(String raw) {
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.matches("[0-9a-f]{32}")) {
            s = s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16) + "-"
                    + s.substring(16, 20) + "-" + s.substring(20);
        }
        if (!s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("not a UUID: " + raw);
        }
        return s;
    }
}
