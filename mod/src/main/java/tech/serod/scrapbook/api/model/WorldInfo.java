package tech.serod.scrapbook.api.model;

/** Position in the world when the screenshot was taken. {@code biome} may be missing. */
public record WorldInfo(String dimension, double x, double y, double z, float yaw, float pitch, String biome) {
}
