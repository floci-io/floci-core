package io.floci.core.identity;

import io.floci.core.config.LegacyKey;
import io.floci.core.storage.WalDialect;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The values core needs from the emulator that are not configuration: they name the emulator rather than tune it.
 * Implemented once per emulator and found with {@link java.util.ServiceLoader} (see the package documentation), so an
 * implementation needs a public no-argument constructor and no injection.
 */
public interface EmulatorIdentity {

    /**
     * The prefix of every config key of the emulator: {@code floci}, {@code floci-az}, {@code floci-gcp} or
     * {@code floci-oci}. Core's keys are read under it ({@code <prefix>.storage.mode}), and it names the data
     * directory's lock file, {@code .<prefix>.lock}.
     */
    String configPrefix();

    /**
     * The prefix of the environment variables that set the emulator's config keys, such as {@code FLOCI_OCI_}: by
     * default the config prefix in upper case, dashes as underscores, with a trailing underscore, which is how
     * SmallRye Config spells a key as an environment variable.
     */
    default String envPrefix() {
        return configPrefix().toUpperCase(Locale.ROOT).replace('-', '_') + "_";
    }

    /**
     * The directory init hooks are read from when {@code init-hooks.dir} is not set, such as
     * {@code /etc/floci-oci/init}; each phase has a sub-directory ({@code boot.d}, {@code start.d}, ...).
     */
    Path defaultInitHookRoot();

    /**
     * Further init-hook directories read after {@link #defaultInitHookRoot()}, for compatibility with another tool's
     * layout (floci-aws reads {@code /etc/localstack/init}). None by default.
     */
    default List<Path> compatInitHookRoots() {
        return List.of();
    }

    /**
     * Environment variables init-hook scripts get beside the emulator's own ones, for compatibility with another
     * tool's settings (floci-aws passes its LocalStack settings on as {@code FLOCI_*}). A variable already set keeps
     * its value. None by default.
     *
     * @param environment the emulator's own environment
     */
    default Map<String, String> initHookEnvironment(Map<String, String> environment) {
        return Map.of();
    }

    /**
     * The {@link WalDialect} of the write-ahead logs the emulator wrote before it used floci-core:
     * {@link WalDialect#AWS_CBOR} for floci-aws, {@link WalDialect#AZURE_BINARY} for floci-az,
     * {@link WalDialect#PUT_DELETE} for floci-gcp and floci-oci.
     */
    WalDialect walDialect();

    /**
     * The config keys the emulator still accepts in place of core's canonical ones, beside {@link LegacyKey#SHARED}.
     * Each is read with a deprecation warning, once per key. None by default.
     */
    default List<LegacyKey> legacyKeys() {
        return List.of();
    }
}
