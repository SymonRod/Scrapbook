package tech.serod.scrapbook.api;

/**
 * The player's side of the handshake. In game it is backed by Mojang's session
 * service; in tests by a fake.
 */
public interface SessionAuthenticator {
    /** Name of the player of the current session. */
    String username();

    /**
     * Tells Mojang that the player is joining "server" {@code serverId}, like a client
     * joining an online-mode server. Called off the render thread.
     */
    void joinServer(String serverId) throws Exception;
}
