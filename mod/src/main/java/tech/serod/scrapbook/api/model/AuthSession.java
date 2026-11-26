package tech.serod.scrapbook.api.model;

import java.time.Instant;

/** Response of {@code POST /auth/verify}. The token must never be logged. */
public record AuthSession(String token, Instant expiresAt, PlayerRef player) {
    @Override
    public String toString() {
        // Keeps the token out of logs by accident.
        return "AuthSession[player=" + player + ", expiresAt=" + expiresAt + "]";
    }
}
