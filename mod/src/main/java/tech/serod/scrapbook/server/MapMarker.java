package tech.serod.scrapbook.server;

/**
 * A screenshot as a point on a map: what an integration needs to draw it, with no map
 * library types.
 *
 * @param id         marker id inside its set (the screenshot id)
 * @param dimension  resource id of the dimension, e.g. {@code minecraft:overworld}
 * @param label      short plain text (no angle brackets)
 * @param detailHtml HTML for the popup, already escaped
 */
public record MapMarker(String id, String dimension, double x, double y, double z, String label, String detailHtml) {
}
