package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * {@code tools/migrate_from_python_service.py} on a database with the Python service's
 * schema, then the Java service on the result. Skipped when {@code python3} is missing.
 */
class MigrationScriptTest extends TestEnv {
    static final Path SCRIPT = Path.of("..", "tools", "migrate_from_python_service.py").toAbsolutePath().normalize();

    /** Schema of the Python service (service/scrapbook/db.py) and a few rows. */
    static final String MAKE_DB = """
            import sqlite3, sys
            conn = sqlite3.connect(sys.argv[1])
            conn.executescript('''
            CREATE TABLE players (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, updated_at TEXT NOT NULL);
            CREATE TABLE tokens (token_hash TEXT PRIMARY KEY, player_uuid TEXT NOT NULL REFERENCES players(uuid),
                created_at TEXT NOT NULL, expires_at TEXT NOT NULL);
            CREATE TABLE challenges (server_id TEXT PRIMARY KEY, username TEXT NOT NULL, expires_at REAL NOT NULL);
            CREATE TABLE avatars (uuid TEXT PRIMARY KEY, fetched_at REAL, attempted_at REAL NOT NULL);
            CREATE TABLE screenshots (id TEXT PRIMARY KEY, owner_uuid TEXT NOT NULL REFERENCES players(uuid),
                public INTEGER NOT NULL DEFAULT 0, caption TEXT, taken_at TEXT NOT NULL, uploaded_at TEXT NOT NULL,
                width INTEGER NOT NULL, height INTEGER NOT NULL, size_bytes INTEGER NOT NULL, sha256 TEXT NOT NULL,
                world_json TEXT, UNIQUE (owner_uuid, sha256));
            ''')
            a, b = sys.argv[2], sys.argv[3]
            conn.execute("INSERT INTO players VALUES (?, 'Alice', '2026-11-01T10:00:00Z')", (a,))
            conn.execute("INSERT INTO players VALUES (?, 'Bob', '2026-11-02T10:00:00Z')", (b,))
            conn.execute("INSERT INTO tokens VALUES (?, ?, '2026-11-01T10:00:00Z', '2099-01-01T00:00:00Z')", (sys.argv[4], a))
            conn.execute("INSERT INTO tokens VALUES ('expiredhash', ?, '2020-01-01T00:00:00Z', '2020-02-01T00:00:00Z')", (a,))
            conn.execute("INSERT INTO avatars VALUES (?, NULL, 1795000000.5)", (a,))
            conn.execute("INSERT INTO screenshots VALUES ('aaaaaaaaaaaaaaaa', ?, 1, 'The first mech', '2026-11-26T20:15:03Z',"
                         " '2026-11-26T20:15:05Z', 320, 180, ?, ?, ?)",
                         (a, int(sys.argv[5]), sys.argv[6],
                          '{"dimension":"minecraft:overworld","x":-2662.5,"y":136.0,"z":2433.5,"yaw":12.5,"pitch":-4.0,"biome":"minecraft:cherry_grove"}'))
            conn.execute("INSERT INTO screenshots VALUES ('bbbbbbbbbbbbbbbb', ?, 0, NULL, '2026-11-20T10:00:00Z',"
                         " '2026-11-20T10:00:01Z', 320, 180, 1000, 'abc', NULL)", (a,))
            conn.commit()
            """;

    static boolean python() {
        try {
            Process p = new ProcessBuilder("python3", "--version").redirectErrorStream(true).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Runs a command; returns its exit status and output. */
    static Object[] runStatus(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return new Object[] {p.exitValue(), new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)};
    }

    static String run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    @Test
    void migratesThePythonDatabase() throws Exception {
        assumeTrue(python(), "python3 not available");
        Path data = tmp.resolve("data");
        Path media = data.resolve("media");
        byte[] png = makePng(320, 180);
        Files.createDirectories(media.resolve("aaaaaaaaaaaaaaaa"));
        Files.write(media.resolve("aaaaaaaaaaaaaaaa/original.png"), png);
        Files.write(media.resolve("aaaaaaaaaaaaaaaa/thumb.png"), png);
        Files.write(media.resolve("aaaaaaaaaaaaaaaa/thumb.webp"), new byte[] {1});
        Files.write(media.resolve("aaaaaaaaaaaaaaaa/view.webp"), new byte[] {1});
        Files.createDirectories(media.resolve("bbbbbbbbbbbbbbbb"));
        Files.write(media.resolve("bbbbbbbbbbbbbbbb/original.png"), makePng(320, 180));
        Path script = tmp.resolve("make_db.py");
        Files.writeString(script, MAKE_DB);
        String alice = playerUuid("Alice");
        String bob = playerUuid("Bob");
        String token = Auth.newToken();
        run(tmp, "python3", "-I", script.toString(), data.resolve("db.sqlite3").toString(), alice, bob,
                Auth.hashToken(token), Integer.toString(png.length), Auth.sha256Hex(png));
        byte[] db = Files.readAllBytes(data.resolve("db.sqlite3"));

        String out = run(tmp, "python3", "-I", SCRIPT.toString(), data.toString());
        assertTrue(out.contains("Migrated 2 players, 2 screenshots, 1 valid tokens"), out);
        assertArrayEquals(db, Files.readAllBytes(data.resolve("db.sqlite3")), "the old database is untouched");

        start();
        // The token survives: no new handshake needed.
        JsonObject me = get("/api/v1/me", bearer(token)).json();
        assertEquals("Alice", me.getAsJsonObject("player").get("name").getAsString());
        assertEquals(2, me.get("count").getAsInt());
        assertEquals(png.length + 1000, me.get("usedBytes").getAsLong());

        JsonObject s = get("/api/v1/screenshots/aaaaaaaaaaaaaaaa").json();
        assertEquals("The first mech", s.get("caption").getAsString());
        assertTrue(s.get("public").getAsBoolean());
        assertEquals("2026-11-26T20:15:03Z", s.get("takenAt").getAsString());
        assertEquals("2026-11-26T20:15:05Z", s.get("uploadedAt").getAsString());
        assertEquals("minecraft:cherry_grove", s.getAsJsonObject("world").get("biome").getAsString());
        assertEquals(-2662.5, s.getAsJsonObject("world").get("x").getAsDouble());
        assertEquals(404, get("/api/v1/screenshots/bbbbbbbbbbbbbbbb").status(), "private stays private");
        JsonArray players = get("/api/v1/players").json().getAsJsonArray("items");
        assertEquals(1, players.size());

        // Duplicate detection uses the migrated SHA-256.
        assertEquals(200, upload(token, png).status());

        // Known players stay allowed even when absent from usercache.json.
        server.stop(Duration.ofSeconds(3));
        Path cache = tmp.resolve("usercache.json");
        Files.writeString(cache, "[]");
        start(b -> b.usercache(cache));
        login("Bob", bob);

        // The JPEG variants are rebuilt and the WebP files go away.
        Path dir = media.resolve("aaaaaaaaaaaaaaaa");
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && Files.exists(dir.resolve("view.webp"))) {
            Thread.sleep(100);
        }
        try (var files = Files.list(dir)) {
            assertEquals(List.of("original.png", "thumb.jpg", "thumb.png", "view.jpg"),
                    files.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertEquals(200, get("/media/aaaaaaaaaaaaaaaa/view.jpg").status());
        assertFalse(Files.readString(data.resolve("store/tokens.json")).contains("expiredhash"));
    }

    @Test
    void forceRefusesToDropScreenshotsCreatedAfterTheMigration() throws Exception {
        assumeTrue(python(), "python3 not available");
        Path data = tmp.resolve("data");
        Files.createDirectories(data.resolve("media/aaaaaaaaaaaaaaaa"));
        byte[] png = makePng(320, 180);
        Files.write(data.resolve("media/aaaaaaaaaaaaaaaa/original.png"), png);
        Path script = tmp.resolve("make_db.py");
        Files.writeString(script, MAKE_DB);
        String alice = playerUuid("Alice");
        run(tmp, "python3", "-I", script.toString(), data.resolve("db.sqlite3").toString(), alice, playerUuid("Bob"),
                Auth.hashToken(Auth.newToken()), Integer.toString(png.length), Auth.sha256Hex(png));
        run(tmp, "python3", "-I", SCRIPT.toString(), data.toString());

        // The Java service runs for a while and a new screenshot arrives.
        start();
        String newId = upload(login("Alice", alice)).json().get("id").getAsString();
        server.stop(Duration.ofSeconds(3));
        Path format = data.resolve("store/format.json");

        Object[] r = runStatus(tmp, "python3", "-I", SCRIPT.toString(), data.toString(), "--force");
        assertEquals(2, r[0], (String) r[1]);
        assertTrue(((String) r[1]).contains(newId), (String) r[1]);
        assertTrue(Files.exists(data.resolve("store/screenshots/" + newId + ".json")), "nothing touched");
        assertTrue(Files.exists(format));

        // An interrupted re-run leaves no format.json: the service refuses to start on it.
        Path players = data.resolve("store/players.json");
        Files.delete(players);
        Files.createDirectories(players.resolve("blocker"));
        r = runStatus(tmp, "python3", "-I", SCRIPT.toString(), data.toString(), "--force", "--discard-new-screenshots");
        assertTrue((int) r[0] != 0, (String) r[1]);
        assertFalse(Files.exists(format), "format.json removed before anything else");
        Files.delete(players.resolve("blocker"));
        Files.delete(players);

        // Explicitly accepted: done, and the new record is gone.
        String out = run(tmp, "python3", "-I", SCRIPT.toString(), data.toString(), "--force", "--discard-new-screenshots");
        assertTrue(out.contains("Migrated 2 players, 2 screenshots"), out);
        assertTrue(Files.exists(format));
        assertFalse(Files.exists(data.resolve("store/screenshots/" + newId + ".json")));
    }
}
