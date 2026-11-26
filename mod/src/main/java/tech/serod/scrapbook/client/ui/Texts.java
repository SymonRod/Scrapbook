package tech.serod.scrapbook.client.ui;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import tech.serod.scrapbook.api.ApiException;

/** Formatted texts: errors, dates, sizes. */
public final class Texts {
    /** Error codes of the contract, each with its own translated text. */
    private static final Set<String> KNOWN_CODES = Set.of("bad_request", "unauthorized", "forbidden",
            "player_not_allowed", "not_found", "too_large", "quota_exceeded", "unsupported_media", "rate_limited",
            "session_unavailable");

    private Texts() {
    }

    /**
     * Readable text for an error (also when wrapped in a {@code CompletionException}).
     * Service errors are shown through the mod's own translations of their {@code code};
     * the service's {@code message} is never shown.
     */
    public static Component error(Throwable t) {
        Throwable e = t;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null) {
            e = e.getCause();
        }
        if (!(e instanceof ApiException api)) {
            return Component.translatable("scrapbook.error.unexpected");
        }
        return switch (api.kind()) {
            case NOT_CONFIGURED -> Component.translatable("scrapbook.error.not_configured");
            case NETWORK -> Component.translatable("scrapbook.error.network");
            case LOCAL_FILE -> Component.translatable("scrapbook.error.local_file");
            case INVALID_RESPONSE -> Component.translatable("scrapbook.error.invalid_response");
            case HTTP -> {
                if (api.code() != null && KNOWN_CODES.contains(api.code())) {
                    yield Component.translatable("scrapbook.error." + api.code());
                }
                yield api.status() >= 500
                        ? Component.translatable("scrapbook.error.server", api.status())
                        : Component.translatable("scrapbook.error.http", api.status());
            }
        };
    }

    /**
     * Caption ready to display: formatting codes and any stray {@code §} removed, so a
     * caption cannot fake colours or styles. Empty string if there is none.
     */
    public static String caption(String raw) {
        if (raw == null) {
            return "";
        }
        String plain = ChatFormatting.stripFormatting(raw);
        return plain == null ? "" : plain.replace("§", "").strip();
    }

    /** The game's locale ({@code en_us} → {@code en-US}). */
    public static Locale locale() {
        try {
            String code = Minecraft.getInstance().getLanguageManager().getSelected();
            return Locale.forLanguageTag(code.replace('_', '-'));
        } catch (RuntimeException e) {
            return Locale.getDefault();
        }
    }

    /** Date and time in the local time zone, short format of the game's language. */
    public static String dateTime(Instant instant) {
        if (instant == null) {
            return "";
        }
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale())
                .withZone(ZoneId.systemDefault()).format(instant);
    }

    /** Size in KB/MB with the decimal separator of the game's language. */
    public static String size(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(locale(), "%.0f KB", bytes / 1024.0);
        }
        return String.format(locale(), "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
