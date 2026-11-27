package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.junit.jupiter.api.Test;

/** Failure paths: image thread errors, abandoned jobs, lock-free snapshots, drain bounds. */
class RobustnessTest extends TestEnv {
    static final Map<String, Object> WORLD = Map.of("dimension", "minecraft:overworld", "x", 1, "y", 2, "z", 3);

    /** A screenshot migrated from the Python service: WebP variants only. */
    private String migrated(String token) throws Exception {
        String id = upload(token, makePng(800, 450), params("public", true)).json().get("id").getAsString();
        Path dir = config.mediaDir().resolve(id);
        for (String v : Variants.DERIVED) {
            Files.delete(dir.resolve(v));
        }
        Files.write(dir.resolve("view.webp"), new byte[] {1, 2, 3});
        return id;
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(50);
        }
    }

    // ------------------------------------------------------------------ errors on the image thread

    @Test
    void errorWhileBuildingVariantsWedgesNothing() throws Exception {
        start();
        String token = login("Steve");
        String bad = migrated(token);
        String good = migrated(token);
        server.stop(Duration.ofSeconds(3));
        AtomicInteger badCalls = new AtomicInteger();
        start(b -> {
        }, s -> s.variantMaker((png, dir, limits) -> {
            if (png.toString().contains(bad)) {
                badCalls.incrementAndGet();
                throw new OutOfMemoryError("test");
            }
            return Images.makeVariants(png, dir, limits);
        }));
        // The startup job survives the Error and goes on with the next screenshot.
        Path goodView = config.mediaDir().resolve(good).resolve("view.jpg");
        waitFor(() -> Files.exists(goodView) && badCalls.get() > 0, "the startup job");
        // The bad one answers at once, and is not retried on every request.
        for (int i = 0; i < 3; i++) {
            long t = System.currentTimeMillis();
            assertEquals(404, get("/media/" + bad + "/view.jpg").status());
            assertTrue(System.currentTimeMillis() - t < 2000);
        }
        assertEquals(1, badCalls.get());
        assertEquals(200, get("/media/" + bad + "/original.png").status());
        // The image thread still works.
        assertEquals(201, upload(token).status());
    }

    @Test
    void errorOnDemandAnswersQuickly() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(b -> {
        }, s -> s.variantMaker((png, dir, limits) -> {
            calls.incrementAndGet();
            throw new StackOverflowError("test");
        }));
        String token = login("Steve");
        // Uploads do not use the maker: the variants are made directly.
        String id = migrated(token);
        long t = System.currentTimeMillis();
        assertEquals(404, get("/media/" + id + "/thumb.jpg").status());
        assertEquals(404, get("/media/" + id + "/view.jpg").status());
        assertTrue(System.currentTimeMillis() - t < 4000);
        assertEquals(1, calls.get());
    }

    // ------------------------------------------------------------------ abandoned image jobs

    @Test
    void abandonedImageJobsCleanUp() throws Exception {
        ThreadPoolExecutor pool = Threads.pool("Test-Images", 1, 8, Thread.NORM_PRIORITY,
                new ThreadPoolExecutor.AbortPolicy());
        try {
            Variants variants = new Variants(null, null, null, pool);
            Path out = Files.createTempFile(tmp, "view-", ".jpg");
            CountDownLatch go = new CountDownLatch(1);
            assertThrows(TimeoutException.class, () -> variants.run(() -> {
                go.await();
                return new Images.Variants(1, 1, out, null, null);
            }, 100, Images.Variants::deleteQuietly));
            // Queued behind it and given up before it started: never runs.
            AtomicBoolean ran = new AtomicBoolean();
            assertThrows(TimeoutException.class, () -> variants.run(() -> {
                ran.set(true);
                return null;
            }, 50, x -> {
            }));
            assertTrue(Files.exists(out));
            go.countDown();
            waitFor(() -> !Files.exists(out), "the temporary file to be deleted");
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertFalse(ran.get());
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ lock-free snapshot

    @Test
    void publicScreenshotsWithWorldNeverWaitsForTheStoreLock() throws Exception {
        start();
        String token = login("Steve");
        String id = upload(token, "public", true, "world", WORLD).json().get("id").getAsString();
        upload(token, "public", false, "world", WORLD);
        upload(token, "public", true);
        List<ScreenshotInfo> list = server.publicScreenshotsWithWorld();
        assertEquals(1, list.size());
        assertEquals(id, list.get(0).id());
        assertEquals("Steve", list.get(0).ownerName());

        // A writer holds the lock (as during a slow fsync): the snapshot is still served.
        var field = Store.class.getDeclaredField("lock");
        field.setAccessible(true);
        ReentrantReadWriteLock lock = (ReentrantReadWriteLock) field.get(server.store());
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            lock.writeLock().lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException ignored) {
                // end
            } finally {
                lock.writeLock().unlock();
            }
        });
        writer.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            List<ScreenshotInfo> during = CompletableFuture.supplyAsync(server::publicScreenshotsWithWorld)
                    .get(2, TimeUnit.SECONDS);
            assertEquals(list, during);
        } finally {
            release.countDown();
            writer.join();
        }

        // Kept up to date: unpublished, renamed owner, deleted.
        assertEquals(200, patchJson("/api/v1/screenshots/" + id, Map.of("public", false), bearer(token)).status());
        assertEquals(List.of(), server.publicScreenshotsWithWorld());
        assertEquals(200, patchJson("/api/v1/screenshots/" + id, Map.of("public", true), bearer(token)).status());
        login("Steve2", playerUuid("Steve"));
        assertEquals("Steve2", server.publicScreenshotsWithWorld().get(0).ownerName());
        assertEquals(204, delete("/api/v1/screenshots/" + id, bearer(token)).status());
        assertEquals(List.of(), server.publicScreenshotsWithWorld());
        assertTrue(server.publicScreenshotsWithWorld() instanceof List<?> l && isImmutable(l));
    }

    private static boolean isImmutable(List<?> l) {
        try {
            l.clear();
            return false;
        } catch (UnsupportedOperationException e) {
            return true;
        }
    }

    // ------------------------------------------------------------------ drain before 413

    /** Sends only the headers of a request declaring a large body; returns the status line if one comes within 2 s. */
    private String statusWithoutBody(String head) throws Exception {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(2000);
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            StringBuilder line = new StringBuilder();
            int c;
            try {
                while ((c = in.read()) >= 0 && c != '\r') {
                    line.append((char) c);
                }
            } catch (java.net.SocketTimeoutException e) {
                return null; // still reading our (missing) body
            }
            return line.toString();
        }
    }

    @Test
    void anonymousOversizedJsonBodyIsNotDrained() throws Exception {
        start();
        String token = login("Steve");
        String head = "POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n"
                + "Content-Length: 1000000\r\n";
        // Anonymous: answered at once, nothing read.
        assertTrue(String.valueOf(statusWithoutBody(head + "\r\n")).startsWith("HTTP/1.1 413"));
        // With a valid token the service is willing to read up to 4 MB so the client sees the
        // 413: here it waits for a body that never comes.
        assertEquals(null, statusWithoutBody(head + "Authorization: Bearer " + token + "\r\n\r\n"));
        // An invalid token counts as anonymous.
        assertTrue(String.valueOf(statusWithoutBody(head + "Authorization: Bearer " + "x".repeat(43) + "\r\n\r\n"))
                .startsWith("HTTP/1.1 413"));
    }
}
