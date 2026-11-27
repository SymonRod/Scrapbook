package tech.serod.scrapbook.neoforge;

import java.util.List;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * {@code config/scrapbook-server.toml}: settings of the embedded service. Registered only on
 * a dedicated server, so clients never create the file.
 */
final class ServerSettings {
    static final String FILE_NAME = "scrapbook-server.toml";

    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();

    static final ModConfigSpec.BooleanValue ENABLED = B
            .comment("Run the Scrapbook service inside this server (API, media and web gallery).")
            .define("enabled", true);
    static final ModConfigSpec.IntValue PORT = B
            .comment("TCP port of the service. Put an HTTPS reverse proxy in front of it: the mod accepts",
                    "https:// addresses only (http:// just for localhost).")
            .defineInRange("port", 8102, 1, 65535);
    static final ModConfigSpec.ConfigValue<String> BIND_ADDRESS = B
            .comment("Address to listen on: 0.0.0.0 for every interface, 127.0.0.1 when the proxy runs on this machine.")
            .define("bindAddress", "0.0.0.0");
    static final ModConfigSpec.ConfigValue<String> DATA_DIR = B
            .comment("Storage folder (JSON metadata and media), relative to the server folder unless absolute.")
            .define("dataDir", "scrapbook");
    static final ModConfigSpec.ConfigValue<String> TITLE = B
            .comment("Title shown by the web gallery.")
            .define("title", "Scrapbook");
    static final ModConfigSpec.BooleanValue RESTRICT_TO_KNOWN_PLAYERS = B
            .comment("Only players listed in usercache.json (players who joined this server) may sign in.",
                    "A player who signed in once stays allowed. false: anyone with a Minecraft account.")
            .define("restrictToKnownPlayers", true);
    static final ModConfigSpec.ConfigValue<String> USERCACHE = B
            .comment("Path of the usercache.json to read; empty means this server's own.")
            .define("usercache", "");
    static final ModConfigSpec.ConfigValue<List<? extends String>> ADMIN_UUIDS = B
            .comment("UUIDs of the players who may delete any screenshot.")
            .defineListAllowEmpty("adminUuids", List.of(), () -> "", o -> o instanceof String);
    static final ModConfigSpec.IntValue MAX_UPLOAD_MB = B
            .comment("Largest screenshot file, in MB.")
            .defineInRange("maxUploadMb", 25, 1, 1024);
    static final ModConfigSpec.IntValue QUOTA_MB = B
            .comment("Space per player (sum of the originals), in MB.")
            .defineInRange("quotaMb", 5120, 1, Integer.MAX_VALUE);
    static final ModConfigSpec.IntValue RATE_PER_MINUTE = B
            .comment("Uploads per minute per player.")
            .defineInRange("ratePerMinute", 30, 1, 100_000);
    static final ModConfigSpec.IntValue AUTH_RATE_PER_MINUTE = B
            .comment("Authentication requests (challenge and verify together) per minute per client IP address.")
            .defineInRange("authRatePerMinute", 20, 1, 100_000);
    static final ModConfigSpec.IntValue TOKEN_DAYS = B
            .comment("Token lifetime in days.")
            .defineInRange("tokenDays", 30, 1, 3650);
    static final ModConfigSpec.ConfigValue<List<? extends String>> TRUSTED_PROXIES = B
            .comment("Reverse proxies whose X-Forwarded-For header is trusted (IP addresses or CIDR ranges).")
            .defineListAllowEmpty("trustedProxies", List.of("127.0.0.1", "::1"), () -> "", o -> o instanceof String);
    static final ModConfigSpec.ConfigValue<String> PUBLIC_URL = B
            .comment("External address of the gallery, e.g. https://scrapbook.example.com (used by integrations).")
            .define("publicUrl", "");
    static final ModConfigSpec.ConfigValue<String> BLUEMAP_URL = B
            .comment("External address of BlueMap, e.g. https://map.example.com. The web gallery then offers",
                    "\"Show on map\" for screenshots with a position.")
            .define("blueMapUrl", "");
    static final ModConfigSpec.ConfigValue<String> SESSION_URL = B
            .comment("Minecraft session server. Change it only for testing.")
            .define("sessionUrl", "https://sessionserver.mojang.com");
    static final ModConfigSpec.BooleanValue AUTH_INSECURE = B
            .comment("DEVELOPMENT ONLY: accept any player name without asking Mojang. Never in production.")
            .define("authInsecure", false);

    static final ModConfigSpec.BooleanValue BLUEMAP_ENABLED = B
            .comment("BlueMap integration (only if BlueMap is installed): public screenshots with a position",
                    "become markers on its maps. Without publicUrl the markers have no pictures.")
            .define("blueMapMarkers", true);
    static final ModConfigSpec.ConfigValue<String> BLUEMAP_LABEL = B
            .comment("Name of the marker set in the BlueMap menu.")
            .define("blueMapMarkerSetLabel", "Scrapbook");
    static final ModConfigSpec.BooleanValue BLUEMAP_DEFAULT_HIDDEN = B
            .comment("The marker set starts switched off in the BlueMap menu (players can turn it on).")
            .define("blueMapMarkersDefaultHidden", false);

    static final ModConfigSpec SPEC = B.build();

    private ServerSettings() {
    }
}
