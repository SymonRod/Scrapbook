package tech.serod.scrapbook.api.model;

import com.google.gson.annotations.SerializedName;
import java.time.Instant;

/** The contract's {@code Screenshot} object. */
public record Screenshot(
        String id,
        PlayerRef owner,
        @SerializedName("public") boolean isPublic,
        String caption,
        Instant takenAt,
        Instant uploadedAt,
        int width,
        int height,
        long sizeBytes,
        WorldInfo world,
        MediaUrls urls) {
}
