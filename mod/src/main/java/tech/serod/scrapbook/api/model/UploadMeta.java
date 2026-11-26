package tech.serod.scrapbook.api.model;

import com.google.gson.annotations.SerializedName;
import java.time.Instant;

/** The {@code meta} part of an upload. {@code caption} and {@code world} may be {@code null}. */
public record UploadMeta(Instant takenAt, @SerializedName("public") boolean isPublic, String caption, WorldInfo world) {
}
