package tech.serod.scrapbook.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IntegrationsApiTest extends TestEnv {
    @Test
    void noBlueMapConfigured() throws Exception {
        start();
        Resp r = get("/api/v1/integrations");
        assertEquals(200, r.status());
        assertTrue(r.json().get("blueMap").isJsonNull());
        assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"));
    }

    @Test
    void mapsAppearWhenBlueMapIsKnown() throws Exception {
        start(b -> b.blueMapUrl("https://map.example.com/"));
        JsonObject bm = get("/api/v1/integrations").json().getAsJsonObject("blueMap");
        assertEquals("https://map.example.com", bm.get("url").getAsString());
        assertTrue(bm.getAsJsonObject("maps").keySet().isEmpty(), "BlueMap not loaded yet");

        server.setBlueMapMaps(Map.of("minecraft:overworld", "overworld", "minecraft:the_nether", "nether"));
        bm = get("/api/v1/integrations").json().getAsJsonObject("blueMap");
        assertEquals("overworld", bm.getAsJsonObject("maps").get("minecraft:overworld").getAsString());
        assertEquals("nether", bm.getAsJsonObject("maps").get("minecraft:the_nether").getAsString());

        server.setBlueMapMaps(Map.of());
        assertTrue(get("/api/v1/integrations").json().getAsJsonObject("blueMap").getAsJsonObject("maps").keySet().isEmpty());
    }

    @Test
    void unusableUrlIsNotOffered() throws Exception {
        start(b -> b.blueMapUrl("javascript:alert(1)"));
        assertTrue(get("/api/v1/integrations").json().get("blueMap").isJsonNull());
    }

    @Test
    void getOnly() throws Exception {
        start();
        assertEquals(405, postJson("/api/v1/integrations", "{}").status());
    }
}
