package tech.serod.scrapbook.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Helpers for screenshot PNG files. They only read, they never modify the files. */
public final class PngFiles {
    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    /** Complete IEND chunk: length 0, type, CRC. Always the last thing written. */
    private static final byte[] IEND = {0, 0, 0, 0, 'I', 'E', 'N', 'D', (byte) 0xAE, 0x42, 0x60, (byte) 0x82};
    /** Name Minecraft gives screenshots: {@code 2026-11-26_20.15.03.png} or {@code ..._2.png}. */
    private static final Pattern VANILLA_NAME = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}_\\d{2}\\.\\d{2}\\.\\d{2})(?:_\\d+)?\\.png$");
    private static final DateTimeFormatter VANILLA_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss", Locale.ROOT);

    private PngFiles() {
    }

    /** True if the file starts with the PNG signature and ends with the IEND chunk. */
    public static boolean isCompletePng(Path file) {
        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size < SIGNATURE.length + IEND.length) {
                return false;
            }
            ByteBuffer head = ByteBuffer.allocate(SIGNATURE.length);
            readFully(ch, head);
            if (!Arrays.equals(head.array(), SIGNATURE)) {
                return false;
            }
            ch.position(size - IEND.length);
            ByteBuffer tail = ByteBuffer.allocate(IEND.length);
            readFully(ch, tail);
            return Arrays.equals(tail.array(), IEND);
        } catch (IOException e) {
            return false;
        }
    }

    /** True if the file starts with the PNG signature (quick check for the folder). */
    public static boolean hasPngSignature(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return Arrays.equals(in.readNBytes(SIGNATURE.length), SIGNATURE);
        } catch (IOException e) {
            return false;
        }
    }

    private static void readFully(SeekableByteChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) {
                throw new IOException("Unexpected end of file");
            }
        }
    }

    /**
     * Waits until the game has finished writing the file: it must exist, be a complete
     * PNG (ending with IEND) and keep the same size for two checks in a row.
     * Blocking: call it in the background only.
     *
     * @return true if the file is ready within {@code timeout}
     */
    public static boolean awaitComplete(Path file, Duration timeout, Duration poll) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        long lastSize = -1;
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(file)) {
                long size;
                try {
                    size = Files.size(file);
                } catch (IOException e) {
                    size = -1;
                }
                if (size > 0 && size == lastSize && isCompletePng(file)) {
                    return true;
                }
                lastSize = size;
            }
            Thread.sleep(poll.toMillis());
        }
        return false;
    }

    /**
     * Reads the capture time from the name Minecraft gives the file (local time), if the
     * name has that format.
     */
    public static Optional<Instant> vanillaTimestamp(String fileName, ZoneId zone) {
        Matcher m = VANILLA_NAME.matcher(fileName);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDateTime.parse(m.group(1), VANILLA_FORMAT).atZone(zone).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
