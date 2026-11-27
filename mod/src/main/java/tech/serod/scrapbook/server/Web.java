package tech.serod.scrapbook.server;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The web gallery: static files shipped in the jar under {@code /scrapbook-web/} (outside
 * {@code assets/} and {@code data/}, so Minecraft's resource managers never look at them).
 * The title is written into the page server side (escaped), so no inline script is needed
 * and the CSP stays strict.
 */
final class Web {
    static final String ROOT = "/scrapbook-web/";
    private static final Map<String, String> ASSETS = Map.of(
            "app.js", "text/javascript; charset=utf-8",
            "style.css", "text/css; charset=utf-8",
            "favicon.svg", "image/svg+xml");

    private record Asset(byte[] bytes, String type, String etag) {
    }

    private final byte[] index;
    private final Map<String, Asset> assets;

    Web(String title) throws IOException {
        String html = new String(load("index.html"), StandardCharsets.UTF_8);
        this.index = html.replace("{{TITLE}}", escape(title)).getBytes(StandardCharsets.UTF_8);
        java.util.HashMap<String, Asset> a = new java.util.HashMap<>();
        for (Map.Entry<String, String> e : ASSETS.entrySet()) {
            byte[] b = load(e.getKey());
            a.put(e.getKey(), new Asset(b, e.getValue(), "\"" + Auth.sha256Hex(b).substring(0, 32) + "\""));
        }
        this.assets = Map.copyOf(a);
    }

    private static byte[] load(String name) throws IOException {
        try (InputStream in = Web.class.getResourceAsStream(ROOT + name)) {
            if (in == null) {
                throw new IOException("web file missing from the jar: " + ROOT + name);
            }
            return in.readAllBytes();
        }
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#x27;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    void index(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        Api.sendBytes(ex, 200, "text/html; charset=utf-8", index);
    }

    void asset(HttpExchange ex, String name) throws IOException, ApiError {
        Asset a = assets.get(name);
        if (a == null) {
            throw ApiError.notFound();
        }
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("ETag", a.etag());
        if (Api.etagMatches(ex.getRequestHeaders().getFirst("If-None-Match"), a.etag())) {
            Api.sendBytes(ex, 304, null, new byte[0]);
            return;
        }
        Api.sendBytes(ex, 200, a.type(), a.bytes());
    }
}
