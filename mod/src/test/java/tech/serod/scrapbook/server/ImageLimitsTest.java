package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Crafted PNGs: whatever is accepted is decoded within a small, known amount of memory, and
 * the shapes that only exist to exhaust memory or CPU are rejected before decoding.
 */
class ImageLimitsTest extends TestEnv {
    static final long LIMIT = 40_000_000L;

    // ------------------------------------------------------------------ crafted files

    /** A PNG of {@code w x h} zero pixels, with optional extra chunks before IDAT. */
    static byte[] crafted(int w, int h, int depth, int colorType, byte[]... extra) throws IOException {
        int channels = switch (colorType) {
            case 2 -> 3;
            case 4 -> 2;
            case 6 -> 4;
            default -> 1;
        };
        long rowBytes = ((long) w * channels * depth + 7) / 8;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        try (DeflaterOutputStream z = new DeflaterOutputStream(idat, new Deflater(9), 1 << 16)) {
            byte[] zeros = new byte[(int) Math.min(rowBytes + 1, 1 << 20)];
            for (long y = 0; y < h; y++) {
                long left = rowBytes + 1;
                while (left > 0) {
                    int k = (int) Math.min(zeros.length, left);
                    z.write(zeros, 0, k);
                    left -= k;
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(Images.PNG_SIGNATURE);
        out.writeBytes(UploadTest.chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte) depth)
                .put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0).array()));
        for (byte[] c : extra) {
            out.writeBytes(c);
        }
        if (colorType == 3) {
            out.writeBytes(UploadTest.chunk("PLTE", new byte[] {0, 0, 0}));
        }
        out.writeBytes(UploadTest.chunk("IDAT", idat.toByteArray()));
        out.writeBytes(UploadTest.chunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    /** A compressed chunk ({@code zTXt} or {@code iCCP}) whose data inflates to {@code inflated} zeros. */
    static byte[] compressedChunk(String type, long inflated) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.writeBytes("Comment".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        data.write(0);
        data.write(0); // compression method
        try (OutputStream z = new DeflaterOutputStream(data, new Deflater(9), 1 << 16)) {
            byte[] zeros = new byte[1 << 16];
            for (long left = inflated; left > 0; left -= zeros.length) {
                z.write(zeros, 0, (int) Math.min(zeros.length, left));
            }
        }
        return UploadTest.chunk(type, data.toByteArray());
    }

    private static byte[] tallBomb;

    /** The reviewer's bomb: 350 kB, 1 x 40 million 16-bit RGBA pixels (700 MB of heap before). */
    static synchronized byte[] tallBomb() throws IOException {
        if (tallBomb == null) {
            tallBomb = crafted(1, 40_000_000, 16, 6);
        }
        return tallBomb;
    }

    private Path file(byte[] data) throws IOException {
        Path p = Files.createTempFile(tmp, "crafted-", ".png");
        Files.write(p, data);
        return p;
    }

    private String rejection(byte[] png, Images.Limits limits) throws IOException {
        Path f = file(png);
        Images.InvalidImage e = assertThrows(Images.InvalidImage.class,
                () -> Images.makeVariants(f, tmp, limits));
        return e.getMessage();
    }

    private static long allocatedBytes() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getCurrentThreadAllocatedBytes();
    }

    /** Builds the variants and returns every byte this thread allocated meanwhile (an upper bound of the peak). */
    private long variantsAllocation(Path png, Images.Limits limits) throws Exception {
        long before = allocatedBytes();
        Images.Variants v = Images.makeVariants(png, tmp, limits);
        long used = allocatedBytes() - before;
        v.deleteQuietly();
        return used;
    }

    // ------------------------------------------------------------------ fast pixel access

    @Test
    void fastRowsMatchGetRgb() {
        java.util.Random r = new java.util.Random(7);
        for (int type : new int[] {java.awt.image.BufferedImage.TYPE_3BYTE_BGR, java.awt.image.BufferedImage.TYPE_4BYTE_ABGR}) {
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(37, 11, type);
            for (int y = 0; y < 11; y++) {
                for (int x = 0; x < 37; x++) {
                    img.setRGB(x, y, r.nextInt());
                }
            }
            Images.Rows rows = Images.rows(img);
            int[] fast = new int[37];
            int[] slow = new int[37];
            for (int y = 0; y < 11; y++) {
                rows.row(y, fast);
                img.getRGB(0, y, 37, 1, slow, 0, 37);
                org.junit.jupiter.api.Assertions.assertArrayEquals(slow, fast, "type " + type + " row " + y);
            }
        }
    }

    // ------------------------------------------------------------------ rejected before decoding

    @Test
    void extremeAspectRatioRejected() throws Exception {
        byte[] bomb = tallBomb();
        assertTrue(bomb.length < 1_000_000);
        assertEquals("image dimensions not accepted", rejection(bomb, Images.Limits.upload(LIMIT)));
        assertEquals("image dimensions not accepted", rejection(crafted(16_000, 1, 8, 6), Images.Limits.upload(LIMIT)));
    }

    @Test
    void oversizedSideRejected() throws Exception {
        assertEquals("image dimensions not accepted", rejection(crafted(16_385, 2100, 8, 2), Images.Limits.upload(LIMIT)));
    }

    @Test
    void sixteenBitAtTheLimitRejected() throws Exception {
        // 7679x4319 16-bit RGBA: 265 MB of pixels to inflate (306 MB of heap before).
        assertEquals("image dimensions not accepted", rejection(crafted(7679, 4319, 16, 6), Images.Limits.upload(LIMIT)));
    }

    @Test
    void compressedMetadataBombsRejected() throws Exception {
        byte[] ztxt = crafted(64, 64, 8, 2, compressedChunk("zTXt", 200_000_000L));
        assertTrue(ztxt.length < 1_000_000, "kilobytes on disk, 200 MB inflated");
        assertEquals("PNG metadata too large", rejection(ztxt, Images.Limits.upload(LIMIT)));
        byte[] iccp = crafted(64, 64, 8, 3, compressedChunk("iCCP", 200_000_000L));
        assertEquals("PNG metadata too large", rejection(iccp, Images.Limits.upload(LIMIT)));
        // Small compressed metadata is fine.
        Images.makeVariants(file(crafted(64, 64, 8, 2, compressedChunk("zTXt", 10_000))), tmp,
                Images.Limits.upload(LIMIT)).deleteQuietly();
    }

    @Test
    void bombUploadAnswers415() throws Exception {
        start();
        String token = login("Steve");
        Resp r = upload(token, tallBomb());
        assertEquals(415, r.status());
        assertEquals("unsupported_media", r.errorCode());
        assertTrue(r.json().getAsJsonObject("error").get("message").getAsString().contains("dimensions"));
    }

    // ------------------------------------------------------------------ bounded decoding

    @Test
    void decodedRasterIsBoundedForEveryShape() {
        int[][] sizes = {{7680, 4320}, {7679, 4319}, {3840, 2160}, {3841, 2161}, {1920, 1080}, {16384, 2048},
            {2048, 16384}, {6324, 6324}, {65535, 610}, {610, 65535}, {65535, 1}, {1, 65535}, {5000, 8000}};
        int[][] formats = {{8, 2}, {8, 6}, {16, 2}, {16, 6}, {16, 4}, {16, 0}, {8, 3}, {1, 0}};
        for (int[] s : sizes) {
            for (int[] f : formats) {
                Images.Header h = new Images.Header(s[0], s[1], f[0], f[1], 0);
                Images.Size view = Images.contain(s[0], s[1], Images.VIEW_W, Images.VIEW_H);
                int[] sub = Images.subsampling(h, view);
                long w = (s[0] + sub[0] - 1) / sub[0];
                long hh = (s[1] + sub[1] - 1) / sub[1];
                assertTrue(w * hh * h.decodedBytesPerPixel() <= Images.MAX_DECODED_BYTES,
                        s[0] + "x" + s[1] + " " + f[0] + "-bit type " + f[1]);
                assertTrue(w <= 2L * view.width() && hh <= 2L * view.height(), "at most twice the view per axis");
            }
        }
    }

    @Test
    void eightKScreenshotAcceptedWithBoundedAllocation() throws Exception {
        Path png = file(crafted(7680, 4320, 8, 6));
        long used = variantsAllocation(png, Images.Limits.upload(LIMIT));
        // Decoded at 3840x2160 (33 MB) plus the view pixels and the encoders.
        assertTrue(used < 80L * 1024 * 1024, "allocated " + (used >> 20) + " MB");
        // One pixel less on each axis used to be decoded at full size (133 MB, 265 MB in 16-bit).
        long odd = variantsAllocation(file(crafted(7679, 4319, 8, 6)), Images.Limits.upload(LIMIT));
        assertTrue(odd < 80L * 1024 * 1024, "allocated " + (odd >> 20) + " MB");
    }

    @Test
    void sixteenBitWithinLimitsIsDecodedWithinTheBudget() throws Exception {
        // 16-bit RGBA, 3840x2160: 66 MB at full size, coarsened to stay within the budget.
        long used = variantsAllocation(file(crafted(3840, 2160, 16, 6)), Images.Limits.upload(LIMIT));
        assertTrue(used < 80L * 1024 * 1024, "allocated " + (used >> 20) + " MB");
        Images.Variants v = Images.makeVariants(file(crafted(3840, 2160, 16, 6)), tmp, Images.Limits.upload(LIMIT));
        assertEquals(1920, read(Files.readAllBytes(v.viewJpeg())).getWidth());
        v.deleteQuietly();
    }

    @Test
    void migratedOriginalsUnderLooserRules() throws Exception {
        // Elongated originals the old service accepted are still rebuilt, within the same memory.
        Path wide = file(crafted(30_000, 1000, 8, 6));
        assertThrows(Images.InvalidImage.class, () -> Images.makeVariants(wide, tmp, Images.Limits.upload(LIMIT)));
        long used = variantsAllocation(wide, Images.Limits.stored(LIMIT));
        assertTrue(used < 80L * 1024 * 1024, "allocated " + (used >> 20) + " MB");
        // Beyond even those: refused, never decoded.
        assertThrows(Images.InvalidImage.class,
                () -> Images.makeVariants(file(tallBomb()), tmp, Images.Limits.stored(LIMIT)));
    }

    @Test
    void unbuildableMigratedOriginalIsServedAndNotRetried() throws Exception {
        start();
        String token = login("Steve");
        String id = upload(token, makePng(64, 36), params("public", true)).json().get("id").getAsString();
        Path dir = config.mediaDir().resolve(id);
        // As if the old service had accepted it: an original far beyond today's rules.
        Files.write(dir.resolve("original.png"), crafted(1, 70_000, 8, 2));
        Files.delete(dir.resolve("view.jpg"));
        long t = System.currentTimeMillis();
        Resp missing = get("/media/" + id + "/view.jpg");
        assertEquals(404, missing.status());
        assertEquals("same-origin", missing.header("Cross-Origin-Resource-Policy"), "errors are never cross-origin");
        assertEquals(null, missing.header("ETag"));
        assertEquals(404, get("/media/" + id + "/view.jpg").status());
        assertTrue(System.currentTimeMillis() - t < 5000);
        assertEquals(200, get("/media/" + id + "/original.png").status());
        assertEquals(200, get("/media/" + id + "/thumb.jpg").status());
    }
}
