package tech.serod.scrapbook.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.serod.scrapbook.api.model.MeInfo;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.api.model.ScreenshotPage;
import tech.serod.scrapbook.api.model.UploadMeta;
import tech.serod.scrapbook.api.model.UploadResult;
import tech.serod.scrapbook.api.model.WorldInfo;
import tech.serod.scrapbook.server.ScrapbookServer;
import tech.serod.scrapbook.server.ServerConfig;

/**
 * The API client against the real service in development mode ({@code authInsecure}): by
 * default the Java service started in this JVM on an ephemeral port; with the
 * {@code SCRAPBOOK_IT_URL} variable set, an external service at that address instead.
 */
class LiveServiceTest {
    @TempDir
    Path tmp;

    private ScrapbookServer server;
    private String base;

    @BeforeEach
    void startService() throws Exception {
        String external = System.getProperty("scrapbook.it.url", "");
        if (!external.isBlank()) {
            base = external;
            return;
        }
        server = new ScrapbookServer(ServerConfig.builder(tmp.resolve("service")).bindAddress("127.0.0.1").port(0)
                .authInsecure(true).sessionUrl("http://127.0.0.1:1").build());
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stopService() {
        if (server != null) {
            server.stop(Duration.ofSeconds(3));
        }
    }

    private ScrapbookApi api(TokenStore tokens, String user) {
        SessionAuthenticator auth = new SessionAuthenticator() {
            @Override
            public String username() {
                return user;
            }

            @Override
            public void joinServer(String serverId) throws Exception {
                throw new Exception("no Mojang session in tests");
            }
        };
        return new ScrapbookApi(() -> base, auth, tokens, null, ScrapbookApi.Timeouts.DEFAULT);
    }

    private static Path realPng(Path dir, String name) throws Exception {
        BufferedImage img = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
        Random r = new Random();
        for (int y = 0; y < 360; y++) {
            for (int x = 0; x < 640; x++) {
                img.setRGB(x, y, r.nextInt(0xFFFFFF));
            }
        }
        Path p = dir.resolve(name);
        ImageIO.write(img, "png", p.toFile());
        return p;
    }

    @Test
    void fullRoundTrip() throws Exception {
        TokenStore tokens = new TokenStore(tmp.resolve("token.json"));
        String user = "ModTest" + (System.nanoTime() % 10000);
        ScrapbookApi api = api(tokens, user);
        assertTrue(api.health());

        Path file = realPng(tmp, "2026-11-26_20.15.03.png");
        byte[] original = Files.readAllBytes(file);
        WorldInfo world = new WorldInfo("minecraft:overworld", -2662.5, 136, 2433.5, 12.5f, -4f, "minecraft:cherry_grove");
        UploadResult first = api.upload(file, new UploadMeta(Instant.parse("2026-11-26T20:15:03Z"), false, null, world));
        assertTrue(first.created());
        Screenshot s = first.screenshot();
        assertFalse(s.isPublic());
        assertEquals(640, s.width());
        assertEquals(user, s.owner().name());
        assertEquals("minecraft:cherry_grove", s.world().biome());
        assertEquals(Instant.parse("2026-11-26T20:15:03Z"), s.takenAt());

        UploadResult dup = api.upload(file, new UploadMeta(Instant.now(), true, null, null));
        assertFalse(dup.created());
        assertEquals(s.id(), dup.screenshot().id());

        MeInfo me = api.me();
        assertEquals(1, me.count());

        ScreenshotPage mine = api.list(true, null, 10, null);
        assertEquals(s.id(), mine.items().get(0).id());

        // Private: without a token the media is hidden, with the token it is visible.
        ScrapbookApi anon = api(new TokenStore(null), "Anonymous" + (System.nanoTime() % 1000));
        assertEquals(404, assertThrows(ApiException.class, () -> anon.fetchMedia(s.urls().thumbPng())).status());
        byte[] thumb = api.fetchMedia(s.urls().thumbPng());
        assertEquals((byte) 0x89, thumb[0]);
        assertArrayEquals(original, api.fetchMedia(s.urls().original()), "the original comes back byte for byte");

        Screenshot pub = api.patch(s.id(), true, Optional.of("Il primo mecha"));
        assertTrue(pub.isPublic());
        assertEquals("Il primo mecha", pub.caption());
        assertTrue(anon.list(false, null, 100, null).items().stream().anyMatch(x -> x.id().equals(s.id())));
        assertTrue(api.players().stream().anyMatch(p -> p.name().equals(user)));

        // Invalid token: 401 on the public list too, new handshake and retry.
        tokens.save(base, user, "fake-token", Instant.now().plus(Duration.ofDays(1)), null);
        assertTrue(api.list(false, null, 5, null).items().size() > 0);
        assertFalse("fake-token".equals(tokens.tokenFor(base, user)));

        api.delete(s.id());
        assertEquals(404, assertThrows(ApiException.class, () -> api.get(s.id())).status());

        // Not a PNG.
        Path fake = tmp.resolve("fake.png");
        Files.write(fake, Arrays.copyOf(original, 100));
        ApiException bad = assertThrows(ApiException.class, () -> api.upload(fake, new UploadMeta(Instant.now(), false, null, null)));
        assertEquals(415, bad.status());
        assertArrayEquals(original, Files.readAllBytes(file));
    }
}
