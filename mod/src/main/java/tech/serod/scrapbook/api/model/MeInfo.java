package tech.serod.scrapbook.api.model;

/** Response of {@code GET /me}. */
public record MeInfo(PlayerRef player, int count, long usedBytes, long quotaBytes, long maxUploadBytes) {
}
