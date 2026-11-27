package tech.serod.scrapbook.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Every route of the service: API v1, media and the web gallery. */
final class Api implements HttpHandler {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    static final String CACHE_PUBLIC = "public, max-age=300";
    static final String CACHE_PRIVATE = "private, no-store";
    static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "connect-src 'self'; font-src 'self'; manifest-src 'self'; base-uri 'none'; "
            + "form-action 'none'; frame-ancestors 'none'";
    /** Allowance for the {@code meta} part and multipart headers on top of the file. */
    static final long MULTIPART_OVERHEAD = 256 * 1024;
    static final int META_MAX_BYTES = 64 * 1024;
    static final int MAX_PARTS = 6;
    static final int ID_LENGTH = 16;
    static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    static final long IMAGE_TIMEOUT_SECONDS = 120;

    private static final Pattern SHOT_PATH = Pattern.compile("^/api/v1/screenshots/([^/]+)$");
    private static final Pattern AVATAR_PATH = Pattern.compile("^/api/v1/players/([^/]+)/avatar\\.png$");
    private static final Pattern MEDIA_PATH = Pattern.compile("^/media/([^/]+)/([^/]+)$");
    private static final Pattern STATIC_PATH = Pattern.compile("^/static/([^/]+)$");
    private static final Pattern UUID_PATH = Pattern.compile(
            "^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ServerConfig config;
    private final Store store;
    private final Storage storage;
    private final Allowlist allowlist;
    private final Auth.Challenges challenges;
    private final RateLimiter uploadRate;
    private final RateLimiter authRate;
    private final Avatars avatars;
    private final Variants variants;
    private final Events events;
    private final TrustedProxies proxies;
    private final Web web;
    private final Supplier<Map<String, String>> blueMapMaps;
    private volatile boolean stopping;

    Api(ServerConfig config, Store store, Storage storage, Avatars avatars, Variants variants, Events events,
            Supplier<Map<String, String>> blueMapMaps) throws IOException {
        this.config = config;
        this.store = store;
        this.storage = storage;
        this.allowlist = new Allowlist(config.usercache());
        this.challenges = new Auth.Challenges(config.challengeTtl());
        this.uploadRate = new RateLimiter(config.ratePerMinute());
        this.authRate = new RateLimiter(config.authRatePerMinute());
        this.avatars = avatars;
        this.variants = variants;
        this.events = events;
        this.blueMapMaps = blueMapMaps;
        this.proxies = new TrustedProxies(config.trustedProxies());
        this.web = new Web(config.title());
    }

    void stopping() {
        stopping = true;
    }

    // ------------------------------------------------------------------ dispatch

    /** Marks the threads that only answer 503 when the worker pool is saturated. */
    static final class OverflowThread extends Thread {
        OverflowThread(Runnable r) {
            super(r);
        }
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        Watchdog.Entry watch = Watchdog.current();
        try {
            if (watch != null) {
                // Body and response go through counting streams (see Watchdog).
                watch.handlerStarted();
                ex.setStreams(watch.watch(ex.getRequestBody()), watch.watch(ex.getResponseBody()));
            }
            if (stopping || Thread.currentThread() instanceof OverflowThread) {
                throw ApiError.unavailable("The service is busy, try again shortly.").header("Connection", "close");
            }
            route(ex);
        } catch (ApiError e) {
            sendError(ex, e);
        } catch (Exception e) {
            if (stopping || Thread.currentThread().isInterrupted()) {
                sendError(ex, ApiError.unavailable("The service is stopping."));
            } else {
                LOG.error("Scrapbook: error on {} {}", ex.getRequestMethod(), ex.getRequestURI().getRawPath(), e);
                sendError(ex, new ApiError(500, "internal_error", "Internal error."));
            }
        } finally {
            if (watch != null) {
                watch.finishing();
            }
            ex.close();
        }
    }

    private void route(HttpExchange ex) throws Exception {
        String path = ex.getRequestURI().getRawPath();
        String method = ex.getRequestMethod();
        boolean upload = path.equals("/api/v1/screenshots") && method.equals("POST");
        if (!upload) {
            checkDeclaredLength(ex, config.maxJsonBytes(), true);
        }
        Matcher m;
        switch (path) {
            case "/" -> {
                requireMethod(method, "GET");
                web.index(ex);
            }
            case "/api/v1/health" -> {
                requireMethod(method, "GET");
                JsonObject o = new JsonObject();
                o.addProperty("status", "ok");
                sendJson(ex, 200, o);
            }
            case "/api/v1/me" -> {
                requireMethod(method, "GET");
                me(ex);
            }
            case "/api/v1/auth/challenge" -> {
                requireMethod(method, "POST");
                challenge(ex);
            }
            case "/api/v1/auth/verify" -> {
                requireMethod(method, "POST");
                verify(ex);
            }
            case "/api/v1/screenshots" -> {
                if (method.equals("GET")) {
                    list(ex);
                } else if (upload) {
                    upload(ex);
                } else {
                    throw methodNotAllowed();
                }
            }
            case "/api/v1/players" -> {
                requireMethod(method, "GET");
                players(ex);
            }
            case "/api/v1/integrations" -> {
                requireMethod(method, "GET");
                integrations(ex);
            }
            default -> {
                if ((m = SHOT_PATH.matcher(path)).matches()) {
                    switch (method) {
                        case "GET" -> getShot(ex, m.group(1));
                        case "PATCH" -> patchShot(ex, m.group(1));
                        case "DELETE" -> deleteShot(ex, m.group(1));
                        default -> throw methodNotAllowed();
                    }
                } else if ((m = AVATAR_PATH.matcher(path)).matches()) {
                    requireMethod(method, "GET");
                    avatar(ex, m.group(1));
                } else if ((m = MEDIA_PATH.matcher(path)).matches()) {
                    requireMethod(method, "GET");
                    media(ex, m.group(1), m.group(2));
                } else if ((m = STATIC_PATH.matcher(path)).matches()) {
                    requireMethod(method, "GET");
                    web.asset(ex, m.group(1));
                } else {
                    throw ApiError.notFound();
                }
            }
        }
    }

    private static ApiError methodNotAllowed() {
        return new ApiError(405, "method_not_allowed", "Method not allowed.");
    }

    private static void requireMethod(String method, String expected) throws ApiError {
        if (!method.equals(expected)) {
            throw methodNotAllowed();
        }
    }

    // ------------------------------------------------------------------ responses

    static void securityHeaders(Headers h) {
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("X-Frame-Options", "DENY");
        h.set("Content-Security-Policy", CSP);
        // Public media sets "cross-origin" before this runs (map pages embed the thumbnails).
        if (h.getFirst("Cross-Origin-Resource-Policy") == null) {
            h.set("Cross-Origin-Resource-Policy", "same-origin");
        }
    }

    static void sendBytes(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        Headers h = ex.getResponseHeaders();
        securityHeaders(h);
        if (type != null) {
            h.set("Content-Type", type);
        }
        if (status == 304 || status == 204) {
            sendHeaders(ex, status, -1);
            return;
        }
        sendHeaders(ex, status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }
    }

    /** sendResponseHeaders, counted by the watchdog as waiting on the client. */
    static void sendHeaders(HttpExchange ex, int status, long length) throws IOException {
        Watchdog.io(() -> ex.sendResponseHeaders(status, length));
    }

    static void sendJson(HttpExchange ex, int status, JsonElement body) throws IOException {
        sendBytes(ex, status, "application/json", GSON.toJson(body).getBytes(StandardCharsets.UTF_8));
    }

    static void sendError(HttpExchange ex, ApiError e) {
        try {
            JsonObject err = new JsonObject();
            err.addProperty("code", e.code);
            err.addProperty("message", e.getMessage());
            JsonObject root = new JsonObject();
            root.add("error", err);
            Headers h = ex.getResponseHeaders();
            h.set("Cache-Control", "no-store");
            // Headers a media route may have set before failing (public media): an error is
            // never cacheable nor embeddable by other sites.
            h.remove("ETag");
            h.remove("Content-Disposition");
            h.set("Cross-Origin-Resource-Policy", "same-origin");
            e.headers.forEach(h::set);
            sendJson(ex, e.status, root);
        } catch (IOException | RuntimeException ignored) {
            // Response already started, or the client went away.
        }
    }

    static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String t : ifNoneMatch.split(",")) {
            String tag = t.strip();
            if (tag.equals("*") || tag.equals(etag) || tag.equals("W/" + etag)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ request helpers

    private void checkDeclaredLength(HttpExchange ex, long limit, boolean jsonRoute) throws ApiError {
        String declared = ex.getRequestHeaders().getFirst("Content-Length");
        if (declared == null) {
            return;
        }
        long n;
        try {
            n = Long.parseLong(declared.strip());
        } catch (NumberFormatException e) {
            throw ApiError.badRequest("Invalid Content-Length.").header("Connection", "close");
        }
        if (n > limit) {
            // Read what the client sends (bounded) so that it really receives the 413
            // instead of a connection reset; beyond the bound the connection is just closed.
            // Anonymous clients get a small bound: they cannot make us read megabytes.
            long budget = !jsonRoute ? 2 * limit : authenticated(ex) ? JSON_DRAIN_AUTHENTICATED : 2L * limit;
            if (n <= budget) {
                drain(ex, n);
            }
            throw ApiError.tooLarge(jsonRoute ? "Request body over the " + (limit / 1024) + " KiB limit."
                    : tooLargeMessage(limit));
        }
    }

    /** Drain budget before a 413 on a JSON route for a client with a valid token. */
    static final long JSON_DRAIN_AUTHENTICATED = 4L * 1024 * 1024;

    /** True if the request carries a valid token (no error either way). */
    private boolean authenticated(HttpExchange ex) {
        try {
            return optionalPlayer(ex) != null;
        } catch (ApiError e) {
            return false;
        }
    }

    private String tooLargeMessage(long ignored) {
        return "The file is over the " + (config.maxUploadBytes() / ServerConfig.MB) + " MB limit.";
    }

    /** Reads a small body, counting bytes as they arrive (holds with or without Content-Length). */
    private byte[] readSmallBody(HttpExchange ex) throws IOException, ApiError {
        int limit = config.maxJsonBytes();
        InputStream in = ex.getRequestBody();
        byte[] buf = new byte[Math.min(limit + 1, 16 * 1024)];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            if (out.size() > limit) {
                throw ApiError.tooLarge("Request body over the " + (limit / 1024) + " KiB limit.");
            }
        }
        return out.toByteArray();
    }

    private JsonObject readJsonObject(HttpExchange ex) throws IOException, ApiError {
        byte[] body = readSmallBody(ex);
        try {
            JsonElement e = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            if (!e.isJsonObject()) {
                throw ApiError.badRequest("Invalid body or parameters (fields: body).");
            }
            return e.getAsJsonObject();
        } catch (RuntimeException e) {
            throw ApiError.badRequest("Invalid body or parameters (fields: body).");
        }
    }

    private static String requiredString(JsonObject o, String field) throws ApiError {
        JsonElement v = o.get(field);
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) {
            throw ApiError.badRequest("Invalid body or parameters (fields: " + field + ").");
        }
        return v.getAsString();
    }

    static Map<String, String> query(HttpExchange ex) throws ApiError {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return q;
        }
        try {
            for (String pair : raw.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                q.put(k, v);
            }
        } catch (IllegalArgumentException e) {
            throw ApiError.badRequest("Invalid query string.");
        }
        return q;
    }

    private String clientAddress(HttpExchange ex) {
        String peer = ex.getRemoteAddress() == null || ex.getRemoteAddress().getAddress() == null
                ? "unknown" : ex.getRemoteAddress().getAddress().getHostAddress();
        return proxies.clientAddress(peer, ex.getRequestHeaders().getFirst("X-Forwarded-For"));
    }

    /** The player of the token, or null without one; invalid or expired token: 401. */
    private Store.Player optionalPlayer(HttpExchange ex) throws ApiError {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null) {
            return null;
        }
        String[] parts = header.strip().split("\\s+", 2);
        if (parts.length != 2 || !parts[0].equalsIgnoreCase("bearer") || parts[1].isBlank()) {
            throw ApiError.unauthorized("Invalid Authorization header.");
        }
        String token = parts[1].strip();
        if (!Auth.TOKEN.matcher(token).matches()) {
            throw ApiError.unauthorized("Expired or invalid token.");
        }
        return store.lookupToken(Auth.hashToken(token))
                .orElseThrow(() -> ApiError.unauthorized("Expired or invalid token."));
    }

    private Store.Player requiredPlayer(HttpExchange ex) throws ApiError {
        Store.Player p = optionalPlayer(ex);
        if (p == null) {
            throw ApiError.unauthorized("Authentication required.");
        }
        return p;
    }

    // ------------------------------------------------------------------ authentication

    private void checkAuthRate(HttpExchange ex) throws ApiError {
        int retry = authRate.hit(clientAddress(ex));
        if (retry > 0) {
            throw new ApiError(429, "rate_limited", "Too many authentication requests, try again later.")
                    .header("Retry-After", Integer.toString(retry));
        }
    }

    private void challenge(HttpExchange ex) throws Exception {
        JsonObject body = readJsonObject(ex);
        String username = requiredString(body, "username");
        checkAuthRate(ex);
        if (!Auth.USERNAME.matcher(username).matches()) {
            throw ApiError.badRequest("Invalid player name.");
        }
        String serverId = challenges.create(username);
        if (serverId == null) {
            throw new ApiError(429, "rate_limited", "Too many requests, try again shortly.").header("Retry-After", "30");
        }
        JsonObject o = new JsonObject();
        o.addProperty("serverId", serverId);
        o.addProperty("expiresIn", config.challengeTtl().toSeconds());
        sendJson(ex, 200, o);
    }

    private void verify(HttpExchange ex) throws Exception {
        JsonObject body = readJsonObject(ex);
        String username = requiredString(body, "username");
        String serverId = requiredString(body, "serverId");
        checkAuthRate(ex);
        if (!Auth.USERNAME.matcher(username).matches() || !Auth.SERVER_ID.matcher(serverId).matches()) {
            throw ApiError.badRequest("Invalid player name or serverId.");
        }
        if (!challenges.consume(username, serverId)) {
            throw ApiError.unauthorized("Unknown, already used or expired serverId.");
        }
        Store.Player player;
        if (config.authInsecure()) {
            player = new Store.Player(Auth.offlineUuid(username), username);
        } else {
            try {
                player = Auth.hasJoined(config.sessionUrl(), config.sessionTimeout(), username, serverId);
            } catch (Auth.SessionUnavailable e) {
                LOG.warn("Scrapbook: session server unavailable: {}", e.getMessage());
                throw new ApiError(502, "session_unavailable",
                        "Minecraft's session server is not answering, try again later.");
            }
            if (player == null) {
                throw ApiError.unauthorized("Mojang does not confirm the identity: join with this serverId first.");
            }
            if (!allowlist.allows(player.uuid()) && !store.knownPlayer(player.uuid())) {
                throw new ApiError(403, "player_not_allowed", "This player has never played on the server.");
            }
        }
        String token = Auth.newToken();
        Instant expires = Instant.now().plus(config.tokenDays(), ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        store.issueToken(player, Auth.hashToken(token), expires);
        JsonObject o = new JsonObject();
        o.addProperty("token", token);
        o.addProperty("expiresAt", Store.iso(expires));
        o.add("player", playerJson(player.uuid(), player.name()));
        sendJson(ex, 200, o);
    }

    // ------------------------------------------------------------------ information

    private static JsonObject playerJson(String uuid, String name) {
        JsonObject p = new JsonObject();
        p.addProperty("uuid", uuid);
        p.addProperty("name", name);
        return p;
    }

    private void me(HttpExchange ex) throws Exception {
        Store.Player p = requiredPlayer(ex);
        JsonObject o = new JsonObject();
        o.add("player", playerJson(p.uuid(), p.name()));
        o.addProperty("count", store.count(p.uuid()));
        o.addProperty("usedBytes", store.usedBytes(p.uuid()));
        o.addProperty("quotaBytes", config.quotaBytes());
        o.addProperty("maxUploadBytes", config.maxUploadBytes());
        sendJson(ex, 200, o);
    }

    private void players(HttpExchange ex) throws Exception {
        JsonArray items = new JsonArray();
        for (Store.PlayerCount p : store.publicPlayers()) {
            JsonObject o = playerJson(p.uuid(), p.name());
            o.addProperty("publicCount", p.publicCount());
            items.add(o);
        }
        JsonObject o = new JsonObject();
        o.add("items", items);
        sendJson(ex, 200, o);
    }

    private void avatar(HttpExchange ex, String raw) throws Exception {
        if (!UUID_PATH.matcher(raw).matches()) {
            throw ApiError.badRequest("Invalid player UUID.");
        }
        Avatars.Result r = avatars.get(ServerConfig.normalizeUuid(raw));
        String etag = "\"" + Auth.sha256Hex(r.png()).substring(0, 32) + "\"";
        Headers h = ex.getResponseHeaders();
        h.set("Cache-Control", "public, max-age=3600");
        h.set("ETag", etag);
        if (etagMatches(ex.getRequestHeaders().getFirst("If-None-Match"), etag)) {
            sendBytes(ex, 304, null, new byte[0]);
            return;
        }
        sendBytes(ex, 200, "image/png", r.png());
    }

    // ------------------------------------------------------------------ screenshots

    JsonObject shotJson(Store.Shot s) {
        JsonObject o = new JsonObject();
        o.addProperty("id", s.id());
        o.add("owner", playerJson(s.owner(), store.playerName(s.owner())));
        o.addProperty("public", s.isPublic());
        o.addProperty("caption", s.caption());
        o.addProperty("takenAt", s.takenAt());
        o.addProperty("uploadedAt", s.uploadedAt());
        o.addProperty("width", s.width());
        o.addProperty("height", s.height());
        o.addProperty("sizeBytes", s.sizeBytes());
        o.add("world", Store.worldToJson(s.world()));
        JsonObject urls = new JsonObject();
        urls.addProperty("thumbPng", "/media/" + s.id() + "/thumb.png");
        urls.addProperty("thumbJpeg", "/media/" + s.id() + "/thumb.jpg");
        urls.addProperty("viewJpeg", "/media/" + s.id() + "/view.jpg");
        urls.addProperty("original", "/media/" + s.id() + "/original.png");
        o.add("urls", urls);
        return o;
    }

    private void list(HttpExchange ex) throws Exception {
        Store.Player player = optionalPlayer(ex);
        Map<String, String> q = query(ex);
        String scope = q.getOrDefault("scope", "public");
        String ownerParam = q.get("owner");
        int limit = 40;
        if (q.containsKey("limit")) {
            try {
                limit = Integer.parseInt(q.get("limit"));
            } catch (NumberFormatException e) {
                throw ApiError.badRequest("Invalid body or parameters (fields: limit).");
            }
            if (limit < 1 || limit > 100) {
                throw ApiError.badRequest("Invalid body or parameters (fields: limit).");
            }
        }
        boolean publicOnly;
        String owner = null;
        if (scope.equals("public")) {
            publicOnly = true;
            if (ownerParam != null) {
                try {
                    owner = ServerConfig.normalizeUuid(ownerParam);
                } catch (IllegalArgumentException e) {
                    throw ApiError.badRequest("Invalid owner parameter.");
                }
            }
        } else if (scope.equals("mine")) {
            if (player == null) {
                throw ApiError.unauthorized("scope=mine requires authentication.");
            }
            if (ownerParam != null) {
                throw ApiError.badRequest("The owner parameter is only allowed with scope=public.");
            }
            publicOnly = false;
            owner = player.uuid();
        } else {
            throw ApiError.badRequest("scope must be public or mine.");
        }
        String afterTaken = null;
        String afterId = null;
        String cursor = q.get("cursor");
        if (cursor != null && !cursor.isEmpty()) {
            try {
                String[] c = Validation.decodeCursor(cursor);
                afterTaken = c[0];
                afterId = c[1];
            } catch (Validation.Invalid e) {
                throw ApiError.badRequest("Invalid cursor.");
            }
        }
        Store.Page page = store.list(publicOnly, owner, afterTaken, afterId, limit);
        JsonArray items = new JsonArray();
        for (Store.Shot s : page.items()) {
            items.add(shotJson(s));
        }
        JsonObject o = new JsonObject();
        o.add("items", items);
        if (page.more() && !page.items().isEmpty()) {
            Store.Shot last = page.items().get(page.items().size() - 1);
            o.addProperty("nextCursor", Validation.encodeCursor(last.takenAt(), last.id()));
        } else {
            o.add("nextCursor", JsonNull.INSTANCE);
        }
        sendJson(ex, 200, o);
    }

    private void getShot(HttpExchange ex, String id) throws Exception {
        Store.Player player = optionalPlayer(ex);
        Store.Shot s = store.get(id);
        if (s == null || (!s.isPublic() && (player == null || !player.uuid().equals(s.owner())))) {
            throw ApiError.notFound("Screenshot not found.");
        }
        sendJson(ex, 200, shotJson(s));
    }

    private void patchShot(HttpExchange ex, String id) throws Exception {
        Store.Player player = requiredPlayer(ex);
        JsonObject body = readJsonObject(ex);
        Boolean isPublic = null;
        Optional<Optional<String>> caption = Optional.empty();
        try {
            if (body.has("public")) {
                isPublic = Validation.strictBool(body.get("public"), "public");
            }
            if (body.has("caption")) {
                caption = Optional.of(Optional.ofNullable(Validation.cleanCaption(body.get("caption"))));
            }
        } catch (Validation.Invalid e) {
            throw ApiError.badRequest("Invalid body or parameters (fields: " + e.getMessage().split(" ")[0] + ").");
        }
        Store.Shot s = store.get(id);
        if (s == null || (!s.isPublic() && !player.uuid().equals(s.owner()))) {
            throw ApiError.notFound("Screenshot not found.");
        }
        if (!player.uuid().equals(s.owner())) {
            throw ApiError.forbidden();
        }
        Store.Shot[] change = store.update(id, isPublic, caption);
        if (change == null) {
            throw ApiError.notFound("Screenshot not found.");
        }
        events.changed(store, change[0], change[1]);
        sendJson(ex, 200, shotJson(change[1]));
    }

    private void deleteShot(HttpExchange ex, String id) throws Exception {
        Store.Player player = requiredPlayer(ex);
        boolean admin = config.adminUuids().contains(player.uuid());
        Store.Shot s = store.get(id);
        boolean owner = s != null && player.uuid().equals(s.owner());
        if (s == null || (!s.isPublic() && !owner && !admin)) {
            throw ApiError.notFound("Screenshot not found.");
        }
        if (!owner && !admin) {
            throw ApiError.forbidden();
        }
        Store.Shot removed = store.remove(id);
        if (removed == null) {
            throw ApiError.notFound("Screenshot not found.");
        }
        deleteMedia(id);
        events.changed(store, removed, null);
        LOG.info("Scrapbook: screenshot {} deleted by {}{}", id, player.name(), owner ? "" : " (administrator)");
        sendBytes(ex, 204, null, new byte[0]);
    }

    private void deleteMedia(String id) {
        for (String v : Variants.ALL_FILES) {
            try {
                storage.delete(id + "/" + v);
            } catch (IOException e) {
                LOG.error("Scrapbook: could not delete {}/{}: {}", id, v, e.toString());
            }
        }
    }

    // ------------------------------------------------------------------ upload

    /** Thrown when the whole request body goes over its limit. */
    private static final class BodyTooLarge extends IOException {
    }

    /** Counts the bytes read and stops as soon as they go over the limit. */
    private static final class LimitedInput extends InputStream {
        private final InputStream in;
        private final long limit;
        private long count;

        LimitedInput(InputStream in, long limit) {
            this.in = in;
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0 && ++count > limit) {
                throw new BodyTooLarge();
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                count += n;
                if (count > limit) {
                    throw new BodyTooLarge();
                }
            }
            return n;
        }
    }

    private static String newId() {
        StringBuilder sb = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            sb.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    private ApiError quotaExceeded() {
        return new ApiError(413, "quota_exceeded", "You have used up your space: delete some screenshots.");
    }

    private void upload(HttpExchange ex) throws Exception {
        Store.Player player = requiredPlayer(ex);
        int retry = uploadRate.hit(player.uuid());
        if (retry > 0) {
            throw new ApiError(429, "rate_limited", "Too many uploads, wait a moment.")
                    .header("Retry-After", Integer.toString(retry));
        }
        String contentType = ex.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            throw ApiError.badRequest("A multipart/form-data body with the parts file and meta is required.");
        }
        long bodyLimit = config.maxUploadBytes() + MULTIPART_OVERHEAD;
        checkDeclaredLength(ex, bodyLimit, false);

        Files.createDirectories(config.tmpDir());
        Path tmp = Files.createTempFile(config.tmpDir(), "upload-", ".part");
        Images.Variants made = null;
        try {
            // --- receive: the file goes straight to disk, hashed on the way
            String metaText = null;
            boolean haveFile = false;
            long size = 0;
            MessageDigest sha = Auth.digest("SHA-256");
            try {
                MultipartStream parts = new MultipartStream(new LimitedInput(ex.getRequestBody(), bodyLimit), contentType);
                int count = 0;
                MultipartStream.Part part;
                while ((part = parts.next()) != null) {
                    if (++count > MAX_PARTS) {
                        throw ApiError.badRequest("Invalid multipart body.");
                    }
                    if (part.name().equals("file")) {
                        if (haveFile) {
                            throw ApiError.badRequest("Invalid multipart body.");
                        }
                        haveFile = true;
                        try (OutputStream out = new DigestOutputStream(
                                new java.io.BufferedOutputStream(Files.newOutputStream(tmp), 256 * 1024), sha)) {
                            size = parts.readBody(out, config.maxUploadBytes());
                        }
                    } else if (part.name().equals("meta")) {
                        if (metaText != null) {
                            throw ApiError.badRequest("Invalid multipart body.");
                        }
                        try {
                            metaText = new String(parts.readSmallBody(META_MAX_BYTES), StandardCharsets.UTF_8);
                        } catch (MultipartStream.PartTooLarge e) {
                            throw ApiError.badRequest("The meta part is too large.");
                        }
                    } else {
                        try {
                            parts.readSmallBody(META_MAX_BYTES);
                        } catch (MultipartStream.PartTooLarge e) {
                            throw ApiError.badRequest("Invalid multipart body.");
                        }
                    }
                }
            } catch (BodyTooLarge | MultipartStream.PartTooLarge e) {
                drainForError(ex, bodyLimit);
                throw ApiError.tooLarge(tooLargeMessage(0));
            } catch (MultipartStream.Malformed e) {
                throw ApiError.badRequest("Invalid multipart body.");
            }
            if (!haveFile) {
                throw ApiError.badRequest("The file part is missing.");
            }
            if (metaText == null) {
                throw ApiError.badRequest("The meta part is missing.");
            }
            Validation.Meta meta;
            try {
                meta = Validation.meta(metaText);
            } catch (Validation.Invalid e) {
                throw ApiError.badRequest("Invalid meta (" + e.getMessage().split(" ")[0] + ").");
            }
            if (size == 0) {
                throw new ApiError(415, "unsupported_media", "The file is empty.");
            }
            String hash = HexFormat.of().formatHex(sha.digest());

            // --- duplicates and quota, before any image work
            Store.Shot existing = store.findByHash(player.uuid(), hash);
            if (existing != null) {
                sendJson(ex, 200, shotJson(existing));
                return;
            }
            if (store.usedBytes(player.uuid()) + size > config.quotaBytes()) {
                throw quotaExceeded();
            }

            // --- validation and variants on the image thread
            try (var ch = java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            try {
                made = variants.run(
                        () -> Images.makeVariants(tmp, config.tmpDir(), Images.Limits.upload(config.maxImagePixels())),
                        IMAGE_TIMEOUT_SECONDS * 1000, Images.Variants::deleteQuietly);
            } catch (Images.InvalidImage e) {
                throw new ApiError(415, "unsupported_media", "Not a valid PNG: " + e.getMessage() + ".");
            } catch (RejectedExecutionException | TimeoutException e) {
                throw ApiError.unavailable("The service is busy, try again shortly.");
            }

            // --- store files, then the record
            String id = newId();
            List<String> saved = new ArrayList<>();
            Store.InsertResult result;
            try {
                storage.saveFile(id + "/original.png", tmp);
                saved.add(id + "/original.png");
                storage.saveFile(id + "/thumb.png", made.thumbPng());
                saved.add(id + "/thumb.png");
                storage.saveFile(id + "/thumb.jpg", made.thumbJpeg());
                saved.add(id + "/thumb.jpg");
                storage.saveFile(id + "/view.jpg", made.viewJpeg());
                saved.add(id + "/view.jpg");
                Store.Shot shot = new Store.Shot(id, player.uuid(), meta.isPublic(), meta.caption(), meta.takenAt(),
                        store.now(), made.width(), made.height(), size, hash, meta.world());
                result = store.insert(shot, config.quotaBytes());
            } catch (IOException | RuntimeException e) {
                deleteKeys(saved);
                throw e;
            }
            if (result.status() != Store.InsertStatus.CREATED) {
                deleteKeys(saved);
                if (result.status() == Store.InsertStatus.QUOTA_EXCEEDED) {
                    throw quotaExceeded();
                }
                sendJson(ex, 200, shotJson(result.shot()));
                return;
            }
            events.changed(store, null, result.shot());
            LOG.info("Scrapbook: screenshot {} uploaded by {} ({} bytes)", id, player.name(), size);
            sendJson(ex, 201, shotJson(result.shot()));
        } finally {
            Files.deleteIfExists(tmp);
            if (made != null) {
                made.deleteQuietly();
            }
        }
    }

    /**
     * Before answering 413 in the middle of a body: reads (and discards) the rest when the
     * client declared a length we were ready to accept anyway, so that closing the
     * connection does not reset it and the client really receives the 413. A body without
     * Content-Length is drained for at most 1 MiB.
     */
    private static void drainForError(HttpExchange ex, long bodyLimit) {
        long budget = 1024 * 1024;
        String declared = ex.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                budget = Math.min(Long.parseLong(declared.strip()), bodyLimit);
            } catch (NumberFormatException ignored) {
                // keep the default
            }
        }
        drain(ex, budget);
    }

    /** Reads and discards at most {@code budget} bytes of the request body. */
    private static void drain(HttpExchange ex, long budget) {
        try {
            InputStream in = ex.getRequestBody();
            byte[] buf = new byte[64 * 1024];
            long read = 0;
            int n;
            while (read < budget && (n = in.read(buf, 0, (int) Math.min(buf.length, budget - read))) >= 0) {
                read += n;
            }
        } catch (IOException ignored) {
            // the client went away
        }
    }

    private void deleteKeys(List<String> keys) {
        for (String k : keys) {
            try {
                storage.delete(k);
            } catch (IOException e) {
                LOG.error("Scrapbook: could not delete {}: {}", k, e.toString());
            }
        }
    }

    // ------------------------------------------------------------------ integrations

    private void integrations(HttpExchange ex) throws IOException {
        JsonObject root = new JsonObject();
        String url = config.blueMapUrl();
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            JsonObject bm = new JsonObject();
            bm.addProperty("url", url);
            JsonObject maps = new JsonObject();
            new TreeMap<>(blueMapMaps.get()).forEach(maps::addProperty);
            bm.add("maps", maps);
            root.add("blueMap", bm);
        } else {
            root.add("blueMap", JsonNull.INSTANCE);
        }
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=30");
        sendJson(ex, 200, root);
    }

    // ------------------------------------------------------------------ media

    private void media(HttpExchange ex, String id, String variant) throws Exception {
        String type = Variants.TYPES.get(variant);
        if (type == null || !Store.ID.matcher(id).matches()) {
            throw ApiError.notFound();
        }
        Store.Shot s = store.get(id);
        if (s == null) {
            throw ApiError.notFound();
        }
        Headers h = ex.getResponseHeaders();
        if (s.isPublic()) {
            h.set("Cache-Control", CACHE_PUBLIC);
            // Anyone may read public media, and other sites (the BlueMap page) embed it.
            h.set("Cross-Origin-Resource-Policy", "cross-origin");
        } else {
            // Invalid token = anonymous: a private screenshot always answers 404.
            Store.Player p;
            try {
                p = optionalPlayer(ex);
            } catch (ApiError e) {
                p = null;
            }
            if (p == null || !p.uuid().equals(s.owner())) {
                throw ApiError.notFound();
            }
            h.set("Cache-Control", CACHE_PRIVATE);
        }
        String key = id + "/" + variant;
        if (variant.equals("original.png")) {
            h.set("Content-Disposition", "inline; filename=\"" + id + ".png\"");
        }
        if (s.isPublic()) {
            // The bytes behind an id never change, so id + variant is a strong ETag.
            String etag = "\"" + id + "-" + variant.replace('.', '-') + "\"";
            h.set("ETag", etag);
            if (etagMatches(ex.getRequestHeaders().getFirst("If-None-Match"), etag)) {
                sendBytes(ex, 304, null, new byte[0]);
                return;
            }
        }
        if (!storage.exists(key) && Variants.DERIVED.contains(variant)) {
            // Migrated screenshot whose variant was not rebuilt yet: wait a little for it.
            if (!variants.ensure(id, Variants.ON_DEMAND_WAIT_SECONDS) && variants.building(id)) {
                throw ApiError.unavailable("The image is being prepared, try again shortly.");
            }
        }
        Path local = storage.localPath(key);
        if (local != null) {
            long length;
            InputStream in;
            try {
                in = Files.newInputStream(local);
                length = Files.size(local);
            } catch (NoSuchFileException e) {
                throw ApiError.notFound();
            }
            try (in) {
                securityHeaders(h);
                h.set("Content-Type", type);
                sendHeaders(ex, 200, length == 0 ? -1 : length);
                try (OutputStream out = ex.getResponseBody()) {
                    in.transferTo(out);
                }
            }
            return;
        }
        InputStream in;
        try {
            in = storage.open(key);
        } catch (NoSuchFileException e) {
            throw ApiError.notFound();
        }
        try (in) {
            securityHeaders(h);
            h.set("Content-Type", type);
            sendHeaders(ex, 200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                in.transferTo(out);
            }
        }
    }
}
