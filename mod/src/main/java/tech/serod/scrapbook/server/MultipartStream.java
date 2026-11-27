package tech.serod.scrapbook.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming {@code multipart/form-data} reader: parts are read one at a time and their
 * bodies copied to a sink as they arrive, never held whole in memory.
 */
final class MultipartStream {
    static final class Malformed extends IOException {
        Malformed(String message) {
            super(message);
        }
    }

    /** A part body went over the limit given to {@link #readBody}. */
    static final class PartTooLarge extends IOException {
        PartTooLarge() {
            super("part too large");
        }
    }

    record Part(String name, String filename) {
    }

    private static final int MAX_HEADER_LINE = 8 * 1024;
    private static final int MAX_HEADERS = 16 * 1024;
    private static final Pattern BOUNDARY = Pattern.compile("(?i)(?:^|;)\\s*boundary\\s*=\\s*(\"([^\"]*)\"|[^;\\s]+)");
    private static final Pattern NAME = Pattern.compile("(?i)(?:^|;)\\s*name\\s*=\\s*(\"([^\"]*)\"|[^;\\s]+)");
    private static final Pattern FILENAME = Pattern.compile("(?i)(?:^|;)\\s*filename\\s*=\\s*(\"([^\"]*)\"|[^;\\s]+)");

    private final InputStream in;
    private final byte[] delimiter;
    private final byte[] buf = new byte[64 * 1024];
    private int pos;
    private int end;
    private boolean finished;
    /** True while inside a part body (the preamble counts as one). */
    private boolean partOpen = true;

    /**
     * @param contentType the request's Content-Type (must carry a boundary)
     */
    MultipartStream(InputStream in, String contentType) throws Malformed {
        this.in = in;
        String boundary = param(BOUNDARY, contentType);
        if (boundary == null || boundary.isEmpty() || boundary.length() > 200) {
            throw new Malformed("missing or invalid boundary");
        }
        this.delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        // The first delimiter has no CRLF before it: pretend there is one.
        buf[0] = '\r';
        buf[1] = '\n';
        end = 2;
    }

    private static String param(Pattern p, String header) {
        if (header == null) {
            return null;
        }
        Matcher m = p.matcher(header);
        if (!m.find()) {
            return null;
        }
        return m.group(2) != null ? m.group(2) : m.group(1);
    }

    /** The next part's headers, or null at the end of the body. Skips the preamble. */
    Part next() throws IOException {
        if (finished) {
            return null;
        }
        // Skip whatever is left of the previous part (or the preamble).
        if (partOpen) {
            readBody(OutputStream.nullOutputStream(), Long.MAX_VALUE);
        }
        // After the delimiter: "--" closes the body, otherwise CRLF and headers.
        int c1 = readByte();
        int c2 = readByte();
        if (c1 == '-' && c2 == '-') {
            finished = true;
            return null;
        }
        while (c1 == ' ' || c1 == '\t') {
            c1 = c2;
            c2 = readByte();
        }
        if (c1 != '\r' || c2 != '\n') {
            throw new Malformed("bad delimiter line");
        }
        String name = null;
        String filename = null;
        int total = 0;
        while (true) {
            String line = readLine();
            total += line.length() + 2;
            if (total > MAX_HEADERS) {
                throw new Malformed("part headers too large");
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new Malformed("bad part header");
            }
            if (line.substring(0, colon).strip().toLowerCase(Locale.ROOT).equals("content-disposition")) {
                String value = line.substring(colon + 1).strip();
                if (!value.toLowerCase(Locale.ROOT).startsWith("form-data")) {
                    throw new Malformed("not form-data");
                }
                name = param(NAME, value);
                filename = param(FILENAME, value);
            }
        }
        if (name == null) {
            throw new Malformed("part without a name");
        }
        partOpen = true;
        return new Part(name, filename);
    }

    /**
     * Copies the rest of the current part's body to {@code sink}.
     *
     * @return bytes copied
     * @throws PartTooLarge as soon as the body goes over {@code max}
     */
    long readBody(OutputStream sink, long max) throws IOException {
        long copied = 0;
        while (true) {
            int found = indexOf(delimiter, pos, end);
            if (found >= 0) {
                copied = emit(sink, found - pos, copied, max);
                pos = found + delimiter.length;
                partOpen = false;
                return copied;
            }
            int safe = Math.max(pos, end - delimiter.length + 1);
            copied = emit(sink, safe - pos, copied, max);
            if (!fill()) {
                throw new Malformed("unexpected end of body");
            }
        }
    }

    /** Reads the current part fully into memory, at most {@code max} bytes. */
    byte[] readSmallBody(int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        readBody(out, max);
        return out.toByteArray();
    }

    private long emit(OutputStream sink, int n, long copied, long max) throws IOException {
        if (n <= 0) {
            return copied;
        }
        if (copied + n > max) {
            throw new PartTooLarge();
        }
        sink.write(buf, pos, n);
        pos += n;
        return copied + n;
    }

    /** Moves unread bytes to the front and reads more; false at end of stream. */
    private boolean fill() throws IOException {
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, end - pos);
            end -= pos;
            pos = 0;
        }
        if (end == buf.length) {
            return true;
        }
        int n = in.read(buf, end, buf.length - end);
        if (n < 0) {
            return false;
        }
        end += n;
        return true;
    }

    private int readByte() throws IOException {
        if (pos == end && !fill()) {
            throw new Malformed("unexpected end of body");
        }
        return buf[pos++] & 0xFF;
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int c = readByte();
            if (c == '\r') {
                if (readByte() != '\n') {
                    throw new Malformed("bad line ending");
                }
                return line.toString(StandardCharsets.UTF_8);
            }
            line.write(c);
            if (line.size() > MAX_HEADER_LINE) {
                throw new Malformed("header line too long");
            }
        }
    }

    private int indexOf(byte[] needle, int from, int to) {
        byte first = needle[0];
        int last = to - needle.length;
        outer:
        for (int i = from; i <= last; i++) {
            if (buf[i] != first) {
                continue;
            }
            for (int j = 1; j < needle.length; j++) {
                if (buf[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
