package tech.serod.scrapbook.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.regex.Pattern;

/** Validation of incoming values: captions, upload metadata, cursors. */
final class Validation {
    static final int CAPTION_MAX = 200;
    static final Pattern ISO = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$");
    static final Pattern RESOURCE = Pattern.compile("^[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,128}$");
    private static final double COORD_LIMIT = 1e9;

    /** A value was rejected; the message names the field. */
    static final class Invalid extends Exception {
        Invalid(String message) {
            super(message);
        }
    }

    record Meta(String takenAt, boolean isPublic, String caption, WorldPosition world) {
    }

    private Validation() {
    }

    /**
     * Cleans a caption: NFC, "§" removed (Minecraft formatting codes), trimmed; control,
     * format, surrogate and private-use characters rejected; empty becomes null.
     */
    static String cleanCaption(JsonElement value) throws Invalid {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new Invalid("caption must be a string");
        }
        String s = Normalizer.normalize(value.getAsString(), Normalizer.Form.NFC).replace("§", "");
        s = strip(s);
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.PRIVATE_USE) {
                throw new Invalid("caption contains characters that are not allowed");
            }
            i += Character.charCount(cp);
        }
        if (s.codePointCount(0, s.length()) > CAPTION_MAX) {
            throw new Invalid("caption is longer than " + CAPTION_MAX + " characters");
        }
        return s.isEmpty() ? null : s;
    }

    private static boolean space(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    private static String strip(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && space(s.codePointAt(a))) {
            a += Character.charCount(s.codePointAt(a));
        }
        while (b > a && space(s.codePointBefore(b))) {
            b -= Character.charCount(s.codePointBefore(b));
        }
        return s.substring(a, b);
    }

    /** ISO 8601 date (offset or Z; without one it is UTC), returned as {@code 2026-11-26T20:15:03Z}. */
    static String takenAt(JsonElement value) throws Invalid {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new Invalid("takenAt");
        }
        String text = value.getAsString().strip();
        Instant instant;
        try {
            instant = Instant.parse(text);
        } catch (DateTimeParseException e1) {
            try {
                instant = OffsetDateTime.parse(text).toInstant();
            } catch (DateTimeParseException e2) {
                try {
                    instant = LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
                } catch (DateTimeParseException e3) {
                    throw new Invalid("takenAt");
                }
            }
        }
        int year = instant.atOffset(ZoneOffset.UTC).getYear();
        if (year < 2009 || year > 2100) {
            throw new Invalid("takenAt");
        }
        return Store.iso(instant);
    }

    private static double coordinate(JsonObject o, String name, boolean required) throws Invalid {
        JsonElement v = o.get(name);
        if (v == null || v.isJsonNull()) {
            if (required) {
                throw new Invalid("world." + name);
            }
            return 0;
        }
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) {
            throw new Invalid("world." + name);
        }
        double d = v.getAsDouble();
        if (!Double.isFinite(d) || Math.abs(d) > COORD_LIMIT) {
            throw new Invalid("world." + name);
        }
        return d;
    }

    static WorldPosition world(JsonElement value) throws Invalid {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (!value.isJsonObject()) {
            throw new Invalid("world");
        }
        JsonObject o = value.getAsJsonObject();
        JsonElement dim = o.get("dimension");
        if (dim == null || !dim.isJsonPrimitive() || !dim.getAsJsonPrimitive().isString()
                || !RESOURCE.matcher(dim.getAsString()).matches()) {
            throw new Invalid("world.dimension");
        }
        String biome = null;
        JsonElement b = o.get("biome");
        if (b != null && !b.isJsonNull()) {
            if (!b.isJsonPrimitive() || !b.getAsJsonPrimitive().isString() || !RESOURCE.matcher(b.getAsString()).matches()) {
                throw new Invalid("world.biome");
            }
            biome = b.getAsString();
        }
        return new WorldPosition(dim.getAsString(), coordinate(o, "x", true), coordinate(o, "y", true),
                coordinate(o, "z", true), coordinate(o, "yaw", false), coordinate(o, "pitch", false), biome);
    }

    /** Strict boolean: JSON true or false only. */
    static boolean strictBool(JsonElement v, String field) throws Invalid {
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) {
            throw new Invalid(field);
        }
        return v.getAsBoolean();
    }

    /** The {@code meta} part of an upload. */
    static Meta meta(String text) throws Invalid {
        JsonObject o;
        try {
            JsonElement e = JsonParser.parseString(text);
            if (!e.isJsonObject()) {
                throw new Invalid("meta");
            }
            o = e.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new Invalid("meta");
        }
        String takenAt = takenAt(o.get("takenAt"));
        boolean isPublic = o.has("public") ? strictBool(o.get("public"), "public") : false;
        String caption = cleanCaption(o.get("caption"));
        WorldPosition world = world(o.get("world"));
        return new Meta(takenAt, isPublic, caption, world);
    }

    // ------------------------------------------------------------------ cursors

    static String encodeCursor(String takenAt, String id) {
        JsonArray a = new JsonArray();
        a.add(takenAt);
        a.add(id);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(a.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** {takenAt, id}; throws Invalid if the cursor is not one of ours. */
    static String[] decodeCursor(String cursor) throws Invalid {
        try {
            if (cursor.length() > 200) {
                throw new Invalid("cursor");
            }
            String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            JsonElement e = JsonParser.parseString(text);
            JsonArray a = e.getAsJsonArray();
            if (a.size() != 2) {
                throw new Invalid("cursor");
            }
            JsonPrimitive t = a.get(0).getAsJsonPrimitive();
            JsonPrimitive i = a.get(1).getAsJsonPrimitive();
            if (!t.isString() || !i.isString() || !ISO.matcher(t.getAsString()).matches()
                    || !Store.ID.matcher(i.getAsString()).matches()) {
                throw new Invalid("cursor");
            }
            return new String[] {t.getAsString(), i.getAsString()};
        } catch (RuntimeException e) {
            throw new Invalid("cursor");
        }
    }
}
