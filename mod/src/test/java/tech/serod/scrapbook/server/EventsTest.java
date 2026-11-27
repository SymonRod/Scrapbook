package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventsTest {
    @TempDir
    Path tmp;

    static Store.Shot shot(int i) {
        return new Store.Shot("shot" + String.format("%08d", i), "u", true, null, "2026-11-26T20:15:03Z",
                "2026-11-26T20:15:05Z", 1, 1, 1, "sha" + i, null);
    }

    @Test
    void droppedEventsAreLoggedAndFollowedByOneResync() throws Exception {
        Store store = new Store(tmp, Clock.systemUTC());
        store.load();
        Events events = new Events(4);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch lost = new CountDownLatch(1);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        events.add(new ScreenshotListener() {
            @Override
            public void published(ScreenshotInfo s) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                calls.add(s.id());
            }

            @Override
            public void eventsLost() {
                calls.add("lost");
                lost.countDown();
            }
        });
        try {
            // The listener is stuck on the first event: the queue (4) fills up, the rest is dropped.
            for (int i = 0; i < 20; i++) {
                events.changed(store, null, shot(i));
            }
            assertEquals(15, events.dropped());
            release.countDown();
            assertTrue(lost.await(5, TimeUnit.SECONDS));
            Thread.sleep(200);
            // Every queued event first, then exactly one resync.
            assertEquals(List.of(shot(0).id(), shot(1).id(), shot(2).id(), shot(3).id(), shot(4).id(), "lost"), calls);
        } finally {
            events.executor().shutdownNow();
        }
    }

    @Test
    void noResyncWithoutDrops() throws Exception {
        Store store = new Store(tmp, Clock.systemUTC());
        store.load();
        Events events = new Events(4);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        events.add(new ScreenshotListener() {
            @Override
            public void published(ScreenshotInfo s) {
                calls.add(s.id());
            }

            @Override
            public void eventsLost() {
                calls.add("lost");
            }
        });
        try {
            events.changed(store, null, shot(1));
            Thread.sleep(300);
            assertEquals(List.of(shot(1).id()), calls);
        } finally {
            events.executor().shutdownNow();
        }
    }
}
