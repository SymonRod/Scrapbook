package tech.serod.scrapbook.neoforge;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.server.MinecraftServer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.server.BlueMapOptions;
import tech.serod.scrapbook.server.ScrapbookServer;
import tech.serod.scrapbook.server.ServerConfig;

/**
 * Dedicated-server entry point: runs the Scrapbook service while the Minecraft server runs.
 * FML loads this class only on a dedicated server (never on a client, so never on an
 * integrated server either), and it touches no client class. The service starts after the
 * server has started, on its own thread, and stops when the server stops. Nothing runs on
 * the server thread except reading the configuration and starting or joining a thread.
 */
@Mod(value = "scrapbook", dist = Dist.DEDICATED_SERVER)
public final class ScrapbookServerMod {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static final Duration STOP_DEADLINE = Duration.ofSeconds(4);

    private static volatile ScrapbookServer service;
    private static Thread starter;

    public ScrapbookServerMod(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, ServerSettings.SPEC, ServerSettings.FILE_NAME);
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> start(e.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, e -> stop());
    }

    /**
     * The running service, for server-side integrations (BlueMap markers): listeners and the
     * list of public screenshots with a position. Empty when disabled or not started.
     */
    public static Optional<ScrapbookServer> service() {
        ScrapbookServer s = service;
        return s != null && s.isRunning() ? Optional.of(s) : Optional.empty();
    }

    private static synchronized void start(MinecraftServer server) {
        if (!server.isDedicatedServer() || service != null) {
            return;
        }
        ServerConfig config;
        try {
            if (!ServerSettings.ENABLED.get()) {
                LOG.info("Scrapbook service disabled in {}", ServerSettings.FILE_NAME);
                return;
            }
            config = readConfig(server.getServerDirectory().toAbsolutePath());
        } catch (RuntimeException e) {
            LOG.error("Scrapbook service not started: invalid {}: {}", ServerSettings.FILE_NAME, e.getMessage());
            return;
        }
        BlueMapOptions blueMap = new BlueMapOptions(ServerSettings.BLUEMAP_ENABLED.get(),
                ServerSettings.BLUEMAP_LABEL.get(), ServerSettings.BLUEMAP_DEFAULT_HIDDEN.get());
        ScrapbookServer s = new ScrapbookServer(config);
        service = s;
        starter = new Thread(() -> {
            try {
                s.start();
                Integrations.started(s, blueMap);
            } catch (Exception e) {
                LOG.error("Scrapbook service not started: {}", e.getMessage(), e);
            }
        }, "Scrapbook-Start");
        starter.setDaemon(true);
        // The service's threads inherit this priority.
        starter.setPriority(Thread.NORM_PRIORITY - 1);
        starter.start();
    }

    private static synchronized void stop() {
        ScrapbookServer s = service;
        if (s == null) {
            return;
        }
        service = null;
        Thread t = new Thread(() -> {
            Integrations.stopping();
            s.stop(STOP_DEADLINE);
        }, "Scrapbook-Stop");
        t.setDaemon(true);
        t.start();
        try {
            // Never longer than this, whatever happens on the service side.
            t.join(STOP_DEADLINE.toMillis() + 1000);
            if (starter != null) {
                starter.join(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        starter = null;
    }

    private static ServerConfig readConfig(Path serverDir) {
        Path dataDir = serverDir.resolve(ServerSettings.DATA_DIR.get().strip()).normalize();
        Path usercache = null;
        if (ServerSettings.RESTRICT_TO_KNOWN_PLAYERS.get()) {
            String raw = ServerSettings.USERCACHE.get().strip();
            usercache = raw.isEmpty() ? serverDir.resolve("usercache.json") : serverDir.resolve(raw).normalize();
        }
        Set<String> admins = new LinkedHashSet<>();
        for (String raw : ServerSettings.ADMIN_UUIDS.get()) {
            if (raw.isBlank()) {
                continue;
            }
            try {
                admins.add(ServerConfig.normalizeUuid(raw));
            } catch (IllegalArgumentException e) {
                LOG.error("Scrapbook: adminUuids contains an invalid UUID, ignored: {}", raw);
            }
        }
        return ServerConfig.builder(dataDir)
                .port(ServerSettings.PORT.get())
                .bindAddress(ServerSettings.BIND_ADDRESS.get())
                .title(ServerSettings.TITLE.get())
                .usercache(usercache)
                .adminUuids(admins)
                .maxUploadBytes(ServerSettings.MAX_UPLOAD_MB.get() * ServerConfig.MB)
                .quotaBytes(ServerSettings.QUOTA_MB.get() * ServerConfig.MB)
                .ratePerMinute(ServerSettings.RATE_PER_MINUTE.get())
                .authRatePerMinute(ServerSettings.AUTH_RATE_PER_MINUTE.get())
                .tokenDays(ServerSettings.TOKEN_DAYS.get())
                .trustedProxies(List.copyOf(ServerSettings.TRUSTED_PROXIES.get()))
                .publicUrl(ServerSettings.PUBLIC_URL.get())
                .blueMapUrl(ServerSettings.BLUEMAP_URL.get())
                .sessionUrl(ServerSettings.SESSION_URL.get())
                .authInsecure(ServerSettings.AUTH_INSECURE.get())
                .build();
    }
}
