package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ServerConfigTest {
    @Test
    void defaultsMatchTheContract() {
        ServerConfig c = ServerConfig.builder(Path.of("data")).build();
        assertEquals(8102, c.port());
        assertEquals("0.0.0.0", c.bindAddress());
        assertEquals("Scrapbook", c.title());
        assertEquals(25 * ServerConfig.MB, c.maxUploadBytes());
        assertEquals(5120 * ServerConfig.MB, c.quotaBytes());
        assertEquals(30, c.ratePerMinute());
        assertEquals(20, c.authRatePerMinute());
        assertEquals(30, c.tokenDays());
        assertEquals("https://sessionserver.mojang.com", c.sessionUrl());
        assertFalse(c.authInsecure());
        assertEquals(List.of("127.0.0.1", "::1"), c.trustedProxies());
        assertEquals(Duration.ofSeconds(60), c.challengeTtl());
        assertEquals(40_000_000L, c.maxImagePixels());
        assertEquals(64 * 1024, c.maxJsonBytes());
    }

    @Test
    void valuesAreCleaned() {
        ServerConfig c = ServerConfig.builder(Path.of("data")).title("  My Server ").sessionUrl("http://fake/")
                .publicUrl("https://s.example.com/").bindAddress(" ").title("x".repeat(150)).build();
        assertEquals("x".repeat(100), c.title());
        assertEquals("http://fake", c.sessionUrl());
        assertEquals("https://s.example.com", c.publicUrl());
        assertEquals("0.0.0.0", c.bindAddress());
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder(Path.of("d")).port(70000).build());
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder(Path.of("d")).ratePerMinute(0).build());
    }

    @Test
    void uuidNormalization() {
        assertEquals("069a79f4-44e9-4726-a5be-fca90e38aaf5", ServerConfig.normalizeUuid("069A79F444E94726A5BEFCA90E38AAF5"));
        assertEquals("069a79f4-44e9-4726-a5be-fca90e38aaf5", ServerConfig.normalizeUuid(" 069a79f4-44e9-4726-a5be-fca90e38aaf5 "));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.normalizeUuid("nope"));
    }
}
