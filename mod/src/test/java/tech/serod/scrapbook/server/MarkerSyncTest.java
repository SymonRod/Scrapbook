package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MarkerSyncTest {
    /** Records what the "map" shows. */
    static class FakeBoard implements MarkerSync.Board {
        final Map<String, MapMarker> shown = new LinkedHashMap<>();
        boolean cleared;
        int rebuilds;

        @Override
        public void replaceAll(Collection<MapMarker> markers) {
            rebuilds++;
            shown.clear();
            markers.forEach(m -> shown.put(m.id(), m));
        }

        @Override
        public void put(MapMarker m) {
            shown.put(m.id(), m);
        }

        @Override
        public void remove(String id) {
            shown.remove(id);
        }

        @Override
        public void clear() {
            cleared = true;
            shown.clear();
        }
    }

    final List<ScreenshotInfo> store = new ArrayList<>();
    final MarkerSync sync = new MarkerSync(() -> List.copyOf(store), s -> MarkerHtml.marker(s, "https://s.example.com"));

    static ScreenshotInfo shot(String id, boolean pub, String caption, boolean withWorld) {
        return new ScreenshotInfo(id, "u", "Steve", pub, caption, Instant.parse("2026-11-26T20:15:03Z"),
                Instant.parse("2026-11-26T20:15:05Z"), 10, 10, 1,
                withWorld ? new WorldPosition("minecraft:overworld", 1, 2, 3, 0, 0, null) : null);
    }

    @Test
    void attachBuildsFromCurrentList() {
        store.add(shot("a", true, "A", true));
        store.add(shot("b", true, null, true));
        FakeBoard board = new FakeBoard();
        sync.attach(board);
        assertEquals(List.of("a", "b"), List.copyOf(board.shown.keySet()));
        assertEquals("A", board.shown.get("a").label());
    }

    @Test
    void liveEvents() {
        FakeBoard board = new FakeBoard();
        sync.attach(board);
        assertTrue(board.shown.isEmpty());

        sync.published(shot("a", true, "first", true));
        assertEquals("first", board.shown.get("a").label());
        sync.captionChanged(shot("a", true, "second", true));
        assertEquals("second", board.shown.get("a").label());
        assertTrue(board.shown.get("a").detailHtml().contains("second"));
        sync.published(shot("nopos", true, null, false));
        assertEquals(1, board.shown.size(), "no position, no marker");
        sync.unpublished(shot("a", false, "second", true));
        assertTrue(board.shown.isEmpty());
        sync.published(shot("b", true, null, true));
        sync.deleted(shot("b", true, null, true));
        assertTrue(board.shown.isEmpty());
    }

    @Test
    void eventsBeforeAttachAreCoveredByTheRebuild() {
        // The map plugin is not up yet: events are dropped, and the rebuild catches up.
        sync.published(shot("a", true, "A", true));
        store.add(shot("a", true, "A", true));
        FakeBoard board = new FakeBoard();
        sync.attach(board);
        assertEquals(1, board.shown.size());
    }

    @Test
    void reloadRebuildsOnTheNewBoardAndIgnoresTheOldOne() {
        store.add(shot("a", true, "A", true));
        FakeBoard first = new FakeBoard();
        sync.attach(first);
        sync.detach(); // map plugin disabled: its maps are gone
        store.add(shot("b", true, "B", true));
        sync.published(shot("b", true, "B", true));
        assertEquals(List.of("a"), List.copyOf(first.shown.keySet()), "detached board is left alone");

        FakeBoard second = new FakeBoard();
        sync.attach(second);
        assertEquals(List.of("a", "b"), List.copyOf(second.shown.keySet()));
        sync.deleted(shot("a", true, "A", true));
        assertEquals(List.of("b"), List.copyOf(second.shown.keySet()));
    }

    @Test
    void closeClearsOnceAndStopsUpdates() {
        FakeBoard board = new FakeBoard();
        sync.attach(board);
        sync.published(shot("a", true, "A", true));
        sync.close();
        assertTrue(board.cleared);
        sync.published(shot("b", true, "B", true));
        assertTrue(board.shown.isEmpty());
        sync.close(); // harmless twice
    }

    @Test
    void aFailingBoardDoesNotBreakTheListener() {
        MarkerSync.Board bad = new FakeBoard() {
            @Override
            public void put(MapMarker m) {
                throw new IllegalStateException("boom");
            }
        };
        sync.attach(bad);
        sync.published(shot("a", true, "A", true));
        sync.unpublished(shot("a", false, "A", true));
        assertNull(((FakeBoard) bad).shown.get("a"));
    }

    @Test
    void concurrentEventsAndAttaches() throws Exception {
        FakeBoard board = new FakeBoard();
        Thread events = new Thread(() -> {
            for (int i = 0; i < 2000; i++) {
                sync.published(shot("s" + (i % 20), true, "c" + i, true));
                sync.unpublished(shot("s" + (i % 20), false, null, true));
            }
        });
        Thread attaches = new Thread(() -> {
            for (int i = 0; i < 200; i++) {
                sync.attach(board);
            }
        });
        events.start();
        attaches.start();
        events.join();
        attaches.join();
        assertTrue(board.shown.isEmpty(), "everything was unpublished again");
    }

    @Test
    void eventsLostRebuildsFromTheCurrentList() {
        store.add(shot("a", true, "A", true));
        store.add(shot("b", true, "B", true));
        FakeBoard board = new FakeBoard();
        sync.attach(board);
        // Changes whose events were dropped.
        store.remove(0);
        store.add(shot("c", true, "C", true));
        sync.eventsLost();
        assertEquals(List.of("b", "c"), List.copyOf(board.shown.keySet()));
        assertEquals(2, board.rebuilds);
        // Not attached: nothing to do.
        sync.detach();
        sync.eventsLost();
        assertEquals(2, board.rebuilds);
    }
}
