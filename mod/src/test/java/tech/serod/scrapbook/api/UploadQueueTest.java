package tech.serod.scrapbook.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.serod.scrapbook.api.model.UploadResult;

class UploadQueueTest {
    @TempDir
    Path tmp;
    FakeService server;
    ScrapbookApi api;
    final List<UploadQueue> queues = new ArrayList<>();

    /** Records outcomes for the assertions. */
    static final class Recorder implements UploadQueue.Listener {
        final List<UploadResult> uploaded = new CopyOnWriteArrayList<>();
        final List<ApiException> retries = new CopyOnWriteArrayList<>();
        final List<ApiException> dropped = new CopyOnWriteArrayList<>();
        final List<Instant> rateLimited = new CopyOnWriteArrayList<>();
        volatile CountDownLatch done = new CountDownLatch(1);
        volatile Runnable afterOutcome = () -> {
        };
        volatile int expected = 1;

        @Override
        public void onUploaded(UploadQueue.Entry entry, UploadResult result) {
            uploaded.add(result);
            afterOutcome.run();
            check();
        }

        @Override
        public void onRetryScheduled(UploadQueue.Entry entry, ApiException error) {
            retries.add(error);
        }

        @Override
        public void onDropped(UploadQueue.Entry entry, ApiException error) {
            dropped.add(error);
            afterOutcome.run();
            check();
        }

        @Override
        public void onRateLimited(UploadQueue.Entry entry, Instant until) {
            rateLimited.add(until);
        }

        private void check() {
            if (uploaded.size() + dropped.size() >= expected) {
                done.countDown();
            }
        }

        void await(int count, long seconds) throws InterruptedException {
            expected = count;
            if (uploaded.size() + dropped.size() >= count) {
                return;
            }
            assertTrue(done.await(seconds, TimeUnit.SECONDS), "expected outcomes: " + count + ", received: "
                    + (uploaded.size() + dropped.size()));
        }
    }

    @BeforeEach
    void start() throws IOException {
        server = new FakeService();
        SessionAuthenticator auth = new SessionAuthenticator() {
            @Override
            public String username() {
                return "Tester";
            }

            @Override
            public void joinServer(String serverId) {
                server.joinedHashes.add(serverId);
            }
        };
        api = new ScrapbookApi(() -> server.baseUrl(), auth, new TokenStore(null), null, ScrapbookApiTest.FAST);
    }

    @AfterEach
    void stop() {
        queues.forEach(UploadQueue::close);
        server.close();
    }

    UploadQueue queue(Recorder rec, Duration base, Duration minInterval) {
        return queue(rec, base, minInterval, () -> true);
    }

    UploadQueue queue(Recorder rec, Duration base, Duration minInterval, java.util.function.BooleanSupplier enabled) {
        return queue(rec, base, minInterval, enabled, UploadQueue.DEFAULT_CAPACITY, api);
    }

    UploadQueue queue(Recorder rec, Duration base, Duration minInterval, java.util.function.BooleanSupplier enabled,
                      int capacity, ScrapbookApi uploaderApi) {
        UploadQueue q = new UploadQueue(tmp.resolve("queue.json"), uploaderApi::upload, rec, base, Duration.ofSeconds(30),
                minInterval, enabled, capacity);
        queues.add(q);
        return q;
    }

    UploadQueue.Entry entry(Path file, UploadQueue.Source source) {
        return new UploadQueue.Entry(file, Instant.parse("2026-11-26T20:15:03Z"), false, null, null, source);
    }

    @Test
    void uploadsAndLeavesFileUntouched() throws Exception {
        Path file = ScrapbookApiTest.png(tmp, "a.png", "a");
        byte[] before = Files.readAllBytes(file);
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO);
        q.start(Duration.ZERO);
        assertTrue(q.enqueue(entry(file, UploadQueue.Source.AUTO)));
        assertFalse(q.enqueue(entry(file, UploadQueue.Source.AUTO)), "no duplicates in the queue");
        rec.await(1, 10);
        assertEquals(1, rec.uploaded.size());
        assertEquals(0, q.size());
        assertTrue(Files.exists(file));
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test
    void disabledQueueMakesNoRequests() throws Exception {
        Path file = ScrapbookApiTest.png(tmp, "waiting.png", "w");
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO, () -> false);
        q.start(Duration.ZERO);
        assertTrue(q.enqueue(entry(file, UploadQueue.Source.MANUAL)));
        Thread.sleep(500);
        assertTrue(server.requests.isEmpty(), "no service configured: no network access");
        assertEquals(1, q.size(), "the entry stays queued");
        assertTrue(rec.uploaded.isEmpty() && rec.retries.isEmpty() && rec.dropped.isEmpty());
    }

    @Test
    void transientErrorsAreRetriedWithGrowingDelay() throws Exception {
        Path file = ScrapbookApiTest.png(tmp, "b.png", "b");
        server.uploadOverride = attempt -> attempt <= 2 ? new int[]{503} : null;
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(200), Duration.ZERO);
        q.start(Duration.ZERO);
        long t0 = System.nanoTime();
        q.enqueue(entry(file, UploadQueue.Source.AUTO));
        rec.await(1, 10);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        assertEquals(2, rec.retries.size());
        assertEquals(1, rec.uploaded.size());
        // 200 ms after the first error, 400 ms after the second.
        assertTrue(elapsedMs >= 550, "growing delays, elapsed " + elapsedMs + " ms");
        assertEquals(Duration.ofMillis(200), q.delayFor(1, null));
        assertEquals(Duration.ofMillis(400), q.delayFor(2, null));
        assertEquals(Duration.ofMillis(800), q.delayFor(3, null));
        assertEquals(Duration.ofSeconds(30), q.delayFor(40, null), "with a maximum");
    }

    @Test
    void permanentErrorDropsEntry() throws Exception {
        Path file = tmp.resolve("fake.png");
        Files.writeString(file, "not a png");
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO);
        q.start(Duration.ZERO);
        q.enqueue(entry(file, UploadQueue.Source.MANUAL));
        rec.await(1, 10);
        assertEquals(1, rec.dropped.size());
        assertEquals(415, rec.dropped.get(0).status());
        assertEquals(0, q.size());
        assertTrue(Files.exists(file), "the local file must never be deleted");
    }

    @Test
    void missingFileIsDropped() throws Exception {
        Path file = ScrapbookApiTest.png(tmp, "gone.png", "x");
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO);
        UploadQueue.Entry e = entry(file, UploadQueue.Source.AUTO);
        Files.delete(file);
        q.start(Duration.ZERO);
        q.enqueue(e);
        rec.await(1, 10);
        assertEquals(ApiException.Kind.LOCAL_FILE, rec.dropped.get(0).kind());
    }

    @Test
    void queueSurvivesRestart() throws Exception {
        Path file = ScrapbookApiTest.png(tmp, "c.png", "c");
        server.close();
        // Service down: the entry stays queued and on disk.
        Recorder rec1 = new Recorder();
        UploadQueue q1 = queue(rec1, Duration.ofSeconds(10), Duration.ZERO);
        q1.start(Duration.ZERO);
        q1.enqueue(entry(file, UploadQueue.Source.AUTO));
        long deadline = System.currentTimeMillis() + 10_000;
        while (rec1.retries.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(1, rec1.retries.size());
        assertEquals(ApiException.Kind.NETWORK, rec1.retries.get(0).kind());
        q1.close();
        assertTrue(Files.readString(tmp.resolve("queue.json")).contains("c.png"));

        // "Restart": new service, new queue from the same file.
        server = new FakeService();
        Recorder rec2 = new Recorder();
        UploadQueue q2 = queue(rec2, Duration.ofSeconds(10), Duration.ZERO);
        assertEquals(1, q2.size());
        assertEquals(1, q2.snapshot().get(0).attempts);
        q2.retryNow();
        q2.start(Duration.ZERO);
        rec2.await(1, 10);
        assertEquals(1, rec2.uploaded.size());
        assertEquals(0, q2.size());
    }

    @Test
    void rateLimitPausesQueueAndResumesSilently() throws Exception {
        // Like the service: at most 3 attempts per window (1.5 s here), Retry-After 1 s.
        server.ratePerWindow = 3;
        server.rateWindowMillis = 1500;
        server.retryAfterSeconds = 1;
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            files.add(ScrapbookApiTest.png(tmp, "old" + i + ".png", "old" + i));
        }
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO);
        q.start(Duration.ZERO);
        for (Path f : files) {
            q.enqueue(entry(f, UploadQueue.Source.BULK));
        }
        rec.await(8, 30);
        assertEquals(8, rec.uploaded.size(), "all uploaded in the end");
        assertTrue(rec.dropped.isEmpty());
        assertTrue(rec.retries.isEmpty(), "a 429 is not an error to report");
        assertFalse(rec.rateLimited.isEmpty(), "the limit was really reached");
        assertEquals(0, q.size());
        // After every 429 the queue waited at least Retry-After (1 s) before trying again.
        List<Long> attempts = new ArrayList<>(server.uploadAttempts);
        for (long rejected : new ArrayList<>(server.rejectedAt)) {
            long next = attempts.stream().filter(t -> t > rejected).min(Long::compare).orElse(Long.MAX_VALUE);
            assertTrue(next - rejected >= 950, "resumed after " + (next - rejected) + " ms instead of 1000");
        }
    }

    @Test
    void minIntervalKeepsQueueUnderTheLimit() throws Exception {
        // Limit of 3 per 1 s window; with 400 ms between attempts the queue never hits 429.
        server.ratePerWindow = 3;
        server.rateWindowMillis = 1000;
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            files.add(ScrapbookApiTest.png(tmp, "slow" + i + ".png", "slow" + i));
        }
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ofMillis(400));
        q.start(Duration.ZERO);
        for (Path f : files) {
            q.enqueue(entry(f, UploadQueue.Source.BULK));
        }
        rec.await(5, 20);
        assertEquals(5, rec.uploaded.size());
        assertTrue(rec.rateLimited.isEmpty(), "the queue pace stays under the limit");
        List<FakeService.Uploaded> ups = server.uploads;
        for (int i = 1; i < ups.size(); i++) {
            long gap = ups.get(i).timeMillis() - ups.get(i - 1).timeMillis();
            assertTrue(gap >= 350, "gap between uploads " + gap + " ms");
        }
    }

    // ------------------------------------------------------------------ queue policy (contract: "Upload queue")

    private ScrapbookApi apiWithBase(String base) {
        SessionAuthenticator auth = new SessionAuthenticator() {
            @Override
            public String username() {
                return "Tester";
            }

            @Override
            public void joinServer(String hash) {
                server.joinedHashes.add(hash);
            }
        };
        return new ScrapbookApi(() -> base, auth, new TokenStore(null), null, ScrapbookApiTest.FAST);
    }

    private List<Path> files(String prefix, int n) throws IOException {
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            files.add(ScrapbookApiTest.png(tmp, prefix + i + ".png", prefix + i));
        }
        return files;
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "condition not reached in " + millis + " ms");
    }

    @Test
    void wrongBasePathPausesInsteadOfDropping() throws Exception {
        // A baseUrl ending in /api/v1: every request answers 404.
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofSeconds(10), Duration.ZERO, () -> true, 500,
                apiWithBase(server.baseUrl() + "/api/v1"));
        q.start(Duration.ZERO);
        for (Path f : files("wrong", 3)) {
            q.enqueue(entry(f, UploadQueue.Source.AUTO));
        }
        waitFor(() -> !rec.retries.isEmpty(), 5000);
        Thread.sleep(300);
        assertEquals(404, rec.retries.get(0).status());
        assertEquals(3, q.size(), "a 404 must not empty the queue");
        assertTrue(rec.dropped.isEmpty());
        assertEquals(1, server.requests.size(), "one attempt per pause, not one per entry");
    }

    @Test
    void methodNotAllowedPausesInsteadOfDropping() throws Exception {
        // Like a baseUrl redirected somewhere that answers 405.
        server.forceStatus = 405;
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofSeconds(10), Duration.ZERO);
        q.start(Duration.ZERO);
        for (Path f : files("redirect", 3)) {
            q.enqueue(entry(f, UploadQueue.Source.AUTO));
        }
        waitFor(() -> !rec.retries.isEmpty(), 5000);
        Thread.sleep(300);
        assertEquals(405, rec.retries.get(0).status());
        assertEquals(3, q.size());
        assertTrue(rec.dropped.isEmpty());
        assertEquals(1, server.requests.size());
    }

    @Test
    void handshakeFailureMakesOneAttemptPerPause() throws Exception {
        server.verifyStatus = 403; // player_not_allowed
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofSeconds(10), Duration.ZERO);
        q.start(Duration.ZERO);
        for (Path f : files("notallowed", 3)) {
            q.enqueue(entry(f, UploadQueue.Source.AUTO));
        }
        waitFor(() -> !rec.retries.isEmpty(), 5000);
        Thread.sleep(300);
        assertEquals(1, server.challenges.get(), "a single handshake for the whole queue");
        assertEquals("player_not_allowed", rec.retries.get(0).code());
        assertEquals(3, q.size());
        assertTrue(rec.dropped.isEmpty());

        // Joining a server allows one more attempt, not one per entry.
        q.retryNow();
        waitFor(() -> rec.retries.size() >= 2, 5000);
        Thread.sleep(300);
        assertEquals(2, server.challenges.get());
        assertEquals(3, q.size());
    }

    @Test
    void uploadRejectionsDropOnlyThatEntry() throws Exception {
        server.uploadOverride = attempt -> attempt == 1 ? new int[]{413} : null;
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO);
        q.start(Duration.ZERO);
        for (Path f : files("reject", 2)) {
            q.enqueue(entry(f, UploadQueue.Source.AUTO));
        }
        rec.await(2, 10);
        assertEquals(1, rec.dropped.size());
        assertEquals(413, rec.dropped.get(0).status());
        assertEquals(1, rec.uploaded.size());
    }

    @Test
    void capacityDropsOldestEntries() throws Exception {
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO, () -> false, 5, api);
        List<UploadQueue.Entry> batch = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            batch.add(entry(tmp.resolve("cap" + i + ".png"), UploadQueue.Source.BULK));
        }
        assertEquals(8, q.enqueueAll(batch));
        assertEquals(5, q.size());
        assertEquals(tmp.resolve("cap3.png").toString(), q.snapshot().get(0).file, "the oldest are dropped");
        q.enqueue(entry(tmp.resolve("cap8.png"), UploadQueue.Source.AUTO));
        assertEquals(5, q.size());
        assertEquals(tmp.resolve("cap4.png").toString(), q.snapshot().get(0).file);
        assertEquals(500, UploadQueue.DEFAULT_CAPACITY);
    }

    @Test
    void enqueueAllWritesTheStateFileOnce() throws Exception {
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO, () -> false);
        List<UploadQueue.Entry> batch = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            batch.add(entry(tmp.resolve("many" + i + ".png"), UploadQueue.Source.BULK));
        }
        int before = q.saveCount();
        assertEquals(400, q.enqueueAll(batch));
        assertEquals(before + 1, q.saveCount(), "one write for the whole batch");
        assertEquals(0, q.enqueueAll(batch), "duplicates are skipped");
        assertEquals(before + 1, q.saveCount());
        assertTrue(Files.readString(tmp.resolve("queue.json")).contains("many399.png"));
    }

    @Test
    void bulkFeederSendsEverythingThroughASmallQueue() throws Exception {
        List<Path> files = files("feed", 30);
        Recorder rec = new Recorder();
        UploadQueue q = queue(rec, Duration.ofMillis(100), Duration.ZERO, () -> true, 10, api);
        BulkFeeder feeder = new BulkFeeder(q, 4);
        java.util.concurrent.atomic.AtomicInteger maxSize = new java.util.concurrent.atomic.AtomicInteger();
        rec.afterOutcome = () -> {
            maxSize.accumulateAndGet(q.size(), Math::max);
            feeder.refill();
        };
        List<UploadQueue.Entry> entries = new ArrayList<>();
        for (Path f : files) {
            entries.add(entry(f, UploadQueue.Source.BULK));
        }
        q.start(Duration.ZERO);
        feeder.add(entries);
        rec.await(30, 30);
        assertEquals(30, rec.uploaded.size(), "nothing lost beyond the queue capacity");
        assertEquals(0, feeder.remaining());
        assertTrue(maxSize.get() <= 10, "queue never above capacity: " + maxSize.get());
    }
}
