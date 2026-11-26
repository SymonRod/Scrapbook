package tech.serod.scrapbook.client.ui;

import com.mojang.authlib.yggdrasil.ProfileResult;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.PlayerSkin;
import tech.serod.scrapbook.client.ScrapbookServices;

/**
 * Player skins, to draw their heads. If the player is in the server's player list, that
 * skin is used; otherwise the profile is fetched from Mojang in the background (once per
 * game session) and the default skin is shown meanwhile.
 */
final class SkinHeads {
    private static final Map<UUID, CompletableFuture<PlayerSkin>> CACHE = new ConcurrentHashMap<>();

    private SkinHeads() {
    }

    static PlayerSkin get(String uuidText) {
        UUID uuid;
        try {
            uuid = UUID.fromString(uuidText);
        } catch (RuntimeException e) {
            return DefaultPlayerSkin.get(new UUID(0L, 0L));
        }
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener connection = mc.getConnection();
        if (connection != null) {
            PlayerInfo info = connection.getPlayerInfo(uuid);
            if (info != null) {
                return info.getSkin();
            }
        }
        PlayerSkin fallback = DefaultPlayerSkin.get(uuid);
        CompletableFuture<PlayerSkin> future = CACHE.computeIfAbsent(uuid, SkinHeads::load);
        return future.getNow(fallback);
    }

    private static CompletableFuture<PlayerSkin> load(UUID uuid) {
        Minecraft mc = Minecraft.getInstance();
        ScrapbookServices services = ScrapbookServices.get();
        return CompletableFuture
                .supplyAsync(() -> mc.getMinecraftSessionService().fetchProfile(uuid, false), services.network())
                .thenComposeAsync((ProfileResult result) -> result != null
                        ? mc.getSkinManager().getOrLoad(result.profile())
                        : CompletableFuture.completedFuture(DefaultPlayerSkin.get(uuid)), mc)
                .exceptionally(e -> DefaultPlayerSkin.get(uuid));
    }
}
