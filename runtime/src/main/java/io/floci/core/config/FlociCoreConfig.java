package io.floci.core.config;

import java.util.Optional;

/**
 * The configuration core reads, under the emulator's own prefix ({@code floci}, {@code floci-az}, {@code floci-gcp},
 * {@code floci-oci}). Each emulator's root {@code @ConfigMapping} extends it and keeps its prefix; a group the emulator
 * extends with keys of its own is declared there with a covariant return ({@code StorageConfig storage()} where
 * {@code StorageConfig extends CoreStorageConfig}). A member whose default differs between emulators has none here,
 * and the emulator redeclares it with its {@code @WithDefault}.
 *
 * <p>Key names are the canonical ones of {@code contract/config-keys/config-keys.md}; an emulator's older names keep
 * working through {@link LegacyKeysInterceptor}. The build fails unless the application has exactly one mapping that
 * extends this interface.
 */
public interface FlociCoreConfig {

    /** {@code port}: the HTTP port (aws 4566, az 4577, gcp 4588, oci 4599). No default here. */
    int port();

    /** {@code hostname}: the host name in URLs the emulator returns, in place of the one in {@link #baseUrl()}. */
    Optional<String> hostname();

    /** {@code base-url}: the URL clients reach the emulator at. No default here. */
    String baseUrl();

    /** {@code storage.*}. */
    CoreStorageConfig storage();

    /** {@code dns.*}. */
    CoreDnsConfig dns();

    /** {@code tls.*}. */
    CoreTlsConfig tls();

    /** {@code docker.*}. */
    CoreDockerConfig docker();

    /** {@code init-hooks.*}. */
    CoreInitHooksConfig initHooks();

    /** {@code jackson.*}. */
    CoreJacksonConfig jackson();
}
