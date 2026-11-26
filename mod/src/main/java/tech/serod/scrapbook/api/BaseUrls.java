package tech.serod.scrapbook.api;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

/**
 * Validation of the configured service address. Only {@code https://} is accepted;
 * {@code http://} only for loopback addresses, for development. Anything else counts as
 * "not configured", so the mod never talks to a service over plain HTTP on the network.
 */
public final class BaseUrls {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    /** Outcome of the check. */
    public enum Status {
        /** Usable. */
        OK,
        /** Empty: the mod is simply not configured. */
        EMPTY,
        /** {@code http://} towards a non-loopback host. */
        INSECURE,
        /** Not an http(s) URL. */
        INVALID
    }

    private BaseUrls() {
    }

    public static Status check(String raw) {
        if (raw == null || raw.isBlank()) {
            return Status.EMPTY;
        }
        URI uri;
        try {
            uri = new URI(normalize(raw));
        } catch (URISyntaxException e) {
            return Status.INVALID;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return Status.INVALID;
        }
        if (scheme.equals("https")) {
            return Status.OK;
        }
        if (scheme.equals("http")) {
            return LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT)) ? Status.OK : Status.INSECURE;
        }
        return Status.INVALID;
    }

    /** Trims spaces and trailing slashes. */
    public static String normalize(String raw) {
        String base = raw.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }
}
