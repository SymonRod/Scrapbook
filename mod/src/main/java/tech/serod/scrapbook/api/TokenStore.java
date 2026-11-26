package tech.serod.scrapbook.api;

import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.PlayerRef;

/**
 * Keeps the token in memory and in a separate file (never in the {@code .toml}, never in
 * logs). A token is only valid for the (service base, player name) pair it was issued
 * for: if either changes, the handshake is done again.
 */
public final class TokenStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    /** A token this close to its expiry is treated as already expired. */
    private static final Duration EXPIRY_MARGIN = Duration.ofMinutes(5);

    /** File contents. */
    public record Stored(String baseUrl, String username, String token, Instant expiresAt, PlayerRef player) {
        @Override
        public String toString() {
            return "Stored[baseUrl=" + baseUrl + ", username=" + username + "]";
        }
    }

    private final Path file;
    private Stored current;
    private boolean loaded;

    /** @param file path of the file, or {@code null} to keep the token in memory only. */
    public TokenStore(Path file) {
        this.file = file;
    }

    /** The valid token for this base and player, or {@code null}. */
    public synchronized String tokenFor(String baseUrl, String username) {
        ensureLoaded();
        Stored s = current;
        if (s == null || s.token() == null) {
            return null;
        }
        if (!Objects.equals(s.baseUrl(), baseUrl) || !Objects.equals(s.username(), username)) {
            return null;
        }
        if (s.expiresAt() != null && Instant.now().plus(EXPIRY_MARGIN).isAfter(s.expiresAt())) {
            return null;
        }
        return s.token();
    }

    /** The player confirmed by the last handshake, while its token is still valid. */
    public synchronized PlayerRef playerFor(String baseUrl, String username) {
        return tokenFor(baseUrl, username) != null ? current.player() : null;
    }

    public synchronized void save(String baseUrl, String username, String token, Instant expiresAt, PlayerRef player) {
        current = new Stored(baseUrl, username, token, expiresAt, player);
        loaded = true;
        write();
    }

    /** Forgets the token (for example after a 401). */
    public synchronized void clear() {
        current = null;
        loaded = true;
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                LOGGER.warn("Scrapbook: cannot delete the token file: {}", e.toString());
            }
        }
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            current = Json.GSON.fromJson(text, Stored.class);
        } catch (IOException | JsonParseException e) {
            // Never log the file contents: only the kind of error.
            LOGGER.warn("Scrapbook: unreadable token file, will authenticate again ({})", e.getClass().getSimpleName());
            current = null;
        }
    }

    private void write() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.GSON.toJson(current), StandardCharsets.UTF_8);
            restrictPermissions(tmp);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Scrapbook: cannot save the token to disk ({}); keeping it in memory only",
                    e.getClass().getSimpleName());
        }
    }

    private static void restrictPermissions(Path path) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } catch (IOException | UnsupportedOperationException ignored) {
                // Not essential.
            }
        }
    }
}
