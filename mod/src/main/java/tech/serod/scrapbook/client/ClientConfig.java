package tech.serod.scrapbook.client;

import java.util.List;
import net.neoforged.neoforge.common.ModConfigSpec;
import tech.serod.scrapbook.api.BaseUrls;

/** {@code config/scrapbook-client.toml}. Entry names are the ones in the contract. */
public final class ClientConfig {
    public static final String FILE_NAME = "scrapbook-client.toml";

    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> BASE_URL = BUILDER
            .comment("Address of the Scrapbook service, without /api/v1 (for example https://scrapbook.example.com).",
                    "Must use https://; http:// is accepted only for localhost, 127.0.0.1 and [::1].",
                    "While empty (or not valid) the mod does nothing on its own.")
            .define("baseUrl", "");

    public static final ModConfigSpec.ConfigValue<List<? extends String>> SERVER_ADDRESSES = BUILDER
            .comment("Minecraft servers where screenshots are uploaded automatically (host names or addresses,",
                    "case-insensitive, port ignored). Empty: any multiplayer server.")
            .defineListAllowEmpty("serverAddresses", List.of(), () -> "", o -> o instanceof String);

    public static final ModConfigSpec.BooleanValue AUTO_UPLOAD = BUILDER
            .comment("Upload every new screenshot taken in multiplayer automatically")
            .define("autoUpload", true);

    public static final ModConfigSpec.BooleanValue SHARE_BY_DEFAULT = BUILDER
            .comment("If true new screenshots start public, otherwise private")
            .define("shareByDefault", false);

    public static final ModConfigSpec SPEC = BUILDER.build();

    private ClientConfig() {
    }

    // Values are read with a fallback to the default: before the file is loaded
    // ModConfigSpec throws, and nothing may escape from here.

    public static String baseUrl() {
        try {
            return BASE_URL.get();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** State of the configured service address. */
    public static BaseUrls.Status baseUrlStatus() {
        return BaseUrls.check(baseUrl());
    }

    /** True if a usable service address is set (https, or http on loopback). */
    public static boolean isConfigured() {
        return baseUrlStatus() == BaseUrls.Status.OK;
    }

    public static List<? extends String> serverAddresses() {
        try {
            return SERVER_ADDRESSES.get();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    public static boolean autoUpload() {
        try {
            return AUTO_UPLOAD.get();
        } catch (RuntimeException e) {
            return true;
        }
    }

    public static boolean shareByDefault() {
        try {
            return SHARE_BY_DEFAULT.get();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
