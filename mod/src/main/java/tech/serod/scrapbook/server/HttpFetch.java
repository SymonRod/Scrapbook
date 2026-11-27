package tech.serod.scrapbook.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;

/**
 * Small blocking HTTP GET for outgoing calls (Mojang): timeouts, no redirects, bounded body
 * and an overall deadline (a server that drips bytes cannot keep a thread busy for long).
 * Runs on the calling service thread; starts no threads of its own.
 */
final class HttpFetch {
    record Result(int status, byte[] body) {
    }

    static final class TooLarge extends IOException {
        TooLarge() {
            super("response too large");
        }
    }

    private HttpFetch() {
    }

    static Result get(URI uri, Duration timeout, long maxBytes, Duration deadline) throws IOException {
        long end = System.nanoTime() + deadline.toNanos();
        HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
        try {
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout((int) timeout.toMillis());
            c.setReadTimeout((int) timeout.toMillis());
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", "scrapbook/1");
            c.setRequestProperty("Accept", "*/*");
            int status = c.getResponseCode();
            long declared = c.getContentLengthLong();
            if (declared > maxBytes) {
                throw new TooLarge();
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                return new Result(status, new byte[0]);
            }
            try (in) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > maxBytes) {
                        throw new TooLarge();
                    }
                    out.write(buf, 0, n);
                    if (System.nanoTime() > end) {
                        throw new IOException("deadline exceeded");
                    }
                }
                return new Result(status, out.toByteArray());
            }
        } finally {
            c.disconnect();
        }
    }
}
