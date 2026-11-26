package tech.serod.scrapbook.api;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Disk cache with a size cap. Above it, the least recently used files are deleted (the
 * modification time acts as "last used": it is updated on every read). I/O errors never
 * escape: a broken cache behaves like an empty one.
 */
public final class DiskCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");

    private final Path dir;
    private final long maxBytes;
    private long totalBytes = -1;

    public DiskCache(Path dir, long maxBytes) {
        this.dir = dir;
        this.maxBytes = maxBytes;
    }

    public Path directory() {
        return dir;
    }

    public Optional<byte[]> get(String key) {
        Path file = dir.resolve(fileName(key));
        try {
            byte[] data = Files.readAllBytes(file);
            try {
                Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
                // Only the eviction order suffers.
            }
            return Optional.of(data);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            LOGGER.debug("Scrapbook: cache read failed: {}", e.toString());
            return Optional.empty();
        }
    }

    public synchronized void put(String key, byte[] data) {
        if (data.length > maxBytes) {
            return;
        }
        Path file = dir.resolve(fileName(key));
        try {
            Files.createDirectories(dir);
            ensureTotal();
            long previous = Files.exists(file) ? Files.size(file) : 0;
            Path tmp = Files.createTempFile(dir, "tmp-", ".part");
            try {
                Files.write(tmp, data);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            totalBytes += data.length - previous;
            if (totalBytes > maxBytes) {
                trim((long) (maxBytes * 0.8));
            }
        } catch (IOException e) {
            LOGGER.debug("Scrapbook: cache write failed: {}", e.toString());
        }
    }

    /** Space used (computed on the first request). */
    public synchronized long sizeBytes() {
        ensureTotal();
        return Math.max(0, totalBytes);
    }

    private void ensureTotal() {
        if (totalBytes >= 0) {
            return;
        }
        long sum = 0;
        for (Entry e : list()) {
            sum += e.size();
        }
        totalBytes = sum;
    }

    private record Entry(Path path, long size, long modified) {
    }

    private List<Entry> list() {
        List<Entry> entries = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return entries;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                    if (a.isRegularFile()) {
                        String name = p.getFileName().toString();
                        if (name.startsWith("tmp-") && name.endsWith(".part")) {
                            // Leftover of an interrupted write.
                            Files.deleteIfExists(p);
                            continue;
                        }
                        entries.add(new Entry(p, a.size(), a.lastModifiedTime().toMillis()));
                    }
                } catch (IOException ignored) {
                    // File vanished in the meantime.
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Scrapbook: cache listing failed: {}", e.toString());
        }
        return entries;
    }

    private void trim(long target) {
        List<Entry> entries = list();
        entries.sort(Comparator.comparingLong(Entry::modified));
        long sum = entries.stream().mapToLong(Entry::size).sum();
        for (Entry e : entries) {
            if (sum <= target) {
                break;
            }
            try {
                Files.deleteIfExists(e.path());
                sum -= e.size();
            } catch (IOException ignored) {
                // Will try again next time.
            }
        }
        totalBytes = sum;
    }

    /** Safe file name for the key: only {@code [a-z0-9._-]}, hex otherwise. */
    static String fileName(String key) {
        if (key.matches("[a-z0-9][a-z0-9._-]{0,120}") && !key.contains("..")) {
            return key;
        }
        return "x" + HexFormat.of().formatHex(key.getBytes(StandardCharsets.UTF_8));
    }
}
