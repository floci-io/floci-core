package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CurrentContainerNetworkResolverTest {

    @Test
    void resolveNetworkName_prefersUserDefinedNetwork() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> networks = networks(
                "bridge", "172.17.0.2",
                "avoxx-network", "172.24.0.2");
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertEquals(Optional.of("avoxx-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.24.0.2"), resolver.resolveContainerIp());
    }

    @Test
    void resolveContainerIpOn_givesFlocisAddressOnThatNetworkOnly() {
        Map<String, ContainerNetwork> networks = networks(
                "floci_default", "172.19.0.2",
                "rds-net", "172.30.0.5");
        CurrentContainerNetworkResolver resolver = resolverOn(networks);

        assertEquals(Optional.of("172.30.0.5"), resolver.resolveContainerIpOn("rds-net"));
        assertEquals(Optional.empty(), resolver.resolveContainerIpOn("other-net"));
        assertEquals(Optional.empty(), resolver.resolveContainerIpOn(null));

        // Floci joins networks as it runs, so the next call sees one it joined.
        networks.put("other-net", network("172.31.0.7"));
        assertEquals(Optional.of("172.31.0.7"), resolver.resolveContainerIpOn("other-net"));
    }

    @Test
    void resolveNetworkName_skipsANetworkFlociMadeWhichItIsStillOnAfterACrash() {
        // Docker lists a container's networks by name, so the cluster's comes first.
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "floci_default", "172.19.0.2"), "floci-aws-emr-j-1-hdfs");

        assertEquals(Optional.of("floci_default"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.19.0.2"), resolver.resolveContainerIp());
    }

    @Test
    void resolveNetworkName_prefersTheDefaultBridgeToANetworkFlociMade() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "bridge", "172.17.0.2"), "floci-aws-emr-j-1-hdfs");

        assertEquals(Optional.of("bridge"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_takesANetworkFlociMadeWhenItIsOnNoOther() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "floci-aws-emr-j-2-hdfs", "172.21.0.2"), "floci-aws-emr-j-1-hdfs", "floci-aws-emr-j-2-hdfs");

        assertEquals(Optional.of("floci-aws-emr-j-1-hdfs"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_prefersTheUsersNetworkToOneDockerCannotInspect() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "first", "172.20.0.2",
                "floci_default", "172.19.0.2"), name -> {
                    if ("first".equals(name)) {
                        throw new IllegalStateException("The daemon is busy");
                    }
                    return Map.of();
                });

        assertEquals(Optional.of("floci_default"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_takesTheFirstUserDefinedNetworkWhenDockerCannotInspectAny() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "bridge", "172.17.0.2",
                "first", "172.20.0.2"), name -> {
                    throw new IllegalStateException("The daemon is busy");
                });

        assertEquals(Optional.of("first"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_prefersAnUninspectedNetworkToAKnownOwnedNetwork() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "owned", "172.20.0.2", "user-network", "172.19.0.2"), name -> {
                    if ("user-network".equals(name)) {
                        throw new IllegalStateException("The daemon is busy");
                    }
                    return Map.of(FlociLabels.OWNER, "default/4566");
                });

        assertEquals(Optional.of("user-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.19.0.2"), resolver.resolveContainerIp());
    }

    @Test
    void resolveNetworkName_retriesWithTheReplacementClientAfterInspectionFails() {
        DockerClient failed = mock(DockerClient.class);
        DockerClient recovered = mock(DockerClient.class);
        DockerClients clients = mock(DockerClients.class);
        when(clients.client()).thenReturn(failed, recovered);
        when(failed.inspectContainerCmd("floci-container")).thenThrow(new IllegalStateException("closed client"));
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        when(recovered.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        Map<String, ContainerNetwork> recoveredNetworks = Map.of("bridge", network("172.17.0.2"));
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(recoveredNetworks);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        CurrentContainerNetworkResolver resolver = new CurrentContainerNetworkResolver(clients, detector,
                labels -> false) {
            @Override
            String currentContainerId() {
                return "floci-container";
            }
        };

        assertEquals(Optional.empty(), resolver.resolveNetworkName());
        assertEquals(Optional.of("bridge"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_skipsANetworkTheEmulatorsOwnRuleRecognises() {
        Function<String, Map<String, String>> labels = name -> "floci-vpc-1".equals(name)
                ? Map.of("floci_vpc_owner_port", "4566") : Map.of();
        NetworkOwnership withEarlierLabel = found -> found.containsKey(FlociLabels.OWNER)
                || found.containsKey("floci_vpc_owner_port");

        assertEquals(Optional.of("floci-vpc-1"), resolverOn(networks(
                "floci-vpc-1", "172.20.0.2",
                "floci_default", "172.19.0.2"), labels, new DefaultNetworkOwnership()).resolveNetworkName());
        assertEquals(Optional.of("floci_default"), resolverOn(networks(
                "floci-vpc-1", "172.20.0.2",
                "floci_default", "172.19.0.2"), labels, withEarlierLabel).resolveNetworkName());
    }

    @Test
    void resolveContainerId_isTheFullIdDockerReportsForTheHostname() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getId()).thenReturn("full-container-id");

        assertEquals(Optional.of("full-container-id"),
                new TestResolver(dockerClient, detector, "floci-container").resolveContainerId());
    }

    @Test
    void resolveContainerId_isEmptyWhenDockerDoesNotKnowTheHostname() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("custom-hostname")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenThrow(new IllegalStateException("no such container"));

        assertEquals(Optional.empty(), new TestResolver(dockerClient, detector, "custom-hostname").resolveContainerId());
    }

    @Test
    void resolveContainerId_asksDockerOnceAndKeepsTheId() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getId()).thenReturn("full-container-id");
        TestResolver resolver = new TestResolver(dockerClient, detector, "floci-container");

        resolver.resolveContainerId();
        assertEquals(Optional.of("full-container-id"), resolver.resolveContainerId());
        verify(dockerClient, times(1)).inspectContainerCmd("floci-container");
    }

    @Test
    void resolveContainerId_asksTheEmulatorsClientAgainAfterAFailure() {
        DockerClient closed = mock(DockerClient.class);
        InspectContainerCmd failing = mock(InspectContainerCmd.class);
        when(closed.inspectContainerCmd("floci-container")).thenReturn(failing);
        when(failing.exec()).thenThrow(new IllegalStateException("client closed"));
        DockerClient rebuilt = mock(DockerClient.class);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        when(rebuilt.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getId()).thenReturn("full-container-id");
        DockerClients clients = mock(DockerClients.class);
        when(clients.client()).thenReturn(closed, rebuilt);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        TestResolver resolver = new TestResolver(clients, detector, "floci-container");

        assertEquals(Optional.empty(), resolver.resolveContainerId());
        assertEquals(Optional.of("full-container-id"), resolver.resolveContainerId());
    }

    @Test
    void resolveContainerId_asksDockerNothingOutsideAContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);

        assertEquals(Optional.empty(), new TestResolver(dockerClient, detector, "floci-container").resolveContainerId());
        verify(dockerClient, never()).inspectContainerCmd(anyString());
    }

    @Test
    void resolveNetworkName_returnsEmptyOutsideContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolveNetworkName().isEmpty());
    }

    @Test
    void resolveContainerIdReturnsEmptyOutsideDocker() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolveContainerId().isEmpty());
    }

    @Test
    void resolvePublishedPort_skipsUnboundEntryAndCachesResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Ports ports = new Ports();
        ports.getBindings().put(ExposedPort.tcp(7000), new Ports.Binding[] {
                null,
                Ports.Binding.bindPort(49173)
        });
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getPorts()).thenReturn(ports);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(7000));

        ports.getBindings().put(ExposedPort.tcp(7000), new Ports.Binding[] {Ports.Binding.bindPort(49174)});
        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(7000));
    }

    @Test
    void resolvePublishedPort_portNotPublished_cachesTheEmptyResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        // EXPOSE 4566 without -p: the port is listed with no host binding.
        Ports ports = new Ports();
        ports.getBindings().put(ExposedPort.tcp(4566), null);
        InspectContainerCmd inspectCmd = inspectReturning(dockerClient, ports);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        verify(inspectCmd, times(1)).exec();
    }

    @Test
    void resolvePublishedPort_retriesAfterInspectionFails() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        InspectContainerResponse recovered = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Ports ports = new Ports();
        ports.bind(ExposedPort.tcp(4566), Ports.Binding.bindPort(49173));
        when(recovered.getNetworkSettings().getPorts()).thenReturn(ports);
        when(inspectCmd.exec()).thenThrow(new RuntimeException("Docker daemon unreachable")).thenReturn(recovered);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(4566));
        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(4566));
        verify(inspectCmd, times(2)).exec();
    }

    private static InspectContainerCmd inspectReturning(DockerClient dockerClient, Ports ports) {
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getPorts()).thenReturn(ports);
        return inspectCmd;
    }

    // A resolver in a container on networks, of which Floci made those named.
    private static CurrentContainerNetworkResolver resolverOn(Map<String, ContainerNetwork> networks,
                                                              String... madeByFloci) {
        Set<String> made = Set.of(madeByFloci);
        return resolverOn(networks, name -> made.contains(name)
                ? Map.of(FlociLabels.OWNER, "default/4566") : Map.of());
    }

    // A resolver in a container on networks, each of which Docker inspects with the labels given, or fails to.
    private static CurrentContainerNetworkResolver resolverOn(Map<String, ContainerNetwork> networks,
                                                              Function<String, Map<String, String>> labels) {
        return resolverOn(networks, labels, new DefaultNetworkOwnership());
    }

    // The same, with the emulator's rule for which networks are its own.
    private static CurrentContainerNetworkResolver resolverOn(Map<String, ContainerNetwork> networks,
                                                              Function<String, Map<String, String>> labels,
                                                              NetworkOwnership ownership) {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);
        when(dockerClient.inspectNetworkCmd()).thenAnswer(invocation -> {
            InspectNetworkCmd cmd = mock(InspectNetworkCmd.class);
            when(cmd.withNetworkId(anyString())).thenAnswer(id -> {
                String name = id.getArgument(0);
                InspectNetworkCmd named = mock(InspectNetworkCmd.class);
                when(named.exec()).thenAnswer(exec -> {
                    // Read first: one that throws inside the stubbing below would leave Mockito half way through it.
                    Map<String, String> found = labels.apply(name);
                    Network network = mock(Network.class);
                    when(network.getLabels()).thenReturn(found);
                    return network;
                });
                return named;
            });
            return cmd;
        });
        return new TestResolver(dockerClient, containerDetector, "floci-container", ownership);
    }

    private static Map<String, ContainerNetwork> networks(String firstName, String firstIp,
                                                          String secondName, String secondIp) {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put(firstName, network(firstIp));
        networks.put(secondName, network(secondIp));
        return networks;
    }

    private static ContainerNetwork network(String ip) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(ip);
        return network;
    }

    private static class TestResolver extends CurrentContainerNetworkResolver {
        private final String containerId;

        TestResolver(DockerClient dockerClient, ContainerDetector containerDetector, String containerId) {
            this(dockerClient, containerDetector, containerId, new DefaultNetworkOwnership());
        }

        TestResolver(DockerClient dockerClient, ContainerDetector containerDetector, String containerId,
                     NetworkOwnership ownership) {
            super(dockerClient, containerDetector, ownership);
            this.containerId = containerId;
        }

        TestResolver(DockerClients dockerClients, ContainerDetector containerDetector, String containerId) {
            super(dockerClients, containerDetector, new DefaultNetworkOwnership());
            this.containerId = containerId;
        }

        @Override
        String currentContainerId() {
            return containerId;
        }
    }
}
