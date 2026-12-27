package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.IntFunction;

/**
 * Hands out TCP host ports from a configured range, for a container whose port must be known before it starts and for
 * a listener the emulator binds itself. A binding that only needs some free port leaves the choice to Docker instead.
 *
 * <p>A port is taken when this allocator reserved it, when a container on the Docker host publishes it, or when it
 * cannot be bound here. The emulator usually runs in a container, where the last check sees only that container's own
 * network namespace: a port another container publishes, such as one a second emulator on the same host started, is
 * known only from Docker.
 */
@ApplicationScoped
public class PortAllocator {

    private static final Logger LOG = Logger.getLogger(PortAllocator.class);
    private static final int SHORT_ID_LENGTH = 12;
    private static final int MAX_PORT = 65_535;

    // Ports handed out here that Docker may not have bound yet, so concurrent launches never share one.
    private final Set<Integer> reserved = new ConcurrentSkipListSet<>();

    // Null for an allocator built without Docker, which then checks only its own reservations and this namespace.
    private final DockerClients dockerClients;
    // Null for an allocator that does not know the emulator's own container, whose ports then count as taken.
    private final CurrentContainerNetworkResolver currentContainer;

    public PortAllocator() {
        this((DockerClients) null, null);
    }

    public PortAllocator(DockerClient dockerClient) {
        this(dockerClient, null);
    }

    public PortAllocator(DockerClient dockerClient, CurrentContainerNetworkResolver currentContainer) {
        this(() -> dockerClient, currentContainer);
    }

    @Inject
    public PortAllocator(DockerClients dockerClients, CurrentContainerNetworkResolver currentContainer) {
        this.dockerClients = dockerClients;
        this.currentContainer = currentContainer;
    }

    /**
     * Reserves the first free port of a range, both ends included. The port stays reserved until {@link #release}, so
     * no other caller gets it before Docker binds it.
     *
     * @throws RuntimeException if no port in the range is free
     */
    public synchronized int allocate(int basePort, int maxPort) {
        // Docker is asked once per allocation, not once per candidate: every caller waits on this lock.
        return allocateFrom(basePort, maxPort, publishedHostPorts(null));
    }

    /**
     * Like {@link #allocate}, for a listener the emulator binds in its own process. Inside a container, a host port
     * Docker publishes for the emulator's own container is that listener's way in, not a port someone else holds, so it
     * is free here; one another container publishes is not, since the host would route it there. A container that
     * Docker cannot identify has its ports counted as taken. Outside a container this is {@link #allocate}.
     */
    public synchronized int allocateForInProcessListener(int basePort, int maxPort) {
        return allocateFrom(basePort, maxPort, publishedHostPorts(ownContainer()));
    }

    /**
     * Reserves {@code port} itself when {@link #allocate} would hand it out, and answers empty when it is taken or not
     * a port number. Used for a configured port that only the first caller can have, and to give a restarted container
     * the port it had.
     */
    public synchronized OptionalInt allocateIfFree(int port) {
        return isPortNumber(port) ? reserveIfAvailable(port, publishedHostPorts(null)) : OptionalInt.empty();
    }

    /**
     * Like {@link #allocateIfFree}, for a listener the emulator binds in its own process: the ports of the emulator's
     * own container are free, as in {@link #allocateForInProcessListener}, so a listener finds the port it kept across
     * a restart again.
     */
    public synchronized OptionalInt allocateIfFreeForInProcessListener(int port) {
        return isPortNumber(port) ? reserveIfAvailable(port, publishedHostPorts(ownContainer())) : OptionalInt.empty();
    }

    /**
     * Keeps {@code port}, which the caller already holds, when no container publishes it and nothing binds it, and
     * answers empty, releasing it, otherwise. The reservation stays in place while the port is checked, so no other
     * caller can take it meanwhile, as one could between a {@link #release} and an {@link #allocateIfFree}.
     */
    public synchronized OptionalInt keepIfFree(int port) {
        if (!publishedHostPorts(null).contains(port) && isPortFree(port)) {
            reserved.add(port);
            return OptionalInt.of(port);
        }
        reserved.remove(port);
        return OptionalInt.empty();
    }

    /**
     * Reserves {@code port} without checking whether it is free: one a container that outlived a restart still holds,
     * or one a remote Docker daemon binds, which this host cannot check.
     *
     * @return false when it was already reserved here
     */
    public synchronized boolean markReserved(int port) {
        return reserved.add(port);
    }

    /** Gives a reserved port back, once the container or listener that used it is gone. */
    public void release(int port) {
        if (reserved.remove(port)) {
            LOG.debugv("Released port {0}", String.valueOf(port));
        }
    }

    /**
     * Allocates a port in the range and hands it to {@code start}, moving on to the next port while
     * Docker refuses the chosen one as already in use. {@link #allocate} cannot rule that out: its
     * probe races Docker binding the port, and from inside a container it cannot see a host process
     * holding one. Refused ports stay reserved until this returns, so no port is tried twice, and are
     * then released, so each is usable again once its holder goes away. Once {@code start} returns,
     * the port is the caller's to release; any other failure releases it and propagates.
     */
    public <T> T allocateAndStart(int basePort, int maxPort, IntFunction<T> start) {
        List<Integer> refused = new ArrayList<>();
        try {
            while (true) {
                int port;
                try {
                    port = allocate(basePort, maxPort);
                } catch (RuntimeException e) {
                    if (refused.isEmpty()) {
                        throw e;
                    }
                    throw new RuntimeException("Docker reports host ports " + refused
                            + " already in use and no other port in " + basePort + "-" + maxPort + " is free", e);
                }
                try {
                    return start.apply(port);
                } catch (RuntimeException e) {
                    if (!isHostPortCollision(e)) {
                        release(port);
                        throw e;
                    }
                    refused.add(port);
                    LOG.warnv("Docker reports host port {0} in use; trying another port in {1}-{2}",
                            String.valueOf(port), String.valueOf(basePort), String.valueOf(maxPort));
                } catch (Error e) {
                    release(port);
                    throw e;
                }
            }
        } finally {
            refused.forEach(this::release);
        }
    }

    /**
     * Whether {@code port} can be bound in this process's network namespace. In a container that says nothing about a
     * port another container publishes on the host.
     */
    public boolean isPortFree(int port) {
        try (ServerSocket socket = new ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The emulator's own container, or null outside a container or when it can't be told. */
    private String ownContainer() {
        return currentContainer != null ? currentContainer.resolveContainerId().orElse(null) : null;
    }

    private int allocateFrom(int basePort, int maxPort, Set<Integer> published) {
        for (int port = basePort; port <= maxPort; port++) {
            if (reserveIfAvailable(port, published).isPresent()) {
                return port;
            }
        }
        throw new RuntimeException("No free port available in range " + basePort + "-" + maxPort);
    }

    private static boolean isPortNumber(int port) {
        return port > 0 && port <= MAX_PORT;
    }

    private OptionalInt reserveIfAvailable(int port, Set<Integer> published) {
        if (reserved.contains(port) || published.contains(port) || !isPortFree(port)) {
            return OptionalInt.empty();
        }
        reserved.add(port);
        LOG.debugv("Allocated port {0}", String.valueOf(port));
        return OptionalInt.of(port);
    }

    private static boolean isHostPortCollision(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.toLowerCase(Locale.ROOT).contains("port is already allocated")
                    || message.toLowerCase(Locale.ROOT).contains("address already in use"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every TCP host port a container on the Docker host publishes, leaving out {@code ownContainer}, an id or a name,
     * when it is not null. Empty without a Docker client and when Docker cannot be asked: a failed lookup never blocks
     * an allocation.
     */
    private Set<Integer> publishedHostPorts(String ownContainer) {
        if (dockerClients == null) {
            return Set.of();
        }
        try {
            List<Container> containers = dockerClients.client().listContainersCmd().withShowAll(true).exec();
            Set<Integer> published = new HashSet<>();
            for (Container container : containers) {
                ContainerPort[] ports = container.getPorts();
                if (ports == null || ownContainer != null && isContainer(container, ownContainer)) {
                    continue;
                }
                for (ContainerPort port : ports) {
                    // A port published over UDP or SCTP alone leaves the TCP port of the same number free.
                    if (port.getPublicPort() != null && isTcp(port)) {
                        published.add(port.getPublicPort());
                    }
                }
            }
            return published;
        } catch (Exception e) {
            LOG.debugv("Could not list the host ports Docker containers publish: {0}", e.getMessage());
            return Set.of();
        }
    }

    // One listed without a type counts as TCP, Docker's default.
    private static boolean isTcp(ContainerPort port) {
        return port.getType() == null || "tcp".equalsIgnoreCase(port.getType());
    }

    // A container's id starts with the short id Docker gives it as its hostname, twelve characters; a name is listed
    // with a leading slash.
    private static boolean isContainer(Container container, String idOrName) {
        String id = container.getId();
        if (id != null && idOrName.length() >= SHORT_ID_LENGTH && id.startsWith(idOrName)) {
            return true;
        }
        String[] names = container.getNames();
        return names != null && Arrays.asList(names).contains("/" + idOrName);
    }
}
