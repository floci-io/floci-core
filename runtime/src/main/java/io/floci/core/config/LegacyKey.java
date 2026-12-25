package io.floci.core.config;

import java.io.Serializable;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A config key an emulator still accepts in place of a canonical one. Both names are relative to the emulator's
 * prefix ({@code tls.aws-https-port} for {@code floci.tls.aws-https-port}). A {@code *} segment matches one segment of
 * any name and stands for the same text on both sides: {@code storage.services.*.flush-interval-ms} maps
 * {@code storage.services.sqs.flush-interval-ms} to {@code storage.services.sqs.flush-interval}.
 *
 * @param legacy     the key as the emulator spelled it
 * @param canonical  the key core reads
 * @param conversion how a legacy value becomes a canonical one, when their units differ
 */
public record LegacyKey(String legacy, String canonical, Conversion conversion) implements Serializable {

    /** Rows every emulator shares. */
    public static final List<LegacyKey> SHARED = List.of(
            new LegacyKey("services.docker-network", "docker.network", Conversion.NONE));

    /** How a legacy value is turned into the canonical key's value. */
    public enum Conversion {
        /** The value is used as it is. */
        NONE,
        /** A number of milliseconds becomes a {@link Duration}. */
        MILLIS_TO_DURATION,
        /** A number of seconds becomes a {@link Duration}. */
        SECONDS_TO_DURATION;

        /**
         * The canonical value for {@code value}. A duration is written in ISO-8601 ({@code PT5S}), which every
         * {@code Duration} converter reads; a value that is not a whole number is passed on unchanged, so the
         * converter reports it against the key.
         */
        public String apply(String value) {
            if (this == NONE || value == null) {
                return value;
            }
            long amount;
            try {
                amount = Long.parseLong(value.strip());
            } catch (NumberFormatException notANumber) {
                return value;
            }
            return (this == MILLIS_TO_DURATION ? Duration.ofMillis(amount) : Duration.ofSeconds(amount)).toString();
        }
    }

    public LegacyKey {
        Objects.requireNonNull(legacy, "legacy");
        Objects.requireNonNull(canonical, "canonical");
        Objects.requireNonNull(conversion, "conversion");
        if (wildcards(legacy) != wildcards(canonical)) {
            throw new IllegalArgumentException("A legacy key and its canonical key have the same * segments: "
                    + legacy + " -> " + canonical);
        }
    }

    /** A row that keeps the value as it is. */
    public LegacyKey(String legacy, String canonical) {
        this(legacy, canonical, Conversion.NONE);
    }

    /** The legacy name for {@code canonicalName}, when this row covers it. */
    public Optional<String> legacyFor(String canonicalName) {
        return translate(canonical, legacy, canonicalName);
    }

    /** The canonical name for {@code legacyName}, when this row covers it. */
    public Optional<String> canonicalFor(String legacyName) {
        return translate(legacy, canonical, legacyName);
    }

    private static Optional<String> translate(String from, String to, String name) {
        if (!from.contains("*")) {
            return from.equals(name) ? Optional.of(to) : Optional.empty();
        }
        Matcher matcher = Pattern.compile(Pattern.quote(from).replace("*", "\\E([^.]+)\\Q")).matcher(name);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String[] parts = to.split("\\*", -1);
        StringBuilder result = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            result.append(matcher.group(i)).append(parts[i]);
        }
        return Optional.of(result.toString());
    }

    private static long wildcards(String key) {
        return key.chars().filter(c -> c == '*').count();
    }
}
