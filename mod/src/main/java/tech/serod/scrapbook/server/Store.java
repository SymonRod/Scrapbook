package tech.serod.scrapbook.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Metadata store: plain JSON files under {@code <dataDir>/store/} with an in-memory index
 * loaded at startup.
 *
 * <pre>
 * store/format.json              {"format": 1}
 * store/players.json             players who authenticated at least once
 * store/tokens.json              token hashes (SHA-256), never the tokens
 * store/avatars.json             when each avatar was last fetched or attempted
 * store/screenshots/&lt;id&gt;.json   one file per screenshot
 * </pre>
 *
 * Every change rewrites the affected file atomically (see {@link AtomicFiles}) while holding
 * the write lock, so the files always match the index and a crash never corrupts them.
 * Reads only touch memory, but take the read lock, so they may wait for a writer's fsync;
 * {@link #publicWithWorld} is the exception: an immutable snapshot replaced after every
 * change, read without any lock (it is what server-side integrations use).
 */
final class Store {
    static final int FORMAT = 1;
    static final Pattern ID = Pattern.compile("^[a-z0-9]{12,32}$");
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    record Player(String uuid, String name) {
    }

    /** A screenshot row. Dates are ISO 8601 UTC strings, which sort chronologically. */
    record Shot(String id, String owner, boolean isPublic, String caption, String takenAt, String uploadedAt,
            int width, int height, long sizeBytes, String sha256, WorldPosition world) {

        Shot withPublic(boolean value) {
            return new Shot(id, owner, value, caption, takenAt, uploadedAt, width, height, sizeBytes, sha256, world);
        }

        Shot withCaption(String value) {
            return new Shot(id, owner, isPublic, value, takenAt, uploadedAt, width, height, sizeBytes, sha256, world);
        }
    }

    record AvatarState(Double fetchedAt, double attemptedAt) {
    }

    enum InsertStatus { CREATED, DUPLICATE, QUOTA_EXCEEDED }

    record InsertResult(InsertStatus status, Shot shot) {
    }

    record Page(List<Shot> items, boolean more) {
    }

    record PlayerCount(String uuid, String name, int publicCount) {
    }

    private record PlayerEntry(String name, String updatedAt) {
    }

    private record TokenEntry(String player, String createdAt, String expiresAt) {
    }

    /** Newest first: {@code takenAt} descending, ties by {@code id} descending. */
    static final Comparator<Shot> ORDER = Comparator.comparing(Shot::takenAt).thenComparing(Shot::id).reversed();

    private final Path dir;
    private final Path shotsDir;
    private final Clock clock;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private final Map<String, PlayerEntry> players = new HashMap<>();
    private final Map<String, TokenEntry> tokens = new HashMap<>();
    private final Map<String, AvatarState> avatars = new HashMap<>();
    private final Map<String, Shot> shots = new HashMap<>();
    private final NavigableSet<Shot> ordered = new TreeSet<>(ORDER);
    /** owner -> sha256 -> id */
    private final Map<String, Map<String, String>> byHash = new HashMap<>();
    private final Map<String, Long> usedBytes = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    /** Public screenshots with a world position, newest first; replaced (never changed) under the write lock. */
    private volatile List<ScreenshotInfo> publicWithWorld = List.of();

    Store(Path storeDir, Clock clock) {
        this.dir = storeDir;
        this.shotsDir = storeDir.resolve("screenshots");
        this.clock = clock;
    }

    static String iso(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.SECONDS));
    }

    String now() {
        return iso(clock.instant());
    }

    // ------------------------------------------------------------------ loading

    /**
     * Reads every file into memory, creating an empty store if there is none.
     *
     * @throws IOException if a store file exists but cannot be read: the service must not
     *                     start (and later overwrite it) on top of data it did not understand
     */
    void load() throws IOException {
        lock.writeLock().lock();
        try {
            Files.createDirectories(shotsDir);
            Path format = dir.resolve("format.json");
            if (Files.exists(format)) {
                JsonObject f = readObject(format);
                int version = f.has("format") ? f.get("format").getAsInt() : -1;
                if (version != FORMAT) {
                    throw new IOException("Unsupported store format " + version + " in " + format);
                }
            } else {
                JsonObject f = new JsonObject();
                f.addProperty("format", FORMAT);
                AtomicFiles.write(format, bytes(f));
            }
            Path p = dir.resolve("players.json");
            if (Files.exists(p)) {
                for (JsonElement e : readObject(p).getAsJsonArray("players")) {
                    JsonObject o = e.getAsJsonObject();
                    players.put(o.get("uuid").getAsString(),
                            new PlayerEntry(o.get("name").getAsString(), o.get("updatedAt").getAsString()));
                }
            }
            Path t = dir.resolve("tokens.json");
            if (Files.exists(t)) {
                for (JsonElement e : readObject(t).getAsJsonArray("tokens")) {
                    JsonObject o = e.getAsJsonObject();
                    tokens.put(o.get("hash").getAsString(), new TokenEntry(o.get("player").getAsString(),
                            o.get("createdAt").getAsString(), o.get("expiresAt").getAsString()));
                }
            }
            Path a = dir.resolve("avatars.json");
            if (Files.exists(a)) {
                for (JsonElement e : readObject(a).getAsJsonArray("avatars")) {
                    JsonObject o = e.getAsJsonObject();
                    Double fetched = o.has("fetchedAt") && !o.get("fetchedAt").isJsonNull()
                            ? o.get("fetchedAt").getAsDouble() : null;
                    avatars.put(o.get("uuid").getAsString(), new AvatarState(fetched, o.get("attemptedAt").getAsDouble()));
                }
            }
            deleteTempFiles(dir);
            deleteTempFiles(shotsDir);
            int skipped = 0;
            try (DirectoryStream<Path> files = Files.newDirectoryStream(shotsDir, "*.json")) {
                for (Path file : files) {
                    try {
                        Shot s = shotFromJson(readObject(file));
                        if (!file.getFileName().toString().equals(s.id() + ".json")) {
                            throw new IOException("id does not match the file name");
                        }
                        index(s);
                    } catch (RuntimeException | IOException e) {
                        skipped++;
                        LOG.error("Scrapbook: ignoring unreadable screenshot record {}: {}", file, e.toString());
                    }
                }
            }
            for (Shot s : shots.values()) {
                players.computeIfAbsent(s.owner(), u -> new PlayerEntry("?", s.uploadedAt()));
            }
            refreshSnapshot();
            LOG.info("Scrapbook: loaded {} screenshots, {} players{}", shots.size(), players.size(),
                    skipped > 0 ? " (" + skipped + " records skipped, see above)" : "");
        } catch (IllegalStateException | ClassCastException | NullPointerException | UnsupportedOperationException e) {
            throw new IOException("Malformed store file in " + dir + ": " + e, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private static void deleteTempFiles(Path folder) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, AtomicFiles.TMP_PREFIX + "*")) {
            for (Path f : files) {
                Files.deleteIfExists(f);
            }
        }
    }

    private static JsonObject readObject(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static byte[] bytes(JsonElement e) {
        return (GSON.toJson(e) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ players and tokens

    Optional<Player> player(String uuid) {
        lock.readLock().lock();
        try {
            PlayerEntry e = players.get(uuid);
            return e == null ? Optional.empty() : Optional.of(new Player(uuid, e.name()));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** True if this player has authenticated before (they stay allowed out of usercache.json). */
    boolean knownPlayer(String uuid) {
        lock.readLock().lock();
        try {
            return players.containsKey(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    String playerName(String uuid) {
        lock.readLock().lock();
        try {
            PlayerEntry e = players.get(uuid);
            return e == null ? "?" : e.name();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Records the player (name updated) and a new token, purging expired tokens. */
    void issueToken(Player player, String tokenHash, Instant expiresAt) throws IOException {
        lock.writeLock().lock();
        try {
            String now = now();
            PlayerEntry previous = players.put(player.uuid(), new PlayerEntry(player.name(), now));
            tokens.values().removeIf(t -> t.expiresAt().compareTo(now) < 0);
            tokens.put(tokenHash, new TokenEntry(player.uuid(), now, iso(expiresAt)));
            try {
                writePlayers();
            } catch (IOException e) {
                if (previous == null) {
                    players.remove(player.uuid());
                } else {
                    players.put(player.uuid(), previous);
                }
                tokens.remove(tokenHash);
                throw e;
            }
            if (previous == null || !previous.name().equals(player.name())) {
                refreshSnapshot(); // the owner name shown with the screenshots
            }
            try {
                writeTokens();
            } catch (IOException e) {
                tokens.remove(tokenHash);
                throw e;
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** The player of a token hash, or empty if unknown or expired. */
    Optional<Player> lookupToken(String tokenHash) {
        lock.readLock().lock();
        try {
            TokenEntry t = tokens.get(tokenHash);
            if (t == null || t.expiresAt().compareTo(now()) <= 0) {
                return Optional.empty();
            }
            PlayerEntry p = players.get(t.player());
            return Optional.of(new Player(t.player(), p == null ? "?" : p.name()));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Test helper: every token expires now. */
    void expireAllTokens() throws IOException {
        lock.writeLock().lock();
        try {
            tokens.replaceAll((h, t) -> new TokenEntry(t.player(), t.createdAt(), "2000-01-01T00:00:00Z"));
            writeTokens();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void writePlayers() throws IOException {
        JsonArray arr = new JsonArray();
        players.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            JsonObject o = new JsonObject();
            o.addProperty("uuid", e.getKey());
            o.addProperty("name", e.getValue().name());
            o.addProperty("updatedAt", e.getValue().updatedAt());
            arr.add(o);
        });
        JsonObject root = new JsonObject();
        root.add("players", arr);
        AtomicFiles.write(dir.resolve("players.json"), bytes(root));
    }

    private void writeTokens() throws IOException {
        JsonArray arr = new JsonArray();
        tokens.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            JsonObject o = new JsonObject();
            o.addProperty("hash", e.getKey());
            o.addProperty("player", e.getValue().player());
            o.addProperty("createdAt", e.getValue().createdAt());
            o.addProperty("expiresAt", e.getValue().expiresAt());
            arr.add(o);
        });
        JsonObject root = new JsonObject();
        root.add("tokens", arr);
        AtomicFiles.write(dir.resolve("tokens.json"), bytes(root));
    }

    // ------------------------------------------------------------------ avatars

    AvatarState avatarState(String uuid) {
        lock.readLock().lock();
        try {
            return avatars.get(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    void recordAvatar(String uuid, boolean success, double nowSeconds) throws IOException {
        lock.writeLock().lock();
        try {
            AvatarState old = avatars.get(uuid);
            Double fetched = success ? Double.valueOf(nowSeconds) : old == null ? null : old.fetchedAt();
            avatars.put(uuid, new AvatarState(fetched, nowSeconds));
            JsonArray arr = new JsonArray();
            avatars.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                JsonObject o = new JsonObject();
                o.addProperty("uuid", e.getKey());
                o.addProperty("fetchedAt", e.getValue().fetchedAt());
                o.addProperty("attemptedAt", e.getValue().attemptedAt());
                arr.add(o);
            });
            JsonObject root = new JsonObject();
            root.add("avatars", arr);
            AtomicFiles.write(dir.resolve("avatars.json"), bytes(root));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Test helper: forget avatar fetch times. */
    void clearAvatarStates() {
        lock.writeLock().lock();
        try {
            avatars.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ------------------------------------------------------------------ screenshots

    Shot get(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return null;
        }
        lock.readLock().lock();
        try {
            return shots.get(id);
        } finally {
            lock.readLock().unlock();
        }
    }

    Shot findByHash(String owner, String sha256) {
        lock.readLock().lock();
        try {
            String id = byHash.getOrDefault(owner, Map.of()).get(sha256);
            return id == null ? null : shots.get(id);
        } finally {
            lock.readLock().unlock();
        }
    }

    long usedBytes(String owner) {
        lock.readLock().lock();
        try {
            return usedBytes.getOrDefault(owner, 0L);
        } finally {
            lock.readLock().unlock();
        }
    }

    int count(String owner) {
        lock.readLock().lock();
        try {
            return counts.getOrDefault(owner, 0);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Inserts a new screenshot unless the owner already has one with the same SHA-256 (then
     * that one is returned) or it would go over {@code quotaBytes}.
     */
    InsertResult insert(Shot shot, long quotaBytes) throws IOException {
        lock.writeLock().lock();
        try {
            String dup = byHash.getOrDefault(shot.owner(), Map.of()).get(shot.sha256());
            if (dup != null) {
                return new InsertResult(InsertStatus.DUPLICATE, shots.get(dup));
            }
            if (usedBytes.getOrDefault(shot.owner(), 0L) + shot.sizeBytes() > quotaBytes) {
                return new InsertResult(InsertStatus.QUOTA_EXCEEDED, null);
            }
            if (shots.containsKey(shot.id())) {
                throw new IOException("id collision: " + shot.id());
            }
            AtomicFiles.write(shotFile(shot.id()), bytes(shotToJson(shot)));
            index(shot);
            refreshSnapshot();
            return new InsertResult(InsertStatus.CREATED, shot);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Changes visibility and/or caption.
     *
     * @param isPublic new visibility, or {@code null} to keep it
     * @param caption  empty to keep the caption, otherwise the new one (an empty optional
     *                 inside means "remove")
     * @return the previous and the new row, or {@code null} if the id is gone
     */
    Shot[] update(String id, Boolean isPublic, Optional<Optional<String>> caption) throws IOException {
        lock.writeLock().lock();
        try {
            Shot old = shots.get(id);
            if (old == null) {
                return null;
            }
            Shot updated = old;
            if (isPublic != null) {
                updated = updated.withPublic(isPublic);
            }
            if (caption.isPresent()) {
                updated = updated.withCaption(caption.get().orElse(null));
            }
            if (!updated.equals(old)) {
                AtomicFiles.write(shotFile(id), bytes(shotToJson(updated)));
                unindex(old);
                index(updated);
                refreshSnapshot();
            }
            return new Shot[] {old, updated};
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Removes the record (the media files are the caller's job); null if it did not exist. */
    Shot remove(String id) throws IOException {
        lock.writeLock().lock();
        try {
            Shot old = shots.get(id);
            if (old == null) {
                return null;
            }
            AtomicFiles.delete(shotFile(id));
            unindex(old);
            refreshSnapshot();
            return old;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * A page in contract order.
     *
     * @param publicOnly   only public screenshots
     * @param owner        only this owner, or {@code null}
     * @param afterTakenAt cursor (exclusive), or {@code null} for the first page
     */
    Page list(boolean publicOnly, String owner, String afterTakenAt, String afterId, int limit) {
        lock.readLock().lock();
        try {
            NavigableSet<Shot> view = ordered;
            if (afterTakenAt != null) {
                Shot probe = new Shot(afterId, null, false, null, afterTakenAt, null, 0, 0, 0, null, null);
                view = ordered.tailSet(probe, false);
            }
            List<Shot> items = new ArrayList<>(Math.min(limit, 100));
            for (Shot s : view) {
                if ((publicOnly && !s.isPublic()) || (owner != null && !owner.equals(s.owner()))) {
                    continue;
                }
                if (items.size() == limit) {
                    return new Page(items, true);
                }
                items.add(s);
            }
            return new Page(items, false);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Players with at least one public screenshot, by name (case-insensitive) then UUID. */
    List<PlayerCount> publicPlayers() {
        lock.readLock().lock();
        try {
            Map<String, Integer> n = new HashMap<>();
            for (Shot s : shots.values()) {
                if (s.isPublic()) {
                    n.merge(s.owner(), 1, Integer::sum);
                }
            }
            List<PlayerCount> out = new ArrayList<>();
            n.forEach((uuid, c) -> {
                PlayerEntry p = players.get(uuid);
                out.add(new PlayerCount(uuid, p == null ? "?" : p.name(), c));
            });
            out.sort(Comparator.comparing((PlayerCount p) -> p.name().toLowerCase(Locale.ROOT))
                    .thenComparing(PlayerCount::uuid));
            return out;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Every screenshot (copy), newest first. */
    List<Shot> all() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(ordered);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Every public screenshot that has a world position, newest first: an immutable list,
     * read without taking any lock (never waits for a writer).
     */
    List<ScreenshotInfo> publicWithWorld() {
        return publicWithWorld;
    }

    /** Under the write lock, after every change that can affect {@link #publicWithWorld}. */
    private void refreshSnapshot() {
        List<ScreenshotInfo> out = new ArrayList<>();
        for (Shot s : ordered) {
            if (s.isPublic() && s.world() != null) {
                PlayerEntry p = players.get(s.owner());
                out.add(info(s, p == null ? "?" : p.name()));
            }
        }
        publicWithWorld = List.copyOf(out);
    }

    private static ScreenshotInfo info(Shot s, String ownerName) {
        return new ScreenshotInfo(s.id(), s.owner(), ownerName, s.isPublic(), s.caption(),
                Instant.parse(s.takenAt()), Instant.parse(s.uploadedAt()), s.width(), s.height(), s.sizeBytes(),
                s.world());
    }

    ScreenshotInfo info(Shot s) {
        return new ScreenshotInfo(s.id(), s.owner(), playerName(s.owner()), s.isPublic(), s.caption(),
                Instant.parse(s.takenAt()), Instant.parse(s.uploadedAt()), s.width(), s.height(), s.sizeBytes(),
                s.world());
    }

    private Path shotFile(String id) {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid id " + id);
        }
        return shotsDir.resolve(id + ".json");
    }

    private void index(Shot s) {
        shots.put(s.id(), s);
        ordered.add(s);
        byHash.computeIfAbsent(s.owner(), k -> new HashMap<>()).put(s.sha256(), s.id());
        usedBytes.merge(s.owner(), s.sizeBytes(), Long::sum);
        counts.merge(s.owner(), 1, Integer::sum);
    }

    private void unindex(Shot s) {
        shots.remove(s.id());
        ordered.remove(s);
        Map<String, String> h = byHash.get(s.owner());
        if (h != null) {
            h.remove(s.sha256(), s.id());
        }
        usedBytes.merge(s.owner(), -s.sizeBytes(), Long::sum);
        counts.merge(s.owner(), -1, Integer::sum);
    }

    // ------------------------------------------------------------------ JSON

    static JsonObject shotToJson(Shot s) {
        JsonObject o = new JsonObject();
        o.addProperty("id", s.id());
        o.addProperty("owner", s.owner());
        o.addProperty("public", s.isPublic());
        o.addProperty("caption", s.caption());
        o.addProperty("takenAt", s.takenAt());
        o.addProperty("uploadedAt", s.uploadedAt());
        o.addProperty("width", s.width());
        o.addProperty("height", s.height());
        o.addProperty("sizeBytes", s.sizeBytes());
        o.addProperty("sha256", s.sha256());
        o.add("world", worldToJson(s.world()));
        return o;
    }

    static JsonElement worldToJson(WorldPosition w) {
        if (w == null) {
            return com.google.gson.JsonNull.INSTANCE;
        }
        JsonObject o = new JsonObject();
        o.addProperty("dimension", w.dimension());
        o.addProperty("x", w.x());
        o.addProperty("y", w.y());
        o.addProperty("z", w.z());
        o.addProperty("yaw", w.yaw());
        o.addProperty("pitch", w.pitch());
        if (w.biome() != null) {
            o.addProperty("biome", w.biome());
        }
        return o;
    }

    static Shot shotFromJson(JsonObject o) {
        WorldPosition world = null;
        JsonElement w = o.get("world");
        if (w != null && w.isJsonObject()) {
            JsonObject wo = w.getAsJsonObject();
            JsonElement biome = wo.get("biome");
            world = new WorldPosition(wo.get("dimension").getAsString(), wo.get("x").getAsDouble(),
                    wo.get("y").getAsDouble(), wo.get("z").getAsDouble(),
                    wo.has("yaw") ? wo.get("yaw").getAsDouble() : 0, wo.has("pitch") ? wo.get("pitch").getAsDouble() : 0,
                    biome == null || biome.isJsonNull() ? null : biome.getAsString());
        }
        JsonElement caption = o.get("caption");
        Shot s = new Shot(o.get("id").getAsString(), o.get("owner").getAsString(), o.get("public").getAsBoolean(),
                caption == null || caption.isJsonNull() ? null : caption.getAsString(),
                o.get("takenAt").getAsString(), o.get("uploadedAt").getAsString(), o.get("width").getAsInt(),
                o.get("height").getAsInt(), o.get("sizeBytes").getAsLong(), o.get("sha256").getAsString(), world);
        if (!ID.matcher(s.id()).matches()) {
            throw new IllegalArgumentException("invalid id " + s.id());
        }
        return s;
    }
}
