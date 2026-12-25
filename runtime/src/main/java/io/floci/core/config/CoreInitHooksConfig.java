package io.floci.core.config;

import io.smallrye.config.WithDefault;

import java.util.Optional;

/** {@code init-hooks.*}: the scripts run at each lifecycle phase. */
public interface CoreInitHooksConfig {

    /**
     * {@code init-hooks.dir}: the directory with one sub-directory per phase. When unset, the emulator's
     * {@link io.floci.core.identity.EmulatorIdentity#defaultInitHookRoot()}.
     */
    Optional<String> dir();

    /** {@code init-hooks.shell-executable}: the shell scripts are run with. */
    @WithDefault("/bin/sh")
    String shellExecutable();

    /** {@code init-hooks.timeout-seconds}: how long one script may run. */
    @WithDefault("30")
    long timeoutSeconds();

    /** {@code init-hooks.shutdown-grace-period-seconds}: how long shutdown scripts get before they are stopped. */
    @WithDefault("2")
    long shutdownGracePeriodSeconds();
}
