package tech.serod.scrapbook.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;

/**
 * Crash-safe file writes: the content goes to a temporary file in the same folder, is
 * flushed to disk, then replaces the target with an atomic rename. A crash leaves either
 * the old or the new file, never a mix; stray temporary files start with {@code .tmp-}.
 */
final class AtomicFiles {
    static final String TMP_PREFIX = ".tmp-";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<PosixFilePermission> FILE_PERMS = PosixFilePermissions.fromString("rw-r--r--");

    private AtomicFiles() {
    }

    static Path tempSibling(Path target) {
        byte[] r = new byte[6];
        RANDOM.nextBytes(r);
        return target.resolveSibling(TMP_PREFIX + HexFormat.of().formatHex(r) + "-" + target.getFileName());
    }

    /** Writes {@code data} to {@code target} atomically and durably. */
    static void write(Path target, byte[] data) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = tempSibling(target);
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            readableByAll(tmp);
            move(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Moves {@code source} onto {@code target} atomically (same file system) and syncs the folder. */
    static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        syncDir(target.getParent());
    }

    /** Deletes a file and syncs its folder. */
    static boolean delete(Path target) throws IOException {
        boolean deleted = Files.deleteIfExists(target);
        if (deleted) {
            syncDir(target.getParent());
        }
        return deleted;
    }

    /** Flushes a folder entry to disk; not possible on every platform (ignored there). */
    static void syncDir(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // Windows cannot open folders: rename is durable enough there.
        }
    }

    /** Makes a file readable by everyone, like the Python service did (0644). */
    static void readableByAll(Path file) {
        try {
            Files.setPosixFilePermissions(file, FILE_PERMS);
        } catch (UnsupportedOperationException | FileSystemException e) {
            // Not a POSIX file system.
        } catch (IOException e) {
            // Best effort.
        }
    }
}
