package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

class UploadTest extends TestEnv {

    @Test
    void uploadCreatesScreenshot() throws Exception {
        start();
        String token = login("Steve");
        byte[] png = makePng(320, 180);
        Map<String, Object> world = Map.of("dimension", "minecraft:overworld", "x", -2662.5, "y", 136.0, "z", 2433.5,
                "yaw", 12.5, "pitch", -4.0, "biome", "minecraft:cherry_grove");
        Resp r = upload(token, png, params("public", false, "caption", "  The first mech ", "world", world));
        assertEquals(201, r.status(), r.text());
        JsonObject s = r.json();
        String id = s.get("id").getAsString();
        assertTrue(id.matches("[a-z0-9]{12,}"));
        assertEquals("Steve", s.getAsJsonObject("owner").get("name").getAsString());
        assertFalse(s.get("public").getAsBoolean());
        assertEquals("The first mech", s.get("caption").getAsString());
        assertEquals("2026-11-26T20:15:03Z", s.get("takenAt").getAsString());
        assertTrue(s.get("uploadedAt").getAsString().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"));
        assertEquals(320, s.get("width").getAsInt());
        assertEquals(180, s.get("height").getAsInt());
        assertEquals(png.length, s.get("sizeBytes").getAsLong());
        assertEquals(json(GSON.toJson(world)), s.get("world"));
        JsonObject urls = s.getAsJsonObject("urls");
        assertEquals("/media/" + id + "/thumb.png", urls.get("thumbPng").getAsString());
        assertEquals("/media/" + id + "/thumb.jpg", urls.get("thumbJpeg").getAsString());
        assertEquals("/media/" + id + "/view.jpg", urls.get("viewJpeg").getAsString());
        assertEquals("/media/" + id + "/original.png", urls.get("original").getAsString());
        assertEquals(4, urls.size());
        JsonObject me = get("/api/v1/me", bearer(token)).json();
        assertEquals(1, me.get("count").getAsInt());
        assertEquals(png.length, me.get("usedBytes").getAsLong());
    }

    @Test
    void minimalMetaAndWorldWithoutBiome() throws Exception {
        start();
        String token = login("Steve");
        Resp r = upload(token, "takenAt", "2026-11-26T21:15:03+01:00");
        assertEquals(201, r.status(), r.text());
        JsonObject s = r.json();
        assertFalse(s.get("public").getAsBoolean());
        assertTrue(s.get("caption").isJsonNull());
        assertTrue(s.get("world").isJsonNull());
        assertEquals("2026-11-26T20:15:03Z", s.get("takenAt").getAsString());
        r = upload(token, "world", Map.of("dimension", "minecraft:the_nether", "x", 1, "y", 2, "z", 3, "yaw", 0, "pitch", 0));
        assertEquals(201, r.status());
        assertFalse(r.json().getAsJsonObject("world").has("biome"));
        assertEquals(1.0, r.json().getAsJsonObject("world").get("x").getAsDouble());
    }

    @Test
    void duplicateReturnsExisting() throws Exception {
        start();
        String token = login("Steve");
        byte[] png = makePng(64, 36);
        Resp first = upload(token, png, params("caption", "first"));
        assertEquals(201, first.status());
        Resp again = upload(token, png, params("caption", "second", "public", true));
        assertEquals(200, again.status());
        assertEquals(first.json(), again.json(), "unchanged");
        assertEquals(1, get("/api/v1/me", bearer(token)).json().get("count").getAsInt());
        String other = login("Friend");
        assertEquals(201, upload(other, png).status(), "another player may upload the same file");
    }

    @Test
    void notAPng() throws Exception {
        start();
        String token = login("Steve");
        Resp r = upload(token, "this is not a png".repeat(10).getBytes(StandardCharsets.UTF_8));
        assertEquals(415, r.status());
        assertEquals("unsupported_media", r.errorCode());
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(10, 10, 1), "jpeg", jpeg);
        assertEquals(415, upload(token, jpeg.toByteArray()).status());
        byte[] png = noisyPng(200, 200);
        assertEquals(415, upload(token, Arrays.copyOf(png, png.length / 2)).status(), "truncated");
        byte[] garbage = new byte[208];
        System.arraycopy(Images.PNG_SIGNATURE, 0, garbage, 0, 8);
        assertEquals(415, upload(token, garbage).status(), "signature then garbage");
        assertEquals(415, upload(token, new byte[0]).status(), "empty");
        // Valid chunk structure, corrupt compressed data (fixed CRCs).
        byte[] corrupt = pngWithIdat(16, 16, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        assertEquals(415, upload(token, corrupt).status(), "corrupt IDAT");
        // A bad chunk checksum.
        byte[] good = makePng(32, 32);
        byte[] badCrc = good.clone();
        badCrc[good.length - 20] ^= 0x55;
        assertEquals(415, upload(token, badCrc).status(), "bad CRC");
        assertEquals(0, get("/api/v1/me", bearer(token)).json().get("count").getAsInt());
    }

    static byte[] chunk(String type, byte[] data) {
        ByteBuffer b = ByteBuffer.allocate(12 + data.length);
        b.putInt(data.length);
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        b.put(t);
        b.put(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        b.putInt((int) crc.getValue());
        return b.array();
    }

    static byte[] pngWithIdat(int w, int h, byte[] idat) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(Images.PNG_SIGNATURE);
        out.writeBytes(chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte) 8).put((byte) 2)
                .put((byte) 0).put((byte) 0).put((byte) 0).array()));
        out.writeBytes(chunk("IDAT", idat));
        out.writeBytes(chunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    @Test
    void decompressionBombRejected() throws Exception {
        start(b -> b.maxImagePixels(1_000_000));
        String token = login("Steve");
        // 20000x20000 1-bit grayscale: a few kB on disk, 400 million pixels.
        int w = 20000;
        int h = 20000;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (DeflaterOutputStream z = new DeflaterOutputStream(raw, new Deflater(9))) {
            byte[] row = new byte[1 + w / 8];
            for (int y = 0; y < h; y++) {
                z.write(row);
            }
        }
        ByteArrayOutputStream bomb = new ByteArrayOutputStream();
        bomb.writeBytes(Images.PNG_SIGNATURE);
        bomb.writeBytes(chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte) 1).put((byte) 0)
                .put((byte) 0).put((byte) 0).put((byte) 0).array()));
        bomb.writeBytes(chunk("IDAT", raw.toByteArray()));
        bomb.writeBytes(chunk("IEND", new byte[0]));
        assertTrue(bomb.size() < 200_000);
        assertEquals(415, upload(token, bomb.toByteArray()).status());
    }

    @Test
    void tooLarge() throws Exception {
        start(b -> b.maxUploadBytes(300_000));
        String token = login("Steve");
        byte[] big = noisyPng(400, 400);
        assertTrue(big.length > 300_000);
        Resp r = upload(token, big);
        assertEquals(413, r.status());
        assertEquals("too_large", r.errorCode());
    }

    @Test
    void tooLargeStreamedWithoutContentLength() throws Exception {
        start(b -> b.maxUploadBytes(100_000));
        String token = login("Steve");
        String head = "--x\r\nContent-Disposition: form-data; name=\"meta\"\r\n\r\n{\"takenAt\": \"2026-11-26T20:15:03Z\"}"
                + "\r\n--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.png\"\r\n\r\n";
        AtomicLong sent = new AtomicLong();
        String answer = rawRequest("POST /api/v1/screenshots HTTP/1.1\r\nHost: test\r\nAuthorization: Bearer " + token
                + "\r\nContent-Type: multipart/form-data; boundary=x\r\nTransfer-Encoding: chunked\r\n\r\n", out -> {
                    try {
                        writeChunk(out, head.getBytes(StandardCharsets.UTF_8));
                        byte[] block = new byte[65536];
                        Arrays.fill(block, (byte) 0x89);
                        for (int i = 0; i < 1000; i++) { // 65 MB if nobody stops us
                            writeChunk(out, block);
                            sent.addAndGet(block.length);
                        }
                        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        assertTrue(answer.startsWith("HTTP/1.1 413"), answer);
        assertTrue(answer.contains("too_large"), answer);
        // The service stopped reading long before the end (socket buffers allow a few MB).
        assertTrue(sent.get() < 30_000_000L, "sent " + sent.get());
    }

    static void writeChunk(java.io.OutputStream out, byte[] data) throws IOException {
        out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void contentLengthPrecheck() throws Exception {
        start(b -> b.maxUploadBytes(100_000));
        String token = login("Steve");
        String answer = rawRequest("POST /api/v1/screenshots HTTP/1.1\r\nHost: test\r\nAuthorization: Bearer " + token
                + "\r\nContent-Type: multipart/form-data; boundary=x\r\nContent-Length: 999999999\r\n\r\n", out -> {
                    try {
                        out.write("--x--".getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        assertTrue(answer.startsWith("HTTP/1.1 413"), answer);
    }

    @Test
    void quota() throws Exception {
        byte[] png1 = noisyPng(300, 300);
        byte[] png2 = noisyPng(300, 300);
        start(b -> b.quotaBytes(png1.length + png2.length / 2));
        String token = login("Steve");
        assertEquals(201, upload(token, png1).status());
        Resp r = upload(token, png2);
        assertEquals(413, r.status());
        assertEquals("quota_exceeded", r.errorCode());
        assertEquals(200, upload(token, png1).status(), "a duplicate does not count as new space");
    }

    @Test
    void rateLimit() throws Exception {
        start(b -> b.ratePerMinute(3));
        String token = login("Steve");
        for (int i = 0; i < 3; i++) {
            assertEquals(201, upload(token).status());
        }
        Resp r = upload(token);
        assertEquals(429, r.status());
        assertEquals("rate_limited", r.errorCode());
        int retry = Integer.parseInt(r.header("Retry-After"));
        assertTrue(retry >= 1 && retry <= 60);
        assertEquals(201, upload(login("Friend")).status(), "the limit is per player");
    }

    @Test
    void badMeta() throws Exception {
        start();
        String token = login("Steve");
        byte[] png = makePng(64, 36);
        List<String> bad = List.of("not json", "{}", "{\"takenAt\": \"ieri\"}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"public\": \"yes\"}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"public\": null}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"caption\": \"" + "x".repeat(201) + "\"}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"caption\": \"bad\\u0007\"}",
                "{\"takenAt\": \"1999-11-26T20:15:03Z\"}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"world\": {\"dimension\": \"../../etc\", \"x\": 0, \"y\": 0, \"z\": 0}}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"world\": {\"dimension\": \"minecraft:overworld\", \"x\": 0, \"y\": 0}}",
                "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"world\": {\"dimension\": \"minecraft:overworld\", \"x\": 1e12, \"y\": 0, \"z\": 0}}");
        for (String meta : bad) {
            Resp r = postMultipart(token, new Part("file", "a.png", png), new Part("meta", null, meta.getBytes(StandardCharsets.UTF_8)));
            assertEquals(400, r.status(), meta);
        }
        assertEquals(400, postMultipart(token, new Part("file", "a.png", png)).status(), "meta missing");
        assertEquals(400, postMultipart(token, new Part("meta", null, "{\"takenAt\": \"2026-11-26T20:15:03Z\"}"
                .getBytes(StandardCharsets.UTF_8))).status(), "file missing");
        assertEquals(400, postJson("/api/v1/screenshots", Map.of("takenAt", "2026-11-26T20:15:03Z"), bearer(token)).status(),
                "not multipart");
        Resp broken = send("POST", "/api/v1/screenshots", java.net.http.HttpRequest.BodyPublishers.ofString("--x\r\nnonsense"),
                concat(bearer(token), "Content-Type", "multipart/form-data; boundary=x"));
        assertEquals(400, broken.status(), "malformed multipart");
    }

    @Test
    void uploadRequiresAuth() throws Exception {
        start();
        assertEquals(401, upload(null, makePng(10, 10)).status());
    }

    @Test
    void filenameIsIgnored() throws Exception {
        start();
        String token = login("Steve");
        Resp r = postMultipart(token, new Part("file", "../../../etc/passwd", makePng(64, 36)),
                new Part("meta", null, "{\"takenAt\": \"2026-11-26T20:15:03Z\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(201, r.status());
        String id = r.json().get("id").getAsString();
        try (Stream<Path> files = Files.list(config.mediaDir().resolve(id))) {
            assertEquals(List.of("original.png", "thumb.jpg", "thumb.png", "view.jpg"),
                    files.map(p -> p.getFileName().toString()).sorted().toList());
        }
        try (Stream<Path> files = Files.list(config.mediaDir())) {
            assertEquals(List.of(id), files.map(p -> p.getFileName().toString()).toList());
        }
        try (Stream<Path> files = Files.list(config.tmpDir())) {
            assertEquals(0, files.count(), "no temporary files left");
        }
    }

    @Test
    void partsInAnyOrderAndExtraParts() throws Exception {
        start();
        String token = login("Steve");
        Resp r = postMultipart(token, new Part("other", null, "x".getBytes(StandardCharsets.UTF_8)),
                new Part("meta", null, "{\"takenAt\": \"2026-11-26T20:15:03Z\", \"public\": true}".getBytes(StandardCharsets.UTF_8)),
                new Part("file", "a.png", makePng(50, 20)));
        assertEquals(201, r.status(), r.text());
        assertTrue(r.json().get("public").getAsBoolean());
    }

    @Test
    void uploadedOriginalIsByteForByte() throws Exception {
        start();
        String token = login("Steve");
        byte[] png = noisyPng(123, 77);
        String id = upload(token, png).json().get("id").getAsString();
        assertTrue(Arrays.equals(png, get("/media/" + id + "/original.png", bearer(token)).body()));
        assertTrue(Arrays.equals(png, Files.readAllBytes(config.mediaDir().resolve(id).resolve("original.png"))));
    }
}
