package tech.serod.scrapbook.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.api.model.ScreenshotPage;
import tech.serod.scrapbook.api.model.UploadMeta;
import tech.serod.scrapbook.api.model.UploadResult;
import tech.serod.scrapbook.api.model.WorldInfo;

class ScrapbookApiTest {
    static final ScrapbookApi.Timeouts FAST = new ScrapbookApi.Timeouts(
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(5));

    @TempDir
    Path tmp;
    FakeService server;
    final List<String> joined = new CopyOnWriteArrayList<>();
    volatile boolean joinFails;

    final SessionAuthenticator auth = new SessionAuthenticator() {
        @Override
        public String username() {
            return "Tester";
        }

        @Override
        public void joinServer(String serverId) throws Exception {
            if (joinFails) {
                throw new Exception("no session");
            }
            joined.add(serverId);
            // Plays the part of Mojang's session server for the fake service.
            server.joinedHashes.add(serverId);
        }
    };

    @BeforeEach
    void start() throws IOException {
        server = new FakeService();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    ScrapbookApi api(String baseUrl, TokenStore tokens) {
        return new ScrapbookApi(() -> baseUrl, auth, tokens, null, FAST);
    }

    ScrapbookApi api() {
        return api(server.baseUrl(), new TokenStore(tmp.resolve("token.json")));
    }

    static Path png(Path dir, String name, String payload) throws IOException {
        byte[] sig = FakeService.PNG_SIGNATURE;
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        byte[] iend = {0, 0, 0, 0, 'I', 'E', 'N', 'D', (byte) 0xAE, 0x42, 0x60, (byte) 0x82};
        byte[] all = new byte[sig.length + body.length + iend.length];
        System.arraycopy(sig, 0, all, 0, sig.length);
        System.arraycopy(body, 0, all, sig.length, body.length);
        System.arraycopy(iend, 0, all, sig.length + body.length, iend.length);
        Path p = dir.resolve(name);
        Files.write(p, all);
        return p;
    }

    @Test
    void healthWithoutAuth() throws Exception {
        assertTrue(api().health());
        assertEquals(0, server.challenges.get());
    }

    @Test
    void handshakeAndMultipartUpload() throws Exception {
        Path file = png(tmp, "2026-11-26_20.15.03.png", "pixel");
        byte[] before = Files.readAllBytes(file);
        long mtimeBefore = Files.getLastModifiedTime(file).toMillis();
        Path tokenFile = tmp.resolve("cfg/token.json");
        ScrapbookApi api = api(server.baseUrl(), new TokenStore(tokenFile));

        WorldInfo world = new WorldInfo("minecraft:overworld", -2662.5, 136, 2433.5, 12.5f, -4f, "minecraft:cherry_grove");
        UploadResult r = api.upload(file, new UploadMeta(Instant.parse("2026-11-26T20:15:03Z"), false, null, world));

        assertTrue(r.created());
        assertEquals(1, server.challenges.get());
        assertEquals(1, server.verifies.get());
        assertEquals(1, joined.size());
        assertEquals(40, joined.get(0).length());
        assertTrue(server.pendingServerIds.isEmpty());
        FakeService.Uploaded up = server.uploads.get(0);
        assertArrayEquals(before, up.file(), "the file must arrive byte for byte");
        assertEquals("2026-11-26T20:15:03Z", up.meta().get("takenAt").getAsString());
        assertFalse(up.meta().get("public").getAsBoolean());
        assertEquals("minecraft:cherry_grove", up.meta().getAsJsonObject("world").get("biome").getAsString());
        assertEquals(r.screenshot().id(), up.id());
        assertEquals(FakeService.PLAYER_UUID, r.screenshot().owner().uuid());

        // The local file was not touched.
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals(mtimeBefore, Files.getLastModifiedTime(file).toMillis());

        // The token is on disk and reused by a new client (no new handshake).
        assertTrue(Files.isRegularFile(tokenFile));
        ScrapbookApi again = api(server.baseUrl(), new TokenStore(tokenFile));
        again.me();
        assertEquals(1, server.challenges.get());
    }

    @Test
    void duplicateUploadReturnsExisting() throws Exception {
        Path a = png(tmp, "a.png", "same");
        Path b = png(tmp, "b.png", "same");
        ScrapbookApi api = api();
        UploadResult first = api.upload(a, new UploadMeta(Instant.now(), false, null, null));
        UploadResult second = api.upload(b, new UploadMeta(Instant.now(), true, null, null));
        assertTrue(first.created());
        assertFalse(second.created());
        assertEquals(first.screenshot().id(), second.screenshot().id());
    }

    @Test
    void paginatedListWithCursor() throws Exception {
        for (int i = 0; i < 5; i++) {
            server.addScreenshot("pub" + i, "2026-11-2" + i + "T10:00:00Z", true, "11111111-2222-3333-4444-555555555555");
        }
        server.addScreenshot("priv0", "2026-11-25T10:00:00Z", false, "11111111-2222-3333-4444-555555555555");
        ScrapbookApi api = api();
        ScreenshotPage p1 = api.list(false, null, 2, null);
        assertEquals(List.of("pub4", "pub3"), p1.items().stream().map(Screenshot::id).toList());
        assertNotNull(p1.nextCursor());
        ScreenshotPage p2 = api.list(false, null, 2, p1.nextCursor());
        assertEquals(List.of("pub2", "pub1"), p2.items().stream().map(Screenshot::id).toList());
        ScreenshotPage p3 = api.list(false, null, 2, p2.nextCursor());
        assertEquals(List.of("pub0"), p3.items().stream().map(Screenshot::id).toList());
        assertNull(p3.nextCursor());
        assertEquals(Instant.parse("2026-11-24T10:00:00Z"), p1.items().get(0).takenAt());
        // The public list needs no authentication.
        assertEquals(0, server.challenges.get());
    }

    @Test
    void mineScopeAuthenticates() throws Exception {
        Path file = png(tmp, "mine.png", "mine");
        ScrapbookApi api = api();
        api.upload(file, new UploadMeta(Instant.now(), false, null, null));
        ScreenshotPage mine = api.list(true, null, 10, null);
        assertEquals(1, mine.items().size());
        assertFalse(mine.items().get(0).isPublic());
        assertTrue(server.requests.stream().anyMatch(r -> r.path().equals("/api/v1/screenshots") && r.method().equals("GET")
                && r.auth() != null));
    }

    @Test
    void unauthorizedTriggersNewHandshakeAndRetry() throws Exception {
        ScrapbookApi api = api();
        api.me();
        assertEquals(1, server.challenges.get());
        server.revokeTokens();
        api.me();
        assertEquals(2, server.challenges.get(), "on a 401 the handshake is done again once");
        long meCalls = server.requests.stream().filter(r -> r.path().equals("/api/v1/me")).count();
        assertEquals(3, meCalls);
    }

    @Test
    void unauthorizedOnOptionalEndpointRetriesToo() throws Exception {
        server.addScreenshot("pub0", "2026-11-20T10:00:00Z", true, "11111111-2222-3333-4444-555555555555");
        ScrapbookApi api = api();
        api.me();
        server.revokeTokens();
        ScreenshotPage page = api.list(false, null, 10, null);
        assertEquals(1, page.items().size());
        assertEquals(2, server.challenges.get());
    }

    @Test
    void unauthorizedTwiceGivesUp() {
        server.verifyStatus = 401;
        ScrapbookApi api = api();
        ApiException e = assertThrows(ApiException.class, api::me);
        assertEquals(401, e.status());
        assertEquals("unauthorized", e.code());
        assertFalse(e.isPermanentUploadFailure());
    }

    @Test
    void joinServerFailureStillTriesVerify() {
        joinFails = true;
        server.insecure = true;
        ScrapbookApi api = api();
        // In development mode the service accepts the serverId even without a join.
        assertDoesNotThrowApi(api::me);
        assertEquals(1, server.verifies.get());
    }

    @Test
    void joinServerGetsHashDerivedFromServerId() throws Exception {
        api().me();
        assertEquals(1, joined.size());
        String serverId = String.format("%040x", 1);
        // Computed independently: lowercase hex SHA-1 of "scrapbook:" + serverId.
        String expected = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1")
                .digest(("scrapbook:" + serverId).getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, joined.get(0));
        assertFalse(joined.contains(serverId), "the service's value must never reach joinServer");
        assertEquals(expected, ScrapbookApi.joinHash(serverId));
    }

    @Test
    void invalidServerIdStopsBeforeJoinServer() {
        for (String bad : List.of("ABCDEF" + "0".repeat(34), "0".repeat(39), "0".repeat(41), "0".repeat(64),
                "g".repeat(40), "0".repeat(39) + "\n")) {
            server.challengeOverride = bad;
            ApiException e = assertThrows(ApiException.class, api()::me, bad);
            assertEquals(ApiException.Kind.INVALID_RESPONSE, e.kind());
        }
        assertTrue(joined.isEmpty(), "joinServer must not be called");
        assertEquals(0, server.verifies.get(), "verify must not be called");
    }

    @Test
    void plainHttpOnlyForLoopback() throws Exception {
        for (String url : List.of("http://example.com", "http://192.168.1.10:8080", "http://localhost.example.com",
                "ftp://localhost", "localhost:8080", "https://")) {
            ApiException e = assertThrows(ApiException.class, api(url, new TokenStore(null))::health, url);
            assertEquals(ApiException.Kind.NOT_CONFIGURED, e.kind(), url);
            assertFalse(api(url, new TokenStore(null)).isConfigured(), url);
        }
        assertTrue(server.requests.isEmpty(), "no request may leave towards a refused address");
        for (String url : List.of("https://scrapbook.example.com", "https://scrapbook.example.com/", "http://localhost:8080",
                "http://127.0.0.1", "http://[::1]:8080", "HTTP://LOCALHOST")) {
            assertEquals(BaseUrls.Status.OK, BaseUrls.check(url), url);
        }
        assertEquals(BaseUrls.Status.INSECURE, BaseUrls.check("http://example.com"));
        assertEquals(BaseUrls.Status.EMPTY, BaseUrls.check(""));
        // The fake service itself runs on http://127.0.0.1 and is accepted.
        assertTrue(api().health());
    }

    @Test
    void sessionUnavailableIsRetryable() {
        server.verifyStatus = 502;
        ApiException e = assertThrows(ApiException.class, api()::me);
        assertEquals(502, e.status());
        assertEquals("session_unavailable", e.code());
        assertFalse(e.isPermanentUploadFailure());
    }

    @Test
    void errorBodyIsParsed() throws Exception {
        Path file = png(tmp, "big.png", "x");
        server.uploadOverride = attempt -> new int[]{413};
        ApiException e = assertThrows(ApiException.class,
                () -> api().upload(file, new UploadMeta(Instant.now(), false, null, null)));
        assertEquals(413, e.status());
        assertEquals("too_large", e.code());
        assertEquals("Forced", e.serverMessage());
        assertTrue(e.isPermanentUploadFailure());
    }

    @Test
    void rateLimitCarriesRetryAfter() throws Exception {
        Path file = png(tmp, "r.png", "x");
        server.retryAfterSeconds = 17;
        server.uploadOverride = attempt -> new int[]{429};
        ApiException e = assertThrows(ApiException.class,
                () -> api().upload(file, new UploadMeta(Instant.now(), false, null, null)));
        assertEquals(429, e.status());
        assertEquals(Duration.ofSeconds(17), e.retryAfter());
        assertFalse(e.isPermanentUploadFailure());
    }

    @Test
    void notPngIsRejected() throws Exception {
        Path file = tmp.resolve("fake.png");
        Files.writeString(file, "I am not a png");
        ApiException e = assertThrows(ApiException.class,
                () -> api().upload(file, new UploadMeta(Instant.now(), false, null, null)));
        assertEquals(415, e.status());
        assertTrue(e.isPermanentUploadFailure());
    }

    @Test
    void missingLocalFile() {
        ApiException e = assertThrows(ApiException.class,
                () -> api().upload(tmp.resolve("missing.png"), new UploadMeta(Instant.now(), false, null, null)));
        assertEquals(ApiException.Kind.LOCAL_FILE, e.kind());
        assertTrue(e.isPermanentUploadFailure());
    }

    @Test
    void unreachableServiceIsNetworkError() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        ScrapbookApi api = api("http://127.0.0.1:" + port, new TokenStore(null));
        ApiException e = assertThrows(ApiException.class, api::health);
        assertEquals(ApiException.Kind.NETWORK, e.kind());
        assertFalse(e.isPermanentUploadFailure());
    }

    @Test
    void timeoutIsNetworkError() throws Exception {
        // A socket that accepts and never answers.
        try (ServerSocket silent = new ServerSocket(0)) {
            ScrapbookApi api = new ScrapbookApi(() -> "http://127.0.0.1:" + silent.getLocalPort(), auth, new TokenStore(null),
                    null, new ScrapbookApi.Timeouts(Duration.ofSeconds(1), Duration.ofMillis(500), Duration.ofMillis(500),
                    Duration.ofMillis(500)));
            long t0 = System.nanoTime();
            ApiException e = assertThrows(ApiException.class, api::health);
            assertEquals(ApiException.Kind.NETWORK, e.kind());
            assertTrue(Duration.ofNanos(System.nanoTime() - t0).toSeconds() < 5);
        }
    }

    @Test
    void blankBaseUrlIsNotConfigured() {
        ApiException e = assertThrows(ApiException.class, api(" ", new TokenStore(null))::health);
        assertEquals(ApiException.Kind.NOT_CONFIGURED, e.kind());
        assertFalse(e.isPermanentUploadFailure());
    }

    @Test
    void patchAndDelete() throws Exception {
        Path file = png(tmp, "p.png", "p");
        ScrapbookApi api = api();
        String id = api.upload(file, new UploadMeta(Instant.now(), false, null, null)).screenshot().id();
        Screenshot pub = api.patch(id, true, Optional.of("Il primo mecha"));
        assertTrue(pub.isPublic());
        assertEquals("Il primo mecha", pub.caption());
        Screenshot noCaption = api.patch(id, null, Optional.empty());
        assertNull(noCaption.caption());
        assertTrue(noCaption.isPublic());
        api.delete(id);
        ApiException e = assertThrows(ApiException.class, () -> api.get(id));
        assertEquals(404, e.status());
    }

    @Test
    void forbiddenOnOthersScreenshot() {
        server.addScreenshot("others", "2026-11-20T10:00:00Z", true, "11111111-2222-3333-4444-555555555555");
        ApiException e = assertThrows(ApiException.class, () -> api().patch("others", false, null));
        assertEquals(403, e.status());
        assertEquals("forbidden", e.code());
    }

    @Test
    void mediaOfPrivateNeedsOwnerToken() throws Exception {
        Path file = png(tmp, "m.png", "m");
        ScrapbookApi api = api();
        Screenshot s = api.upload(file, new UploadMeta(Instant.now(), false, null, null)).screenshot();
        byte[] data = api.fetchMedia(s.urls().thumbPng());
        assertEquals("media:/media/" + s.id() + "/thumb.png", new String(data, StandardCharsets.UTF_8));
        ApiException e = assertThrows(ApiException.class,
                () -> api(server.baseUrl(), new TokenStore(null)).fetchMedia(s.urls().original()));
        assertEquals(404, e.status());
    }

    @Test
    void mediaRepositoryUsesDiskCache() throws Exception {
        server.addScreenshot("pubm", "2026-11-20T10:00:00Z", true, "11111111-2222-3333-4444-555555555555");
        ScrapbookApi api = api();
        Screenshot s = api.get("pubm");
        MediaRepository repo = new MediaRepository(api, new DiskCache(tmp.resolve("thumbs"), 1 << 20),
                new DiskCache(tmp.resolve("orig"), 1 << 20), Runnable::run);
        byte[] a = repo.thumbnail(s).get();
        long mediaCalls = server.requests.stream().filter(r -> r.path().startsWith("/media/")).count();
        byte[] b = repo.thumbnail(s).get();
        assertArrayEquals(a, b);
        assertEquals(mediaCalls, server.requests.stream().filter(r -> r.path().startsWith("/media/")).count(),
                "the second request must come from the disk cache");
    }

    private static void assertDoesNotThrowApi(ThrowingRunnable r) {
        try {
            r.run();
        } catch (Exception e) {
            throw new AssertionError("Unexpected exception: " + e, e);
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }
}
