package tech.serod.scrapbook.api;

import java.io.FileNotFoundException;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Minimal {@code multipart/form-data} body. The file is never loaded in memory: it is
 * streamed by the publisher of {@link HttpRequest.BodyPublishers#ofFile(Path)}, which
 * opens it read-only.
 */
final class Multipart {
    private static final SecureRandom RANDOM = new SecureRandom();

    private sealed interface Part permits FieldPart, FilePart {
    }

    private record FieldPart(String name, String value) implements Part {
    }

    private record FilePart(String name, String filename, String contentType, Path path) implements Part {
    }

    private final String boundary;
    private final List<Part> parts = new ArrayList<>();

    Multipart() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        this.boundary = "----Scrapbook" + HexFormat.of().formatHex(bytes);
    }

    Multipart field(String name, String value) {
        parts.add(new FieldPart(name, value));
        return this;
    }

    Multipart file(String name, String filename, String contentType, Path path) {
        parts.add(new FilePart(name, filename, contentType, path));
        return this;
    }

    String contentType() {
        return "multipart/form-data; boundary=" + boundary;
    }

    /** Creates a fresh publisher on every call (the request is repeated after a 401). */
    HttpRequest.BodyPublisher publisher() {
        List<HttpRequest.BodyPublisher> pieces = new ArrayList<>();
        for (Part part : parts) {
            StringBuilder head = new StringBuilder();
            head.append("--").append(boundary).append("\r\n");
            if (part instanceof FieldPart f) {
                head.append("Content-Disposition: form-data; name=\"").append(escape(f.name())).append("\"\r\n");
                head.append("\r\n");
                pieces.add(HttpRequest.BodyPublishers.ofString(head.toString(), StandardCharsets.UTF_8));
                pieces.add(HttpRequest.BodyPublishers.ofString(f.value(), StandardCharsets.UTF_8));
            } else if (part instanceof FilePart f) {
                head.append("Content-Disposition: form-data; name=\"").append(escape(f.name()))
                        .append("\"; filename=\"").append(escape(f.filename())).append("\"\r\n");
                head.append("Content-Type: ").append(f.contentType()).append("\r\n");
                head.append("\r\n");
                pieces.add(HttpRequest.BodyPublishers.ofString(head.toString(), StandardCharsets.UTF_8));
                try {
                    pieces.add(HttpRequest.BodyPublishers.ofFile(f.path()));
                } catch (FileNotFoundException e) {
                    throw new UncheckedIOException(e);
                }
            }
            pieces.add(HttpRequest.BodyPublishers.ofString("\r\n", StandardCharsets.UTF_8));
        }
        pieces.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "--\r\n", StandardCharsets.UTF_8));
        return HttpRequest.BodyPublishers.concat(pieces.toArray(HttpRequest.BodyPublisher[]::new));
    }

    /** Strips quotes and line breaks from header values. */
    private static String escape(String s) {
        return s.replace("\"", "%22").replace("\r", "").replace("\n", "");
    }
}
