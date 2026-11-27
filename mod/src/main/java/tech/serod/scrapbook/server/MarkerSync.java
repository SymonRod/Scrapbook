package tech.serod.scrapbook.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps map markers in step with the public screenshots. The map side sits behind
 * {@link Board} (BlueMap in production, a fake in tests); this class knows nothing about it.
 *
 * <p>Thread-safe: listener events arrive on the Scrapbook events thread, {@link #attach}
 * and {@link #detach} on the map plugin's threads. One lock orders all of them, so a
 * board is never updated by two threads at once, and an attach (full rebuild from the
 * current list) never interleaves with a live update. Nothing here blocks: the source is
 * an in-memory list and board calls only touch in-memory map state.
 */
public final class MarkerSync implements ScreenshotListener {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");

    /** Where the markers are shown: every map that displays the dimension of a marker. */
    public interface Board {
        /** Replaces everything this integration shows with exactly {@code markers}. */
        void replaceAll(Collection<MapMarker> markers);

        /** Adds a marker, or replaces the one with the same id. */
        void put(MapMarker marker);

        /** Removes a marker if present. */
        void remove(String id);

        /** Removes everything this integration put on the maps. */
        void clear();
    }

    private final Supplier<List<ScreenshotInfo>> source;
    private final Function<ScreenshotInfo, MapMarker> factory;
    private Board board;

    /**
     * @param source  the public screenshots that have a position
     * @param factory screenshot to marker; may return {@code null} to skip one
     */
    public MarkerSync(Supplier<List<ScreenshotInfo>> source, Function<ScreenshotInfo, MapMarker> factory) {
        this.source = source;
        this.factory = factory;
    }

    /** The map plugin became available (or reloaded): show every current marker on {@code b}. */
    public synchronized void attach(Board b) {
        board = b;
        List<MapMarker> all = new ArrayList<>();
        for (ScreenshotInfo s : source.get()) {
            MapMarker m = s.isPublic() ? factory.apply(s) : null;
            if (m != null) {
                all.add(m);
            }
        }
        try {
            b.replaceAll(all);
        } catch (RuntimeException e) {
            LOG.warn("Scrapbook: could not place the map markers: {}", e.toString());
        }
    }

    /** Events were dropped: rebuild every marker from the current list, if attached. */
    @Override
    public synchronized void eventsLost() {
        if (board != null) {
            attach(board);
        }
    }

    /** The map plugin went away (its maps are gone with it): stop updating the old board. */
    public synchronized void detach() {
        board = null;
    }

    /** Detaches and removes the markers from the maps, if still attached. */
    public synchronized void close() {
        Board b = board;
        board = null;
        if (b != null) {
            try {
                b.clear();
            } catch (RuntimeException e) {
                LOG.debug("Scrapbook: clearing map markers failed: {}", e.toString());
            }
        }
    }

    @Override
    public synchronized void published(ScreenshotInfo s) {
        put(s);
    }

    @Override
    public synchronized void captionChanged(ScreenshotInfo s) {
        put(s);
    }

    @Override
    public synchronized void unpublished(ScreenshotInfo s) {
        remove(s);
    }

    @Override
    public synchronized void deleted(ScreenshotInfo s) {
        remove(s);
    }

    private void put(ScreenshotInfo s) {
        MapMarker m = s.isPublic() ? factory.apply(s) : null;
        if (board == null || m == null) {
            return;
        }
        try {
            board.put(m);
        } catch (RuntimeException e) {
            LOG.warn("Scrapbook: could not update a map marker: {}", e.toString());
        }
    }

    private void remove(ScreenshotInfo s) {
        if (board == null) {
            return;
        }
        try {
            board.remove(s.id());
        } catch (RuntimeException e) {
            LOG.warn("Scrapbook: could not remove a map marker: {}", e.toString());
        }
    }
}
