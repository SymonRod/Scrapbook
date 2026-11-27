package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * Base of the service tests: the real service on an ephemeral port with a temporary data
 * folder and a fake session server, driven over HTTP.
 */
abstract class TestEnv {
    static final Gson GSON = new Gson();
    static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir
    Path tmp;

    FakeSessionServer session;
    ScrapbookServer server;
    ServerConfig config;
    private final List<ScrapbookServer> started = new ArrayList<>();

    @BeforeEach
    void setUpSession() throws IOException {
        session = new FakeSessionServer();
    }

    @AfterEach
    void tearDown() {
        for (ScrapbookServer s : started) {
            s.stop(Duration.ofSeconds(3));
        }
        session.close();
    }

    ServerConfig.Builder defaults() {
        return ServerConfig.builder(tmp.resolve("data")).port(0).bindAddress("127.0.0.1").sessionUrl(session.url());
    }

    /** Starts the service with the defaults changed by {@code tweak}. */
    ScrapbookServer start(Consumer<ServerConfig.Builder> tweak) throws IOException {
        return start(tweak, s -> {
        });
    }

    /** Starts the service with the defaults changed by {@code tweak}, after {@code before} (package hooks). */
    ScrapbookServer start(Consumer<ServerConfig.Builder> tweak, Consumer<ScrapbookServer> before) throws IOException {
        ServerConfig.Builder b = defaults();
        tweak.accept(b);
        config = b.build();
        server = new ScrapbookServer(config);
        before.accept(server);
        server.start();
        started.add(server);
        return server;
    }

    ScrapbookServer start() throws IOException {
        return start(b -> {
        });
    }

    String base() {
        return "http://127.0.0.1:" + server.port();
    }

    // ------------------------------------------------------------------ HTTP

    record Resp(int status, HttpResponse<byte[]> raw) {
        byte[] body() {
            return raw.body();
        }

        String text() {
            return new String(raw.body(), StandardCharsets.UTF_8);
        }

        JsonObject json() {
            return JsonParser.parseString(text()).getAsJsonObject();
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        String errorCode() {
            return json().getAsJsonObject("error").get("code").getAsString();
        }
    }

    Resp send(String method, String path, HttpRequest.BodyPublisher body, String... headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(30))
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : body);
            for (int i = 0; i < headers.length; i += 2) {
                b.header(headers[i], headers[i + 1]);
            }
            HttpResponse<byte[]> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Resp(r.statusCode(), r);
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    Resp get(String path, String... headers) {
        return send("GET", path, null, headers);
    }

    Resp postJson(String path, Object body, String... headers) {
        String text = body instanceof String s ? s : GSON.toJson(body);
        return send("POST", path, HttpRequest.BodyPublishers.ofString(text), concat(headers, "Content-Type", "application/json"));
    }

    Resp patchJson(String path, Object body, String... headers) {
        String text = body instanceof String s ? s : GSON.toJson(body);
        return send("PATCH", path, HttpRequest.BodyPublishers.ofString(text), concat(headers, "Content-Type", "application/json"));
    }

    Resp delete(String path, String... headers) {
        return send("DELETE", path, null, headers);
    }

    static String[] concat(String[] a, String... b) {
        String[] r = new String[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static String[] bearer(String token) {
        return new String[] {"Authorization", "Bearer " + token};
    }

    static String path(String p, Map<String, Object> params) {
        StringBuilder sb = new StringBuilder(p);
        char sep = '?';
        for (Map.Entry<String, Object> e : params.entrySet()) {
            sb.append(sep).append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(String.valueOf(e.getValue()), StandardCharsets.UTF_8));
            sep = '&';
        }
        return sb.toString();
    }

    static Map<String, Object> params(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ------------------------------------------------------------------ multipart

    record Part(String name, String filename, byte[] data) {
    }

    static final String BOUNDARY = "testboundary7d3a";

    static byte[] multipart(Part... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Part p : parts) {
            String head = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + p.name() + "\""
                    + (p.filename() != null ? "; filename=\"" + p.filename() + "\"\r\nContent-Type: image/png" : "")
                    + "\r\n\r\n";
            out.writeBytes(head.getBytes(StandardCharsets.UTF_8));
            out.writeBytes(p.data());
            out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    Resp postMultipart(String token, Part... parts) {
        String[] h = {"Content-Type", "multipart/form-data; boundary=" + BOUNDARY};
        if (token != null) {
            h = concat(h, bearer(token));
        }
        return send("POST", "/api/v1/screenshots", HttpRequest.BodyPublishers.ofByteArray(multipart(parts)), h);
    }

    Resp upload(String token, byte[] png, Map<String, Object> meta) {
        Map<String, Object> m = new LinkedHashMap<>(meta);
        m.putIfAbsent("takenAt", "2026-11-26T20:15:03Z");
        return postMultipart(token, new Part("file", "screenshot.png", png),
                new Part("meta", null, GSON.toJson(m).getBytes(StandardCharsets.UTF_8)));
    }

    Resp upload(String token, byte[] png) {
        return upload(token, png, Map.of());
    }

    Resp upload(String token) {
        return upload(token, makePng(64, 36));
    }

    Resp upload(String token, Object... meta) {
        return upload(token, makePng(64, 36), params(meta));
    }

    // ------------------------------------------------------------------ raw socket

    /** Status line and headers of a raw request; the body is produced by {@code body}. */
    String rawRequest(String head, Consumer<OutputStream> body) throws IOException {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(15_000);
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            try {
                body.accept(out);
                out.flush();
            } catch (RuntimeException e) {
                // The server stopped reading and closed: fine, read its answer.
            }
            InputStream in = s.getInputStream();
            ByteArrayOutputStream resp = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    resp.write(buf, 0, n);
                    if (resp.toString(StandardCharsets.ISO_8859_1).contains("}}")) {
                        break;
                    }
                }
            } catch (IOException e) {
                // reset after the answer
            }
            return resp.toString(StandardCharsets.ISO_8859_1);
        }
    }

    // ------------------------------------------------------------------ players and images

    static String playerUuid(String name) {
        return UUID.nameUUIDFromBytes(("players.test:" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String sha1Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    String challenge(String name) {
        Resp r = postJson("/api/v1/auth/challenge", Map.of("username", name));
        assertEquals(200, r.status(), r.text());
        return r.json().get("serverId").getAsString();
    }

    Resp verify(String name, String serverId) {
        return postJson("/api/v1/auth/verify", Map.of("username", name, "serverId", serverId));
    }

    /** Full handshake against the fake session server; returns the token. */
    String login(String name, String uuid) {
        String serverId = challenge(name);
        session.join(name, serverId, uuid);
        Resp r = verify(name, serverId);
        assertEquals(200, r.status(), r.text());
        return r.json().get("token").getAsString();
    }

    String login(String name) {
        return login(name, playerUuid(name));
    }

    private static final Random SEEDS = new Random();

    /** A valid PNG; different calls give different content (and SHA-256). */
    static byte[] makePng(int w, int h) {
        return makePng(w, h, SEEDS.nextInt(), false);
    }

    static byte[] makePng(int w, int h, int seed, boolean noise) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Random r = new Random(seed);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = noise ? r.nextInt(0xFFFFFF) : ((x * 255 / Math.max(1, w - 1)) * 0x010101);
                img.setRGB(x, y, v);
            }
        }
        img.setRGB(0, 0, seed & 0xFFFFFF);
        return png(img);
    }

    static byte[] noisyPng(int w, int h) {
        return makePng(w, h, SEEDS.nextInt(), true);
    }

    static byte[] png(BufferedImage img) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static BufferedImage read(byte[] data) {
        try {
            return ImageIO.read(new ByteArrayInputStream(data));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Format name of an image ("png", "JPEG"...) read by ImageIO. */
    static String format(byte[] data) {
        try (var iis = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            var readers = ImageIO.getImageReaders(iis);
            return readers.hasNext() ? readers.next().getFormatName().toLowerCase() : null;
        } catch (IOException e) {
            return null;
        }
    }

    static JsonElement json(String text) {
        return JsonParser.parseString(text);
    }
}
