package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class VariantsWebTest extends TestEnv {

    @ParameterizedTest
    @CsvSource({
        "1920,1080,384,216,1920,1080",
        "3840,2160,384,216,1920,1080",
        "2560,1440,384,216,1920,1080",
        "1000,1000,216,216,1000,1000", // never enlarged
        "500,2000,54,216,270,1080",
        "3440,1440,384,161,1920,804",
        "200,100,200,100,200,100",
        "7680,4320,384,216,1920,1080", // decoded with subsampling
    })
    void variantSizes(int w, int h, int tw, int th, int vw, int vh) throws Exception {
        start();
        String token = login("Steve");
        byte[] png = makePng(w, h);
        Resp r = upload(token, png, params("public", true));
        assertEquals(201, r.status(), r.text());
        String id = r.json().get("id").getAsString();
        assertEquals(w, r.json().get("width").getAsInt());
        assertEquals(h, r.json().get("height").getAsInt());
        assertSize("/media/" + id + "/thumb.png", "png", tw, th);
        assertSize("/media/" + id + "/thumb.jpg", "jpeg", tw, th);
        assertSize("/media/" + id + "/view.jpg", "jpeg", vw, vh);
        assertArrayEquals(png, get("/media/" + id + "/original.png").body());
    }

    void assertSize(String path, String format, int w, int h) {
        Resp r = get(path);
        assertEquals(200, r.status(), path);
        assertEquals(format, format(r.body()), path);
        BufferedImage img = read(r.body());
        assertEquals(w, img.getWidth(), path);
        assertEquals(h, img.getHeight(), path);
    }

    @Test
    void containSize() {
        assertEquals(new Images.Size(384, 216), Images.contain(1920, 1080, 384, 216));
        assertEquals(new Images.Size(100, 50), Images.contain(100, 50, 384, 216));
    }

    @Test
    void downscaleIsAnAreaAverage() {
        // 4x2 black and white columns -> 2x1: each output pixel averages a black and a white one.
        int[] src = {0xFF000000, 0xFFFFFFFF, 0xFF000000, 0xFFFFFFFF, 0xFF000000, 0xFFFFFFFF, 0xFF000000, 0xFFFFFFFF};
        int[] out = Images.resize(Images.rows(src, 4, 2), 2, 1);
        for (int p : out) {
            assertEquals(0xFF, p >>> 24);
            assertTrue(Math.abs(((p >> 16) & 0xFF) - 128) <= 1, Integer.toHexString(p));
        }
        // Transparent pixels do not darken their neighbours (premultiplied alpha).
        int[] alpha = {0x00000000, 0xFFFF0000};
        int[] o = Images.resize(Images.rows(alpha, 2, 1), 1, 1);
        assertEquals(0xFF0000, o[0] & 0xFFFFFF);
        assertTrue(Math.abs((o[0] >>> 24) - 128) <= 1);
    }

    @Test
    void imageTypes() throws Exception {
        start();
        String token = login("Steve");
        int[] types = {BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_BYTE_INDEXED, BufferedImage.TYPE_BYTE_GRAY,
            BufferedImage.TYPE_USHORT_GRAY, BufferedImage.TYPE_3BYTE_BGR, BufferedImage.TYPE_BYTE_BINARY};
        for (int type : types) {
            BufferedImage img = new BufferedImage(640, 360, type);
            img.setRGB(5, 5, 0x80FF0000);
            img.setRGB(6, 5, type);
            Resp r = upload(token, png(img), params("public", true));
            assertTrue(r.status() == 200 || r.status() == 201, type + ": " + r.text());
            String id = r.json().get("id").getAsString();
            assertSize("/media/" + id + "/view.jpg", "jpeg", 640, 360);
            assertSize("/media/" + id + "/thumb.png", "png", 384, 216);
        }
    }

    @Test
    void webPage() throws Exception {
        start();
        Resp r = get("/");
        assertEquals(200, r.status());
        assertTrue(r.header("Content-Type").startsWith("text/html"));
        assertTrue(r.text().contains("<html lang=\"en\">"));
        assertTrue(r.text().contains("<title>Scrapbook</title>"));
        assertTrue(r.header("Content-Security-Policy").contains("default-src 'none'"));
        for (String asset : List.of("/static/app.js", "/static/style.css", "/static/favicon.svg")) {
            Resp a = get(asset);
            assertEquals(200, a.status(), asset);
            Resp again = get(asset, "If-None-Match", a.header("ETag"));
            assertEquals(304, again.status(), asset);
        }
        assertTrue(get("/static/app.js").text().contains("thumbJpeg"));
        assertEquals(404, get("/static/../scrapbook/Api.class").status());
        assertEquals(404, get("/static/index.html").status());
        assertEquals(404, get("/static/%2e%2e%2fapp.js").status());
    }

    @Test
    void unknownRouteErrorFormat() throws Exception {
        start();
        Resp r = get("/api/v1/missing");
        assertEquals(404, r.status());
        assertEquals(json("{\"error\": {\"code\": \"not_found\", \"message\": \"Not found.\"}}"), r.json());
        assertEquals(405, send("PUT", "/api/v1/health", null).status());
        assertEquals("method_not_allowed", send("DELETE", "/api/v1/me", null).errorCode());
    }

    @Test
    void webTitleIsConfigurableAndEscaped() throws Exception {
        start(b -> b.title("Our <World> & \"Friends\""));
        String html = get("/").text();
        assertTrue(html.contains("<title>Our &lt;World&gt; &amp; &quot;Friends&quot;</title>"), html);
        assertFalse(html.contains("{{TITLE}}"));
        assertFalse(html.contains("<World>"));
    }

    /** A screenshot migrated from the Python service: WebP variants only. */
    private String migratedScreenshot(String token) throws Exception {
        String id = upload(token, makePng(800, 450), params("public", true)).json().get("id").getAsString();
        Path dir = config.mediaDir().resolve(id);
        Files.delete(dir.resolve("thumb.jpg"));
        Files.delete(dir.resolve("view.jpg"));
        Files.delete(dir.resolve("thumb.png"));
        Files.write(dir.resolve("thumb.webp"), new byte[] {1, 2, 3});
        Files.write(dir.resolve("view.webp"), new byte[] {1, 2, 3});
        return id;
    }

    @Test
    void missingVariantsAreBuiltOnRequest() throws Exception {
        start();
        String token = login("Steve");
        String id = migratedScreenshot(token);
        assertSize("/media/" + id + "/view.jpg", "jpeg", 800, 450);
        assertSize("/media/" + id + "/thumb.png", "png", 384, 216);
        assertSize("/media/" + id + "/thumb.jpg", "jpeg", 384, 216);
        assertFalse(Files.exists(config.mediaDir().resolve(id).resolve("thumb.webp")), "old WebP files deleted");
        assertFalse(Files.exists(config.mediaDir().resolve(id).resolve("view.webp")));
    }

    @Test
    void missingVariantsAreBuiltAtStartup() throws Exception {
        start();
        String token = login("Steve");
        String id = migratedScreenshot(token);
        server.stop(Duration.ofSeconds(3));
        start();
        Path dir = config.mediaDir().resolve(id);
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && !(Files.exists(dir.resolve("view.jpg"))
                && !Files.exists(dir.resolve("view.webp")))) {
            Thread.sleep(100);
        }
        try (var files = Files.list(dir)) {
            assertEquals(List.of("original.png", "thumb.jpg", "thumb.png", "view.jpg"),
                    files.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void deleteRemovesLegacyFilesToo() throws Exception {
        start();
        String token = login("Steve");
        String id = migratedScreenshot(token);
        assertEquals(204, delete("/api/v1/screenshots/" + id, bearer(token)).status());
        assertFalse(Files.exists(config.mediaDir().resolve(id)));
    }

    @Test
    void legacyDatabaseWithoutMigrationRefusesToStart() throws Exception {
        Path data = tmp.resolve("data");
        Files.createDirectories(data);
        Files.write(data.resolve("db.sqlite3"), new byte[] {0});
        try {
            start();
            throw new AssertionError("should not start");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("migrate"), e.getMessage());
        }
    }

    @Test
    void securityHeadersOnErrors() throws Exception {
        start();
        Resp r = get("/api/v1/me");
        assertEquals("nosniff", r.header("X-Content-Type-Options"));
        assertEquals("DENY", r.header("X-Frame-Options"));
        assertEquals("no-store", r.header("Cache-Control"));
        assertEquals("Bearer", r.header("WWW-Authenticate"));
        assertEquals(Map.of(), Map.of());
    }
}
