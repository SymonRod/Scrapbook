package tech.serod.scrapbook.server;

/**
 * Where a screenshot was taken.
 *
 * @param dimension resource id, e.g. {@code minecraft:overworld}
 * @param biome     resource id, or {@code null} when the client did not send it
 */
public record WorldPosition(String dimension, double x, double y, double z, double yaw, double pitch, String biome) {
}
