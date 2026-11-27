package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PrivacyPermissionsTest extends TestEnv {
    static final List<String> VARIANTS = List.of("thumb.png", "thumb.jpg", "view.jpg", "original.png");

    @Test
    void privateInvisibleToOthers() throws Exception {
        start();
        String owner = login("Alice");
        String other = login("Bob");
        JsonObject s = upload(owner, "public", false).json();
        String id = s.get("id").getAsString();

        assertEquals(404, get("/api/v1/screenshots/" + id).status());
        assertEquals(404, get("/api/v1/screenshots/" + id, bearer(other)).status());
        assertEquals(200, get("/api/v1/screenshots/" + id, bearer(owner)).status());
        assertEquals(0, get("/api/v1/screenshots").json().getAsJsonArray("items").size());
        assertEquals(0, get("/api/v1/screenshots", bearer(other)).json().getAsJsonArray("items").size());
        String ownerUuid = s.getAsJsonObject("owner").get("uuid").getAsString();
        assertEquals(0, get(path("/api/v1/screenshots", params("owner", ownerUuid))).json().getAsJsonArray("items").size());
        assertEquals(0, get(path("/api/v1/screenshots", params("scope", "mine")), bearer(other)).json()
                .getAsJsonArray("items").size());
        assertEquals(0, get("/api/v1/players").json().getAsJsonArray("items").size());

        for (String v : VARIANTS) {
            for (String[] headers : List.of(new String[0], bearer(other), bearer("made-up-but-well-formed-token"))) {
                Resp r = get("/media/" + id + "/" + v, headers);
                assertEquals(404, r.status(), v);
                assertEquals("not_found", r.errorCode());
                assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"));
            }
            Resp r = get("/media/" + id + "/" + v, bearer(owner));
            assertEquals(200, r.status());
            assertEquals("private, no-store", r.header("Cache-Control"));
            // Private media must never be embeddable by other sites.
            assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"), v);
        }
    }

    @Test
    void publicMedia() throws Exception {
        start();
        String owner = login("Alice");
        byte[] png = makePng(100, 50);
        String id = upload(owner, png, params("public", true)).json().get("id").getAsString();
        Map<String, String> types = Map.of("thumb.png", "image/png", "thumb.jpg", "image/jpeg", "view.jpg", "image/jpeg",
                "original.png", "image/png");
        for (Map.Entry<String, String> e : types.entrySet()) {
            Resp r = get("/media/" + id + "/" + e.getKey());
            assertEquals(200, r.status());
            assertEquals(e.getValue(), r.header("Content-Type"));
            assertEquals("public, max-age=300", r.header("Cache-Control"));
            assertNotNull(r.header("ETag"));
            assertEquals("nosniff", r.header("X-Content-Type-Options"));
            // Public media may be embedded by other origins (map pages show the thumbnails).
            assertEquals("cross-origin", r.header("Cross-Origin-Resource-Policy"), e.getKey());
            Resp again = get("/media/" + id + "/" + e.getKey(), "If-None-Match", r.header("ETag"));
            assertEquals(304, again.status());
            assertEquals("cross-origin", again.header("Cross-Origin-Resource-Policy"));
        }
        // Everything else stays same-origin: the API, the page and the errors.
        assertEquals("same-origin", get("/api/v1/health").header("Cross-Origin-Resource-Policy"));
        assertEquals("same-origin", get("/api/v1/screenshots/" + id).header("Cross-Origin-Resource-Policy"));
        assertEquals("same-origin", get("/").header("Cross-Origin-Resource-Policy"));
        assertEquals("same-origin", get("/media/" + id + "/nope.png").header("Cross-Origin-Resource-Policy"));
        assertArrayEquals(png, get("/media/" + id + "/original.png").body());
        assertEquals("inline; filename=\"" + id + ".png\"", get("/media/" + id + "/original.png").header("Content-Disposition"));
    }

    @Test
    void mediaBadPaths() throws Exception {
        start();
        String owner = login("Alice");
        String id = upload(owner, "public", true).json().get("id").getAsString();
        for (String p : List.of("/media/" + id + "/secret.txt", "/media/" + id + "/..%2f..%2fstore%2ftokens.json",
                "/media/..%2fstore/original.png", "/media/" + id.toUpperCase() + "/original.png", "/media/abc/original.png",
                "/media/" + id + "/thumb.webp", "/media/avatars/x.png")) {
            assertEquals(404, get(p).status(), p);
        }
    }

    @Test
    void patchPermissions() throws Exception {
        start();
        String owner = login("Alice");
        String other = login("Bob");
        String id = upload(owner, "public", false).json().get("id").getAsString();
        String p = "/api/v1/screenshots/" + id;

        assertEquals(401, patchJson(p, Map.of("public", true)).status());
        assertEquals(404, patchJson(p, Map.of("public", true), bearer(other)).status(), "private: does not exist for others");

        Resp r = patchJson(p, Map.of("public", true, "caption", "The first mech"), bearer(owner));
        assertEquals(200, r.status());
        assertTrue(r.json().get("public").getAsBoolean());
        assertEquals("The first mech", r.json().get("caption").getAsString());
        assertEquals(200, get(p).status());
        assertEquals(200, get("/media/" + id + "/thumb.jpg").status());

        r = patchJson(p, Map.of("caption", "mine!"), bearer(other));
        assertEquals(403, r.status());
        assertEquals("forbidden", r.errorCode());

        Map<String, Object> nullCaption = new HashMap<>();
        nullCaption.put("caption", null);
        r = patchJson(p, GSON.newBuilder().serializeNulls().create().toJson(nullCaption), bearer(owner));
        assertTrue(r.json().get("caption").isJsonNull());
        assertTrue(r.json().get("public").getAsBoolean());
        r = patchJson(p, Map.of(), bearer(owner));
        assertEquals(200, r.status());
        assertTrue(r.json().get("public").getAsBoolean());

        assertEquals(400, patchJson(p, Map.of("caption", "x".repeat(201)), bearer(owner)).status());
        assertEquals(400, patchJson(p, "{\"public\": null}", bearer(owner)).status());
        assertEquals(400, patchJson(p, Map.of("public", "no"), bearer(owner)).status());
        assertEquals(400, patchJson(p, "[]", bearer(owner)).status());

        patchJson(p, Map.of("public", false), bearer(owner));
        assertEquals(404, get(p).status());
        assertEquals(404, get("/media/" + id + "/thumb.jpg").status());
        assertEquals(404, patchJson("/api/v1/screenshots/missing000000", Map.of(), bearer(owner)).status());
    }

    @Test
    void deleteByOwnerRemovesFiles() throws Exception {
        start();
        String owner = login("Alice");
        String id = upload(owner, "public", true).json().get("id").getAsString();
        Path folder = config.mediaDir().resolve(id);
        try (var files = Files.list(folder)) {
            assertEquals(4, files.count());
        }
        assertEquals(204, delete("/api/v1/screenshots/" + id, bearer(owner)).status());
        assertFalse(Files.exists(folder));
        assertFalse(Files.exists(config.storeDir().resolve("screenshots").resolve(id + ".json")));
        assertEquals(404, get("/api/v1/screenshots/" + id, bearer(owner)).status());
        assertEquals(404, get("/media/" + id + "/original.png").status());
        assertEquals(0, get("/api/v1/me", bearer(owner)).json().get("usedBytes").getAsLong());
        assertEquals(404, delete("/api/v1/screenshots/" + id, bearer(owner)).status());
    }

    @Test
    void deleteByOtherAndAdmin() throws Exception {
        start(b -> b.adminUuids(Set.of(playerUuid("Admin"))));
        String owner = login("Alice");
        String other = login("Bob");
        String admin = login("Admin");
        String pub = upload(owner, "public", true).json().get("id").getAsString();
        String priv = upload(owner, "public", false).json().get("id").getAsString();

        assertEquals(401, delete("/api/v1/screenshots/" + pub).status());
        assertEquals(403, delete("/api/v1/screenshots/" + pub, bearer(other)).status());
        assertEquals(404, delete("/api/v1/screenshots/" + priv, bearer(other)).status());
        assertEquals(200, get("/api/v1/screenshots/" + pub).status());

        assertEquals(403, patchJson("/api/v1/screenshots/" + pub, Map.of("caption", "x"), bearer(admin)).status());
        assertEquals(204, delete("/api/v1/screenshots/" + pub, bearer(admin)).status());
        assertEquals(204, delete("/api/v1/screenshots/" + priv, bearer(admin)).status());
        assertFalse(Files.exists(config.mediaDir().resolve(pub)));
        assertFalse(Files.exists(config.mediaDir().resolve(priv)));
        assertEquals(0, get("/api/v1/me", bearer(owner)).json().get("count").getAsInt());
    }
}
