package tech.serod.scrapbook.client.ui;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.api.model.ScreenshotPage;
import tech.serod.scrapbook.client.ScrapbookServices;

/**
 * Paged list behind one tab ("Mine" or "Everyone"). Used from the main thread only;
 * pages arrive in the background.
 */
final class GalleryFeed {
    private static final int PAGE_SIZE = 40;

    final boolean mine;
    final List<Screenshot> items = new ArrayList<>();
    private String nextCursor;
    private boolean loading;
    private boolean exhausted;
    private boolean loadedOnce;
    private Component error;
    private int generation;
    /** Grid scroll position, kept when the screen is resized. */
    double scroll;
    /** Notified when the content changes. */
    Runnable onChange = () -> {
    };

    GalleryFeed(boolean mine) {
        this.mine = mine;
    }

    boolean isLoading() {
        return loading;
    }

    boolean hasMore() {
        return !exhausted;
    }

    boolean loadedOnce() {
        return loadedOnce;
    }

    Component error() {
        return error;
    }

    /** Loads the next page, unless one is already loading or there was an error. */
    void loadMore() {
        if (loading || exhausted || error != null) {
            return;
        }
        ScrapbookServices services = ScrapbookServices.get();
        loading = true;
        int gen = generation;
        String cursor = nextCursor;
        services.async(() -> services.api().list(mine, null, PAGE_SIZE, cursor)).whenComplete((page, err) -> {
            if (gen != generation) {
                return;
            }
            loading = false;
            loadedOnce = true;
            if (err != null) {
                error = Texts.error(err);
            } else {
                append(page);
            }
            onChange.run();
        });
    }

    private void append(ScreenshotPage page) {
        for (Screenshot s : page.items()) {
            // Avoids duplicates if the list changed between two pages.
            if (indexOf(s.id()) < 0) {
                items.add(s);
            }
        }
        nextCursor = page.nextCursor();
        exhausted = nextCursor == null || page.items().isEmpty();
    }

    /** Starts over. */
    void refresh() {
        generation++;
        items.clear();
        nextCursor = null;
        loading = false;
        exhausted = false;
        loadedOnce = false;
        error = null;
        scroll = 0;
        onChange.run();
        loadMore();
    }

    int indexOf(String id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    void replace(Screenshot updated) {
        int i = indexOf(updated.id());
        if (i >= 0) {
            items.set(i, updated);
            onChange.run();
        }
    }

    void remove(String id) {
        int i = indexOf(id);
        if (i >= 0) {
            items.remove(i);
            onChange.run();
        }
    }
}
