package tech.serod.scrapbook.server;

import java.util.LinkedHashMap;
import java.util.Map;

/** An error answered in the contract format: {@code {"error": {"code", "message"}}}. */
final class ApiError extends Exception {
    final int status;
    final String code;
    final Map<String, String> headers = new LinkedHashMap<>();

    ApiError(int status, String code, String message) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    ApiError header(String name, String value) {
        headers.put(name, value);
        return this;
    }

    static ApiError badRequest(String message) {
        return new ApiError(400, "bad_request", message);
    }

    static ApiError unauthorized(String message) {
        return new ApiError(401, "unauthorized", message).header("WWW-Authenticate", "Bearer");
    }

    static ApiError forbidden() {
        return new ApiError(403, "forbidden", "This screenshot is not yours.");
    }

    static ApiError notFound(String message) {
        return new ApiError(404, "not_found", message);
    }

    static ApiError notFound() {
        return notFound("Not found.");
    }

    static ApiError tooLarge(String message) {
        return new ApiError(413, "too_large", message).header("Connection", "close");
    }

    static ApiError unavailable(String message) {
        return new ApiError(503, "unavailable", message).header("Retry-After", "5");
    }
}
