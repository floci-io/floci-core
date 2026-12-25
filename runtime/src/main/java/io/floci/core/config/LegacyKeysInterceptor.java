package io.floci.core.config;

import io.smallrye.config.ConfigSourceInterceptor;
import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.Priorities;
import jakarta.annotation.Priority;

import java.io.Serial;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Answers a canonical config key from a legacy key the emulator still accepts, with a deprecation warning once per
 * key, so a user's existing configuration keeps working after a key moves.
 *
 * <p>The legacy value is used when the canonical key has no value, or when the legacy value comes from a source of
 * higher ordinal (an environment variable over {@code application.yml}); a canonical key set at the same or a higher
 * ordinal wins, and a blank legacy value counts as unset. Values are converted when the units differ
 * ({@link LegacyKey.Conversion}), after any expression in them is expanded. A profile's key ({@code %dev.}) maps
 * like the key itself.
 * {@link #iterateNames(ConfigSourceInterceptorContext)} renames each legacy key to its canonical name, so config
 * mappings never see the legacy key as unknown.
 *
 * <p>Installed by {@link LegacyKeysConfigBuilder} during Quarkus application configuration, after the identity provider
 * is compiled. A plain SmallRye config builder can install this interceptor with {@code withInterceptors}.
 * The priority places it inside the expression interceptor, so an expression naming the canonical key also sees a
 * legacy value.
 */
@Priority(Priorities.LIBRARY + 200 - 5)
public class LegacyKeysInterceptor implements ConfigSourceInterceptor {

    @Serial
    private static final long serialVersionUID = 1L;

    private final LegacyKeys keys;

    public LegacyKeysInterceptor() {
        this(LegacyKeys.current());
    }

    LegacyKeysInterceptor(LegacyKeys keys) {
        this.keys = keys;
    }

    @Override
    public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
        ConfigValue value = context.proceed(name);
        String profile = profileOf(name);
        LegacyKeys.Match selected = null;
        for (LegacyKeys.Match match : keys.legacyFor(name.substring(profile.length()))) {
            String legacyName = profile + match.legacyName();
            ConfigValue legacy = context.proceed(legacyName);
            if (legacy == null || legacy.getValue() == null || legacy.getValue().isBlank()) {
                continue;
            }
            if (value == null || value.getValue() == null
                    || legacy.getConfigSourceOrdinal() > value.getConfigSourceOrdinal()) {
                value = legacy;
                selected = match;
            }
        }
        if (selected == null) {
            return value;
        }
        LegacyKeys.warnOnce(selected);
        return value.withName(name).withValue(convert(context, selected, profile + selected.legacyName(),
                value.getValue()));
    }

    @Override
    public Iterator<String> iterateNames(ConfigSourceInterceptorContext context) {
        Set<String> names = new LinkedHashSet<>();
        Iterator<String> iterator = context.iterateNames();
        while (iterator.hasNext()) {
            String name = iterator.next();
            String profile = profileOf(name);
            names.add(keys.canonicalFor(name.substring(profile.length())).map(canonical -> profile + canonical)
                    .orElse(name));
        }
        return names.iterator();
    }

    /**
     * {@code raw} in the canonical key's unit. This interceptor runs inside the expression interceptor, so a value
     * such as {@code ${FLOCI_X_MS:5000}} arrives unexpanded; it is expanded first, or the conversion would pass it
     * through and the canonical key would read {@code 5000} in its own unit.
     */
    private static String convert(ConfigSourceInterceptorContext context, LegacyKeys.Match match, String legacyName,
                                  String raw) {
        LegacyKey.Conversion conversion = match.row().conversion();
        if (conversion == LegacyKey.Conversion.NONE || !raw.contains("${")) {
            return conversion.apply(raw);
        }
        ConfigValue expanded = context.restart(legacyName);
        return conversion.apply(expanded == null || expanded.getValue() == null ? raw : expanded.getValue());
    }

    /** The {@code %profile.} prefix of {@code name}, or an empty string: a profile's legacy key maps like the key. */
    private static String profileOf(String name) {
        if (!name.startsWith("%")) {
            return "";
        }
        int dot = name.indexOf('.');
        return dot < 0 ? "" : name.substring(0, dot + 1);
    }
}
