package tech.serod.scrapbook.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Player avatars: the face of the Minecraft skin, cached on disk.
 *
 * <p>Flow for a known player: session server profile, {@code textures} property (base64
 * JSON), skin URL on textures.minecraft.net, PNG, face plus hat layer, 64x64.
 *
 * <p>Safety rules: nothing is fetched for a UUID that is not a player of this service;
 * skins come only from textures.minecraft.net or from the origin of the session URL (tests),
 * with no redirects, bounded size and a deadline; at most one fetch in flight per UUID, at
 * most one successful refresh a day, and after a failure no new attempt for a few minutes.
 */
final class Avatars {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    static final int MAX_SKIN_BYTES = 256 * 1024;
    static final int MAX_PROFILE_BYTES = 64 * 1024;
    static final Duration FETCH_DEADLINE = Duration.ofSeconds(20);
    static final String SKIN_HOST = "textures.minecraft.net";

    record Result(byte[] png, boolean placeholder) {
    }

    static final class AvatarError extends IOException {
        AvatarError(String message) {
            super(message);
        }
    }

    private final Store store;
    private final Storage storage;
    private final ServerConfig config;
    private final URI sessionOrigin;
    private final ThreadPoolExecutor net;
    private final byte[] placeholder;
    private final Map<String, CompletableFuture<Void>> inflight = new HashMap<>();

    Avatars(Store store, Storage storage, ServerConfig config, ThreadPoolExecutor net) throws IOException {
        this.store = store;
        this.storage = storage;
        this.config = config;
        this.sessionOrigin = URI.create(config.sessionUrl());
        this.net = net;
        this.placeholder = Images.placeholderAvatar();
    }

    byte[] placeholder() {
        return placeholder;
    }

    static String key(String uuid32) {
        return "avatars/" + uuid32 + ".png";
    }

    private static double nowSeconds() {
        return System.currentTimeMillis() / 1000.0;
    }

    /** Avatar for a dashed lowercase UUID. Never fails for fetch problems. */
    Result get(String uuid) {
        if (!store.knownPlayer(uuid)) {
            return new Result(placeholder, true);
        }
        String uuid32 = uuid.replace("-", "");
        byte[] cached = readCached(uuid32);
        Store.AvatarState state = store.avatarState(uuid);
        double now = nowSeconds();
        boolean stale = state == null || state.fetchedAt() == null
                || now - state.fetchedAt() >= config.avatarRefresh().toMillis() / 1000.0;
        boolean mayTry = state == null || now - state.attemptedAt() >= config.avatarRetry().toMillis() / 1000.0;
        if (stale && mayTry) {
            CompletableFuture<Void> task = refreshAsync(uuid, uuid32);
            if (cached == null) {
                // Nothing to show yet: wait a little, then fall back to the placeholder (the
                // fetch carries on in the background).
                try {
                    task.get(config.avatarWait().toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException e) {
                    // placeholder below
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                cached = readCached(uuid32);
            }
        }
        return cached != null ? new Result(cached, false) : new Result(placeholder, true);
    }

    private CompletableFuture<Void> refreshAsync(String uuid, String uuid32) {
        CompletableFuture<Void> f;
        synchronized (inflight) {
            f = inflight.get(uuid32);
            if (f != null && !f.isDone()) {
                return f;
            }
            f = new CompletableFuture<>();
            inflight.put(uuid32, f);
        }
        CompletableFuture<Void> task = f;
        Runnable done = () -> {
            task.complete(null);
            synchronized (inflight) {
                inflight.remove(uuid32, task);
            }
        };
        try {
            net.execute(() -> {
                try {
                    refresh(uuid, uuid32);
                } finally {
                    done.run();
                }
            });
        } catch (RejectedExecutionException e) {
            done.run();
        }
        return task;
    }

    private byte[] readCached(String uuid32) {
        try (InputStream in = storage.open(key(uuid32))) {
            return in.readAllBytes();
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            LOG.warn("Scrapbook: cannot read avatar {}: {}", uuid32, e.toString());
            return null;
        }
    }

    private void refresh(String uuid, String uuid32) {
        long deadline = System.nanoTime() + FETCH_DEADLINE.toNanos();
        try {
            URI skinUrl = skinUrl(uuid32, deadline);
            byte[] png = null;
            if (skinUrl != null) {
                byte[] skin = download(skinUrl, MAX_SKIN_BYTES, deadline);
                try {
                    png = Images.faceFromSkin(skin);
                } catch (Images.InvalidImage e) {
                    throw new AvatarError(e.getMessage());
                }
            }
            // No custom skin: the player uses a default skin, which we do not ship; the
            // placeholder stands in for it (and an old face is removed).
            if (png == null) {
                storage.delete(key(uuid32));
            } else {
                storage.save(key(uuid32), new ByteArrayInputStream(png));
            }
            store.recordAvatar(uuid, true, nowSeconds());
        } catch (IOException | RuntimeException e) {
            LOG.warn("Scrapbook: avatar for {} not refreshed: {}", uuid, e.toString());
            try {
                store.recordAvatar(uuid, false, nowSeconds());
            } catch (IOException e2) {
                LOG.error("Scrapbook: could not record avatar failure", e2);
            }
        }
    }

    private URI skinUrl(String uuid32, long deadline) throws IOException {
        byte[] data = download(URI.create(config.sessionUrl() + "/session/minecraft/profile/" + uuid32),
                MAX_PROFILE_BYTES, deadline);
        String url;
        try {
            JsonObject profile = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
            String textures = null;
            for (JsonElement p : profile.getAsJsonArray("properties")) {
                JsonObject o = p.getAsJsonObject();
                if ("textures".equals(o.get("name").getAsString())) {
                    textures = o.get("value").getAsString();
                    break;
                }
            }
            if (textures == null) {
                throw new AvatarError("profile without textures");
            }
            JsonObject decoded = JsonParser.parseString(new String(Base64.getMimeDecoder().decode(textures),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement all = decoded.get("textures");
            JsonElement skin = all != null && all.isJsonObject() ? all.getAsJsonObject().get("SKIN") : null;
            if (skin == null || !skin.isJsonObject()) {
                return null;
            }
            JsonElement u = skin.getAsJsonObject().get("url");
            if (u == null || !u.isJsonPrimitive()) {
                throw new AvatarError("skin without url");
            }
            url = u.getAsString();
        } catch (RuntimeException e) {
            throw new AvatarError("profile without readable textures");
        }
        URI parsed;
        try {
            parsed = new URI(url);
        } catch (java.net.URISyntaxException e) {
            throw new AvatarError("invalid skin url");
        }
        if (!allowedSkinUrl(parsed)) {
            throw new AvatarError("skin host not allowed: " + parsed.getHost());
        }
        return parsed;
    }

    boolean allowedSkinUrl(URI url) {
        String scheme = url.getScheme() == null ? "" : url.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") || url.getRawUserInfo() != null || url.getHost() == null) {
            return false;
        }
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (host.equals(SKIN_HOST)) {
            return true;
        }
        String oScheme = sessionOrigin.getScheme() == null ? "" : sessionOrigin.getScheme().toLowerCase(Locale.ROOT);
        String oHost = sessionOrigin.getHost() == null ? "" : sessionOrigin.getHost().toLowerCase(Locale.ROOT);
        return scheme.equals(oScheme) && host.equals(oHost) && port(url) == port(sessionOrigin);
    }

    private static int port(URI u) {
        if (u.getPort() >= 0) {
            return u.getPort();
        }
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private byte[] download(URI url, int limit, long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new AvatarError("deadline exceeded");
        }
        HttpFetch.Result r;
        try {
            r = HttpFetch.get(url, config.sessionTimeout(), limit, Duration.ofNanos(left));
        } catch (HttpFetch.TooLarge e) {
            throw new AvatarError("response too large");
        }
        if (r.status() != 200) {
            throw new AvatarError(url.getHost() + " answered " + r.status());
        }
        return r.body();
    }
}
