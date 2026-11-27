package tech.serod.scrapbook.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** {@link Storage} on a local folder: key {@code a/b.png} is the file {@code <root>/a/b.png}. */
public final class FilesystemStorage implements Storage {
    private final Path root;

    public FilesystemStorage(Path root) throws IOException {
        Files.createDirectories(root);
        this.root = root.toAbsolutePath().normalize();
    }

    private Path path(String key) {
        Storage.checkKey(key);
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root) || p.equals(root)) {
            throw new IllegalArgumentException("Key outside the storage root: " + key);
        }
        return p;
    }

    @Override
    public void save(String key, InputStream source) throws IOException {
        Path target = path(key);
        Files.createDirectories(target.getParent());
        Path tmp = AtomicFiles.tempSibling(target);
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                    OutputStream out = java.nio.channels.Channels.newOutputStream(ch)) {
                source.transferTo(out);
                out.flush();
                ch.force(true);
            }
            AtomicFiles.readableByAll(tmp);
            AtomicFiles.move(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void saveFile(String key, Path file) throws IOException {
        Path target = path(key);
        Files.createDirectories(target.getParent());
        AtomicFiles.readableByAll(file);
        // The temporary files live in the same data folder: a rename, no copy.
        AtomicFiles.move(file, target);
    }

    @Override
    public InputStream open(String key) throws IOException {
        return Files.newInputStream(path(key));
    }

    @Override
    public void delete(String key) throws IOException {
        Path p = path(key);
        Files.deleteIfExists(p);
        // Remove the screenshot folder once it is empty.
        try {
            Files.deleteIfExists(p.getParent());
        } catch (DirectoryNotEmptyException e) {
            // Other variants are still there.
        }
    }

    @Override
    public Path localPath(String key) {
        Path p = path(key);
        return Files.isRegularFile(p) ? p : null;
    }

    @Override
    public boolean exists(String key) {
        return Files.isRegularFile(path(key));
    }

    Path root() {
        return root;
    }
}
