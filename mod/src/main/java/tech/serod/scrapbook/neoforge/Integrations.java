package tech.serod.scrapbook.neoforge;

import net.neoforged.fml.ModList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.server.BlueMapOptions;
import tech.serod.scrapbook.server.ScrapbookServer;

/**
 * Starts and stops the optional integrations with other server mods. This class holds no
 * type of any of them: each integration lives in its own class, which the JVM loads only
 * after the mod is known to be present, so Scrapbook loads and works without them. A
 * missing or incompatible class ({@link LinkageError}) switches the integration off with
 * one log line.
 */
final class Integrations {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    private static boolean blueMapRunning;

    private Integrations() {
    }

    /** The service is listening. Runs on the service's start thread, never the server thread. */
    static synchronized void started(ScrapbookServer service, BlueMapOptions options) {
        if (!options.enabled()) {
            LOG.info("Scrapbook: BlueMap markers disabled in {}", ServerSettings.FILE_NAME);
            return;
        }
        if (!ModList.get().isLoaded("bluemap")) {
            return;
        }
        try {
            BlueMapIntegration.start(service, options);
            blueMapRunning = true;
        } catch (LinkageError e) {
            LOG.warn("Scrapbook: BlueMap is installed but its API cannot be used ({}): no map markers", e.toString());
        } catch (RuntimeException e) {
            LOG.warn("Scrapbook: BlueMap integration failed to start, no map markers", e);
        }
    }

    /** The server is stopping (before the service stops). */
    static synchronized void stopping() {
        if (!blueMapRunning) {
            return;
        }
        blueMapRunning = false;
        try {
            BlueMapIntegration.stop();
        } catch (LinkageError | RuntimeException e) {
            LOG.debug("Scrapbook: BlueMap integration did not stop cleanly: {}", e.toString());
        }
    }
}
