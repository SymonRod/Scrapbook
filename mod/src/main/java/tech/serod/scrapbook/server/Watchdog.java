package tech.serod.scrapbook.server;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cuts HTTP exchanges whose client stalls, so that slow or stalled connections cannot pin
 * the HTTP workers (the JDK server has no timeouts of its own, and its system properties
 * are JVM-wide and would also kill legitimate slow uploads).
 *
 * <p>Every task the JDK server hands to the worker pools (overflow thread included) runs
 * inside an {@link Entry}. One daemon timer thread checks the entries:
 * <ul>
 * <li>request line and headers (read by the JDK before the handler runs) must arrive
 *     within {@link Settings#headersMs};
 * <li>in the handler, the request body and the response go through counting streams: a
 *     client that, over a check period during which the worker was mostly waiting on the
 *     network, moved less than {@link Settings#minBytesPerSecond}, gets a strike; after
 *     {@link Settings#strikes} periods in a row the exchange is cut. A slow but steady
 *     upload never collects strikes; a stalled or trickling client does. Time the worker
 *     spends on its own work (decoding, disk) never counts;
 * <li>after the handler, closing the exchange (which may drain an unread body or flush the
 *     response) must end within {@link Settings#finishMs}.
 * </ul>
 * Cutting means interrupting the worker thread: its socket channel is interruptible, so
 * the blocked read or write fails at once, the channel is closed and the worker is free.
 * An interrupt is only sent while the exchange is registered, and the flag is cleared
 * before the worker takes another task.
 */
final class Watchdog {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static final ThreadLocal<Entry> CURRENT = new ThreadLocal<>();

    /**
     * @param tickMs            how often the timer looks at the exchanges
     * @param periodMs          length of a throughput check period
     * @param minBytesPerSecond slowest accepted transfer while the worker waits on the client
     * @param strikes           slow periods in a row before the exchange is cut
     * @param headersMs         longest time to receive the request line and headers
     * @param finishMs          longest time to close an exchange after the handler
     */
    record Settings(long tickMs, long periodMs, long minBytesPerSecond, int strikes, long headersMs, long finishMs) {
        static Settings defaults() {
            return new Settings(1000, 10_000, 8 * 1024, 3, 20_000, 15_000);
        }
    }

    enum Phase { HEADERS, HANDLER, FINISH }

    private final Settings settings;
    private final Set<Entry> entries = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor timer;
    private final AtomicInteger cut = new AtomicInteger();
    private volatile long lastLog;

    Watchdog(Settings settings) {
        this.settings = settings;
        timer = new ScheduledThreadPoolExecutor(1, Threads.factory("Scrapbook-Watchdog", Thread.NORM_PRIORITY));
        timer.setRemoveOnCancelPolicy(true);
        timer.scheduleWithFixedDelay(this::check, settings.tickMs(), settings.tickMs(), TimeUnit.MILLISECONDS);
    }

    void stop() {
        timer.shutdownNow();
    }

    /** Exchanges cut so far (tests). */
    int cutCount() {
        return cut.get();
    }

    /** Runs every task of {@code pool} inside a watched entry. */
    Executor wrap(Executor pool) {
        return task -> pool.execute(() -> run(task));
    }

    private void run(Runnable task) {
        Entry e = new Entry(Thread.currentThread());
        entries.add(e);
        CURRENT.set(e);
        try {
            task.run();
        } finally {
            synchronized (e) {
                e.done = true;
            }
            entries.remove(e);
            CURRENT.remove();
            // A cut may have interrupted us: the next task must start clean.
            Thread.interrupted();
        }
    }

    /** The entry of the exchange running on this thread, or {@code null} outside one. */
    static Entry current() {
        return CURRENT.get();
    }

    /** Marks a blocking network call (such as sending the response headers) as waiting on the client. */
    static <X extends Exception> void io(IoCall<X> call) throws X {
        Entry e = CURRENT.get();
        if (e == null) {
            call.run();
            return;
        }
        e.enterIo();
        try {
            call.run();
        } finally {
            e.exitIo(0);
        }
    }

    interface IoCall<X extends Exception> {
        void run() throws X;
    }

    private void check() {
        try {
            long now = System.nanoTime();
            for (Entry e : entries) {
                String reason = e.verdict(now);
                if (reason != null) {
                    e.cut(reason);
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("Scrapbook: HTTP watchdog error: {}", ex.toString());
        }
    }

    private void logCut(String reason) {
        int n = cut.incrementAndGet();
        long now = System.nanoTime();
        if (now - lastLog > TimeUnit.MINUTES.toNanos(1)) {
            lastLog = now;
            LOG.info("Scrapbook: closed a stalled HTTP connection ({}; {} so far)", reason, n);
        }
    }

    /** One exchange (or the reading of its headers) on one worker thread. */
    final class Entry {
        private final Thread thread;
        private final long started = System.nanoTime();
        private volatile Phase phase = Phase.HEADERS;
        private volatile long phaseStart = started;
        // Written by the worker only, read by the timer.
        private volatile long bytes;
        private volatile long ioSince;
        private volatile long blocked;
        // Timer only.
        private long sampleAt = started;
        private long sampleBytes;
        private long sampleBlocked;
        private int strikes;
        // Guarded by this.
        private boolean done;
        private boolean cutSent;

        private Entry(Thread thread) {
            this.thread = thread;
        }

        /** The handler took over: from now on the counting streams tell whether the client keeps up. */
        void handlerStarted() {
            phaseStart = System.nanoTime();
            phase = Phase.HANDLER;
        }

        /** The handler is done: what is left is closing the exchange. */
        void finishing() {
            phaseStart = System.nanoTime();
            phase = Phase.FINISH;
        }

        InputStream watch(InputStream in) {
            return new FilterInputStream(in) {
                @Override
                public int read() throws IOException {
                    enterIo();
                    int b = -1;
                    try {
                        b = super.read();
                    } finally {
                        exitIo(b >= 0 ? 1 : 0);
                    }
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    enterIo();
                    int n = -1;
                    try {
                        n = super.read(b, off, len);
                    } finally {
                        exitIo(Math.max(0, n));
                    }
                    return n;
                }

                @Override
                public long skip(long n) throws IOException {
                    enterIo();
                    long k = 0;
                    try {
                        k = super.skip(n);
                    } finally {
                        exitIo(Math.max(0, k));
                    }
                    return k;
                }
            };
        }

        OutputStream watch(OutputStream out) {
            return new FilterOutputStream(out) {
                @Override
                public void write(int b) throws IOException {
                    enterIo();
                    try {
                        out.write(b);
                    } finally {
                        exitIo(1);
                    }
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    // In slices, so that progress is visible within a long write.
                    while (len > 0) {
                        int n = Math.min(len, 16 * 1024);
                        enterIo();
                        try {
                            out.write(b, off, n);
                        } finally {
                            exitIo(n);
                        }
                        off += n;
                        len -= n;
                    }
                }

                @Override
                public void flush() throws IOException {
                    enterIo();
                    try {
                        out.flush();
                    } finally {
                        exitIo(0);
                    }
                }

                @Override
                public void close() throws IOException {
                    enterIo();
                    try {
                        out.close();
                    } finally {
                        exitIo(0);
                    }
                }
            };
        }

        private void enterIo() {
            ioSince = System.nanoTime();
        }

        private void exitIo(long moved) {
            long since = ioSince;
            ioSince = 0;
            blocked += System.nanoTime() - since;
            bytes += moved;
        }

        /** Timer thread: null if fine, otherwise why the exchange must be cut. */
        private String verdict(long now) {
            Phase p = phase;
            if (p == Phase.HEADERS) {
                return now - phaseStart > TimeUnit.MILLISECONDS.toNanos(settings.headersMs())
                        ? "request headers not received in time" : null;
            }
            if (p == Phase.FINISH) {
                return now - phaseStart > TimeUnit.MILLISECONDS.toNanos(settings.finishMs())
                        ? "exchange not closed in time" : null;
            }
            long period = TimeUnit.MILLISECONDS.toNanos(settings.periodMs());
            long since = ioSince;
            long blockedNow = blocked + (since != 0 ? now - since : 0);
            if (now - sampleAt >= period) {
                long elapsed = now - sampleAt;
                long dBlocked = blockedNow - sampleBlocked;
                long dBytes = bytes - sampleBytes;
                // Only periods spent mostly waiting on the client count.
                boolean waiting = dBlocked * 2 >= elapsed;
                boolean slow = dBytes * 1_000_000_000L < settings.minBytesPerSecond() * dBlocked;
                strikes = waiting && slow ? strikes + 1 : 0;
                sampleAt = now;
                sampleBytes = bytes;
                sampleBlocked = blockedNow;
            }
            // Cut only while the worker is actually blocked on the client.
            return strikes >= settings.strikes() && since != 0 ? "client too slow or stalled" : null;
        }

        private void cut(String reason) {
            boolean first;
            synchronized (this) {
                if (done) {
                    return;
                }
                thread.interrupt();
                first = !cutSent;
                cutSent = true;
            }
            if (first) {
                logCut(reason);
            }
        }
    }
}
