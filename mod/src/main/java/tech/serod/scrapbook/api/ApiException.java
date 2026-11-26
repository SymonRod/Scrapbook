package tech.serod.scrapbook.api;

import java.time.Duration;

/**
 * A failed call to the service. The message never contains the token.
 */
public final class ApiException extends Exception {
    /** Nature of the error, used to decide whether to retry. */
    public enum Kind {
        /** {@code baseUrl} empty or invalid. */
        NOT_CONFIGURED,
        /** Connection failed, timeout, response cut short. */
        NETWORK,
        /** The service answered with an error status. */
        HTTP,
        /** Response that cannot be understood. */
        INVALID_RESPONSE,
        /** The local file to upload is missing or unreadable. */
        LOCAL_FILE
    }

    private final Kind kind;
    private final int status;
    private final String code;
    private final String serverMessage;
    private final Duration retryAfter;
    private final String request;

    /** The request that the queue treats as "the upload itself". */
    public static final String UPLOAD_REQUEST = "POST /api/v1/screenshots";

    public ApiException(Kind kind, int status, String code, String serverMessage, Duration retryAfter, Throwable cause) {
        this(kind, status, code, serverMessage, retryAfter, null, cause);
    }

    /**
     * @param request method and path that produced the error (for example
     *                {@code POST /api/v1/auth/verify}), or {@code null}
     */
    public ApiException(Kind kind, int status, String code, String serverMessage, Duration retryAfter, String request,
                        Throwable cause) {
        super(describe(kind, status, code, serverMessage, request), cause);
        this.kind = kind;
        this.status = status;
        this.code = code;
        this.serverMessage = serverMessage;
        this.retryAfter = retryAfter;
        this.request = request;
    }

    public static ApiException notConfigured(String detail) {
        return new ApiException(Kind.NOT_CONFIGURED, 0, "not_configured", detail, null, null);
    }

    public static ApiException network(Throwable cause) {
        String detail = cause.getClass().getSimpleName() + (cause.getMessage() != null ? ": " + cause.getMessage() : "");
        return new ApiException(Kind.NETWORK, 0, "network", detail, null, cause);
    }

    public static ApiException invalidResponse(String detail, Throwable cause) {
        return new ApiException(Kind.INVALID_RESPONSE, 0, "invalid_response", detail, null, cause);
    }

    public static ApiException localFile(String detail, Throwable cause) {
        return new ApiException(Kind.LOCAL_FILE, 0, "local_file", detail, null, cause);
    }

    private static String describe(Kind kind, int status, String code, String serverMessage, String request) {
        StringBuilder sb = new StringBuilder(kind.name());
        if (request != null) {
            sb.append(" (").append(request).append(')');
        }
        if (status > 0) {
            sb.append(' ').append(status);
        }
        if (code != null) {
            sb.append(" [").append(code).append(']');
        }
        if (serverMessage != null) {
            sb.append(": ").append(serverMessage);
        }
        return sb.toString();
    }

    public Kind kind() {
        return kind;
    }

    /** HTTP status, or 0 when the request got no response. */
    public int status() {
        return status;
    }

    /** The contract's {@code error.code}, or a local code ({@code network}, ...). */
    public String code() {
        return code;
    }

    /** The service's human readable message, if any. Only for logs: the UI shows {@link #code()}. */
    public String serverMessage() {
        return serverMessage;
    }

    /** Value of {@code Retry-After}, if present. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** Method and path of the request that failed, or {@code null}. */
    public String request() {
        return request;
    }

    /**
     * True only when this upload can never succeed: {@code POST /screenshots} itself
     * answered 400, 413 or 415, or the local file is gone. Everything else (handshake
     * failures, 401, 403, 404, 405, 429, 5xx, network) is a problem of the service, the
     * configuration or the session, and must not cost the player their queued screenshots.
     */
    public boolean isPermanentUploadFailure() {
        if (kind == Kind.LOCAL_FILE) {
            return true;
        }
        return kind == Kind.HTTP && UPLOAD_REQUEST.equals(request)
                && (status == 400 || status == 413 || status == 415);
    }
}
