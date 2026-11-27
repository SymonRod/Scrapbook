package tech.serod.scrapbook.api.model;

/** Paths of the variants, relative to the service base. The mod itself uses the PNG ones. */
public record MediaUrls(String thumbPng, String thumbJpeg, String viewJpeg, String original) {
}
