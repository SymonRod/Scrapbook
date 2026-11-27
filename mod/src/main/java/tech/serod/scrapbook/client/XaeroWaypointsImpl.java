package tech.serod.scrapbook.client;

import java.io.IOException;
import java.util.Locale;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.WorldInfo;
import xaero.common.minimap.waypoints.Waypoint;
import xaero.hud.minimap.BuiltInHudModules;
import xaero.hud.minimap.module.MinimapSession;
import xaero.hud.minimap.waypoint.WaypointColor;
import xaero.hud.minimap.waypoint.WaypointPurpose;
import xaero.hud.minimap.waypoint.set.WaypointSet;
import xaero.hud.minimap.world.MinimapWorld;

/**
 * The Xaero calls (built against Xaero's Minimap 26.5.0). Only {@link XaeroWaypoints}
 * may reference this class, and only after checking that the mod is loaded.
 */
final class XaeroWaypointsImpl {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    private static final int MAX_NAME = 40;

    private XaeroWaypointsImpl() {
    }

    static XaeroWaypoints.Result add(WorldInfo pos, String rawName) {
        MinimapSession session = BuiltInHudModules.MINIMAP.getCurrentSession();
        if (session == null) {
            return XaeroWaypoints.Result.NO_SESSION;
        }
        MinimapWorld target = findWorld(session, pos.dimension());
        if (target == null) {
            return XaeroWaypoints.Result.DIMENSION_UNKNOWN;
        }
        String name = cleanName(rawName);
        int x = (int) Math.floor(pos.x());
        int y = (int) Math.floor(pos.y());
        int z = (int) Math.floor(pos.z());

        // "Already added": same name and block in any set of that world.
        for (WaypointSet set : target.getIterableWaypointSets()) {
            for (Waypoint w : set.getWaypoints()) {
                if (w.getX() == x && w.getY() == y && w.getZ() == z && name.equals(w.getName())) {
                    return XaeroWaypoints.Result.ALREADY_ADDED;
                }
            }
        }

        String initials = new String(Character.toChars(name.codePointAt(0))).toUpperCase(Locale.ROOT);
        Waypoint waypoint = new Waypoint(x, y, z, name, initials, WaypointColor.AQUA, WaypointPurpose.NORMAL,
                false, true);
        target.getCurrentWaypointSet().add(waypoint);
        try {
            session.getWorldManagerIO().saveWorld(target);
        } catch (IOException e) {
            // The waypoint is already live; Xaero will write it again on its next save.
            LOGGER.warn("Could not save the Xaero waypoint file", e);
        }
        return XaeroWaypoints.Result.ADDED;
    }

    /**
     * The waypoint world for {@code dimension}: the current one if it is in that dimension,
     * otherwise the only world of the current server/save container that is. Null if there is
     * none or the choice would be ambiguous (several multiworld-detection worlds).
     */
    private static MinimapWorld findWorld(MinimapSession session, String dimension) {
        ResourceLocation dim = ResourceLocation.tryParse(dimension);
        MinimapWorld current = session.getWorldManager().getCurrentWorld();
        if (dim == null || current == null) {
            return null;
        }
        if (isDimension(current, dim)) {
            return current;
        }
        MinimapWorld found = null;
        for (MinimapWorld w : current.getContainer().getWorlds()) {
            if (isDimension(w, dim)) {
                if (found != null) {
                    return null;
                }
                found = w;
            }
        }
        return found;
    }

    private static boolean isDimension(MinimapWorld world, ResourceLocation dim) {
        return world.getDimId() != null && dim.equals(world.getDimId().location());
    }

    /** Single line without the characters Xaero's file format uses as separators. */
    private static String cleanName(String raw) {
        String s = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}:§]", " ").strip();
        if (s.isEmpty()) {
            s = "Screenshot";
        }
        if (s.codePointCount(0, s.length()) > MAX_NAME) {
            s = s.substring(0, s.offsetByCodePoints(0, MAX_NAME - 1)).stripTrailing() + "…";
        }
        return s;
    }
}
