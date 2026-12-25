package io.floci.core.docker;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.FlociCoreConfig;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DockerHostResolverTest {

    @Test
    void resolve_usesDetectedContainerNetworkIpWhenRunningInContainer() {
        FlociCoreConfig config = config(null);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(currentContainerNetworkResolver.resolveContainerIp()).thenReturn(Optional.of("172.24.0.2"));

        DockerHostResolver resolver =
                new DockerHostResolver(config, containerDetector, currentContainerNetworkResolver);

        assertEquals("172.24.0.2", resolver.resolve());
    }

    @Test
    void resolveOn_usesTheEmulatorsAddressOnTheNetworkWhenItIsOnIt() {
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(currentContainerNetworkResolver.resolveContainerIp()).thenReturn(Optional.of("172.24.0.2"));
        when(currentContainerNetworkResolver.resolveContainerIpOn("rds-net")).thenReturn(Optional.of("172.30.0.5"));

        DockerHostResolver resolver =
                new DockerHostResolver(config(null), containerDetector, currentContainerNetworkResolver);

        assertEquals("172.30.0.5", resolver.resolveOn("rds-net"));
        assertEquals("172.24.0.2", resolver.resolveOn("other-net"));
    }

    /** Floci's address on a network it is on, which a configured override doesn't replace; none on another. */
    @Test
    void attachedAddressOn_isTheEmulatorsAddressThereWhateverTheOverride() {
        ContainerDetector inContainer = mock(ContainerDetector.class);
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(inContainer.isRunningInContainer()).thenReturn(true);
        when(currentContainerNetworkResolver.resolveContainerIpOn("vpc-net")).thenReturn(Optional.of("10.0.0.2"));
        when(currentContainerNetworkResolver.resolveContainerIpOn("other-net")).thenReturn(Optional.empty());
        DockerHostResolver resolver = new DockerHostResolver(config("floci.internal"), inContainer,
                currentContainerNetworkResolver);

        assertEquals(Optional.of("10.0.0.2"), resolver.attachedAddressOn("vpc-net"));
        assertEquals(Optional.empty(), resolver.attachedAddressOn("other-net"));
        assertEquals(Optional.empty(), resolver.attachedAddressOn(null));
    }

    @Test
    void resolveOn_keepsAConfiguredOverrideAndTheHostAlias() {
        ContainerDetector inContainer = mock(ContainerDetector.class);
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(inContainer.isRunningInContainer()).thenReturn(true);
        when(currentContainerNetworkResolver.resolveContainerIpOn("rds-net")).thenReturn(Optional.of("172.30.0.5"));
        assertEquals("floci.internal", new DockerHostResolver(config("floci.internal"), inContainer,
                currentContainerNetworkResolver).resolveOn("rds-net"));

        ContainerDetector onHost = mock(ContainerDetector.class);
        assertEquals("host.docker.internal", new DockerHostResolver(config(null), onHost,
                currentContainerNetworkResolver).resolveOn("rds-net"));
    }

    @Test
    void resolve_usesTheDockerHostOverrideKey() {
        DockerHostResolver resolver = inContainerResolver(config("floci.docker"));

        assertEquals("floci.docker", resolver.resolve());
        assertEquals("floci.docker", resolver.resolveOn("rds-net"));
    }

    private static DockerHostResolver inContainerResolver(FlociCoreConfig config) {
        ContainerDetector inContainer = mock(ContainerDetector.class);
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(inContainer.isRunningInContainer()).thenReturn(true);
        when(currentContainerNetworkResolver.resolveContainerIp()).thenReturn(Optional.of("172.24.0.2"));
        when(currentContainerNetworkResolver.resolveContainerIpOn("rds-net")).thenReturn(Optional.of("172.30.0.5"));
        return new DockerHostResolver(config, inContainer, currentContainerNetworkResolver);
    }

    private static FlociCoreConfig config(String hostOverride) {
        FlociCoreConfig config = mock(FlociCoreConfig.class);
        CoreDockerConfig docker = mock(CoreDockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.hostOverride()).thenReturn(Optional.ofNullable(hostOverride));
        return config;
    }
}
