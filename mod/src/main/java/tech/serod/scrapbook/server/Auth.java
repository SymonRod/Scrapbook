package tech.serod.scrapbook.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Authentication helpers: challenges (serverId), the session server check (hasJoined) and
 * token hashing. The handshake is the one of an online-mode Minecraft server.
 */
final class Auth {
    static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
    static final Pattern SERVER_ID = Pattern.compile("^[0-9a-f]{40}$");
    static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_-]{20,128}$");
    static final int MAX_ACTIVE_CHALLENGES = 10_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Auth() {
    }

    static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(digest("SHA-256").digest(data));
    }

    static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hashToken(String token) {
        return sha256Hex(token.getBytes(StandardCharsets.US_ASCII));
    }

    /** A new opaque token: 32 random bytes, URL-safe base64 (43 characters). */
    static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /**
     * Value the mod passes to joinServer and we pass to hasJoined: derived from the serverId
     * so that the mod never hands a value chosen by the service to joinServer.
     */
    static String joinHash(String serverId) {
        return HexFormat.of().formatHex(digest("SHA-1").digest(("scrapbook:" + serverId).getBytes(StandardCharsets.UTF_8)));
    }

    /** Minecraft's offline UUID: {@code UUID.nameUUIDFromBytes("OfflinePlayer:<name>")}. */
    static String offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Pending challenges, in memory only (they live 60 seconds). */
    static final class Challenges {
        private record Pending(String username, long expiresAt) {
        }

        private final Map<String, Pending> pending = new LinkedHashMap<>();
        private final Duration ttl;

        Challenges(Duration ttl) {
            this.ttl = ttl;
        }

        /** A new serverId (40 lowercase hex), or null if too many are active. */
        synchronized String create(String username) {
            long now = System.nanoTime();
            purge(now);
            if (pending.size() >= MAX_ACTIVE_CHALLENGES) {
                return null;
            }
            byte[] b = new byte[20];
            RANDOM.nextBytes(b);
            String serverId = HexFormat.of().formatHex(b);
            pending.put(serverId, new Pending(username.toLowerCase(Locale.ROOT), now + ttl.toNanos()));
            return serverId;
        }

        /** Consumes the challenge (valid once, even if the check then fails). */
        synchronized boolean consume(String username, String serverId) {
            Pending p = pending.remove(serverId);
            if (p == null) {
                return false;
            }
            boolean sameUser = MessageDigest.isEqual(p.username().getBytes(StandardCharsets.UTF_8),
                    username.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return sameUser && System.nanoTime() - p.expiresAt() <= 0;
        }

        private void purge(long now) {
            // Insertion order is expiry order (fixed lifetime).
            Iterator<Pending> it = pending.values().iterator();
            while (it.hasNext()) {
                if (now - it.next().expiresAt() > 0) {
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }

    /** The session server did not give a usable answer. */
    static final class SessionUnavailable extends IOException {
        SessionUnavailable(String message) {
            super(message);
        }
    }

    /**
     * Asks the session server whether {@code username} joined with the joinHash of
     * {@code serverId}.
     *
     * @return the confirmed identity, or null if rejected (204)
     */
    static Store.Player hasJoined(String sessionUrl, Duration timeout, String username, String serverId)
            throws SessionUnavailable {
        URI uri = URI.create(sessionUrl + "/session/minecraft/hasJoined?username="
                + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&serverId=" + joinHash(serverId));
        HttpFetch.Result r;
        try {
            r = HttpFetch.get(uri, timeout, 64 * 1024, timeout.multipliedBy(2));
        } catch (IOException | RuntimeException e) {
            throw new SessionUnavailable(e.toString());
        }
        if (r.status() == 204) {
            return null;
        }
        if (r.status() != 200) {
            throw new SessionUnavailable("status " + r.status());
        }
        String uuid;
        String name;
        try {
            JsonObject o = JsonParser.parseString(new String(r.body(), StandardCharsets.UTF_8)).getAsJsonObject();
            uuid = ServerConfig.normalizeUuid(o.get("id").getAsString());
            name = o.get("name").getAsString();
        } catch (RuntimeException e) {
            throw new SessionUnavailable("invalid response");
        }
        if (!USERNAME.matcher(name).matches() || !name.equalsIgnoreCase(username)) {
            throw new SessionUnavailable("returned name differs from the requested one");
        }
        return new Store.Player(uuid, name);
    }
}
