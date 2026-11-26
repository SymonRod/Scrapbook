package tech.serod.scrapbook.api.model;

/**
 * Result of an upload: {@code created} is false when the service already had an
 * identical file from the same player (200 instead of 201).
 */
public record UploadResult(Screenshot screenshot, boolean created) {
}
