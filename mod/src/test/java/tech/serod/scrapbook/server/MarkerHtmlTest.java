package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class MarkerHtmlTest {
    static final WorldPosition WORLD = new WorldPosition("minecraft:the_nether", 10.5, 64, -3, 0, 0, null);

    static ScreenshotInfo shot(String caption, String owner, WorldPosition world) {
        return new ScreenshotInfo("abc123def456ghij", "00000000-0000-0000-0000-000000000001", owner, true, caption,
                Instant.parse("2026-11-26T20:15:03Z"), Instant.parse("2026-11-26T20:15:05Z"), 1920, 1080, 1000, world);
    }

    @Test
    void noPositionNoMarker() {
        assertNull(MarkerHtml.marker(shot("x", "Steve", null), "https://s.example.com"));
    }

    @Test
    void fullMarker() {
        MapMarker m = MarkerHtml.marker(shot("The first mech", "Steve", WORLD), "https://s.example.com/");
        assertEquals("abc123def456ghij", m.id());
        assertEquals("minecraft:the_nether", m.dimension());
        assertEquals(10.5, m.x());
        assertEquals(64, m.y());
        assertEquals(-3, m.z());
        assertEquals("The first mech", m.label());
        String h = m.detailHtml();
        assertTrue(h.contains("<img src=\"https://s.example.com/media/abc123def456ghij/thumb.jpg\""), h);
        assertTrue(h.contains("<a href=\"https://s.example.com/media/abc123def456ghij/view.jpg\""), h);
        assertTrue(h.contains("https://s.example.com/#abc123def456ghij"), h);
        assertTrue(h.contains("The first mech"), h);
        assertTrue(h.contains("by Steve"), h);
        assertTrue(h.contains("2026-11-26 20:15 UTC"), h);
    }

    @Test
    void userInputIsEscaped() {
        String evil = "<script>alert(1)</script>\"onerror='x'&";
        MapMarker m = MarkerHtml.marker(shot(evil, "<img src=x onerror=alert(2)>", WORLD), "https://s.example.com");
        String h = m.detailHtml();
        assertFalse(h.contains("<script"), h);
        assertFalse(h.contains("<img src=x"), h);
        assertFalse(h.contains("\"onerror"), h);
        assertTrue(h.contains("&lt;script&gt;alert(1)&lt;/script&gt;&quot;onerror=&#39;x&#39;&amp;"), h);
        assertTrue(h.contains("by &lt;img src=x onerror=alert(2)&gt;"), h);
        assertFalse(m.label().contains("<"), m.label());
        assertFalse(m.label().contains(">"), m.label());
        // The alt text carries the caption inside an attribute: quotes must be escaped there too.
        assertFalse(h.contains("alt=\"<"), h);
    }

    @Test
    void textOnlyWithoutPublicUrl() {
        for (String url : new String[] {"", "  ", null, "javascript:alert(1)", "ftp://x"}) {
            MapMarker m = MarkerHtml.marker(shot("Hi", "Steve", WORLD), url);
            assertFalse(m.detailHtml().contains("<img"), url);
            assertFalse(m.detailHtml().contains("<a "), url);
            assertTrue(m.detailHtml().contains("Hi"));
            assertTrue(m.detailHtml().contains("by Steve"));
        }
    }

    @Test
    void labelFallbackAndLength() {
        assertEquals("Screenshot by Steve", MarkerHtml.marker(shot(null, "Steve", WORLD), "").label());
        assertEquals("Screenshot by Steve", MarkerHtml.marker(shot("  ", "Steve", WORLD), "").label());
        String longText = "x".repeat(200);
        assertEquals(60, MarkerHtml.marker(shot(longText, "Steve", WORLD), "").label().length());
    }

    @Test
    void usableBase() {
        assertEquals("https://a.example.com", MarkerHtml.usableBase(" https://a.example.com// "));
        assertEquals("HTTP://a", MarkerHtml.usableBase("HTTP://a"));
        assertNull(MarkerHtml.usableBase("a.example.com"));
    }
}
