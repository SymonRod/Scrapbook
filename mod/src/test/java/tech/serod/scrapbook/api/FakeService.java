package tech.serod.scrapbook.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Fake service simulating the contract as far as the tests need: handshake, multipart
 * upload (with duplicates), paged list, PATCH, DELETE, media, errors, rate limit.
 */
final class FakeService implements AutoCloseable {
    static final String PLAYER_UUID = "0f5a6a3e-1b2c-4d5e-8f90-123456789abc";
    static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    record Uploaded(String id, byte[] file, JsonObject meta, long timeMillis) {
    }

    record Request(String method, String path, String auth) {
    }

    private final HttpServer server;
    final List<Request> requests = new CopyOnWriteArrayList<>();
    final AtomicInteger challenges = new AtomicInteger();
    final AtomicInteger verifies = new AtomicInteger();
    final List<Uploaded> uploads = new CopyOnWriteArrayList<>();
    final Set<String> validTokens = ConcurrentHashMap.newKeySet();
    final Set<String> pendingServerIds = ConcurrentHashMap.newKeySet();
    final Map<String, JsonObject> screenshots = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, String> hashes = new ConcurrentHashMap<>();
    private final AtomicInteger tokenCounter = new AtomicInteger();
    private final AtomicInteger idCounter = new AtomicInteger();
    /** If set, decides the response of an upload before the normal behaviour (null = normal). */
    volatile Function<Integer, int[]> uploadOverride;
    /** Login hashes "joined" through the fake Mojang session service. */
    final Set<String> joinedHashes = ConcurrentHashMap.newKeySet();
    /** Development mode: verify does not check the join. */
    volatile boolean insecure;
    /** If set, the serverId returned by every challenge. */
    volatile String challengeOverride;
    /** If set, every request is answered with this status. */
    volatile Integer forceStatus;
    /** Status forced on verify (to simulate Mojang being unreachable). */
    volatile int verifyStatus = 200;
    /** Uploads allowed per window (like the real service), 0 = no limit. */
    volatile int ratePerWindow;
    volatile long rateWindowMillis = 60_000;
    volatile int retryAfterSeconds = 1;
    final List<Long> uploadAttempts = Collections.synchronizedList(new ArrayList<>());
    final List<Long> rejectedAt = Collections.synchronizedList(new ArrayList<>());

    FakeService() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Invalidates every issued token (like an expiry on the service side). */
    void revokeTokens() {
        validTokens.clear();
    }

    /** Adds a screenshot of another player. */
    void addScreenshot(String id, String takenAt, boolean isPublic, String ownerUuid) {
        screenshots.put(id, screenshot(id, takenAt, isPublic, ownerUuid, 100));
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------ handling

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            requests.add(new Request(method, path, auth));
            byte[] body = ex.getRequestBody().readAllBytes();
            String token = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : null;
            boolean authed = token != null && validTokens.contains(token);

            Integer forced = forceStatus;
            if (forced != null) {
                // Like a wrong baseUrl pointing at something that is not the service.
                error(ex, forced, "forced", "Forced", null);
            } else if (path.equals("/api/v1/health")) {
                send(ex, 200, "{\"status\":\"ok\"}");
            } else if (path.equals("/api/v1/auth/challenge") && method.equals("POST")) {
                challenges.incrementAndGet();
                String serverId = challengeOverride != null ? challengeOverride : String.format("%040x", challenges.get());
                pendingServerIds.add(serverId);
                send(ex, 200, "{\"serverId\":\"" + serverId + "\",\"expiresIn\":60}");
            } else if (path.equals("/api/v1/auth/verify") && method.equals("POST")) {
                verifies.incrementAndGet();
                if (verifyStatus == 502) {
                    error(ex, 502, "session_unavailable", "Mojang is not answering", null);
                    return;
                }
                JsonObject o = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                String serverId = o.get("serverId").getAsString();
                // Like Mojang's hasJoined: the client must have joined with the hash derived
                // from the serverId (development mode skips this check).
                boolean joinedOk = insecure || joinedHashes.contains(sha1Hex("scrapbook:" + serverId));
                if (verifyStatus == 401 || !pendingServerIds.remove(serverId) || !joinedOk) {
                    error(ex, 401, "unauthorized", "Session not confirmed", null);
                    return;
                }
                if (verifyStatus == 403) {
                    error(ex, 403, "player_not_allowed", "Not allowed", null);
                    return;
                }
                String newToken = "tok-" + tokenCounter.incrementAndGet();
                validTokens.add(newToken);
                send(ex, 200, "{\"token\":\"" + newToken + "\",\"expiresAt\":\"2099-01-01T00:00:00Z\","
                        + "\"player\":{\"uuid\":\"" + PLAYER_UUID + "\",\"name\":\"" + o.get("username").getAsString() + "\"}}");
            } else if (token != null && !authed && !path.startsWith("/media/")) {
                // Invalid token: 401 even where authentication is optional.
                error(ex, 401, "unauthorized", "Invalid token", null);
            } else if (path.equals("/api/v1/me")) {
                if (!authed) {
                    error(ex, 401, "unauthorized", "Token required", null);
                    return;
                }
                send(ex, 200, "{\"player\":{\"uuid\":\"" + PLAYER_UUID + "\",\"name\":\"Tester\"},\"count\":"
                        + uploads.size() + ",\"usedBytes\":10,\"quotaBytes\":1000,\"maxUploadBytes\":500}");
            } else if (path.equals("/api/v1/screenshots") && method.equals("POST")) {
                if (!authed) {
                    error(ex, 401, "unauthorized", "Token required", null);
                    return;
                }
                handleUpload(ex, body);
            } else if (path.equals("/api/v1/screenshots") && method.equals("GET")) {
                handleList(ex, authed);
            } else if (path.startsWith("/api/v1/screenshots/")) {
                String id = path.substring("/api/v1/screenshots/".length());
                JsonObject s = screenshots.get(id);
                boolean mine = s != null && authed && PLAYER_UUID.equals(s.getAsJsonObject("owner").get("uuid").getAsString());
                if (s == null || (!s.get("public").getAsBoolean() && !mine)) {
                    error(ex, 404, "not_found", "Does not exist", null);
                } else if (method.equals("GET")) {
                    send(ex, 200, s.toString());
                } else if (!authed) {
                    error(ex, 401, "unauthorized", "Token required", null);
                } else if (!mine) {
                    error(ex, 403, "forbidden", "Not yours", null);
                } else if (method.equals("PATCH")) {
                    JsonObject patch = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                    if (patch.has("public")) {
                        s.add("public", patch.get("public"));
                    }
                    if (patch.has("caption")) {
                        s.add("caption", patch.get("caption"));
                    }
                    send(ex, 200, s.toString());
                } else if (method.equals("DELETE")) {
                    screenshots.remove(id);
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                } else {
                    error(ex, 400, "bad_request", "Method", null);
                }
            } else if (path.equals("/api/v1/players")) {
                send(ex, 200, "{\"items\":[{\"uuid\":\"" + PLAYER_UUID + "\",\"name\":\"Tester\",\"publicCount\":1}]}");
            } else if (path.startsWith("/media/")) {
                String id = path.split("/")[2];
                JsonObject s = screenshots.get(id);
                boolean mine = s != null && authed;
                if (s == null || (!s.get("public").getAsBoolean() && !mine)) {
                    error(ex, 404, "not_found", "Does not exist", null);
                } else {
                    byte[] data = ("media:" + path).getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(data);
                    }
                }
            } else {
                error(ex, 404, "not_found", "Path", null);
            }
        } catch (RuntimeException e) {
            e.printStackTrace();
            error(ex, 500, "internal", e.toString(), null);
        }
    }

    private void handleUpload(HttpExchange ex, byte[] body) throws IOException {
        long now = System.currentTimeMillis();
        int attempt;
        synchronized (uploadAttempts) {
            // Like the real service: every attempt counts, before the body is even read.
            uploadAttempts.add(now);
            attempt = uploadAttempts.size();
            if (ratePerWindow > 0) {
                long recent = uploadAttempts.stream().filter(t -> now - t < rateWindowMillis).count();
                if (recent > ratePerWindow) {
                    rejectedAt.add(now);
                    error(ex, 429, "rate_limited", "Too many uploads", String.valueOf(retryAfterSeconds));
                    return;
                }
            }
        }
        Function<Integer, int[]> override = uploadOverride;
        if (override != null) {
            int[] forced = override.apply(attempt);
            if (forced != null) {
                String code = switch (forced[0]) {
                    case 413 -> "too_large";
                    case 415 -> "unsupported_media";
                    case 429 -> "rate_limited";
                    default -> "internal";
                };
                error(ex, forced[0], code, "Forced", forced[0] == 429 ? String.valueOf(retryAfterSeconds) : null);
                return;
            }
        }
        String contentType = ex.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.startsWith("multipart/form-data; boundary=")) {
            error(ex, 400, "bad_request", "Not multipart", null);
            return;
        }
        String boundary = contentType.substring("multipart/form-data; boundary=".length());
        Map<String, byte[]> parts = parseMultipart(body, boundary);
        byte[] file = parts.get("file");
        byte[] meta = parts.get("meta");
        if (file == null || meta == null) {
            error(ex, 400, "bad_request", "Missing parts", null);
            return;
        }
        if (file.length < 8 || !java.util.Arrays.equals(java.util.Arrays.copyOf(file, 8), PNG_SIGNATURE)) {
            error(ex, 415, "unsupported_media", "Not a PNG", null);
            return;
        }
        JsonObject metaJson = JsonParser.parseString(new String(meta, StandardCharsets.UTF_8)).getAsJsonObject();
        if (!metaJson.has("takenAt")) {
            error(ex, 400, "bad_request", "Missing takenAt", null);
            return;
        }
        String hash = java.util.HexFormat.of().formatHex(sha256(file));
        String existing = hashes.get(hash);
        if (existing != null) {
            send(ex, 200, screenshots.get(existing).toString());
            return;
        }
        String id = String.format("id%010d", idCounter.incrementAndGet());
        boolean isPublic = metaJson.has("public") && metaJson.get("public").getAsBoolean();
        JsonObject s = screenshot(id, metaJson.get("takenAt").getAsString(), isPublic, PLAYER_UUID, file.length);
        if (metaJson.has("world")) {
            s.add("world", metaJson.get("world"));
        }
        screenshots.put(id, s);
        hashes.put(hash, id);
        uploads.add(new Uploaded(id, file, metaJson, now));
        send(ex, 201, s.toString());
    }

    private void handleList(HttpExchange ex, boolean authed) throws IOException {
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        boolean mine = "mine".equals(q.getOrDefault("scope", "public"));
        if (mine && !authed) {
            error(ex, 401, "unauthorized", "Token required", null);
            return;
        }
        int limit = Integer.parseInt(q.getOrDefault("limit", "40"));
        int offset = q.containsKey("cursor") ? Integer.parseInt(q.get("cursor").substring(1)) : 0;
        List<JsonObject> all = new ArrayList<>();
        synchronized (screenshots) {
            for (JsonObject s : screenshots.values()) {
                boolean own = PLAYER_UUID.equals(s.getAsJsonObject("owner").get("uuid").getAsString());
                if (mine ? own : s.get("public").getAsBoolean()) {
                    all.add(s);
                }
            }
        }
        all.sort((a, b) -> {
            int c = b.get("takenAt").getAsString().compareTo(a.get("takenAt").getAsString());
            return c != 0 ? c : a.get("id").getAsString().compareTo(b.get("id").getAsString());
        });
        List<JsonObject> page = all.subList(Math.min(offset, all.size()), Math.min(offset + limit, all.size()));
        String next = offset + limit < all.size() ? "\"c" + (offset + limit) + "\"" : "null";
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < page.size(); i++) {
            sb.append(i > 0 ? "," : "").append(page.get(i));
        }
        sb.append("],\"nextCursor\":").append(next).append('}');
        send(ex, 200, sb.toString());
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject screenshot(String id, String takenAt, boolean isPublic, String owner, long size) {
        JsonObject s = new JsonObject();
        s.addProperty("id", id);
        JsonObject o = new JsonObject();
        o.addProperty("uuid", owner);
        o.addProperty("name", owner.equals(PLAYER_UUID) ? "Tester" : "Other");
        s.add("owner", o);
        s.addProperty("public", isPublic);
        s.add("caption", com.google.gson.JsonNull.INSTANCE);
        s.addProperty("takenAt", takenAt);
        s.addProperty("uploadedAt", "2026-11-26T20:15:05Z");
        s.addProperty("width", 1920);
        s.addProperty("height", 1080);
        s.addProperty("sizeBytes", size);
        s.add("world", com.google.gson.JsonNull.INSTANCE);
        JsonObject urls = new JsonObject();
        urls.addProperty("thumbPng", "/media/" + id + "/thumb.png");
        urls.addProperty("thumbWebp", "/media/" + id + "/thumb.webp");
        urls.addProperty("viewWebp", "/media/" + id + "/view.webp");
        urls.addProperty("original", "/media/" + id + "/original.png");
        s.add("urls", urls);
        return s;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) {
            return m;
        }
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    /** Minimal multipart parser: part name → content. */
    static Map<String, byte[]> parseMultipart(byte[] body, String boundary) {
        Map<String, byte[]> parts = new HashMap<>();
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int pos = indexOf(body, delim, 0);
        while (pos >= 0) {
            int start = pos + delim.length;
            if (start + 2 <= body.length && body[start] == '-' && body[start + 1] == '-') {
                break;
            }
            start += 2; // \r\n
            int headersEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), start);
            String headers = new String(body, start, headersEnd - start, StandardCharsets.UTF_8);
            int contentStart = headersEnd + 4;
            int next = indexOf(body, ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1), contentStart);
            String name = headers.replaceAll("(?s).*?; name=\"([^\"]*)\".*", "$1");
            parts.put(name, java.util.Arrays.copyOfRange(body, contentStart, next));
            pos = next + 2;
        }
        return parts;
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = from; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    static String sha1Hex(String text) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    private static void error(HttpExchange ex, int status, String code, String message, String retryAfter) throws IOException {
        if (retryAfter != null) {
            ex.getResponseHeaders().set("Retry-After", retryAfter);
        }
        send(ex, status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }
}
