package tech.serod.scrapbook.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * UUIDs listed in the Minecraft server's {@code usercache.json}, re-read when it changes
 * (modification time and size). Only the file is read, never game state. With no path
 * everyone is allowed. If the file cannot be read the last valid list is kept; if none was
 * ever read, nobody is allowed.
 */
final class Allowlist {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private final Path path;
    private String stamp;
    private Set<String> uuids = Set.of();

    Allowlist(Path path) {
        this.path = path;
    }

    boolean enabled() {
        return path != null;
    }

    synchronized boolean allows(String uuid) {
        if (path == null) {
            return true;
        }
        refresh();
        return uuids.contains(uuid);
    }

    private void refresh() {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(path, BasicFileAttributes.class);
        } catch (IOException e) {
            LOG.warn("Scrapbook: usercache not readable ({}): {}", path, e.toString());
            return;
        }
        String now = attrs.lastModifiedTime().toMillis() + ":" + attrs.size();
        if (now.equals(stamp)) {
            return;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
            if (!root.isJsonArray()) {
                throw new IOException("not an array");
            }
            Set<String> read = new HashSet<>();
            for (JsonElement e : root.getAsJsonArray()) {
                if (e.isJsonObject()) {
                    JsonObject o = e.getAsJsonObject();
                    JsonElement u = o.get("uuid");
                    if (u != null && u.isJsonPrimitive() && u.getAsJsonPrimitive().isString()) {
                        try {
                            read.add(ServerConfig.normalizeUuid(u.getAsString()));
                        } catch (IllegalArgumentException ignored) {
                            // skip it
                        }
                    }
                }
            }
            uuids = Set.copyOf(read);
            stamp = now;
            LOG.info("Scrapbook: usercache reloaded, {} allowed players", read.size());
        } catch (IOException | RuntimeException e) {
            // May happen while the server rewrites the file: we will try again.
            LOG.warn("Scrapbook: usercache invalid ({}): {}", path, e.toString());
        }
    }
}
