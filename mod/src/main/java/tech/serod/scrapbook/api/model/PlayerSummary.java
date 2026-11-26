package tech.serod.scrapbook.api.model;

/** An entry of {@code GET /players}. */
public record PlayerSummary(String uuid, String name, int publicCount) {
}
