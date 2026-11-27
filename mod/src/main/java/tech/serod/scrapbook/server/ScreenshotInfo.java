package tech.serod.scrapbook.server;

import java.time.Instant;

/**
 * Immutable snapshot of a screenshot, for integrations (see {@link ScreenshotListener}).
 *
 * @param world      {@code null} for screenshots uploaded without position
 * @param caption    {@code null} when there is none
 */
public record ScreenshotInfo(
        String id,
        String ownerUuid,
        String ownerName,
        boolean isPublic,
        String caption,
        Instant takenAt,
        Instant uploadedAt,
        int width,
        int height,
        long sizeBytes,
        WorldPosition world) {

    /** Path of a media variant relative to the service base, e.g. {@code /media/<id>/thumb.jpg}. */
    public String mediaPath(String variant) {
        return "/media/" + id + "/" + variant;
    }
}
