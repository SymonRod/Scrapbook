package tech.serod.scrapbook.api;

import java.util.List;
import java.util.Locale;

/**
 * Matching of the Minecraft server the player is connected to against the configured
 * {@code serverAddresses}: case-insensitive, port ignored. An empty list matches any server.
 */
public final class ServerAddresses {
    private ServerAddresses() {
    }

    /**
     * @param configured  the configured addresses (may contain ports)
     * @param current     the address of the current server as typed by the player
     *                    ({@code host}, {@code host:port}, {@code [v6]:port}), or {@code null}
     */
    public static boolean matches(List<? extends String> configured, String current) {
        if (configured == null || configured.isEmpty()) {
            return true;
        }
        if (current == null || current.isBlank()) {
            return false;
        }
        String host = host(current);
        for (String c : configured) {
            if (c != null && !c.isBlank() && host(c).equals(host)) {
                return true;
            }
        }
        return false;
    }

    /** Host part, lower case, without port, brackets or a trailing dot. */
    static String host(String address) {
        String a = address.trim().toLowerCase(Locale.ROOT);
        if (a.startsWith("[")) {
            int end = a.indexOf(']');
            a = end > 0 ? a.substring(1, end) : a.substring(1);
        } else if (a.indexOf(':') == a.lastIndexOf(':') && a.indexOf(':') >= 0) {
            // Exactly one colon: host:port. More than one: bare IPv6 address, kept whole.
            a = a.substring(0, a.indexOf(':'));
        }
        while (a.endsWith(".")) {
            a = a.substring(0, a.length() - 1);
        }
        return a;
    }
}
