package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HardeningTest extends TestEnv {

    // --- body limit on JSON routes

    @Test
    void largeJsonBodyRejectedByContentLength() throws Exception {
        start();
        Resp r = postJson("/api/v1/auth/challenge", Map.of("username", "Steve", "padding", "x".repeat(1024 * 1024)));
        assertEquals(413, r.status());
        assertEquals("too_large", r.errorCode());
        String token = login("Steve");
        String id = upload(token).json().get("id").getAsString();
        r = patchJson("/api/v1/screenshots/" + id, Map.of("caption", "x", "pad", "y".repeat(70_000)), bearer(token));
        assertEquals(413, r.status());
        assertEquals(200, postJson("/api/v1/auth/challenge", Map.of("username", "Steve", "pad", "x".repeat(60_000))).status(),
                "just under the limit is fine");
    }

    @Test
    void largeJsonBodyRejectedWhileStreaming() throws Exception {
        start();
        AtomicLong sent = new AtomicLong();
        String answer = rawRequest("POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n", out -> {
                    try {
                        UploadTest.writeChunk(out, "{\"username\": \"Steve\", \"pad\": \"".getBytes(StandardCharsets.UTF_8));
                        byte[] block = "x".repeat(16384).getBytes(StandardCharsets.UTF_8);
                        for (int i = 0; i < 10_000; i++) { // 160 MB if fully read
                            UploadTest.writeChunk(out, block);
                            sent.addAndGet(block.length);
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        assertTrue(answer.startsWith("HTTP/1.1 413"), answer);
        assertTrue(sent.get() < 30_000_000L, "sent " + sent.get());
    }

    @Test
    void smallStreamedJsonBodyStillWorks() throws Exception {
        start();
        String answer = rawRequest("POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n"
                + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n", out -> {
                    try {
                        UploadTest.writeChunk(out, "{\"username\": ".getBytes(StandardCharsets.UTF_8));
                        UploadTest.writeChunk(out, "\"Steve\"}".getBytes(StandardCharsets.UTF_8));
                        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        assertTrue(answer.startsWith("HTTP/1.1 200"), answer);
    }

    @Test
    void uploadRouteKeepsItsOwnLimit() throws Exception {
        start();
        String token = login("Steve");
        byte[] png = noisyPng(300, 300);
        assertTrue(png.length > 64 * 1024);
        assertEquals(201, upload(token, png).status());
    }

    // --- joinHash

    @Test
    void rawServerIdJoinIsRejected() throws Exception {
        start();
        String serverId = challenge("Steve");
        session.joinRaw("Steve", serverId, playerUuid("Steve"));
        assertEquals(401, verify("Steve", serverId).status());
    }

    // --- per-IP authentication rate

    @Test
    void authRateLimitPerIp() throws Exception {
        start(b -> b.authRatePerMinute(3));
        for (int i = 0; i < 2; i++) {
            assertEquals(200, postJson("/api/v1/auth/challenge", Map.of("username", "Steve")).status());
        }
        assertEquals(401, verify("Steve", "a".repeat(40)).status(), "verify counts too");
        Resp r = postJson("/api/v1/auth/challenge", Map.of("username", "Steve"));
        assertEquals(429, r.status());
        assertEquals("rate_limited", r.errorCode());
        int retry = Integer.parseInt(r.header("Retry-After"));
        assertTrue(retry >= 1 && retry <= 60);
        assertEquals(429, verify("Steve", "a".repeat(40)).status());
        // Another client behind the trusted proxy (loopback) is not affected.
        assertEquals(200, postJson("/api/v1/auth/challenge", Map.of("username", "Steve"),
                "X-Forwarded-For", "203.0.113.9").status());
    }

    @Test
    void forwardedForIgnoredFromUntrustedPeers() throws Exception {
        start(b -> b.authRatePerMinute(1).trustedProxies(List.of("10.0.0.0/8")));
        assertEquals(200, postJson("/api/v1/auth/challenge", Map.of("username", "Steve"), "X-Forwarded-For", "203.0.113.1").status());
        // The peer (127.0.0.1) is not trusted: the header is ignored, same address, limited.
        assertEquals(429, postJson("/api/v1/auth/challenge", Map.of("username", "Steve"), "X-Forwarded-For", "203.0.113.2").status());
    }

    @Test
    void trustedProxiesRules() {
        TrustedProxies p = new TrustedProxies(List.of("127.0.0.1", "::1", "10.0.0.0/8", "not-an-ip", "beef"));
        assertTrue(p.trusts("10.1.2.3"));
        assertTrue(p.trusts("0:0:0:0:0:0:0:1"));
        assertTrue(!p.trusts("11.0.0.1"));
        assertEquals("203.0.113.9", p.clientAddress("127.0.0.1", "198.51.100.1, 203.0.113.9, 10.0.0.5"));
        assertEquals("192.0.2.1", p.clientAddress("192.0.2.1", "203.0.113.9"));
        assertEquals("127.0.0.1", p.clientAddress("127.0.0.1", null));
    }

    @Test
    void rateLimiterMemoryIsBounded() {
        long[] now = {0};
        RateLimiter limiter = new RateLimiter(5, 60_000_000_000L, () -> now[0], 100);
        for (int i = 0; i < 5000; i++) {
            now[0] += 1_000_000;
            assertEquals(0, limiter.hit("10.0." + (i / 256) + "." + (i % 256)));
        }
        assertTrue(limiter.size() <= 100);
        for (int i = 0; i < 5; i++) {
            limiter.hit("attacker");
        }
        assertTrue(limiter.hit("attacker") > 0);
        now[0] += 120_000_000_000L;
        for (int i = 0; i < 101; i++) {
            limiter.hit("new-" + i);
        }
        assertTrue(limiter.size() <= 100);
    }

    // --- media cache and revalidation

    @Test
    void publicMediaEtagAnd304() throws Exception {
        start();
        String token = login("Steve");
        String id = upload(token, "public", true).json().get("id").getAsString();
        String p = "/media/" + id + "/thumb.jpg";
        Resp r = get(p);
        assertEquals(200, r.status());
        assertEquals("public, max-age=300", r.header("Cache-Control"));
        String etag = r.header("ETag");
        Resp r2 = get(p, "If-None-Match", etag);
        assertEquals(304, r2.status());
        assertEquals(0, r2.body().length);
        assertEquals(etag, r2.header("ETag"));
        assertEquals(200, get(p, "If-None-Match", "\"other\"").status());
        patchJson("/api/v1/screenshots/" + id, Map.of("public", false), bearer(token));
        assertEquals(404, get(p, "If-None-Match", etag).status(), "made private: revalidation no longer succeeds");
        Resp r3 = get(p, concat(bearer(token), "If-None-Match", etag));
        assertEquals(200, r3.status());
        assertEquals("private, no-store", r3.header("Cache-Control"));
    }

    // --- captions

    @Test
    void sectionSignRemovedFromCaption() throws Exception {
        start();
        String token = login("Steve");
        Resp s = upload(token, "caption", "§aGreen §lbase");
        assertEquals("aGreen lbase", s.json().get("caption").getAsString());
        Resp r = patchJson("/api/v1/screenshots/" + s.json().get("id").getAsString(), Map.of("caption", "§§"), bearer(token));
        assertTrue(r.json().get("caption").isJsonNull());
    }

    @Test
    void captionRules() throws Exception {
        assertEquals("café", Validation.cleanCaption(json("\"café\"")), "NFC");
        assertEquals("x".repeat(200), Validation.cleanCaption(json("\"" + "x".repeat(200) + "\"")));
        for (String bad : List.of("\"a\\u200bb\"", "\"a\\ue000b\"", "\"a\\nb\"", "5")) {
            try {
                Validation.cleanCaption(json(bad));
                throw new AssertionError(bad);
            } catch (Validation.Invalid expected) {
                // ok
            }
        }
    }

    // --- overload

    @Test
    void overloadAnswers503() throws Exception {
        start(b -> b.httpThreads(1).httpQueue(1));
        // Two requests whose bodies never arrive: one holds the only worker, one waits in the queue.
        String head = "POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n"
                + "Content-Length: 100\r\n\r\n{";
        try (Socket a = new Socket("127.0.0.1", server.port()); Socket b = new Socket("127.0.0.1", server.port())) {
            for (Socket s : List.of(a, b)) {
                OutputStream out = s.getOutputStream();
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                Thread.sleep(300);
            }
            Resp r = get("/api/v1/health");
            assertEquals(503, r.status());
            assertEquals("unavailable", r.errorCode());
        }
        // Once they are gone the service answers again.
        long deadline = System.currentTimeMillis() + 10_000;
        int status = 0;
        while (System.currentTimeMillis() < deadline && status != 200) {
            status = get("/api/v1/health").status();
            Thread.sleep(100);
        }
        assertEquals(200, status);
    }
}
