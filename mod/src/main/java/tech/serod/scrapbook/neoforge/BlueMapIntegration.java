package tech.serod.scrapbook.neoforge;

import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.server.BlueMapOptions;
import tech.serod.scrapbook.server.MapMarker;
import tech.serod.scrapbook.server.MarkerHtml;
import tech.serod.scrapbook.server.MarkerSync;
import tech.serod.scrapbook.server.ScrapbookServer;

/**
 * The only class that touches BlueMap types (BlueMapAPI 2.7, compile-time only). It is
 * loaded only by {@link Integrations}, after BlueMap is known to be installed.
 *
 * <p>BlueMap can come up before or after the Scrapbook service, and it reloads on its own
 * ({@code /bluemap reload}): both orders end the same way, because
 * {@code BlueMapAPI.onEnable} calls back at once when BlueMap is already running, and again
 * after every reload, and {@link MarkerSync#attach} rebuilds every marker from the
 * service's current list.
 */
final class BlueMapIntegration {
    private static final Logger LOG = LoggerFactory.getLogger("scrapbook");
    static final String SET_ID = "scrapbook";

    private static ScrapbookServer service;
    private static MarkerSync sync;
    private static Consumer<BlueMapAPI> onEnable;
    private static Consumer<BlueMapAPI> onDisable;

    private BlueMapIntegration() {
    }

    static synchronized void start(ScrapbookServer s, BlueMapOptions options) {
        if (service != null) {
            return;
        }
        String publicUrl = MarkerHtml.usableBase(s.config().publicUrl());
        if (publicUrl == null) {
            LOG.warn("Scrapbook: publicUrl is not set (or not http/https): BlueMap markers show text only,"
                    + " without pictures");
        }
        service = s;
        sync = new MarkerSync(s::publicScreenshotsWithWorld, info -> MarkerHtml.marker(info, publicUrl));
        s.addListener(sync);
        MarkerSync mine = sync;
        onEnable = api -> enable(api, s, mine, options);
        onDisable = api -> disable(s, mine);
        // Both call back immediately on this thread if BlueMap is already enabled.
        BlueMapAPI.onEnable(onEnable);
        BlueMapAPI.onDisable(onDisable);
    }

    static synchronized void stop() {
        if (service == null) {
            return;
        }
        BlueMapAPI.unregisterListener(onEnable);
        BlueMapAPI.unregisterListener(onDisable);
        service.removeListener(sync);
        sync.close();
        service.setBlueMapMaps(Map.of());
        service = null;
        sync = null;
    }

    private static void enable(BlueMapAPI api, ScrapbookServer s, MarkerSync mine, BlueMapOptions options) {
        try {
            Board board = new Board(api, options);
            s.setBlueMapMaps(board.mapIds());
            mine.attach(board);
            LOG.info("Scrapbook: BlueMap {} found, markers on {} map(s)", api.getBlueMapVersion(),
                    board.mapCount());
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Scrapbook: could not set up the BlueMap markers", e);
        }
    }

    private static void disable(ScrapbookServer s, MarkerSync mine) {
        mine.detach();
        s.setBlueMapMaps(Map.of());
    }

    /**
     * The marker sets of one BlueMap run, one per map. A map shows the screenshots of the
     * dimension of its world: BlueMap's world id is {@code <save folder>#<dimension id>}.
     */
    static final class Board implements MarkerSync.Board {
        private final BlueMapAPI api;
        private final BlueMapOptions options;

        Board(BlueMapAPI api, BlueMapOptions options) {
            this.api = api;
            this.options = options;
        }

        static String dimensionOf(BlueMapMap map) {
            BlueMapWorld world = map.getWorld();
            String id = world == null ? null : world.getId();
            int hash = id == null ? -1 : id.lastIndexOf('#');
            return hash < 0 ? null : id.substring(hash + 1);
        }

        int mapCount() {
            return api.getMaps().size();
        }

        /** Dimension id to map id; if several maps show a dimension, the first one wins. */
        Map<String, String> mapIds() {
            Map<String, String> out = new LinkedHashMap<>();
            for (BlueMapMap map : api.getMaps()) {
                String dim = dimensionOf(map);
                if (dim != null) {
                    out.putIfAbsent(dim, map.getId());
                }
            }
            return out;
        }

        private MarkerSet newSet() {
            return new MarkerSet(options.label(), true, options.defaultHidden());
        }

        private static POIMarker poi(MapMarker m) {
            POIMarker p = new POIMarker(m.label(), new Vector3d(m.x(), m.y(), m.z()));
            p.setDetail(m.detailHtml());
            return p;
        }

        @Override
        public void replaceAll(Collection<MapMarker> markers) {
            for (BlueMapMap map : api.getMaps()) {
                String dim = dimensionOf(map);
                MarkerSet set = newSet();
                for (MapMarker m : markers) {
                    if (m.dimension().equals(dim)) {
                        set.put(m.id(), poi(m));
                    }
                }
                // One put: the old set (if any) is swapped for the complete new one.
                map.getMarkerSets().put(SET_ID, set);
            }
        }

        @Override
        public void put(MapMarker m) {
            for (BlueMapMap map : api.getMaps()) {
                if (m.dimension().equals(dimensionOf(map))) {
                    MarkerSet set = map.getMarkerSets().get(SET_ID);
                    if (set == null) {
                        set = newSet();
                        map.getMarkerSets().put(SET_ID, set);
                    }
                    set.put(m.id(), poi(m));
                }
            }
        }

        @Override
        public void remove(String id) {
            for (BlueMapMap map : api.getMaps()) {
                MarkerSet set = map.getMarkerSets().get(SET_ID);
                if (set != null) {
                    set.remove(id);
                }
            }
        }

        @Override
        public void clear() {
            for (BlueMapMap map : api.getMaps()) {
                map.getMarkerSets().remove(SET_ID);
            }
        }
    }
}
