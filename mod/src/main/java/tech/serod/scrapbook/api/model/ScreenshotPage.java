package tech.serod.scrapbook.api.model;

import java.util.List;

/** One page of {@code GET /screenshots}. {@code nextCursor} is {@code null} on the last one. */
public record ScreenshotPage(List<Screenshot> items, String nextCursor) {
    public ScreenshotPage {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
