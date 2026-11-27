package tech.serod.scrapbook.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mimics sessionserver.mojang.com: hasJoined answers 200 only for the (name, serverId)
 * pairs registered with {@link #join}, otherwise 204. Also serves profiles and skins.
 */
final class FakeSessionServer implements AutoCloseable {
    record Request(String path, Map<String, String> query) {
    }

    final List<Request> requests = new CopyOnWriteArrayList<>();
    final Map<String, String[]> joined = new ConcurrentHashMap<>();
    /** uuid32 -> skin URL; a key with an empty string means "profile without a custom skin". */
    final Map<String, String> profiles = new ConcurrentHashMap<>();
    final Map<String, byte[]> files = new ConcurrentHashMap<>();
    volatile int failWith;
    volatile long delayMillis;
    volatile boolean sendLength = true;

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fake-session");
        t.setDaemon(true);
        return t;
    });

    FakeSessionServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(pool);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    int port() {
        return server.getAddress().getPort();
    }

    /** What the mod does: joinServer with the joinHash derived from serverId (written out from CONTRACT.md). */
    void join(String name, String serverId, String uuid) {
        joinRaw(name, TestEnv.sha1Hex("scrapbook:" + serverId), uuid);
    }

    void joinRaw(String name, String value, String uuid) {
        joined.put(name + "\n" + value, new String[] {uuid.replace("-", ""), name});
    }

    String setSkin(String uuid, byte[] png) {
        String uuid32 = uuid.replace("-", "");
        String path = "/textures/" + uuid32;
        files.put(path, png);
        profiles.put(uuid32, url() + path);
        return path;
    }

    long count(String prefix) {
        return requests.stream().filter(r -> r.path().startsWith(prefix)).count();
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = new HashMap<>();
            String raw = ex.getRequestURI().getRawQuery();
            if (raw != null) {
                for (String p : raw.split("&")) {
                    int eq = p.indexOf('=');
                    if (eq > 0) {
                        q.put(URLDecoder.decode(p.substring(0, eq), StandardCharsets.UTF_8),
                                URLDecoder.decode(p.substring(eq + 1), StandardCharsets.UTF_8));
                    }
                }
            }
            requests.add(new Request(path, q));
            if (failWith != 0) {
                ex.sendResponseHeaders(failWith, -1);
                return;
            }
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (path.startsWith("/session/minecraft/profile/")) {
                profile(ex, path.substring(path.lastIndexOf('/') + 1));
                return;
            }
            if (files.containsKey(path)) {
                send(ex, 200, files.get(path), "image/png");
                return;
            }
            String[] who = joined.get(q.getOrDefault("username", "") + "\n" + q.getOrDefault("serverId", ""));
            if (path.equals("/session/minecraft/hasJoined") && who != null) {
                JsonObject o = new JsonObject();
                o.addProperty("id", who[0]);
                o.addProperty("name", who[1]);
                o.add("properties", new JsonArray());
                send(ex, 200, o.toString().getBytes(StandardCharsets.UTF_8), "application/json");
            } else {
                ex.sendResponseHeaders(204, -1);
            }
        }
    }

    private void profile(HttpExchange ex, String uuid32) throws IOException {
        if (!profiles.containsKey(uuid32)) {
            ex.sendResponseHeaders(204, -1);
            return;
        }
        String skinUrl = profiles.get(uuid32);
        JsonObject textures = new JsonObject();
        textures.addProperty("timestamp", 0);
        textures.addProperty("profileId", uuid32);
        textures.addProperty("profileName", "x");
        JsonObject t = new JsonObject();
        if (!skinUrl.isEmpty()) {
            JsonObject skin = new JsonObject();
            skin.addProperty("url", skinUrl);
            t.add("SKIN", skin);
        }
        textures.add("textures", t);
        JsonObject prop = new JsonObject();
        prop.addProperty("name", "textures");
        prop.addProperty("value", Base64.getEncoder().encodeToString(textures.toString().getBytes(StandardCharsets.UTF_8)));
        JsonArray props = new JsonArray();
        props.add(prop);
        JsonObject body = new JsonObject();
        body.addProperty("id", uuid32);
        body.addProperty("name", "x");
        body.add("properties", props);
        send(ex, 200, body.toString().getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private void send(HttpExchange ex, int status, byte[] body, String type) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        // Without a length the JDK server sends it chunked: no Content-Length either way.
        ex.sendResponseHeaders(status, sendLength ? body.length : 0);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }
}
