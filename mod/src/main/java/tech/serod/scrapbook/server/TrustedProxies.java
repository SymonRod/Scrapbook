package tech.serod.scrapbook.server;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Proxies whose {@code X-Forwarded-For} is trusted: IP addresses, CIDR ranges, or {@code *}.
 * Only literal addresses are accepted (no DNS lookups).
 */
final class TrustedProxies {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]*:[0-9a-fA-F:.]*$");

    private record Range(byte[] network, int bits) {
        boolean contains(byte[] addr) {
            if (addr.length != network.length) {
                return false;
            }
            int full = bits / 8;
            for (int i = 0; i < full; i++) {
                if (addr[i] != network[i]) {
                    return false;
                }
            }
            int rest = bits % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (addr[full] & mask) == (network[full] & mask);
        }
    }

    private final List<Range> ranges = new ArrayList<>();
    private boolean all;

    TrustedProxies(List<String> entries) {
        for (String raw : entries) {
            String e = raw.strip();
            if (e.isEmpty()) {
                continue;
            }
            if (e.equals("*")) {
                all = true;
                continue;
            }
            String addr = e;
            int bits = -1;
            int slash = e.indexOf('/');
            if (slash >= 0) {
                addr = e.substring(0, slash);
                try {
                    bits = Integer.parseInt(e.substring(slash + 1));
                } catch (NumberFormatException ex) {
                    LOG.warn("Scrapbook: ignoring invalid trusted proxy {}", e);
                    continue;
                }
            }
            byte[] b = parse(addr);
            if (b == null || bits > b.length * 8) {
                LOG.warn("Scrapbook: ignoring invalid trusted proxy {} (IP addresses or CIDR ranges only)", e);
                continue;
            }
            ranges.add(new Range(b, bits < 0 ? b.length * 8 : bits));
        }
    }

    static byte[] parse(String literal) {
        String s = literal.strip();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        // Literal addresses only: InetAddress must never resolve a host name here.
        if (!IPV4.matcher(s).matches() && !IPV6.matcher(s).matches()) {
            return null;
        }
        try {
            return InetAddress.getByName(s).getAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    boolean trusts(String address) {
        if (all) {
            return true;
        }
        byte[] b = parse(address);
        if (b == null) {
            return false;
        }
        for (Range r : ranges) {
            if (r.contains(b)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The client address: the peer itself, or, when the peer is a trusted proxy, the
     * right-most address of {@code X-Forwarded-For} that is not a trusted proxy.
     */
    String clientAddress(String peer, String forwardedFor) {
        if (forwardedFor == null || forwardedFor.isBlank() || !trusts(peer)) {
            return peer;
        }
        String[] hops = forwardedFor.split(",");
        String candidate = peer;
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].strip();
            if (hop.isEmpty()) {
                continue;
            }
            candidate = hop;
            if (!trusts(hop)) {
                return hop;
            }
        }
        return candidate;
    }
}
