package io.floci.core.config;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.WithConverter;
import io.smallrye.config.WithDefault;

import java.time.Duration;
import java.util.Optional;

/** {@code docker.*}: the Docker daemon the emulator starts containers on. */
public interface CoreDockerConfig {

    /** {@code docker.docker-host}: the daemon's address. */
    @WithDefault("unix:///var/run/docker.sock")
    String dockerHost();

    /**
     * {@code docker.allow-ssh-host}: allow an {@code ssh://} Docker host (from {@code docker-host},
     * {@code DOCKER_HOST}, or the active Docker context). Off by default, because each Docker connection runs an
     * {@code ssh} process on the host; an {@code ssh://} endpoint is refused at startup until this is {@code true}.
     */
    @WithDefault("false")
    boolean allowSshHost();

    /** {@code docker.docker-config-path}: a Docker client config directory with registry credentials. */
    Optional<String> dockerConfigPath();

    /** {@code docker.log-max-size}: the {@code max-size} of each container's json-file log. */
    @WithDefault("10m")
    String logMaxSize();

    /** {@code docker.log-max-file}: the {@code max-file} of each container's json-file log. */
    @WithDefault("3")
    String logMaxFile();

    /** {@code docker.resource-namespace}: a name that keeps this emulator's containers apart from another's. */
    Optional<String> resourceNamespace();

    /**
     * {@code docker.host-override}: the address containers reach the emulator at, when it cannot be detected. Accepts
     * floci-aws's {@code services.lambda.docker-host-override} and floci-az's
     * {@code services.functions.docker-host-override}.
     */
    Optional<String> hostOverride();

    /**
     * {@code docker.network}: the network every container the emulator starts joins, unless a service names its own.
     * Accepts {@code services.docker-network}.
     */
    Optional<String> network();

    /**
     * {@code docker.api-timeout}: how long a Docker API call may take; 300 s, floci-aws's value (floci-gcp redeclares
     * its 30 s). Accepts floci-aws's {@code docker.api-timeout-seconds}.
     */
    @WithConverter(DurationConverter.class)
    @WithDefault("PT5M")
    Duration apiTimeout();
}
