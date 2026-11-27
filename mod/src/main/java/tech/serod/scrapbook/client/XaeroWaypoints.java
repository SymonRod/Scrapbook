package tech.serod.scrapbook.client;

import java.util.concurrent.atomic.AtomicBoolean;
import net.neoforged.fml.ModList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.WorldInfo;

/**
 * Optional Xaero's Minimap integration: adds a waypoint at the place where a screenshot
 * was taken.
 *
 * <p>This class never touches Xaero types, so it is safe to load without Xaero. All the
 * Xaero calls live in {@link XaeroWaypointsImpl}, which is only loaded after the
 * {@code ModList} check, and any linkage error or exception coming out of it (Xaero's
 * internals change between versions) is logged once and turns the integration off for the
 * rest of the session instead of crashing.
 *
 * <p>Call only on the client main thread: Xaero's waypoint data is not synchronised.
 */
public final class XaeroWaypoints {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    static final String MOD_ID = "xaerominimap";

    private static final AtomicBoolean BROKEN = new AtomicBoolean();

    /** Outcome of {@link #add}. */
    public enum Result {
        /** The waypoint was created. */
        ADDED,
        /** A waypoint with the same name and position already exists there. */
        ALREADY_ADDED,
        /** Xaero has no minimap session (not in a world). */
        NO_SESSION,
        /**
         * Xaero has no (or more than one) waypoint world for that dimension on this server:
         * it only creates them when the player visits a dimension, and we never guess.
         */
        DIMENSION_UNKNOWN,
        /** Xaero is present but its API did not behave as expected. */
        FAILED
    }

    private XaeroWaypoints() {
    }

    /** True if Xaero's Minimap is installed and its integration has not failed. */
    public static boolean isAvailable() {
        return !BROKEN.get() && ModList.get().isLoaded(MOD_ID);
    }

    /**
     * Adds a waypoint named {@code name} at {@code world}, in the dimension of {@code world},
     * in the current waypoint set of that dimension.
     */
    public static Result add(WorldInfo world, String name) {
        if (!isAvailable() || world == null || world.dimension() == null) {
            return Result.FAILED;
        }
        try {
            return XaeroWaypointsImpl.add(world, name);
        } catch (LinkageError | RuntimeException e) {
            if (BROKEN.compareAndSet(false, true)) {
                LOGGER.warn("Xaero's Minimap integration disabled: its API is not what Scrapbook expects", e);
            }
            return Result.FAILED;
        }
    }
}
