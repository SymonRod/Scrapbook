package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuthTest extends TestEnv {

    @Test
    void challengeFormat() throws Exception {
        start();
        Resp r = postJson("/api/v1/auth/challenge", Map.of("username", "Steve"));
        assertEquals(200, r.status());
        String id = r.json().get("serverId").getAsString();
        assertTrue(id.matches("[0-9a-f]{40}"));
        assertEquals(60, r.json().get("expiresIn").getAsInt());
        assertNotEquals(id, challenge("Steve"));
    }

    @Test
    void fullHandshake() throws Exception {
        start();
        String pid = playerUuid("Steve");
        String serverId = challenge("Steve");
        session.join("Steve", serverId, pid);
        Resp r = verify("Steve", serverId);
        assertEquals(200, r.status(), r.text());
        JsonObject body = r.json();
        assertEquals(pid, body.getAsJsonObject("player").get("uuid").getAsString());
        assertEquals("Steve", body.getAsJsonObject("player").get("name").getAsString());
        assertTrue(body.get("expiresAt").getAsString().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"));
        FakeSessionServer.Request req = session.requests.get(session.requests.size() - 1);
        assertEquals("/session/minecraft/hasJoined", req.path());
        assertEquals(Map.of("username", "Steve", "serverId", sha1Hex("scrapbook:" + serverId)), req.query());

        Resp me = get("/api/v1/me", bearer(body.get("token").getAsString()));
        assertEquals(200, me.status());
        JsonObject m = me.json();
        assertEquals(pid, m.getAsJsonObject("player").get("uuid").getAsString());
        assertEquals(0, m.get("count").getAsInt());
        assertEquals(0, m.get("usedBytes").getAsLong());
        assertEquals(config.quotaBytes(), m.get("quotaBytes").getAsLong());
        assertEquals(config.maxUploadBytes(), m.get("maxUploadBytes").getAsLong());
    }

    @Test
    void tokenStoredOnlyAsHash() throws Exception {
        start();
        String token = login("Steve");
        String tokens = Files.readString(config.storeDir().resolve("tokens.json"));
        assertFalse(tokens.contains(token));
        assertTrue(tokens.contains(Auth.hashToken(token)));
        for (Path p : Files.walk(config.dataDir()).filter(Files::isRegularFile).toList()) {
            assertFalse(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1).contains(token), p.toString());
        }
    }

    @Test
    void mojangRejectsWith204() throws Exception {
        start();
        Resp r = verify("Steve", challenge("Steve"));
        assertEquals(401, r.status());
        assertEquals("unauthorized", r.errorCode());
    }

    @Test
    void serverIdSingleUse() throws Exception {
        start();
        String serverId = challenge("Steve");
        session.join("Steve", serverId, playerUuid("Steve"));
        assertEquals(200, verify("Steve", serverId).status());
        assertEquals(401, verify("Steve", serverId).status());
    }

    @Test
    void serverIdConsumedEvenOnFailure() throws Exception {
        start();
        String serverId = challenge("Steve");
        assertEquals(401, verify("Steve", serverId).status());
        session.join("Steve", serverId, playerUuid("Steve"));
        assertEquals(401, verify("Steve", serverId).status());
    }

    @Test
    void serverIdExpired() throws Exception {
        start(b -> b.challengeTtl(Duration.ofSeconds(1)));
        String serverId = challenge("Steve");
        session.join("Steve", serverId, playerUuid("Steve"));
        Thread.sleep(1200);
        assertEquals(401, verify("Steve", serverId).status());
        assertTrue(session.requests.isEmpty(), "expired: Mojang is not even called");
    }

    @Test
    void serverIdBoundToUsername() throws Exception {
        start();
        String serverId = challenge("Steve");
        session.join("Mallory", serverId, playerUuid("Mallory"));
        assertEquals(401, verify("Mallory", serverId).status());
    }

    @Test
    void unknownServerId() throws Exception {
        start();
        assertEquals(401, verify("Steve", "a".repeat(40)).status());
    }

    @Test
    void badInputs() throws Exception {
        start();
        assertEquals(400, postJson("/api/v1/auth/challenge", Map.of("username", "../etc")).status());
        assertEquals(400, postJson("/api/v1/auth/challenge", Map.of("username", "x".repeat(17))).status());
        assertEquals(400, postJson("/api/v1/auth/challenge", Map.of()).status());
        assertEquals(400, postJson("/api/v1/auth/challenge", "not json").status());
        assertEquals(400, postJson("/api/v1/auth/challenge", Map.of("username", 5)).status());
        Resp r = verify("Steve", "XYZ");
        assertEquals(400, r.status());
        assertEquals("bad_request", r.errorCode());
    }

    @Test
    void sessionServerDown() throws Exception {
        start();
        session.failWith = 500;
        Resp r = verify("Steve", challenge("Steve"));
        assertEquals(502, r.status());
        assertEquals("session_unavailable", r.errorCode());
    }

    @Test
    void sessionServerUnreachable() throws Exception {
        start(b -> b.sessionUrl("http://127.0.0.1:1").sessionTimeout(Duration.ofSeconds(2)));
        Resp r = verify("Steve", challenge("Steve"));
        assertEquals(502, r.status());
    }

    static void writeUsercache(Path p, List<Map<String, String>> entries) throws Exception {
        Files.writeString(p, GSON.toJson(entries));
        // Make sure the change is seen even on coarse timestamps.
        Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis() + (long) (Math.random() * 1e7)));
    }

    @Test
    void playerNotInUsercache() throws Exception {
        Path cache = tmp.resolve("usercache.json");
        writeUsercache(cache, List.of(Map.of("name", "Steve", "uuid", playerUuid("Steve"), "expiresOn", "2027-01-01 10:00:00 +0100")));
        start(b -> b.usercache(cache));
        login("Steve");

        String serverId = challenge("Stranger");
        session.join("Stranger", serverId, playerUuid("Stranger"));
        Resp r = verify("Stranger", serverId);
        assertEquals(403, r.status());
        assertEquals("player_not_allowed", r.errorCode());

        // The Minecraft server updates usercache.json: the file is re-read.
        writeUsercache(cache, List.of(
                Map.of("name", "Steve", "uuid", playerUuid("Steve"), "expiresOn", "x"),
                Map.of("name", "Stranger", "uuid", playerUuid("Stranger").replace("-", "").toUpperCase(), "expiresOn", "x")));
        login("Stranger");
    }

    @Test
    void usercacheMissingDeniesEveryone() throws Exception {
        start(b -> b.usercache(tmp.resolve("missing.json")));
        String serverId = challenge("Steve");
        session.join("Steve", serverId, playerUuid("Steve"));
        assertEquals(403, verify("Steve", serverId).status());
    }

    @Test
    void knownPlayerStaysAllowedAfterLeavingUsercache() throws Exception {
        Path cache = tmp.resolve("usercache.json");
        writeUsercache(cache, List.of(Map.of("name", "Steve", "uuid", playerUuid("Steve"), "expiresOn", "x")));
        start(b -> b.usercache(cache));
        login("Steve");
        writeUsercache(cache, List.of(Map.of("name", "Alex", "uuid", playerUuid("Alex"), "expiresOn", "x")));
        login("Steve"); // dropped out of the cache, but known
        login("Alex");
        String serverId = challenge("Stranger");
        session.join("Stranger", serverId, playerUuid("Stranger"));
        assertEquals(403, verify("Stranger", serverId).status());
    }

    @Test
    void insecureMode() throws Exception {
        start(b -> b.authInsecure(true));
        String serverId = challenge("Dev");
        Resp r = verify("Dev", serverId);
        assertEquals(200, r.status(), r.text());
        assertEquals(Auth.offlineUuid("Dev"), r.json().getAsJsonObject("player").get("uuid").getAsString());
        assertTrue(session.requests.isEmpty(), "Mojang not called");
        assertEquals(401, verify("Dev", serverId).status(), "the serverId is still valid only once");
    }

    @Test
    void offlineUuidMatchesJava() {
        assertEquals("b50ad385-829d-3141-a216-7e7d7539ba7f", Auth.offlineUuid("Notch"));
    }

    @Test
    void invalidOrExpiredToken() throws Exception {
        start();
        assertEquals(401, get("/api/v1/me").status());
        assertEquals(401, get("/api/v1/me", bearer("x".repeat(43))).status());
        assertEquals(401, get("/api/v1/me", "Authorization", "Basic abc").status());
        String token = login("Steve");
        assertEquals(200, get("/api/v1/me", bearer(token)).status());
        server.store().expireAllTokens();
        Resp r = get("/api/v1/me", bearer(token));
        assertEquals(401, r.status());
        assertEquals("unauthorized", r.errorCode());
    }

    @Test
    void nameUpdatedOnLogin() throws Exception {
        start();
        String pid = playerUuid("OldName");
        login("OldName", pid);
        String token = login("NewName", pid);
        assertEquals("NewName", get("/api/v1/me", bearer(token)).json().getAsJsonObject("player").get("name").getAsString());
    }

    @Test
    void health() throws Exception {
        start();
        Resp r = get("/api/v1/health");
        assertEquals(200, r.status());
        assertEquals("ok", r.json().get("status").getAsString());
    }

    @Test
    void tokensSurviveRestart() throws Exception {
        start();
        String token = login("Steve");
        server.stop(Duration.ofSeconds(3));
        start();
        assertEquals(200, get("/api/v1/me", bearer(token)).status());
    }
}
