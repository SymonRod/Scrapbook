package tech.serod.scrapbook.server;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Iterator;
import java.util.zip.CRC32;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.FileImageInputStream;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * PNG validation and variant generation with the JDK only (ImageIO, BufferedImage). No AWT
 * drawing is used: pixels are read and resampled in plain Java, so nothing depends on a
 * display or on Java2D pipelines.
 *
 * <p>All methods are blocking and CPU heavy: run them on the image thread only.
 */
final class Images {
    static final int THUMB_W = 384;
    static final int THUMB_H = 216;
    static final int VIEW_W = 1920;
    static final int VIEW_H = 1080;
    static final float THUMB_JPEG_QUALITY = 0.80f;
    static final float VIEW_JPEG_QUALITY = 0.85f;
    static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    /** Largest single text chunk and total text, like the Python service (Pillow limits). */
    static final long MAX_TEXT_CHUNK = 1024 * 1024;
    static final long MAX_TEXT_TOTAL = 4 * 1024 * 1024;

    static final class InvalidImage extends Exception {
        InvalidImage(String message) {
            super(message);
        }

        InvalidImage(String message, Throwable cause) {
            super(message, cause);
        }
    }

    record Size(int width, int height) {
    }

    /** Result of {@link #makeVariants}: temporary files the caller moves into storage. */
    record Variants(int width, int height, Path thumbPng, Path thumbJpeg, Path viewJpeg) {
        void deleteQuietly() {
            for (Path p : new Path[] {thumbPng, thumbJpeg, viewJpeg}) {
                try {
                    if (p != null) {
                        Files.deleteIfExists(p);
                    }
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    private Images() {
    }

    /** Size fitted in the box, aspect ratio kept, never enlarged (Python's rounding). */
    static Size contain(int width, int height, int boxW, int boxH) {
        double scale = Math.min(Math.min((double) boxW / width, (double) boxH / height), 1.0);
        return new Size((int) Math.max(1, Math.rint(width * scale)), (int) Math.max(1, Math.rint(height * scale)));
    }

    // ------------------------------------------------------------------ PNG structure

    /**
     * Checks the PNG structure without decoding pixels: signature, IHDR first with a size
     * within {@code maxPixels}, every chunk CRC, bounded text chunks, IEND present. This is
     * what keeps decompression bombs from ever reaching the decoder.
     */
    static Size checkPng(Path file, long maxPixels) throws InvalidImage, IOException {
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file), 65536))) {
            return checkPng(in, maxPixels);
        }
    }

    static Size checkPng(DataInputStream in, long maxPixels) throws InvalidImage, IOException {
        byte[] sig = new byte[8];
        try {
            in.readFully(sig);
        } catch (EOFException e) {
            throw new InvalidImage("the file is not a PNG");
        }
        if (!Arrays.equals(sig, PNG_SIGNATURE)) {
            throw new InvalidImage("the file is not a PNG");
        }
        CRC32 crc = new CRC32();
        byte[] buf = new byte[65536];
        Size size = null;
        long text = 0;
        boolean first = true;
        try {
            while (true) {
                long length = in.readInt() & 0xFFFFFFFFL;
                byte[] type = new byte[4];
                in.readFully(type);
                String name = new String(type, StandardCharsets.ISO_8859_1);
                if (length > Integer.MAX_VALUE || !name.chars().allMatch(Character::isLetter)) {
                    throw new InvalidImage("corrupt PNG chunk");
                }
                if (first != name.equals("IHDR")) {
                    throw new InvalidImage("corrupt PNG: IHDR must come first");
                }
                if (name.equals("tEXt") || name.equals("zTXt") || name.equals("iTXt")) {
                    text += length;
                    if (length > MAX_TEXT_CHUNK || text > MAX_TEXT_TOTAL) {
                        throw new InvalidImage("PNG text chunks too large");
                    }
                }
                crc.reset();
                crc.update(type);
                if (first) {
                    if (length != 13) {
                        throw new InvalidImage("corrupt PNG header");
                    }
                    byte[] ihdr = new byte[13];
                    in.readFully(ihdr);
                    crc.update(ihdr);
                    long w = ((ihdr[0] & 0xFFL) << 24) | ((ihdr[1] & 0xFF) << 16) | ((ihdr[2] & 0xFF) << 8) | (ihdr[3] & 0xFF);
                    long h = ((ihdr[4] & 0xFFL) << 24) | ((ihdr[5] & 0xFF) << 16) | ((ihdr[6] & 0xFF) << 8) | (ihdr[7] & 0xFF);
                    if (w <= 0 || h <= 0 || w * h > maxPixels || w > Integer.MAX_VALUE || h > Integer.MAX_VALUE) {
                        throw new InvalidImage("image dimensions not accepted");
                    }
                    size = new Size((int) w, (int) h);
                    first = false;
                } else {
                    long left = length;
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) {
                            throw new EOFException();
                        }
                        crc.update(buf, 0, n);
                        left -= n;
                    }
                }
                if ((in.readInt() & 0xFFFFFFFFL) != crc.getValue()) {
                    throw new InvalidImage("corrupt PNG: bad chunk checksum");
                }
                if (name.equals("IEND")) {
                    return size;
                }
            }
        } catch (EOFException e) {
            throw new InvalidImage("truncated PNG");
        }
    }

    // ------------------------------------------------------------------ decoding

    private static ImageReader pngReader() throws IOException {
        Iterator<ImageReader> it = ImageIO.getImageReadersByFormatName("png");
        if (!it.hasNext()) {
            throw new IOException("no PNG reader available");
        }
        return it.next();
    }

    /** Decodes a PNG (structure already checked), subsampled by an integer factor. */
    static BufferedImage decode(ImageInputStream source, int subsampling) throws InvalidImage {
        ImageReader reader = null;
        try (ImageInputStream iis = source) {
            reader = pngReader();
            reader.setInput(iis, true, true);
            ImageReadParam param = reader.getDefaultReadParam();
            if (subsampling > 1) {
                param.setSourceSubsampling(subsampling, subsampling, 0, 0);
            }
            return reader.read(0, param);
        } catch (IOException | RuntimeException e) {
            throw new InvalidImage("the PNG cannot be decoded", e);
        } finally {
            if (reader != null) {
                reader.dispose();
            }
        }
    }

    // ------------------------------------------------------------------ resampling

    /** A source of ARGB rows. */
    interface Rows {
        int width();

        int height();

        void row(int y, int[] out);
    }

    static Rows rows(BufferedImage img) {
        return new Rows() {
            @Override
            public int width() {
                return img.getWidth();
            }

            @Override
            public int height() {
                return img.getHeight();
            }

            @Override
            public void row(int y, int[] out) {
                img.getRGB(0, y, img.getWidth(), 1, out, 0, img.getWidth());
            }
        };
    }

    static Rows rows(int[] argb, int width, int height) {
        return new Rows() {
            @Override
            public int width() {
                return width;
            }

            @Override
            public int height() {
                return height;
            }

            @Override
            public void row(int y, int[] out) {
                System.arraycopy(argb, y * width, out, 0, width);
            }
        };
    }

    /** Box filter weights: for each output index, the source range and the overlap of each source pixel. */
    private record Weights(int[] start, int[] count, float[] weight, int stride) {
        static Weights of(int src, int dst) {
            double scale = (double) src / dst;
            int stride = (int) Math.ceil(scale) + 2;
            int[] start = new int[dst];
            int[] count = new int[dst];
            float[] weight = new float[dst * stride];
            for (int o = 0; o < dst; o++) {
                double a = o * scale;
                double b = Math.min(src, (o + 1) * scale);
                int i0 = (int) Math.floor(a);
                int i1 = Math.min(src - 1, (int) Math.ceil(b) - 1);
                start[o] = i0;
                count[o] = i1 - i0 + 1;
                for (int i = i0; i <= i1; i++) {
                    double w = Math.min(b, i + 1) - Math.max(a, i);
                    weight[o * stride + (i - i0)] = (float) (w / scale);
                }
            }
            return new Weights(start, count, weight, stride);
        }
    }

    /**
     * Area-average downscaling (each output pixel is the exact average of the source area it
     * covers, alpha premultiplied). Reads the source one row at a time.
     */
    static int[] resize(Rows src, int tw, int th) {
        int sw = src.width();
        int sh = src.height();
        int[] out = new int[tw * th];
        int[] row = new int[sw];
        if (tw == sw && th == sh) {
            for (int y = 0; y < sh; y++) {
                src.row(y, row);
                System.arraycopy(row, 0, out, y * sw, sw);
            }
            return out;
        }
        Weights wx = Weights.of(sw, tw);
        Weights wy = Weights.of(sh, th);
        float[] acc = new float[tw * 4];
        float[] line = new float[tw * 4];
        int cached = -1;
        for (int oy = 0; oy < th; oy++) {
            Arrays.fill(acc, 0f);
            for (int k = 0; k < wy.count()[oy]; k++) {
                int sy = wy.start()[oy] + k;
                float fy = wy.weight()[oy * wy.stride() + k];
                if (sy != cached) {
                    src.row(sy, row);
                    cached = sy;
                    // Horizontal pass for this source row.
                    for (int ox = 0; ox < tw; ox++) {
                        float a = 0;
                        float r = 0;
                        float g = 0;
                        float b = 0;
                        int base = ox * wx.stride();
                        int s0 = wx.start()[ox];
                        for (int j = 0; j < wx.count()[ox]; j++) {
                            int p = row[s0 + j];
                            float f = wx.weight()[base + j];
                            float pa = (p >>> 24) * f;
                            a += pa;
                            r += ((p >> 16) & 0xFF) * pa;
                            g += ((p >> 8) & 0xFF) * pa;
                            b += (p & 0xFF) * pa;
                        }
                        line[ox * 4] = a;
                        line[ox * 4 + 1] = r;
                        line[ox * 4 + 2] = g;
                        line[ox * 4 + 3] = b;
                    }
                }
                for (int i = 0; i < acc.length; i++) {
                    acc[i] += line[i] * fy;
                }
            }
            for (int ox = 0; ox < tw; ox++) {
                float a = acc[ox * 4];
                int ai = clamp(Math.round(a));
                int r = 0;
                int g = 0;
                int b = 0;
                if (a > 0) {
                    r = clamp(Math.round(acc[ox * 4 + 1] / a));
                    g = clamp(Math.round(acc[ox * 4 + 2] / a));
                    b = clamp(Math.round(acc[ox * 4 + 3] / a));
                }
                out[oy * tw + ox] = (ai << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return out;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }

    // ------------------------------------------------------------------ encoding

    static void writeJpeg(int[] argb, int w, int h, float quality, Path target) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] rgb = new int[argb.length];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int a = p >>> 24;
            if (a == 255) {
                rgb[i] = p & 0xFFFFFF;
            } else {
                // JPEG has no alpha: composite over black.
                int r = ((p >> 16) & 0xFF) * a / 255;
                int g = ((p >> 8) & 0xFF) * a / 255;
                int b = (p & 0xFF) * a / 255;
                rgb[i] = (r << 16) | (g << 8) | b;
            }
        }
        img.setRGB(0, 0, w, h, rgb, 0, w);
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        if (!it.hasNext()) {
            throw new IOException("no JPEG writer available");
        }
        ImageWriter writer = it.next();
        try (ImageOutputStream out = new MemoryCacheImageOutputStream(Files.newOutputStream(target))) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
    }

    static byte[] pngBytes(int[] argb, int w, int h, boolean alpha) throws IOException {
        BufferedImage img = new BufferedImage(w, h, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, w, h, argb, 0, w);
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("png");
        if (!it.hasNext()) {
            throw new IOException("no PNG writer available");
        }
        ImageWriter writer = it.next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            writer.write(null, new IIOImage(img, null, null), writer.getDefaultWriteParam());
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    // ------------------------------------------------------------------ variants

    /**
     * Validates {@code png} and writes {@code thumb.png}, {@code thumb.jpg} and {@code view.jpg}
     * as temporary files in {@code tmpDir}.
     */
    static Variants makeVariants(Path png, Path tmpDir, long maxPixels) throws InvalidImage, IOException {
        Size size = checkPng(png, maxPixels);
        Size view = contain(size.width(), size.height(), VIEW_W, VIEW_H);
        Size thumb = contain(size.width(), size.height(), THUMB_W, THUMB_H);
        // Very large images are decoded with point subsampling down to at least twice the
        // view size, which bounds memory; the area average then does the real downscaling.
        int sub = Math.max(1, Math.min(size.width() / (2 * view.width()), size.height() / (2 * view.height())));
        BufferedImage img = decode(new FileImageInputStream(png.toFile()), sub);
        boolean alpha = img.getColorModel().hasAlpha();
        int[] viewPx = resize(rows(img), view.width(), view.height());
        img = null; // let the decoded image go before the next allocations
        int[] thumbPx = resize(rows(viewPx, view.width(), view.height()), thumb.width(), thumb.height());
        Variants v = new Variants(size.width(), size.height(), Files.createTempFile(tmpDir, "thumb-", ".png"),
                Files.createTempFile(tmpDir, "thumb-", ".jpg"), Files.createTempFile(tmpDir, "view-", ".jpg"));
        try {
            Files.write(v.thumbPng(), pngBytes(thumbPx, thumb.width(), thumb.height(), alpha));
            writeJpeg(thumbPx, thumb.width(), thumb.height(), THUMB_JPEG_QUALITY, v.thumbJpeg());
            writeJpeg(viewPx, view.width(), view.height(), VIEW_JPEG_QUALITY, v.viewJpeg());
        } catch (IOException | RuntimeException e) {
            v.deleteQuietly();
            throw e;
        }
        return v;
    }

    // ------------------------------------------------------------------ avatars

    static final int AVATAR_SIZE = 64;

    /** A neutral, generated 8x8 head scaled to 64x64 (no Mojang assets). */
    static byte[] placeholderAvatar() throws IOException {
        int base = 0xFF5C626A;
        int light = 0xFF747B84;
        int dark = 0xFF3A3E44;
        String[] rows = {"LLLLLLLL", "LBBBBBBL", "BBBBBBBB", "BBBBBBBB", "BDDBBDDB", "BBBBBBBB", "BBBDDBBB", "BBBBBBBB"};
        int[] face = new int[64];
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                char c = rows[y].charAt(x);
                face[y * 8 + x] = c == 'L' ? light : c == 'D' ? dark : base;
            }
        }
        return pngBytes(scaleNearest(face, 8, AVATAR_SIZE / 8), AVATAR_SIZE, AVATAR_SIZE, true);
    }

    private static int[] scaleNearest(int[] px, int size, int factor) {
        int out = size * factor;
        int[] r = new int[out * out];
        for (int y = 0; y < out; y++) {
            for (int x = 0; x < out; x++) {
                r[y * out + x] = px[(y / factor) * size + (x / factor)];
            }
        }
        return r;
    }

    /**
     * Face (8,8)-(16,16) with the hat layer (40,8)-(48,16) composited on top, scaled to 64x64
     * without smoothing. Accepts 64x64 and legacy 64x32 skins.
     */
    static byte[] faceFromSkin(byte[] data) throws InvalidImage, IOException {
        Size size;
        try {
            size = checkPng(new DataInputStream(new ByteArrayInputStream(data)), 64 * 64);
        } catch (InvalidImage e) {
            throw new InvalidImage("skin is not a valid PNG");
        }
        if (size.width() != 64 || (size.height() != 64 && size.height() != 32)) {
            throw new InvalidImage("unexpected skin size " + size.width() + "x" + size.height());
        }
        BufferedImage skin = decode(new MemoryCacheImageInputStream(new ByteArrayInputStream(data)), 1);
        int[] face = new int[64];
        int[] hat = new int[64];
        skin.getRGB(8, 8, 8, 8, face, 0, 8);
        skin.getRGB(40, 8, 8, 8, hat, 0, 8);
        if (size.height() == 32) {
            // Legacy skins: like the game, a fully opaque overlay area means "no overlay".
            int[] overlay = new int[32 * 16];
            skin.getRGB(32, 0, 32, 16, overlay, 0, 32);
            boolean opaque = true;
            for (int p : overlay) {
                if ((p >>> 24) < 128) {
                    opaque = false;
                    break;
                }
            }
            if (opaque) {
                Arrays.fill(hat, 0);
            }
        }
        for (int i = 0; i < 64; i++) {
            // The game draws the base layer opaque, whatever its alpha.
            face[i] = over(hat[i], face[i] | 0xFF000000);
        }
        return pngBytes(scaleNearest(face, 8, AVATAR_SIZE / 8), AVATAR_SIZE, AVATAR_SIZE, true);
    }

    /** {@code src} over an opaque {@code dst}. */
    private static int over(int src, int dst) {
        int a = src >>> 24;
        if (a == 0) {
            return dst;
        }
        if (a == 255) {
            return src;
        }
        int r = Math.round((((src >> 16) & 0xFF) * a + ((dst >> 16) & 0xFF) * (255 - a)) / 255f);
        int g = Math.round((((src >> 8) & 0xFF) * a + ((dst >> 8) & 0xFF) * (255 - a)) / 255f);
        int b = Math.round(((src & 0xFF) * a + (dst & 0xFF) * (255 - a)) / 255f);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
