package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the allocator learns from Docker: a port another container on the same host publishes, which this process's own
 * socket probe cannot see from inside the emulator's container.
 */
class PortAllocatorDockerAwareTest {

    @Test
    void allocateSkipsAPortAlreadyPublishedByAnotherContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.withShowAll(anyBoolean())).thenReturn(listCmd);

        ContainerPort boundPort = new ContainerPort().withPublicPort(19900);
        Container sibling = mock(Container.class);
        when(sibling.getPorts()).thenReturn(new ContainerPort[]{boundPort});
        when(listCmd.exec()).thenReturn(List.of(sibling));

        PortAllocator allocator = new PortAllocator(dockerClient);

        int allocated = allocator.allocate(19900, 19999);

        assertNotEquals(19900, allocated, "must not allocate a port a container already publishes, even though this process's own socket check sees it as free");
        allocator.release(allocated);
    }

    private static final String FLOCI_ID = "0123456789ab" + "c".repeat(52);

    private static Container container(String id, String name, int... publicPorts) {
        ContainerPort[] ports = new ContainerPort[publicPorts.length];
        for (int i = 0; i < publicPorts.length; i++) {
            ports[i] = new ContainerPort().withPublicPort(publicPorts[i]);
        }
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getNames()).thenReturn(new String[] {"/" + name});
        when(container.getPorts()).thenReturn(ports);
        return container;
    }

    private static DockerClient dockerListing(Container... containers) {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.withShowAll(anyBoolean())).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(List.of(containers));
        return dockerClient;
    }

    private static CurrentContainerNetworkResolver flociIn(String hostname) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.ofNullable(hostname));
        return resolver;
    }

    @Test
    void anInProcessListenerInAContainerCanUseARangeFlocisOwnContainerPublishes() {
        // Floci's compose file publishes 19900-19902 for its own MWAA web proxies. allocate() reads
        // those as taken and runs out; the listener binds inside Floci's container, where they are free.
        DockerClient dockerClient = dockerListing(container(FLOCI_ID, "floci", 19900, 19901, 19902));
        PortAllocator allocator = new PortAllocator(dockerClient, flociIn("0123456789ab"));

        assertThrows(RuntimeException.class, () -> allocator.allocate(19900, 19902));
        int port = allocator.allocateForInProcessListener(19900, 19902);

        assertEquals(19900, port);
        allocator.release(port);
    }

    @Test
    void anInProcessListenerInAContainerSkipsAPortAnotherContainerPublishes() {
        // Floci publishes only part of the range and another container a port in it: the host routes
        // that port to the other container, so a proxy listening on it in Floci's container is unreachable.
        DockerClient dockerClient = dockerListing(container(FLOCI_ID, "floci", 19901),
                container("fedcba987654" + "d".repeat(52), "other", 19900));
        PortAllocator allocator = new PortAllocator(dockerClient, flociIn("0123456789ab"));

        int port = allocator.allocateForInProcessListener(19900, 19901);

        assertEquals(19901, port);
        allocator.release(port);
    }

    @Test
    void anInProcessListenerFindsThePortItKeptAgainInAContainerThatPublishesIt() {
        // Floci's container publishes 19900-19901 and another container 19902: a listener that kept 19900 across a
        // restart gets it back, where allocateIfFree reads it as taken and would move the listener elsewhere.
        DockerClient dockerClient = dockerListing(container(FLOCI_ID, "floci", 19900, 19901),
                container("fedcba987654" + "d".repeat(52), "other", 19902));
        PortAllocator allocator = new PortAllocator(dockerClient, flociIn("0123456789ab"));

        assertTrue(allocator.allocateIfFree(19900).isEmpty());
        assertEquals(OptionalInt.of(19900), allocator.allocateIfFreeForInProcessListener(19900));
        assertTrue(allocator.allocateIfFreeForInProcessListener(19900).isEmpty(), "held now");
        assertTrue(allocator.allocateIfFreeForInProcessListener(19902).isEmpty(), "routed to the other container");
        allocator.release(19900);
    }

    @Test
    void flocisOwnContainerIsAlsoFoundByTheNameItsHostnameGives() {
        DockerClient dockerClient = dockerListing(container(FLOCI_ID, "floci", 19900));
        PortAllocator allocator = new PortAllocator(dockerClient, flociIn("floci"));

        int port = allocator.allocateForInProcessListener(19900, 19900);

        assertEquals(19900, port);
        allocator.release(port);
    }

    @Test
    void anInProcessListenerOutsideAContainerStillSkipsPublishedPorts() {
        DockerClient dockerClient = dockerListing(container(FLOCI_ID, "some-container", 19900));
        PortAllocator allocator = new PortAllocator(dockerClient, flociIn(null));

        int port = allocator.allocateForInProcessListener(19900, 19999);

        assertNotEquals(19900, port);
        allocator.release(port);
    }

    @Test
    void allocateStillWorksWithNoDockerClient() {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        assertEquals(19900, port, "with no DockerClient, the first free port in range is still chosen");
        allocator.release(port);
    }

    @Test
    void allocateFetchesTheContainerListOncePerInvocation() {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.withShowAll(anyBoolean())).thenReturn(listCmd);

        // Several leading candidates already published - the exact scenario the
        // Docker check exists for, and the one where a per-candidate round-trip
        // would multiply API calls inside the allocator's lock.
        Container sibling = mock(Container.class);
        when(sibling.getPorts()).thenReturn(new ContainerPort[]{
                new ContainerPort().withPublicPort(19900),
                new ContainerPort().withPublicPort(19901),
                new ContainerPort().withPublicPort(19902),
        });
        when(listCmd.exec()).thenReturn(List.of(sibling));

        PortAllocator allocator = new PortAllocator(dockerClient);
        int allocated = allocator.allocate(19900, 19999);

        assertNotEquals(19900, allocated);
        assertNotEquals(19901, allocated);
        assertNotEquals(19902, allocated);
        // The snapshot is only as fresh as the start of allocate() either way,
        // so one listContainersCmd round-trip must serve every candidate.
        verify(dockerClient, times(1)).listContainersCmd();
        allocator.release(allocated);
    }

    @Test
    void dockerApiFailureDoesNotBlockAllocation() {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.listContainersCmd()).thenThrow(new RuntimeException("docker daemon unreachable"));

        PortAllocator allocator = new PortAllocator(dockerClient);
        int port = allocator.allocate(19900, 19999);
        assertEquals(19900, port);
        allocator.release(port);
    }

    @Test
    void aPortPublishedOverUdpOrSctpAloneLeavesTheTcpPortFree() {
        Container sibling = container("fedcba987654" + "d".repeat(52), "other");
        when(sibling.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withPublicPort(19900).withType("udp"),
                new ContainerPort().withPublicPort(19901).withType("udp"),
                new ContainerPort().withPublicPort(19901).withType("tcp"),
                new ContainerPort().withPublicPort(19902).withType("sctp")});
        PortAllocator allocator = new PortAllocator(dockerListing(sibling));

        assertEquals(OptionalInt.of(19900), allocator.allocateIfFree(19900));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(19901));
        assertEquals(OptionalInt.of(19902), allocator.allocateIfFree(19902));
    }

    @Test
    void anAllocatorAsksForItsClientOnEveryUse() {
        DockerClient closed = dockerListing();
        DockerClient rebuilt = dockerListing(container("fedcba987654" + "d".repeat(52), "other", 19900));
        AtomicReference<DockerClient> current = new AtomicReference<>(closed);
        PortAllocator allocator = new PortAllocator(current::get, flociIn(null));
        current.set(rebuilt);

        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(19900));
        verify(closed, never()).listContainersCmd();
    }
}
