package tech.serod.scrapbook.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.serod.scrapbook.api.model.PlayerRef;

class UtilitiesTest {
    @TempDir
    Path tmp;

    @Test
    void completePngDetection() throws Exception {
        Path ok = ScrapbookApiTest.png(tmp, "ok.png", "data");
        assertTrue(PngFiles.isCompletePng(ok));
        byte[] all = Files.readAllBytes(ok);
        Path half = tmp.resolve("half.png");
        Files.write(half, Arrays.copyOf(all, all.length - 5));
        assertFalse(PngFiles.isCompletePng(half));
        assertTrue(PngFiles.hasPngSignature(half));
        assertFalse(PngFiles.isCompletePng(tmp.resolve("missing.png")));
    }

    @Test
    void awaitCompleteWaitsForTheWriter() throws Exception {
        Path target = tmp.resolve("slow.png");
        byte[] all = Files.readAllBytes(ScrapbookApiTest.png(tmp, "source.png", "x".repeat(1000)));
        // A "game" writing the file in pieces, like NativeImage.writeToFile does.
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(200);
                Files.write(target, Arrays.copyOf(all, 500));
                Thread.sleep(300);
                Files.write(target, Arrays.copyOfRange(all, 500, all.length), StandardOpenOption.APPEND);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertTrue(PngFiles.awaitComplete(target, Duration.ofSeconds(5), Duration.ofMillis(50)));
        writer.join();
        assertArrayEquals(all, Files.readAllBytes(target));
        assertFalse(PngFiles.awaitComplete(tmp.resolve("never.png"), Duration.ofMillis(300), Duration.ofMillis(50)));
    }

    @Test
    void vanillaTimestamp() {
        ZoneId utc = ZoneOffset.UTC;
        assertEquals(Instant.parse("2026-11-26T20:15:03Z"),
                PngFiles.vanillaTimestamp("2026-11-26_20.15.03.png", utc).orElseThrow());
        assertEquals(Instant.parse("2026-11-26T20:15:03Z"),
                PngFiles.vanillaTimestamp("2026-11-26_20.15.03_2.png", utc).orElseThrow());
        assertTrue(PngFiles.vanillaTimestamp("foto.png", utc).isEmpty());
    }

    @Test
    void diskCacheTrimsOldest() throws Exception {
        DiskCache cache = new DiskCache(tmp.resolve("cache"), 1000);
        cache.put("a", new byte[400]);
        Files.setLastModifiedTime(tmp.resolve("cache/a"), java.nio.file.attribute.FileTime.fromMillis(1000));
        cache.put("b", new byte[400]);
        cache.put("c", new byte[400]);
        assertTrue(cache.get("a").isEmpty(), "the oldest must be evicted");
        assertTrue(cache.get("c").isPresent());
        assertTrue(cache.sizeBytes() <= 1000);
        cache.put("../outside", new byte[1]);
        assertFalse(Files.exists(tmp.resolve("outside")));
        assertTrue(cache.get("../outside").isPresent());
    }

    @Test
    void tokenStoreIsScopedAndPersistent() throws Exception {
        Path file = tmp.resolve("cfg/token.json");
        TokenStore store = new TokenStore(file);
        store.save("http://a", "Tester", "secret", Instant.now().plus(Duration.ofDays(1)), new PlayerRef("u", "Tester"));
        assertEquals("secret", new TokenStore(file).tokenFor("http://a", "Tester"));
        assertNull(new TokenStore(file).tokenFor("http://b", "Tester"), "other base: no token");
        assertNull(new TokenStore(file).tokenFor("http://a", "Other"), "other player: no token");
        store.save("http://a", "Tester", "old", Instant.now().minusSeconds(10), null);
        assertNull(store.tokenFor("http://a", "Tester"), "expired");
        store.clear();
        assertFalse(Files.exists(file));
    }

    @Test
    void instantFormat() {
        assertEquals("2026-11-26T20:15:03Z", Json.formatInstant(Instant.parse("2026-11-26T20:15:03.789Z")));
        assertEquals(Instant.parse("2026-11-26T20:15:03Z"), Json.parseInstant("2026-11-26T21:15:03+01:00"));
    }

    @Test
    void serverAddressMatching() {
        java.util.List<String> configured = java.util.List.of("Play.Example.com", "10.0.0.5:25570", "[2001:db8::1]");
        assertTrue(ServerAddresses.matches(java.util.List.of(), "anything:25565"), "empty list: any server");
        assertTrue(ServerAddresses.matches(configured, "play.example.com"));
        assertTrue(ServerAddresses.matches(configured, "PLAY.example.COM:25566"), "case and port ignored");
        assertTrue(ServerAddresses.matches(configured, "10.0.0.5"));
        assertTrue(ServerAddresses.matches(configured, "[2001:db8::1]:25565"));
        assertFalse(ServerAddresses.matches(configured, "other.example.com"));
        assertFalse(ServerAddresses.matches(configured, "example.com"));
        assertFalse(ServerAddresses.matches(configured, null), "single player / no server");
    }
}
