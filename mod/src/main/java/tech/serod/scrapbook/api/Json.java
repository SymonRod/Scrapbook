package tech.serod.scrapbook.api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/** Shared Gson setup: ISO 8601 UTC dates as in the contract. */
public final class Json {
    /** Skips {@code null} values. */
    public static final Gson GSON = builder().create();
    /** Also writes {@code null} values (PATCH needs it to remove the caption). */
    public static final Gson GSON_WITH_NULLS = builder().serializeNulls().create();

    private Json() {
    }

    private static GsonBuilder builder() {
        return new GsonBuilder().disableHtmlEscaping().registerTypeAdapter(Instant.class, new InstantAdapter());
    }

    /** Formats an instant as {@code 2026-11-26T20:15:03Z}. */
    public static String formatInstant(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.SECONDS));
    }

    /** Parses an ISO 8601 instant; an explicit offset instead of {@code Z} is accepted too. */
    public static Instant parseInstant(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return OffsetDateTime.parse(text).toInstant();
        }
    }

    private static final class InstantAdapter extends TypeAdapter<Instant> {
        @Override
        public void write(JsonWriter out, Instant value) throws IOException {
            if (value == null) {
                out.nullValue();
            } else {
                out.value(formatInstant(value));
            }
        }

        @Override
        public Instant read(JsonReader in) throws IOException {
            if (in.peek() == JsonToken.NULL) {
                in.nextNull();
                return null;
            }
            String text = in.nextString();
            try {
                return parseInstant(text);
            } catch (DateTimeParseException e) {
                throw new IOException("Invalid date: " + text, e);
            }
        }
    }
}
