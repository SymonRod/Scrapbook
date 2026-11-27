package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AvatarsTest extends TestEnv {
    static final int RED = 0xFFC81E1E;
    static final int BLUE = 0xFF1428DC;
    static final int HALF_GREEN = 0x8000FF00;

    static byte[] syntheticSkin(int height, boolean hat, boolean opaqueOverlay) {
        BufferedImage skin = new BufferedImage(64, height, BufferedImage.TYPE_INT_ARGB);
        for (int x = 8; x < 16; x++) {
            for (int y = 8; y < 16; y++) {
                skin.setRGB(x, y, RED);
            }
        }
        skin.setRGB(8, 8, RED & 0x00FFFFFF); // transparent base pixel: drawn opaque anyway
        if (opaqueOverlay) {
            for (int x = 32; x < 64; x++) {
                for (int y = 0; y < 16; y++) {
                    skin.setRGB(x, y, 0xFF000000);
                }
            }
        } else if (hat) {
            skin.setRGB(40, 8, BLUE);
            skin.setRGB(41, 8, HALF_GREEN);
        }
        return png(skin);
    }

    static byte[] syntheticSkin() {
        return syntheticSkin(64, true, false);
    }

    /** Colour of the 8x8 block (bx, by) of a 64x64 avatar, checking it is uniform. */
    static int block(BufferedImage img, int bx, int by) {
        Set<Integer> colors = new HashSet<>();
        for (int dx = 0; dx < 8; dx++) {
            for (int dy = 0; dy < 8; dy++) {
                colors.add(img.getRGB(bx * 8 + dx, by * 8 + dy));
            }
        }
        assertEquals(1, colors.size(), colors.toString());
        return colors.iterator().next();
    }

    static BufferedImage openAvatar(byte[] data) {
        assertEquals("png", format(data));
        BufferedImage img = read(data);
        assertEquals(64, img.getWidth());
        assertEquals(64, img.getHeight());
        return img;
    }

    // --- extraction

    @Test
    void faceAndHatLayer() throws Exception {
        BufferedImage img = openAvatar(Images.faceFromSkin(syntheticSkin()));
        assertEquals(BLUE, block(img, 0, 0));
        int blended = block(img, 1, 0);
        assertEquals(0xFF, blended >>> 24);
        assertTrue(Math.abs(((blended >> 16) & 0xFF) - 100) <= 2);
        assertTrue(Math.abs(((blended >> 8) & 0xFF) - 143) <= 2);
        assertTrue(Math.abs((blended & 0xFF) - 15) <= 2);
        for (int bx = 0; bx < 8; bx++) {
            for (int by = 0; by < 8; by++) {
                if (!(by == 0 && bx < 2)) {
                    assertEquals(RED, block(img, bx, by));
                }
            }
        }
    }

    @Test
    void legacy64x32Skin() throws Exception {
        assertEquals(BLUE, block(openAvatar(Images.faceFromSkin(syntheticSkin(32, true, false))), 0, 0));
        BufferedImage img = openAvatar(Images.faceFromSkin(syntheticSkin(32, false, true)));
        assertEquals(RED, block(img, 0, 0));
        assertEquals(RED, block(img, 7, 7));
    }

    @Test
    void invalidSkinsRejected() {
        assertThrows(Images.InvalidImage.class, () -> Images.faceFromSkin(png(new BufferedImage(128, 128, 2))));
        assertThrows(Images.InvalidImage.class, () -> Images.faceFromSkin("not a png".getBytes()));
    }

    // --- endpoint

    Resp avatar(String uuid) {
        Resp r = get("/api/v1/players/" + uuid + "/avatar.png");
        assertEquals(200, r.status(), r.text());
        assertEquals("image/png", r.header("Content-Type"));
        assertEquals("public, max-age=3600", r.header("Cache-Control"));
        return r;
    }

    byte[] placeholder() throws Exception {
        return Images.placeholderAvatar();
    }

    @Test
    void knownPlayerGetsFaceAndCacheIsUsed() throws Exception {
        start();
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, syntheticSkin());
        Resp r = avatar(pid);
        assertEquals(BLUE, block(openAvatar(r.body()), 0, 0));
        for (int i = 0; i < 4; i++) {
            assertArrayEquals(r.body(), avatar(pid).body());
        }
        assertArrayEquals(r.body(), avatar(pid.replace("-", "").toUpperCase()).body(), "undashed and uppercase");
        assertEquals(1, session.count("/session/minecraft/profile/"));
        assertEquals(1, session.count("/textures/"));
        assertEquals(304, get("/api/v1/players/" + pid + "/avatar.png", "If-None-Match", r.header("ETag")).status());
    }

    @Test
    void unknownUuidGetsPlaceholderWithoutFetching() throws Exception {
        start();
        String stranger = playerUuid("Stranger");
        session.setSkin(stranger, syntheticSkin());
        assertArrayEquals(placeholder(), avatar(stranger).body());
        assertTrue(session.requests.isEmpty());
    }

    @Test
    void malformedUuid() throws Exception {
        start();
        for (String bad : List.of("nope", "1234", "..%2f..%2fetc%2fpasswd", "g".repeat(32), "069a79f4-44e9-4726-a5be-fca90e38aaf5x")) {
            Resp r = get("/api/v1/players/" + bad + "/avatar.png");
            assertTrue(r.status() == 400 || r.status() == 404, bad);
            if (r.status() == 400) {
                assertEquals("bad_request", r.errorCode());
            }
        }
        assertEquals(400, get("/api/v1/players/nope/avatar.png").status());
    }

    @Test
    void sessionServerDownPlaceholderThenRetryLater() throws Exception {
        start(b -> b.avatarRetry(Duration.ofMinutes(5)));
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, syntheticSkin());
        session.requests.clear();
        session.failWith = 503;
        assertArrayEquals(placeholder(), avatar(pid).body());
        session.failWith = 0;
        assertArrayEquals(placeholder(), avatar(pid).body(), "a failure is not retried right away");
        assertEquals(1, session.count("/session/minecraft/profile/"));
    }

    @Test
    void sessionServerDownKeepsLastCopy() throws Exception {
        start(b -> b.avatarRefresh(Duration.ZERO).avatarRetry(Duration.ZERO));
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, syntheticSkin());
        byte[] good = avatar(pid).body();
        assertFalse(java.util.Arrays.equals(good, placeholder()));
        session.failWith = 500;
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(good, avatar(pid).body());
        }
    }

    @Test
    void skinOnDisallowedHostIsRefused() throws Exception {
        start();
        login("Steve");
        String pid = playerUuid("Steve");
        String uuid32 = pid.replace("-", "");
        for (String url : List.of("http://169.254.169.254/latest/meta-data", "https://textures.minecraft.net.evil.example/x",
                "file:///etc/passwd", "https://user@textures.minecraft.net/x")) {
            session.profiles.put(uuid32, url);
            server.store().clearAvatarStates();
            assertArrayEquals(placeholder(), avatar(pid).body(), url);
        }
    }

    @Test
    void reachableButDisallowedHostIsNotContacted() throws Exception {
        start();
        login("Steve");
        String pid = playerUuid("Steve");
        String path = session.setSkin(pid, syntheticSkin());
        session.profiles.put(pid.replace("-", ""), "http://localhost:" + session.port() + path);
        assertArrayEquals(placeholder(), avatar(pid).body());
        assertEquals(0, session.count("/textures/"));
    }

    @Test
    void allowedSkinHosts() throws Exception {
        start(b -> b.sessionUrl("https://sessionserver.mojang.com"));
        Avatars a = new Avatars(server.store(), new FilesystemStorage(tmp.resolve("x")), config, null);
        assertTrue(a.allowedSkinUrl(URI.create("http://textures.minecraft.net/texture/abc")));
        assertTrue(a.allowedSkinUrl(URI.create("https://textures.minecraft.net/texture/abc")));
        assertTrue(a.allowedSkinUrl(URI.create("https://sessionserver.mojang.com/anything")));
        assertFalse(a.allowedSkinUrl(URI.create("http://sessionserver.mojang.com/anything")), "different origin");
        assertFalse(a.allowedSkinUrl(URI.create("https://textures.minecraft.net.evil.example/x")));
        assertFalse(a.allowedSkinUrl(URI.create("https://evil.example/textures.minecraft.net")));
        assertFalse(a.allowedSkinUrl(URI.create("ftp://textures.minecraft.net/x")));
    }

    @Test
    void slowSessionServerAnswersPlaceholderQuickly() throws Exception {
        start(b -> b.avatarWait(Duration.ofMillis(300)));
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, syntheticSkin());
        session.delayMillis = 1000;
        long t0 = System.nanoTime();
        assertArrayEquals(placeholder(), avatar(pid).body());
        assertTrue(System.nanoTime() - t0 < 900_000_000L);
        long deadline = System.currentTimeMillis() + 8000;
        byte[] data = placeholder();
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            data = avatar(pid).body();
            if (!java.util.Arrays.equals(data, placeholder())) {
                break;
            }
        }
        assertEquals(BLUE, block(openAvatar(data), 0, 0));
        assertEquals(1, session.count("/session/minecraft/profile/"));
    }

    @Test
    void concurrentRequestsFetchOnce() throws Exception {
        start(b -> b.avatarWait(Duration.ofSeconds(5)));
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, syntheticSkin());
        session.requests.clear();
        session.delayMillis = 300;
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            List<Future<Resp>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                results.add(pool.submit(() -> avatar(pid)));
            }
            Set<String> distinct = new HashSet<>();
            for (Future<Resp> f : results) {
                byte[] body = f.get().body();
                assertFalse(java.util.Arrays.equals(body, placeholder()));
                distinct.add(java.util.HexFormat.of().formatHex(body));
            }
            assertEquals(1, distinct.size());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, session.count("/session/minecraft/profile/"));
        assertEquals(1, session.count("/textures/"));
    }

    @Test
    void playerWithoutCustomSkin() throws Exception {
        start();
        login("Steve");
        String pid = playerUuid("Steve");
        session.profiles.put(pid.replace("-", ""), "");
        assertArrayEquals(placeholder(), avatar(pid).body());
        avatar(pid);
        assertEquals(1, session.count("/session/minecraft/profile/"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oversizedSkinRefused(boolean sendLength) throws Exception {
        start();
        login("Steve");
        String pid = playerUuid("Steve");
        session.setSkin(pid, skinWithPadding(300 * 1024));
        session.sendLength = sendLength;
        assertArrayEquals(placeholder(), avatar(pid).body());
    }

    /** A valid 64x64 PNG made large by a text chunk. */
    static byte[] skinWithPadding(int bytes) throws Exception {
        BufferedImage skin = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        ImageWriter w = ImageIO.getImageWritersByFormatName("png").next();
        IIOMetadata meta = w.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(skin), null);
        IIOMetadataNode root = new IIOMetadataNode("javax_imageio_png_1.0");
        IIOMetadataNode text = new IIOMetadataNode("tEXt");
        IIOMetadataNode entry = new IIOMetadataNode("tEXtEntry");
        entry.setAttribute("keyword", "padding");
        entry.setAttribute("value", "x".repeat(bytes));
        text.appendChild(entry);
        root.appendChild(text);
        meta.mergeTree("javax_imageio_png_1.0", root);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(out)) {
            w.setOutput(ios);
            w.write(new IIOImage(skin, null, meta));
        }
        assertTrue(out.size() > 256 * 1024);
        return out.toByteArray();
    }
}
