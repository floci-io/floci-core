package io.floci.core.config;

import io.floci.core.identity.EmulatorIdentities;
import io.floci.core.identity.EmulatorIdentity;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Reads the emulator's config keys before CDI and SmallRye Config's interceptors are available, for the configuration
 * sources that must run first (each emulator's TLS source). It looks in system properties, then environment
 * variables, as those sources always have (a blank value counts as unset), and then in the same legacy keys
 * {@link LegacyKeysInterceptor} accepts.
 * {@code application.yml} is not visible here.
 */
public final class PreCdiConfig {

    private final String prefix;
    private final String envPrefix;
    private final LegacyKeys keys;
    private final UnaryOperator<String> properties;
    private final UnaryOperator<String> environment;

    PreCdiConfig(EmulatorIdentity identity, UnaryOperator<String> properties, UnaryOperator<String> environment) {
        this.prefix = identity.configPrefix() + ".";
        this.envPrefix = identity.envPrefix();
        this.keys = LegacyKeys.of(identity);
        this.properties = properties;
        this.environment = environment;
    }

    /** Reads the running emulator's keys from this JVM's system properties and environment. */
    public static PreCdiConfig current() {
        return new PreCdiConfig(EmulatorIdentities.current(), System::getProperty, System::getenv);
    }

    /**
     * The value of {@code key}, relative to the emulator's prefix ({@code tls.https-port}), or of a legacy key the
     * emulator accepts for it, converted to the canonical key's unit.
     */
    public Optional<String> get(String key) {
        String name = prefix + key;
        List<LegacyKeys.Match> matches = keys.legacyFor(name);
        // Source by source, as the interceptor ranks them: a legacy system property beats a canonical env var.
        for (UnaryOperator<String> source : List.of(properties, environmentSource())) {
            String value = read(source, name);
            if (value != null) {
                return Optional.of(value);
            }
            for (LegacyKeys.Match match : matches) {
                String legacy = read(source, match.legacyName());
                if (legacy != null) {
                    LegacyKeys.warnOnce(match);
                    return Optional.of(match.row().conversion().apply(legacy));
                }
            }
        }
        return Optional.empty();
    }

    /** The value of {@code key} as {@link #get(String)} finds it, or {@code defaultValue}. */
    public String get(String key, String defaultValue) {
        return get(key).orElse(defaultValue);
    }

    /** The full name of {@code key}: the emulator's prefix, a dot, the key. */
    public String name(String key) {
        return prefix + key;
    }

    private UnaryOperator<String> environmentSource() {
        return name -> environment.apply(envPrefix + environmentName(name.substring(prefix.length())));
    }

    /** A blank value counts as unset, as the configuration sources that read this way always treated it. */
    private static String read(UnaryOperator<String> source, String name) {
        String value = source.apply(name);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * How SmallRye Config spells {@code name} as an environment variable: every character other than a letter or a
     * digit becomes an underscore, and letters are upper case ({@code floci-oci.tls.https-port} is
     * {@code FLOCI_OCI_TLS_HTTPS_PORT}).
     */
    static String environmentName(String name) {
        StringBuilder result = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            result.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        return result.toString().toUpperCase(Locale.ROOT);
    }
}
