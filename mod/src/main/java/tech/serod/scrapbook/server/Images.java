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
    /** Longest accepted side of an upload (an 8K screenshot is 7680 wide). */
    static final int MAX_SIDE = 16384;
    /** Most elongated accepted upload (32:9 is about 3.6). */
    static final int MAX_ASPECT = 8;
    /**
     * Largest decoded raster: twice the view size on each axis at 4 bytes per pixel
     * (3840x2160 RGBA, 33 MB). Big images are subsampled while decoding to stay within it,
     * whatever their size, bit depth or shape.
     */
    static final long MAX_DECODED_BYTES = 2L * VIEW_W * 2 * VIEW_H * 4;
    /** Largest downscale factor the resampler accepts on one axis (bounds its tables). */
    static final int MAX_RESIZE_RATIO = 64;

    /**
     * What a PNG may be before anything is decoded. Whatever passes these checks is decoded
     * within {@link #MAX_DECODED_BYTES}: they bound the work (pixels to inflate) and keep
     * the shapes sane, not the heap.
     *
     * @param maxPixels largest width x height
     * @param maxSide   largest width or height
     * @param maxAspect largest ratio between the long and the short side
     */
    record Limits(long maxPixels, int maxSide, int maxAspect) {
        /** Uploads. */
        static Limits upload(long maxPixels) {
            return new Limits(maxPixels, MAX_SIDE, MAX_ASPECT);
        }

        /** Originals accepted in the past under looser rules (migrated from the Python service). */
        static Limits stored(long maxPixels) {
            return new Limits(Math.max(maxPixels, 40_000_000L), 65_535, 65_535);
        }

        /** Only the pixel count (small images such as skins). */
        static Limits pixels(long maxPixels) {
            return new Limits(maxPixels, Integer.MAX_VALUE, Integer.MAX_VALUE);
        }
    }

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

    /** The IHDR fields that matter here. */
    record Header(int width, int height, int bitDepth, int colorType, int interlace) {
        Size size() {
            return new Size(width, height);
        }

        /** Samples per pixel in the file (a palette index counts as one). */
        int channels() {
            return switch (colorType) {
                case 2 -> 3;
                case 4 -> 2;
                case 6 -> 4;
                default -> 1;
            };
        }

        /** Bytes per pixel of the raster ImageIO decodes this into (at least one). */
        int decodedBytesPerPixel() {
            return channels() * (bitDepth == 16 ? 2 : 1);
        }

        /** Bytes of filtered scanlines the decoder has to inflate. */
        long rawBytes() {
            return (long) height * (1 + ((long) width * channels() * bitDepth + 7) / 8);
        }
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
     * Checks the PNG structure without decoding pixels: signature, a valid IHDR first with
     * a size within {@code limits}, every chunk CRC, bounded metadata (compressed metadata is
     * inflated here, counting, never stored), IEND present. This is what keeps
     * decompression bombs from ever reaching the decoder.
     */
    static Header checkPng(Path file, Limits limits) throws InvalidImage, IOException {
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file), 65536))) {
            return checkPng(in, limits);
        }
    }

    static Header checkPng(DataInputStream in, Limits limits) throws InvalidImage, IOException {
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
        Header header = null;
        long text = 0;
        boolean first = true;
        try {
            while (true) {
                long length = in.readInt() & 0xFFFFFFFFL;
                byte[] type = new byte[4];
                in.readFully(type);
                String name = new String(type, StandardCharsets.ISO_8859_1);
                if (length > Integer.MAX_VALUE || !name.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                    throw new InvalidImage("corrupt PNG chunk");
                }
                if (first != name.equals("IHDR")) {
                    throw new InvalidImage("corrupt PNG: IHDR must come first");
                }
                boolean metadata = name.equals("tEXt") || name.equals("zTXt") || name.equals("iTXt") || name.equals("iCCP");
                if (metadata && length > MAX_TEXT_CHUNK) {
                    throw new InvalidImage("PNG metadata too large");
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
                    header = header(ihdr, limits);
                    first = false;
                } else if (metadata) {
                    byte[] data = new byte[(int) length];
                    in.readFully(data);
                    crc.update(data);
                    text += metadataSize(name, data, MAX_TEXT_TOTAL - text);
                    if (text > MAX_TEXT_TOTAL) {
                        throw new InvalidImage("PNG metadata too large");
                    }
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
                    return header;
                }
            }
        } catch (EOFException e) {
            throw new InvalidImage("truncated PNG");
        }
    }

    private static Header header(byte[] ihdr, Limits limits) throws InvalidImage {
        long w = ((ihdr[0] & 0xFFL) << 24) | ((ihdr[1] & 0xFF) << 16) | ((ihdr[2] & 0xFF) << 8) | (ihdr[3] & 0xFF);
        long h = ((ihdr[4] & 0xFFL) << 24) | ((ihdr[5] & 0xFF) << 16) | ((ihdr[6] & 0xFF) << 8) | (ihdr[7] & 0xFF);
        int depth = ihdr[8] & 0xFF;
        int colorType = ihdr[9] & 0xFF;
        int interlace = ihdr[12] & 0xFF;
        boolean validDepth = switch (colorType) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            case 2, 4, 6 -> depth == 8 || depth == 16;
            default -> false;
        };
        if (!validDepth || ihdr[10] != 0 || ihdr[11] != 0 || interlace > 1) {
            throw new InvalidImage("corrupt PNG header");
        }
        if (w <= 0 || h <= 0 || w > limits.maxSide() || h > limits.maxSide() || w * h > limits.maxPixels()
                || Math.max(w, h) > (long) limits.maxAspect() * Math.min(w, h)) {
            throw new InvalidImage("image dimensions not accepted");
        }
        Header header = new Header((int) w, (int) h, depth, colorType, interlace);
        // Work to inflate: at most what an 8-bit RGBA image of the largest size would need
        // (16-bit images may have half the pixels).
        if (header.rawBytes() > limits.maxPixels() * 4 + h) {
            throw new InvalidImage("image dimensions not accepted");
        }
        return header;
    }

    /**
     * Size a metadata chunk takes once decoded: its length, or for compressed text and ICC
     * profiles what the compressed part inflates to, counted without storing it and stopping
     * as soon as it goes over {@code budget}.
     */
    private static long metadataSize(String name, byte[] data, long budget) throws InvalidImage {
        int nul = indexOf(data, 0);
        if (nul < 0) {
            throw new InvalidImage("corrupt PNG metadata");
        }
        int compressed = -1;
        if (name.equals("zTXt") || name.equals("iCCP")) {
            compressed = nul + 2;
        } else if (name.equals("iTXt")) {
            if (nul + 2 >= data.length) {
                throw new InvalidImage("corrupt PNG metadata");
            }
            if (data[nul + 1] != 0) {
                int lang = indexOf(data, nul + 3);
                int keyword = lang < 0 ? -1 : indexOf(data, lang + 1);
                if (keyword < 0) {
                    throw new InvalidImage("corrupt PNG metadata");
                }
                compressed = keyword + 1;
            }
        }
        if (compressed < 0) {
            return data.length;
        }
        if (compressed > data.length) {
            throw new InvalidImage("corrupt PNG metadata");
        }
        java.util.zip.Inflater inflater = new java.util.zip.Inflater();
        try {
            inflater.setInput(data, compressed, data.length - compressed);
            byte[] out = new byte[16384];
            long total = compressed;
            while (!inflater.finished()) {
                int n = inflater.inflate(out);
                total += n;
                if (total > budget) {
                    throw new InvalidImage("PNG metadata too large");
                }
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break; // truncated stream: the decoder will reject or ignore it
                }
            }
            return total;
        } catch (java.util.zip.DataFormatException e) {
            throw new InvalidImage("corrupt PNG metadata");
        } finally {
            inflater.end();
        }
    }

    private static int indexOf(byte[] data, int from) {
        for (int i = from; i < data.length; i++) {
            if (data[i] == 0) {
                return i;
            }
        }
        return -1;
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
        return decode(source, subsampling, subsampling);
    }

    /** Decodes a PNG (structure already checked), keeping one pixel every {@code sx} x {@code sy}. */
    static BufferedImage decode(ImageInputStream source, int sx, int sy) throws InvalidImage {
        ImageReader reader = null;
        try (ImageInputStream iis = source) {
            reader = pngReader();
            reader.setInput(iis, true, true);
            ImageReadParam param = reader.getDefaultReadParam();
            if (sx > 1 || sy > 1) {
                param.setSourceSubsampling(sx, sy, 0, 0);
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
        Rows fast = interleavedRows(img);
        if (fast != null) {
            return fast;
        }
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

    /**
     * What the PNG reader gives for 8-bit RGB and RGBA (screenshots): bytes read straight from
     * the raster, several times faster than {@link BufferedImage#getRGB} and the same values.
     * {@code null} for any other layout.
     */
    private static Rows interleavedRows(BufferedImage img) {
        int type = img.getType();
        if (type != BufferedImage.TYPE_3BYTE_BGR && type != BufferedImage.TYPE_4BYTE_ABGR) {
            return null;
        }
        java.awt.image.WritableRaster raster = img.getRaster();
        if (raster.getParent() != null || raster.getSampleModelTranslateX() != 0 || raster.getSampleModelTranslateY() != 0
                || !(raster.getDataBuffer() instanceof java.awt.image.DataBufferByte db) || db.getNumBanks() != 1
                || !(raster.getSampleModel() instanceof java.awt.image.PixelInterleavedSampleModel sm)) {
            return null;
        }
        byte[] data = db.getData();
        int offset = db.getOffset();
        int stride = sm.getScanlineStride();
        int pixel = sm.getPixelStride();
        int[] bands = sm.getBandOffsets(); // R, G, B[, A]
        boolean alpha = bands.length == 4;
        int width = img.getWidth();
        int height = img.getHeight();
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
                int p = offset + y * stride;
                for (int x = 0; x < width; x++, p += pixel) {
                    int a = alpha ? data[p + bands[3]] & 0xFF : 0xFF;
                    out[x] = (a << 24) | ((data[p + bands[0]] & 0xFF) << 16) | ((data[p + bands[1]] & 0xFF) << 8)
                            | (data[p + bands[2]] & 0xFF);
                }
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

    /**
     * Source subsampling for decoding an image of {@code header}'s size that will be
     * downscaled to {@code target}: per axis, the smallest factor that leaves at most twice
     * the target, then larger if needed to keep the raster within {@link #MAX_DECODED_BYTES}.
     *
     * @return {x factor, y factor}
     */
    static int[] subsampling(Header header, Size target) {
        int sx = ceilDiv(header.width(), 2 * target.width());
        int sy = ceilDiv(header.height(), 2 * target.height());
        long bpp = header.decodedBytesPerPixel();
        while ((long) ceilDiv(header.width(), sx) * ceilDiv(header.height(), sy) * bpp > MAX_DECODED_BYTES) {
            // Coarsen the axis that is still further above its target.
            if ((double) ceilDiv(header.width(), sx) / target.width() >= (double) ceilDiv(header.height(), sy) / target.height()) {
                sx++;
            } else {
                sy++;
            }
        }
        return new int[] {sx, sy};
    }

    private static int ceilDiv(int a, int b) {
        return Math.max(1, (a + b - 1) / b);
    }

    /** Box filter weights: for each output index, the source range and the overlap of each source pixel. */
    private record Weights(int[] start, int[] count, float[] weight, int stride) {
        static Weights of(int src, int dst) {
            // (Also correct for src < dst, which only happens to 16-bit images coarsened to fit.)
            if (dst <= 0 || src <= 0 || src > (long) dst * MAX_RESIZE_RATIO) {
                throw new IllegalArgumentException("unsupported resize " + src + " -> " + dst);
            }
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
        // Fill the image's own buffer: no second copy of the pixels.
        int[] rgb = ((java.awt.image.DataBufferInt) img.getRaster().getDataBuffer()).getData();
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
     *
     * <p>Memory: the decoded raster is at most {@link #MAX_DECODED_BYTES} (33 MB) whatever the
     * input, plus the view pixels (8 MB) and per-row buffers, so about 45 MB at worst.
     */
    static Variants makeVariants(Path png, Path tmpDir, Limits limits) throws InvalidImage, IOException {
        Header header = checkPng(png, limits);
        Size size = header.size();
        Size view = contain(size.width(), size.height(), VIEW_W, VIEW_H);
        Size thumb = contain(size.width(), size.height(), THUMB_W, THUMB_H);
        // Big images are decoded with point subsampling down to at most twice the view size
        // on each axis; the area average then does the real downscaling.
        int[] sub = subsampling(header, view);
        BufferedImage img = decode(new FileImageInputStream(png.toFile()), sub[0], sub[1]);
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
        } catch (IOException | RuntimeException | Error e) {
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
            size = checkPng(new DataInputStream(new ByteArrayInputStream(data)), Limits.pixels(64 * 64)).size();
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
