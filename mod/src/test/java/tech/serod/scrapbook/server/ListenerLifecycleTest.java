package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ListenerLifecycleTest extends TestEnv {
    static final Map<String, Object> WORLD = Map.of("dimension", "minecraft:overworld", "x", 10.5, "y", 64, "z", -3,
            "yaw", 0, "pitch", 0, "biome", "minecraft:plains");

    record Event(String kind, ScreenshotInfo info, String thread) {
    }

    @Test
    void listenerEventsAndEnumeration() throws Exception {
        start();
        BlockingQueue<Event> events = new LinkedBlockingQueue<>();
        server.addListener(new ScreenshotListener() {
            @Override
            public void published(ScreenshotInfo s) {
                events.add(new Event("published", s, Thread.currentThread().getName()));
            }

            @Override
            public void unpublished(ScreenshotInfo s) {
                events.add(new Event("unpublished", s, Thread.currentThread().getName()));
            }

            @Override
            public void deleted(ScreenshotInfo s) {
                events.add(new Event("deleted", s, Thread.currentThread().getName()));
            }

            @Override
            public void captionChanged(ScreenshotInfo s) {
                events.add(new Event("captionChanged", s, Thread.currentThread().getName()));
            }
        });
        String token = login("Steve");
        String pub = upload(token, "public", true, "world", WORLD, "caption", "Hi").json().get("id").getAsString();
        Event e = events.poll(5, TimeUnit.SECONDS);
        assertEquals("published", e.kind());
        assertEquals(pub, e.info().id());
        assertEquals("Steve", e.info().ownerName());
        assertEquals(10.5, e.info().world().x());
        assertEquals("minecraft:plains", e.info().world().biome());
        assertTrue(e.thread().startsWith("Scrapbook-Events"), e.thread());

        String priv = upload(token, "world", WORLD).json().get("id").getAsString();
        upload(token, "public", true); // public without world
        assertEquals("published", events.poll(5, TimeUnit.SECONDS).kind());

        // Enumeration: public screenshots with a position only.
        List<ScreenshotInfo> all = server.publicScreenshotsWithWorld();
        assertEquals(List.of(pub), all.stream().map(ScreenshotInfo::id).toList());

        patchJson("/api/v1/screenshots/" + pub, Map.of("caption", "Hello"), bearer(token));
        e = events.poll(5, TimeUnit.SECONDS);
        assertEquals("captionChanged", e.kind());
        assertEquals("Hello", e.info().caption());
        patchJson("/api/v1/screenshots/" + priv, Map.of("caption", "nobody sees it"), bearer(token));
        patchJson("/api/v1/screenshots/" + pub, Map.of("public", false), bearer(token));
        assertEquals("unpublished", events.poll(5, TimeUnit.SECONDS).kind(), "no event for private captions");
        patchJson("/api/v1/screenshots/" + priv, Map.of("public", true), bearer(token));
        e = events.poll(5, TimeUnit.SECONDS);
        assertEquals("published", e.kind());
        assertEquals(priv, e.info().id());
        delete("/api/v1/screenshots/" + priv, bearer(token));
        e = events.poll(5, TimeUnit.SECONDS);
        assertEquals("deleted", e.kind());
        assertTrue(e.info().isPublic());
        assertNull(events.poll(300, TimeUnit.MILLISECONDS));
        assertTrue(server.publicScreenshotsWithWorld().isEmpty());
    }

    static List<String> serviceThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive).map(Thread::getName)
                .filter(n -> n.startsWith("Scrapbook-") || n.startsWith("HTTP-Dispatcher")).toList();
    }

    @Test
    void stopsCleanlyWithoutLingeringThreads() throws Exception {
        List<String> before = serviceThreads();
        start();
        String token = login("Steve");
        assertEquals(201, upload(token, "public", true).status());
        assertFalse(serviceThreads().isEmpty());
        long t0 = System.nanoTime();
        server.stop(Duration.ofSeconds(3));
        assertTrue(System.nanoTime() - t0 < 3_500_000_000L);
        assertFalse(server.isRunning());
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !serviceThreads().equals(before)) {
            Thread.sleep(50);
        }
        assertEquals(before, serviceThreads());
        server.stop(Duration.ofSeconds(1)); // idempotent
    }

    @Test
    void portInUseFailsCleanly() throws Exception {
        start();
        int port = server.port();
        ScrapbookServer second = new ScrapbookServer(defaults().dataDir(tmp.resolve("other")).port(port).build());
        try {
            second.start();
            throw new AssertionError("should not bind");
        } catch (java.io.IOException expected) {
            assertFalse(second.isRunning());
        }
    }
}
