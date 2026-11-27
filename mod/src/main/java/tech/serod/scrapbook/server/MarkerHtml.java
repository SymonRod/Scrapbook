package tech.serod.scrapbook.server;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Builds the map marker of a public screenshot: label and popup HTML. Captions and player
 * names are user input, so everything that goes into the HTML is escaped here.
 *
 * <p>With a usable {@code publicUrl} the popup shows the thumbnail (linked to the full
 * image), caption, author, date and a link to the gallery. Without one it is text only:
 * map pages cannot reach the images, so no broken pictures are shown.
 */
public final class MarkerHtml {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final int LABEL_MAX = 60;

    private MarkerHtml() {
    }

    /**
     * The marker for a screenshot, or {@code null} when it has no position.
     *
     * @param publicUrl the gallery's external address; blank or not http(s) means text only
     */
    public static MapMarker marker(ScreenshotInfo s, String publicUrl) {
        WorldPosition w = s.world();
        if (w == null || w.dimension() == null) {
            return null;
        }
        return new MapMarker(s.id(), w.dimension(), w.x(), w.y(), w.z(), label(s), detail(s, usableBase(publicUrl)));
    }

    /** The base URL without a trailing slash, or {@code null} if it is empty or not http(s). */
    public static String usableBase(String publicUrl) {
        if (publicUrl == null) {
            return null;
        }
        String u = publicUrl.strip();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        String lower = u.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://") ? u : null;
    }

    /** Caption, or "Screenshot by NAME"; no angle brackets, because some map UIs render labels as HTML. */
    static String label(ScreenshotInfo s) {
        String text = s.caption() != null && !s.caption().isBlank() ? s.caption().strip()
                : "Screenshot by " + name(s);
        text = text.replace('<', ' ').replace('>', ' ').replaceAll("\\s+", " ").strip();
        if (text.length() > LABEL_MAX) {
            text = text.substring(0, LABEL_MAX - 1).stripTrailing() + "…";
        }
        return text;
    }

    static String detail(ScreenshotInfo s, String base) {
        StringBuilder h = new StringBuilder("<div class=\"scrapbook-marker\" style=\"max-width:260px\">");
        if (base != null) {
            String full = escape(base + s.mediaPath("view.jpg"));
            h.append("<a href=\"").append(full).append("\" target=\"_blank\" rel=\"noopener\">")
                    .append("<img src=\"").append(escape(base + s.mediaPath("thumb.jpg")))
                    .append("\" alt=\"").append(escape(label(s)))
                    .append("\" loading=\"lazy\" style=\"display:block;width:100%;height:auto;border-radius:4px\"></a>");
        }
        if (s.caption() != null && !s.caption().isBlank()) {
            h.append("<div class=\"scrapbook-caption\" style=\"margin-top:6px;font-weight:bold\">")
                    .append(escape(s.caption().strip())).append("</div>");
        }
        h.append("<div class=\"scrapbook-meta\" style=\"margin-top:4px\">by ").append(escape(name(s)))
                .append(" &middot; <time datetime=\"").append(escape(s.takenAt().toString())).append("\">")
                .append(DATE.format(s.takenAt())).append(" UTC</time></div>");
        if (base != null) {
            h.append("<div class=\"scrapbook-links\" style=\"margin-top:4px\"><a href=\"")
                    .append(escape(base + s.mediaPath("view.jpg")))
                    .append("\" target=\"_blank\" rel=\"noopener\">Full image</a> &middot; <a href=\"")
                    .append(escape(base + "/#" + s.id()))
                    .append("\" target=\"_blank\" rel=\"noopener\">Open in the gallery</a></div>");
        }
        return h.append("</div>").toString();
    }

    private static String name(ScreenshotInfo s) {
        return s.ownerName() == null || s.ownerName().isBlank() ? "unknown player" : s.ownerName();
    }

    /** Escapes text for HTML content and double-quoted attributes. */
    static String escape(String text) {
        StringBuilder b = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
