package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ListTest extends TestEnv {
    String alice;
    String bob;
    List<JsonObject> created = new ArrayList<>();

    void seed() {
        alice = login("Alice");
        bob = login("Bob");
        Object[][] specs = {
            {alice, "2026-11-20T10:00:00Z", true},
            {alice, "2026-11-21T10:00:00Z", false},
            {alice, "2026-11-22T10:00:00Z", true},
            {alice, "2026-11-22T10:00:00Z", true},
            {alice, "2026-11-23T10:00:00Z", false},
            {bob, "2026-11-24T10:00:00Z", true},
            {bob, "2026-11-25T10:00:00Z", false},
        };
        for (Object[] s : specs) {
            Resp r = upload((String) s[0], "takenAt", s[1], "public", s[2]);
            assertEquals(201, r.status(), r.text());
            created.add(r.json());
        }
    }

    record Collected(List<JsonObject> items, int pages) {
    }

    Collected collect(Map<String, Object> params, String... headers) {
        List<JsonObject> items = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        while (true) {
            Map<String, Object> q = new LinkedHashMap<>(params);
            if (cursor != null) {
                q.put("cursor", cursor);
            }
            Resp r = get(path("/api/v1/screenshots", q), headers);
            assertEquals(200, r.status(), r.text());
            JsonArray page = r.json().getAsJsonArray("items");
            assertTrue(page.size() <= (int) q.getOrDefault("limit", 40));
            for (JsonElement e : page) {
                items.add(e.getAsJsonObject());
            }
            pages++;
            JsonElement next = r.json().get("nextCursor");
            if (next.isJsonNull()) {
                return new Collected(items, pages);
            }
            cursor = next.getAsString();
        }
    }

    static List<String> ids(List<JsonObject> items) {
        return items.stream().map(o -> o.get("id").getAsString()).toList();
    }

    static List<String> expectedOrder(List<JsonObject> items) {
        Comparator<JsonObject> c = Comparator.comparing((JsonObject o) -> o.get("takenAt").getAsString())
                .thenComparing(o -> o.get("id").getAsString());
        return ids(items.stream().sorted(c.reversed()).toList());
    }

    @Test
    void publicScopePaginated() throws Exception {
        start();
        seed();
        Collected c = collect(params("limit", 2));
        List<JsonObject> pub = created.stream().filter(o -> o.get("public").getAsBoolean()).toList();
        assertEquals(expectedOrder(pub), ids(c.items()));
        assertEquals(2, c.pages());
        assertTrue(c.items().stream().allMatch(o -> o.get("public").getAsBoolean()));
        JsonObject all = get("/api/v1/screenshots").json();
        assertEquals(4, all.getAsJsonArray("items").size());
        assertTrue(all.get("nextCursor").isJsonNull());
    }

    @Test
    void publicScopeOwnerFilter() throws Exception {
        start();
        seed();
        String bobUuid = created.get(6).getAsJsonObject("owner").get("uuid").getAsString();
        assertEquals(List.of(created.get(5).get("id").getAsString()), ids(collect(params("owner", bobUuid, "limit", 1)).items()));
        assertEquals(List.of(created.get(5).get("id").getAsString()),
                ids(collect(params("owner", bobUuid.replace("-", "").toUpperCase())).items()), "undashed form");
        assertEquals(400, get(path("/api/v1/screenshots", params("owner", "not-a-uuid"))).status());
    }

    @Test
    void mineScope() throws Exception {
        start();
        seed();
        Collected c = collect(params("scope", "mine", "limit", 2), bearer(alice));
        assertEquals(expectedOrder(created.subList(0, 5)), ids(c.items()));
        assertEquals(3, c.pages());
        assertTrue(c.items().stream().anyMatch(o -> !o.get("public").getAsBoolean()));
        assertEquals(401, get(path("/api/v1/screenshots", params("scope", "mine"))).status());
        String aliceUuid = created.get(0).getAsJsonObject("owner").get("uuid").getAsString();
        assertEquals(400, get(path("/api/v1/screenshots", params("scope", "mine", "owner", aliceUuid)), bearer(alice)).status());
    }

    @Test
    void badParams() throws Exception {
        start();
        assertEquals(400, get(path("/api/v1/screenshots", params("limit", 0))).status());
        assertEquals(400, get(path("/api/v1/screenshots", params("limit", 101))).status());
        assertEquals(400, get(path("/api/v1/screenshots", params("limit", "abc"))).status());
        assertEquals(400, get(path("/api/v1/screenshots", params("scope", "everyone"))).status());
        Resp r = get(path("/api/v1/screenshots", params("cursor", "rotto!!")));
        assertEquals(400, r.status());
        assertEquals("bad_request", r.errorCode());
        assertEquals(400, get(path("/api/v1/screenshots", params("cursor", Validation.encodeCursor("x", "y")))).status());
    }

    @Test
    void players() throws Exception {
        start();
        seed();
        JsonArray items = get("/api/v1/players").json().getAsJsonArray("items");
        assertEquals(2, items.size());
        assertEquals("Alice", items.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(3, items.get(0).getAsJsonObject().get("publicCount").getAsInt());
        assertEquals("Bob", items.get(1).getAsJsonObject().get("name").getAsString());
        assertEquals(1, items.get(1).getAsJsonObject().get("publicCount").getAsInt());
        String carol = login("Carol");
        upload(carol, "public", false);
        assertEquals(2, get("/api/v1/players").json().getAsJsonArray("items").size());
    }

    @Test
    void storeSurvivesRestart() throws Exception {
        start();
        seed();
        String before = get(path("/api/v1/screenshots", params("scope", "mine")), bearer(alice)).text();
        String players = get("/api/v1/players").text();
        server.stop(Duration.ofSeconds(3));
        start();
        assertEquals(before, get(path("/api/v1/screenshots", params("scope", "mine")), bearer(alice)).text());
        assertEquals(players, get("/api/v1/players").text());
    }
}
