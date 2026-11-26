package tech.serod.scrapbook.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import tech.serod.scrapbook.api.SessionAuthenticator;

/** The player's side of the handshake, with the game's Mojang session. */
final class MinecraftSessionAuthenticator implements SessionAuthenticator {
    @Override
    public String username() {
        return Minecraft.getInstance().getUser().getName();
    }

    @Override
    public void joinServer(String serverId) throws Exception {
        Minecraft mc = Minecraft.getInstance();
        User user = mc.getUser();
        // The access token only goes to the session service, never to the logs.
        mc.getMinecraftSessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
    }
}
