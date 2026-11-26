package tech.serod.scrapbook.api;

import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Remembers which local files have already been uploaded (path, size and modification
 * time), so "Upload old screenshots" does not send the whole folder every time. The
 * service drops duplicates anyway: this registry only saves bandwidth and rate limit.
 */
public final class UploadedRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");

    public record Record(long size, long modified, String id) {
    }

    private final Path stateFile;
    private final Map<String, Record> records = new HashMap<>();

    public UploadedRegistry(Path stateFile) {
        this.stateFile = stateFile;
        load();
    }

    public synchronized boolean isUploaded(Path file) {
        Record r = records.get(key(file));
        if (r == null) {
            return false;
        }
        try {
            return Files.size(file) == r.size() && Files.getLastModifiedTime(file).toMillis() == r.modified();
        } catch (IOException e) {
            return false;
        }
    }

    public synchronized String idFor(Path file) {
        Record r = records.get(key(file));
        return r != null ? r.id() : null;
    }

    public synchronized void markUploaded(Path file, String id) {
        try {
            records.put(key(file), new Record(Files.size(file), Files.getLastModifiedTime(file).toMillis(), id));
            save();
        } catch (IOException e) {
            LOGGER.debug("Scrapbook: cannot record {} as uploaded: {}", file.getFileName(), e.toString());
        }
    }

    private static String key(Path file) {
        return file.toAbsolutePath().normalize().toString();
    }

    private void load() {
        if (stateFile == null || !Files.isRegularFile(stateFile)) {
            return;
        }
        try {
            Map<String, Record> loaded = Json.GSON.fromJson(Files.readString(stateFile, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, Record>>() {
                    }.getType());
            if (loaded != null) {
                records.putAll(loaded);
            }
        } catch (IOException | JsonParseException e) {
            LOGGER.warn("Scrapbook: unreadable upload registry, starting over: {}", e.toString());
        }
    }

    private void save() {
        if (stateFile == null) {
            return;
        }
        try {
            Files.createDirectories(stateFile.getParent());
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.writeString(tmp, Json.GSON.toJson(records), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Scrapbook: cannot save the upload registry: {}", e.toString());
        }
    }
}
