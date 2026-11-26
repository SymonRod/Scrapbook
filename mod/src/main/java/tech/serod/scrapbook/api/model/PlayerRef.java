package tech.serod.scrapbook.api.model;

/** A player as the service describes it: dashed UUID and last seen name. */
public record PlayerRef(String uuid, String name) {
}
