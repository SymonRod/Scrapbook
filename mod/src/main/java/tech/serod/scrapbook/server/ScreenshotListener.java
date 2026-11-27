package tech.serod.scrapbook.server;

/**
 * Notified when the public face of a screenshot changes. Calls arrive in order on a
 * dedicated service thread (never the Minecraft server thread, never an HTTP worker):
 * an implementation that has to touch game state must hand the work over to the server
 * thread itself. Exceptions are logged and ignored.
 */
public interface ScreenshotListener {
    /** The screenshot became public (uploaded as public, or published later). */
    default void published(ScreenshotInfo screenshot) {
    }

    /** The screenshot was public and was made private. */
    default void unpublished(ScreenshotInfo screenshot) {
    }

    /** The screenshot was deleted; {@code screenshot.isPublic()} tells whether it was public. */
    default void deleted(ScreenshotInfo screenshot) {
    }

    /** The caption of a public screenshot changed (it may now be {@code null}). */
    default void captionChanged(ScreenshotInfo screenshot) {
    }

    /**
     * Some events were dropped because the listeners were not keeping up (the queue is
     * bounded). Called once the backlog is gone: rebuild from
     * {@link ScrapbookServer#publicScreenshotsWithWorld}, which is up to date.
     */
    default void eventsLost() {
    }
}
