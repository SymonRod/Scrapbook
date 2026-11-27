package tech.serod.scrapbook.client;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.neoforged.neoforge.client.event.ScreenshotEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.PngFiles;
import tech.serod.scrapbook.api.ServerAddresses;
import tech.serod.scrapbook.api.UploadQueue;
import tech.serod.scrapbook.api.model.WorldInfo;

/**
 * Listens for screenshots. The event arrives on the render thread before the game writes
 * the file (it writes it afterwards, on another thread): here only the world data is
 * read, then a background thread waits until the PNG is complete and queues it.
 */
public final class ScreenshotHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration POLL = Duration.ofMillis(250);

    private ScreenshotHandler() {
    }

    /** Registered with the lowest priority and without receiving events cancelled by other mods. */
    static void onScreenshot(ScreenshotEvent event) {
        try {
            handle(event);
        } catch (RuntimeException e) {
            // Never break the game's screenshot because of us.
            LOGGER.error("Scrapbook: error while handling a screenshot", e);
        }
    }

    private static void handle(ScreenshotEvent event) {
        ScrapbookServices services = ScrapbookServices.get();
        File target = event.getScreenshotFile();
        if (services == null || target == null || !ClientConfig.isConfigured()) {
            // Without a service the mod does nothing on its own.
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Path file = target.toPath().toAbsolutePath().normalize();
        Instant takenAt = Instant.now();
        WorldInfo world = captureWorld(mc);
        boolean inWorld = mc.level != null;
        // Automatic upload only on the configured servers (any server if the list is empty);
        // elsewhere it behaves as in single player.
        boolean auto = ClientConfig.autoUpload() && onConfiguredServer(mc);
        boolean share = ClientConfig.shareByDefault();

        services.rememberShot(new ScrapbookServices.PendingShot(file, takenAt, world));

        services.watcher().execute(() -> {
            try {
                if (!PngFiles.awaitComplete(file, WRITE_TIMEOUT, POLL)) {
                    LOGGER.warn("Scrapbook: screenshot {} not written within {} s, not uploading it",
                            file.getFileName(), WRITE_TIMEOUT.toSeconds());
                    return;
                }
                if (auto) {
                    services.queue().enqueue(new UploadQueue.Entry(file, takenAt, share, null, world, UploadQueue.Source.AUTO));
                } else if (inWorld) {
                    String name = file.getFileName().toString();
                    mc.execute(() -> services.notifier().offerManualUpload(name));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                LOGGER.error("Scrapbook: error while waiting for a screenshot", e);
            }
        });
    }

    /** World data read on the main thread; {@code null} outside a world. */
    private static WorldInfo captureWorld(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return null;
        }
        String dimension = level.dimension().location().toString();
        String biome = level.getBiome(player.blockPosition()).unwrapKey()
                .map(key -> key.location().toString()).orElse(null);
        return new WorldInfo(dimension, round(player.getX()), round(player.getY()), round(player.getZ()),
                (float) round(Mth.wrapDegrees(player.getYRot())), (float) round(player.getXRot()), biome);
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * True when the player is in a world on a multiplayer server listed in
     * {@code serverAddresses} (any multiplayer server if the list is empty): the world whose
     * positions the screenshots in the gallery refer to. Never in single player.
     */
    public static boolean onConfiguredServer(Minecraft mc) {
        if (mc.level == null || mc.hasSingleplayerServer()) {
            return false;
        }
        ServerData server = mc.getCurrentServer();
        return ServerAddresses.matches(ClientConfig.serverAddresses(), server != null ? server.ip : null);
    }
}
