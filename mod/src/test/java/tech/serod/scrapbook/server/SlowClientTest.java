package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * The HTTP watchdog: stalled or trickling clients are disconnected, other requests keep
 * being served, and a slow but steady client is left alone. Raw sockets throughout.
 */
class SlowClientTest extends TestEnv {
    /** Checks every 100 ms, 300 ms periods, at least 1 KiB/s, cut after 2 slow periods, 1 s for headers. */
    static final Watchdog.Settings FAST = new Watchdog.Settings(100, 300, 1024, 2, 1000, 1000);
    /** Well above what the settings above need to cut a connection. */
    static final long DEADLINE_MS = 4000;

    private ScrapbookServer startWatched(Consumer<ServerConfig.Builder> tweak) throws IOException {
        return start(tweak, s -> s.watchdogSettings(FAST));
    }

    private Socket open() throws IOException {
        Socket s = new Socket("127.0.0.1", server.port());
        s.setSoTimeout((int) DEADLINE_MS * 3);
        return s;
    }

    private static void send(Socket s, String text) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** Reads until the server closes; returns how long that took after {@code start}. */
    private static long closedAfter(Socket s, long start) throws IOException {
        InputStream in = s.getInputStream();
        byte[] buf = new byte[8192];
        try {
            while (in.read(buf) >= 0) {
                // whatever the server sent before closing
            }
        } catch (SocketException e) {
            // reset: closed too
        }
        return System.currentTimeMillis() - start;
    }

    static final String STALLED_BODY = "POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\n"
            + "Content-Type: application/json\r\nContent-Length: 100\r\n\r\n{";

    @Test
    void stalledSenderIsCutWhileOthersAreServed() throws Exception {
        startWatched(b -> b.httpThreads(3));
        long start = System.currentTimeMillis();
        try (Socket a = open(); Socket b = open()) {
            send(a, STALLED_BODY);
            send(b, STALLED_BODY);
            Thread.sleep(200);
            // Two workers are held, the third still answers at once.
            long t = System.currentTimeMillis();
            assertEquals(200, get("/api/v1/health").status());
            assertTrue(System.currentTimeMillis() - t < 1000);
            assertTrue(closedAfter(a, start) < DEADLINE_MS, "stalled sender not disconnected");
            assertTrue(closedAfter(b, start) < DEADLINE_MS, "stalled sender not disconnected");
        }
        assertTrue(server.watchdog().cutCount() >= 2);
    }

    @Test
    void stalledSendersCannotPinEveryWorker() throws Exception {
        startWatched(b -> b.httpThreads(2).httpQueue(1));
        List<Socket> sockets = new ArrayList<>();
        try {
            // Both workers, the queue slot and the 503 thread (stuck in its headers).
            for (int i = 0; i < 3; i++) {
                Socket s = open();
                sockets.add(s);
                send(s, STALLED_BODY);
                Thread.sleep(100);
            }
            Socket overflow = open();
            sockets.add(overflow);
            send(overflow, "GET /api/v1/hea");
            long start = System.currentTimeMillis();
            for (Socket s : sockets) {
                assertTrue(closedAfter(s, start) < DEADLINE_MS, "a stalled connection was not cut");
            }
            assertEquals(200, get("/api/v1/health").status());
        } finally {
            for (Socket s : sockets) {
                s.close();
            }
        }
    }

    @Test
    void partialHeadersAreCut() throws Exception {
        startWatched(b -> b.httpThreads(1));
        try (Socket a = open()) {
            long start = System.currentTimeMillis();
            send(a, "GET /api/v1/health HTTP/1.1\r\nHost: te");
            assertTrue(closedAfter(a, start) < DEADLINE_MS);
        }
        assertEquals(200, get("/api/v1/health").status(), "the only worker is free again");
    }

    @Test
    void tricklingSenderIsCut() throws Exception {
        startWatched(b -> b.httpThreads(1));
        try (Socket a = open()) {
            send(a, "POST /api/v1/auth/challenge HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n"
                    + "Content-Length: 10000\r\n\r\n");
            long start = System.currentTimeMillis();
            boolean cut = false;
            // A few bytes per second: progress, but far below the minimum rate.
            while (System.currentTimeMillis() - start < DEADLINE_MS) {
                try {
                    send(a, "x");
                } catch (IOException e) {
                    cut = true;
                    break;
                }
                Thread.sleep(150);
            }
            assertTrue(cut || closedAfter(a, start) < DEADLINE_MS + 500, "trickling sender not disconnected");
        }
        assertEquals(200, get("/api/v1/health").status());
    }

    @Test
    void slowButSteadyUploadSucceeds() throws Exception {
        startWatched(b -> b.httpThreads(1));
        String token = login("Steve");
        byte[] body = multipart(new Part("file", "a.png", noisyPng(110, 100)),
                new Part("meta", null, "{\"takenAt\": \"2026-11-26T20:15:03Z\"}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(body.length > 30_000);
        try (Socket a = open()) {
            send(a, "POST /api/v1/screenshots HTTP/1.1\r\nHost: test\r\nAuthorization: Bearer " + token
                    + "\r\nContent-Type: multipart/form-data; boundary=" + BOUNDARY + "\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n");
            OutputStream out = a.getOutputStream();
            // About 20 KiB/s, for more than five check periods: slow, but well above the minimum.
            for (int off = 0; off < body.length; off += 1024) {
                out.write(body, off, Math.min(1024, body.length - off));
                out.flush();
                Thread.sleep(50);
            }
            ByteArrayOutputStream resp = new ByteArrayOutputStream();
            a.getInputStream().transferTo(resp);
            String answer = resp.toString(StandardCharsets.ISO_8859_1);
            assertTrue(answer.startsWith("HTTP/1.1 201"), answer);
        }
        assertEquals(0, server.watchdog().cutCount());
    }

    @Test
    void nonReadingReceiverIsCut() throws Exception {
        startWatched(b -> b.httpThreads(2));
        String token = login("Steve");
        byte[] big = noisyPng(2600, 2400); // ~18 MB: more than every socket buffer on the way
        Resp up = upload(token, big, Map.of("public", true));
        assertEquals(201, up.status(), up.text());
        String id = up.json().get("id").getAsString();
        try (Socket a = new Socket()) {
            a.setReceiveBufferSize(4096);
            a.connect(new java.net.InetSocketAddress("127.0.0.1", server.port()));
            send(a, "GET /media/" + id + "/original.png HTTP/1.1\r\nHost: test\r\n\r\n");
            // Never read. Meanwhile the other worker answers.
            Thread.sleep(300);
            assertEquals(200, get("/api/v1/health").status());
            long start = System.currentTimeMillis();
            while (server.watchdog().cutCount() == 0 && System.currentTimeMillis() - start < DEADLINE_MS) {
                Thread.sleep(50);
            }
            assertEquals(1, server.watchdog().cutCount(), "non-reading client not disconnected");
            // What arrives is cut short.
            a.setSoTimeout(5000);
            long received = 0;
            byte[] buf = new byte[65536];
            try {
                int n;
                while ((n = a.getInputStream().read(buf)) >= 0) {
                    received += n;
                }
            } catch (SocketException e) {
                // reset
            }
            assertTrue(received < big.length, "received " + received);
        }
        // Both workers are free: two requests in parallel are answered.
        assertEquals(200, get("/api/v1/health").status());
        assertEquals(200, get("/media/" + id + "/thumb.jpg").status());
    }
}
