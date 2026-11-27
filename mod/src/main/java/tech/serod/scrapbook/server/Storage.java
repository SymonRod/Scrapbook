package tech.serod.scrapbook.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * File storage by key ({@code <id>/<variant>} or {@code avatars/<uuid hex>.png}). Three
 * operations, so that another backend (S3) can be added later without touching the rest.
 */
public interface Storage {
    /** Allowed keys: safe characters only, no "..". */
    Pattern KEY = Pattern.compile(
            "^(?:[a-z0-9]{12,64}/[a-z0-9_]{1,32}\\.(?:png|jpg|webp)|avatars/[0-9a-f]{32}\\.png)$");

    /** Stores the content of {@code source} under {@code key}, replacing it atomically. */
    void save(String key, InputStream source) throws IOException;

    /**
     * Opens for reading.
     *
     * @throws NoSuchFileException if missing
     */
    InputStream open(String key) throws IOException;

    /** Deletes; no error if already missing. */
    void delete(String key) throws IOException;

    /**
     * Stores a local file under {@code key}; the file is consumed (moved when possible).
     * The default copies it.
     */
    default void saveFile(String key, Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            save(key, in);
        }
        Files.deleteIfExists(file);
    }

    /** Local path of an existing key, if the backend has one (enables zero-copy serving). */
    default Path localPath(String key) {
        return null;
    }

    /** True if the key exists. */
    default boolean exists(String key) {
        try (InputStream in = open(key)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String checkKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid storage key: " + key);
        }
        return key;
    }
}
