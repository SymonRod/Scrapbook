package tech.serod.scrapbook.api;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.AuthSession;
import tech.serod.scrapbook.api.model.MeInfo;
import tech.serod.scrapbook.api.model.PlayerRef;
import tech.serod.scrapbook.api.model.PlayerSummary;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.api.model.ScreenshotPage;
import tech.serod.scrapbook.api.model.UploadMeta;
import tech.serod.scrapbook.api.model.UploadResult;

/**
 * Client for the Scrapbook API (see {@code CONTRACT.md}). Every method blocks: call them
 * from a background thread, never from the render thread. No dependency on Minecraft
 * classes.
 */
public final class ScrapbookApi {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    private static final String API_PREFIX = "/api/v1";
    private static final String USER_AGENT = "Scrapbook/1.0 (Minecraft mod)";
    private static final Pattern SERVER_ID = Pattern.compile("^[0-9a-f]{40}$");

    /** How a request uses the token. */
    private enum Auth {
        /** Never. */
        NONE,
        /** If there is one; on a 401 the handshake is tried again, otherwise the request is repeated without it. */
        OPTIONAL,
        /** Always: if missing, the handshake runs before the request. */
        REQUIRED
    }

    /** Time limits, configurable for tests. */
    public record Timeouts(Duration connect, Duration request, Duration upload, Duration media) {
        public static final Timeouts DEFAULT = new Timeouts(
                Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(120), Duration.ofSeconds(60));
    }

    private final Supplier<String> baseUrlSupplier;
    private final SessionAuthenticator authenticator;
    private final TokenStore tokens;
    private final Timeouts timeouts;
    private final HttpClient http;
    private final Object authLock = new Object();

    public ScrapbookApi(Supplier<String> baseUrl, SessionAuthenticator authenticator, TokenStore tokens,
                        Executor httpExecutor, Timeouts timeouts) {
        this.baseUrlSupplier = baseUrl;
        this.authenticator = authenticator;
        this.tokens = tokens;
        this.timeouts = timeouts;
        HttpClient.Builder builder = HttpClient.newBuilder()
                // HTTP/1.1: avoids the h2c upgrade over plain http, which some servers dislike.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeouts.connect())
                .followRedirects(HttpClient.Redirect.NORMAL);
        if (httpExecutor != null) {
            builder.executor(httpExecutor);
        }
        this.http = builder.build();
    }

    /** True if a usable {@code baseUrl} is configured (see {@link BaseUrls}). Does no network access. */
    public boolean isConfigured() {
        return BaseUrls.check(baseUrlSupplier.get()) == BaseUrls.Status.OK;
    }

    // ------------------------------------------------------------------ endpoints

    /** {@code GET /health}: true if the service answers {@code ok}. */
    public boolean health() throws ApiException {
        JsonObject o = parseObject(call("GET", API_PREFIX + "/health", null, null, Auth.NONE, timeouts.request()));
        return o.has("status") && "ok".equals(o.get("status").getAsString());
    }

    /** {@code GET /me}. */
    public MeInfo me() throws ApiException {
        return parse(call("GET", API_PREFIX + "/me", null, null, Auth.REQUIRED, timeouts.request()), MeInfo.class);
    }

    /** {@code POST /screenshots}: uploads the file as it is. The file is only read. */
    public UploadResult upload(Path file, UploadMeta meta) throws ApiException {
        if (!Files.isRegularFile(file)) {
            throw ApiException.localFile("File not found: " + file.getFileName(), null);
        }
        String metaJson = Json.GSON.toJson(meta);
        Multipart multipart = new Multipart()
                .file("file", file.getFileName().toString(), "image/png", file)
                .field("meta", metaJson);
        Response r = call("POST", API_PREFIX + "/screenshots", multipart::publisher, multipart.contentType(),
                Auth.REQUIRED, timeouts.upload());
        return new UploadResult(parse(r, Screenshot.class), r.status() == 201);
    }

    /**
     * {@code GET /screenshots}.
     *
     * @param mine   true for {@code scope=mine} (needs the token), false for {@code public}
     * @param owner  UUID to filter the public ones of one player, or {@code null}
     * @param limit  1–100, or {@code null} for the service default
     * @param cursor {@code nextCursor} of the previous page, or {@code null}
     */
    public ScreenshotPage list(boolean mine, String owner, Integer limit, String cursor) throws ApiException {
        List<String> params = new ArrayList<>();
        params.add("scope=" + (mine ? "mine" : "public"));
        if (owner != null && !mine) {
            params.add("owner=" + enc(owner));
        }
        if (limit != null) {
            params.add("limit=" + limit);
        }
        if (cursor != null) {
            params.add("cursor=" + enc(cursor));
        }
        String path = API_PREFIX + "/screenshots?" + String.join("&", params);
        return parse(call("GET", path, null, null, mine ? Auth.REQUIRED : Auth.OPTIONAL, timeouts.request()),
                ScreenshotPage.class);
    }

    /** {@code GET /screenshots/{id}}. */
    public Screenshot get(String id) throws ApiException {
        return parse(call("GET", API_PREFIX + "/screenshots/" + enc(id), null, null, Auth.OPTIONAL, timeouts.request()),
                Screenshot.class);
    }

    /**
     * {@code PATCH /screenshots/{id}}.
     *
     * @param isPublic new visibility, or {@code null} to leave it alone
     * @param caption  {@code null} to leave it alone, {@code Optional.empty()} to remove it
     */
    public Screenshot patch(String id, Boolean isPublic, Optional<String> caption) throws ApiException {
        JsonObject body = new JsonObject();
        if (isPublic != null) {
            body.addProperty("public", isPublic);
        }
        if (caption != null) {
            body.add("caption", caption.<JsonElement>map(c -> Json.GSON.toJsonTree(c)).orElse(JsonNull.INSTANCE));
        }
        byte[] bytes = Json.GSON_WITH_NULLS.toJson(body).getBytes(StandardCharsets.UTF_8);
        return parse(call("PATCH", API_PREFIX + "/screenshots/" + enc(id),
                () -> HttpRequest.BodyPublishers.ofByteArray(bytes), "application/json; charset=utf-8",
                Auth.REQUIRED, timeouts.request()), Screenshot.class);
    }

    /** {@code DELETE /screenshots/{id}}. */
    public void delete(String id) throws ApiException {
        call("DELETE", API_PREFIX + "/screenshots/" + enc(id), null, null, Auth.REQUIRED, timeouts.request());
    }

    /** {@code GET /players}. */
    public List<PlayerSummary> players() throws ApiException {
        PlayersResponse p = parse(call("GET", API_PREFIX + "/players", null, null, Auth.NONE, timeouts.request()),
                PlayersResponse.class);
        return p.items() == null ? List.of() : p.items();
    }

    /**
     * Downloads a variant ({@code /media/...}, path relative to the base). Sends the token
     * when there is one, because the variants of private screenshots need it. On
     * {@code /media/} an invalid token counts as anonymous (404), not 401.
     */
    public byte[] fetchMedia(String relativePath) throws ApiException {
        if (relativePath == null || !relativePath.startsWith("/")) {
            throw ApiException.invalidResponse("Invalid media path", null);
        }
        return call("GET", relativePath, null, null, Auth.OPTIONAL, timeouts.media()).body();
    }

    /** The player confirmed by the last handshake, while the token is still valid. */
    public PlayerRef authenticatedPlayer() {
        try {
            return tokens.playerFor(baseUrl(), authenticator.username());
        } catch (ApiException e) {
            return null;
        }
    }

    /** Body of {@code GET /players}. */
    record PlayersResponse(List<PlayerSummary> items) {
    }

    // ------------------------------------------------------------------ authentication

    private String ensureToken(String base) throws ApiException {
        synchronized (authLock) {
            String token = tokens.tokenFor(base, authenticator.username());
            return token != null ? token : handshake(base);
        }
    }

    /** Full handshake: challenge, joinServer, verify. Must hold {@code authLock}. */
    private String handshake(String base) throws ApiException {
        String username = authenticator.username();
        JsonObject challengeBody = new JsonObject();
        challengeBody.addProperty("username", username);
        JsonObject challenge = parseObject(checked(exchange(base, "POST", API_PREFIX + "/auth/challenge",
                jsonBody(challengeBody), "application/json; charset=utf-8", null, timeouts.request()),
                "POST", API_PREFIX + "/auth/challenge"));
        String serverId = challenge.has("serverId") && challenge.get("serverId").isJsonPrimitive()
                ? challenge.get("serverId").getAsString() : null;
        if (serverId == null || !SERVER_ID.matcher(serverId).matches()) {
            // Never pass anything unexpected near joinServer.
            throw ApiException.invalidResponse("Challenge response with an invalid serverId", null);
        }

        try {
            // Only a value derived from the serverId goes to Mojang: a hostile service cannot
            // make the player "join" a real Minecraft server with a login hash of its choice.
            authenticator.joinServer(joinHash(serverId));
        } catch (Exception e) {
            // As the contract says, go on: a service in development mode accepts anyway,
            // a normal one will answer 401. Never log the session token.
            LOGGER.warn("Scrapbook: joinServer failed ({}), trying verify anyway", e.getClass().getSimpleName());
        }

        JsonObject verifyBody = new JsonObject();
        verifyBody.addProperty("username", username);
        verifyBody.addProperty("serverId", serverId);
        AuthSession session = parse(checked(exchange(base, "POST", API_PREFIX + "/auth/verify",
                jsonBody(verifyBody), "application/json; charset=utf-8", null, timeouts.request()),
                "POST", API_PREFIX + "/auth/verify"), AuthSession.class);
        if (session.token() == null || session.token().isEmpty()) {
            throw ApiException.invalidResponse("Verify response without token", null);
        }
        tokens.save(base, username, session.token(), session.expiresAt(), session.player());
        LOGGER.info("Scrapbook: authenticated as {}", session.player() != null ? session.player().name() : username);
        return session.token();
    }

    /**
     * The value passed to {@code joinServer}: lowercase hex SHA-1 of
     * {@code "scrapbook:" + serverId} (UTF-8), as the contract says.
     */
    public static String joinHash(String serverId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(("scrapbook:" + serverId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 not available", e);
        }
    }

    private static Supplier<HttpRequest.BodyPublisher> jsonBody(JsonObject body) {
        byte[] bytes = Json.GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        return () -> HttpRequest.BodyPublishers.ofByteArray(bytes);
    }

    // ------------------------------------------------------------------ transport

    /** A response already read into memory. */
    record Response(int status, byte[] body, Optional<String> retryAfter) {
    }

    /**
     * Runs a request with the authentication policy: on a 401 the handshake is done again
     * once and the request repeated. Error statuses become {@link ApiException}.
     */
    private Response call(String method, String path, Supplier<HttpRequest.BodyPublisher> body, String contentType,
                          Auth auth, Duration timeout) throws ApiException {
        String base = baseUrl();
        String token = switch (auth) {
            case NONE -> null;
            case OPTIONAL -> tokens.tokenFor(base, authenticator.username());
            case REQUIRED -> ensureToken(base);
        };
        Response r = exchange(base, method, path, body, contentType, token, timeout);
        if (r.status() == 401 && token != null) {
            String retryToken;
            synchronized (authLock) {
                // Another thread may have renewed the token in the meantime.
                String fresh = tokens.tokenFor(base, authenticator.username());
                if (fresh != null && !fresh.equals(token)) {
                    retryToken = fresh;
                } else {
                    tokens.clear();
                    if (auth == Auth.REQUIRED) {
                        retryToken = handshake(base);
                    } else {
                        try {
                            retryToken = handshake(base);
                        } catch (ApiException e) {
                            retryToken = null;
                        }
                    }
                }
            }
            r = exchange(base, method, path, body, contentType, retryToken, timeout);
        }
        return checked(r, method, path);
    }

    /** Turns error statuses into {@link ApiException}, remembering which request failed. */
    private static Response checked(Response r, String method, String path) throws ApiException {
        if (r.status() >= 400) {
            int q = path.indexOf('?');
            throw errorFrom(r, method + " " + (q >= 0 ? path.substring(0, q) : path));
        }
        return r;
    }

    private Response exchange(String base, String method, String path, Supplier<HttpRequest.BodyPublisher> body,
                              String contentType, String token, Duration timeout) throws ApiException {
        HttpRequest.Builder b;
        try {
            b = HttpRequest.newBuilder(URI.create(base + path));
        } catch (IllegalArgumentException e) {
            throw ApiException.notConfigured("Invalid URL");
        }
        b.timeout(timeout).header("User-Agent", USER_AGENT).header("Accept", "application/json");
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        try {
            b.method(method, body != null ? body.get() : HttpRequest.BodyPublishers.noBody());
            HttpResponse<byte[]> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(resp.statusCode(), resp.body(), resp.headers().firstValue("Retry-After"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.network(e);
        } catch (IOException e) {
            Throwable cause = e.getCause();
            if (e instanceof FileNotFoundException || e instanceof NoSuchFileException
                    || cause instanceof FileNotFoundException || cause instanceof NoSuchFileException) {
                throw ApiException.localFile("File not readable", e);
            }
            throw ApiException.network(e);
        } catch (RuntimeException e) {
            // For example UncheckedIOException from the file publisher.
            if (e.getCause() instanceof IOException io) {
                throw ApiException.localFile("File not readable: " + io.getClass().getSimpleName(), e);
            }
            throw ApiException.network(e);
        }
    }

    private static ApiException errorFrom(Response r, String request) {
        String code = null;
        String message = null;
        try {
            JsonElement root = JsonParser.parseString(new String(r.body(), StandardCharsets.UTF_8));
            if (root.isJsonObject() && root.getAsJsonObject().has("error")
                    && root.getAsJsonObject().get("error").isJsonObject()) {
                JsonObject err = root.getAsJsonObject().getAsJsonObject("error");
                code = err.has("code") && err.get("code").isJsonPrimitive() ? err.get("code").getAsString() : null;
                message = err.has("message") && err.get("message").isJsonPrimitive() ? err.get("message").getAsString() : null;
            }
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException ignored) {
            // Not a JSON body (for example an error page from a proxy).
        }
        Duration retryAfter = r.retryAfter().map(ScrapbookApi::parseRetryAfter).orElse(null);
        return new ApiException(ApiException.Kind.HTTP, r.status(), code, message, retryAfter, request, null);
    }

    private static Duration parseRetryAfter(String value) {
        try {
            long seconds = Long.parseLong(value.trim());
            return seconds >= 0 ? Duration.ofSeconds(seconds) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String baseUrl() throws ApiException {
        String raw = baseUrlSupplier.get();
        return switch (BaseUrls.check(raw)) {
            case OK -> BaseUrls.normalize(raw);
            case EMPTY -> throw ApiException.notConfigured("baseUrl is empty");
            case INSECURE -> throw ApiException.notConfigured("baseUrl must use https:// (http:// only for loopback)");
            case INVALID -> throw ApiException.notConfigured("baseUrl is not a valid URL");
        };
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static <T> T parse(Response r, Class<T> type) throws ApiException {
        try {
            T value = Json.GSON.fromJson(new String(r.body(), StandardCharsets.UTF_8), type);
            if (value == null) {
                throw ApiException.invalidResponse("Empty response", null);
            }
            return value;
        } catch (JsonParseException | IllegalStateException e) {
            throw ApiException.invalidResponse("Invalid JSON", e);
        }
    }

    private static JsonObject parseObject(Response r) throws ApiException {
        try {
            JsonElement e = JsonParser.parseString(new String(r.body(), StandardCharsets.UTF_8));
            if (!e.isJsonObject()) {
                throw ApiException.invalidResponse("Expected a JSON object", null);
            }
            return e.getAsJsonObject();
        } catch (JsonParseException e) {
            throw ApiException.invalidResponse("Invalid JSON", e);
        }
    }
}
