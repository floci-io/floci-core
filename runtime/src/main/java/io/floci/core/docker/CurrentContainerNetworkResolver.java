package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Resolves the Docker network used by the Floci container itself.
 *
 * <p>When Floci runs in Docker and launches sibling containers through the
 * mounted Docker socket, those siblings must join the same Docker network to
 * reach the emulator's in-container endpoints.
 */
@ApplicationScoped
public class CurrentContainerNetworkResolver {

    private static final Logger LOG = Logger.getLogger(CurrentContainerNetworkResolver.class);

    private static final String HOSTNAME_FILE = "/etc/hostname";

    // Asked on every use: the emulator may rebuild its client, and one that never starts containers needs none.
    private final DockerClients dockerClients;
    private final ContainerDetector containerDetector;
    private final NetworkOwnership networkOwnership;
    private final Map<Integer, OptionalInt> cachedPublishedPorts = new ConcurrentHashMap<>();

    private volatile Optional<CurrentContainerNetwork> cachedNetwork;
    private volatile String cachedContainerId;

    @Inject
    public CurrentContainerNetworkResolver(DockerClients dockerClients, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership) {
        this.dockerClients = dockerClients;
        this.containerDetector = containerDetector;
        this.networkOwnership = networkOwnership;
    }

    /** A resolver on {@code dockerClient}, with the emulator's rule for which networks are its own. */
    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership) {
        this((DockerClients) () -> dockerClient, containerDetector, networkOwnership);
    }

    /** A resolver on {@code dockerClient} that takes a network with an owner label for the emulator's own. */
    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector) {
        this(dockerClient, containerDetector, new DefaultNetworkOwnership());
    }

    public Optional<String> resolveNetworkName() {
        return resolve().map(CurrentContainerNetwork::name);
    }

    /**
     * The emulator's own container's full id, as Docker reports it for the name in {@code /etc/hostname}. Empty outside
     * a container, or when Docker does not confirm it: a container started with its own {@code --hostname} has no id
     * there. The full id is what Docker keys a network's containers by.
     */
    public Optional<String> resolveContainerId() {
        if (!containerDetector.isRunningInContainer()) {
            return Optional.empty();
        }
        String cached = cachedContainerId;
        if (cached != null) {
            return Optional.of(cached);
        }
        String candidate = currentContainerId();
        if (candidate.isBlank()) {
            return Optional.empty();
        }
        try {
            String containerId = dockerClients.client().inspectContainerCmd(candidate).exec().getId();
            String resolved = containerId == null || containerId.isBlank() ? candidate : containerId;
            // A container's id never changes; a failed lookup is not kept, so the next call asks Docker again.
            cachedContainerId = resolved;
            return Optional.of(resolved);
        } catch (Exception e) {
            LOG.debugv("Could not resolve current Docker container {0}: {1}", candidate, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<String> resolveContainerIp() {
        return resolve().map(CurrentContainerNetwork::ipAddress);
    }

    /**
     * Floci's own address on {@code network}, empty when Floci is not in a container, is not on that network or its
     * container cannot be inspected. Unlike {@link #resolveContainerIp} it is not cached: Floci joins networks as it
     * runs, one per network an emulated service creates.
     */
    public Optional<String> resolveContainerIpOn(String network) {
        if (!containerDetector.isRunningInContainer()) {
            return Optional.empty();
        }
        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<String, ContainerNetwork> networks = dockerClients.client().inspectContainerCmd(containerId).exec()
                    .getNetworkSettings().getNetworks();
            return Optional.ofNullable(networks == null ? null : networks.get(network))
                    .filter(this::isUsable)
                    .map(ContainerNetwork::getIpAddress);
        } catch (Exception e) {
            LOG.debugv("Could not inspect current Docker container {0} for its address on {1}: {2}", containerId,
                    network, e.getMessage());
            return Optional.empty();
        }
    }

    public OptionalInt resolvePublishedPort(int containerPort) {
        OptionalInt cachedPublishedPort = cachedPublishedPorts.get(containerPort);
        if (cachedPublishedPort != null) {
            return cachedPublishedPort;
        }

        try {
            OptionalInt resolvedPublishedPort = detectPublishedPort(containerPort);
            OptionalInt publishedPort = cachedPublishedPorts.putIfAbsent(containerPort, resolvedPublishedPort);
            return publishedPort == null ? resolvedPublishedPort : publishedPort;
        } catch (Exception e) {
            LOG.debugv("Could not resolve published port {0}: {1}", String.valueOf(containerPort), e.getMessage());
            return OptionalInt.empty();
        }
    }

    Optional<CurrentContainerNetwork> resolve() {
        Optional<CurrentContainerNetwork> cached = cachedNetwork;
        if (cached != null) {
            return cached;
        }
        Optional<CurrentContainerNetwork> detected = detect();
        if (detected.isPresent()) {
            cachedNetwork = detected;
        }
        return detected;
    }

    /**
     * The host port Floci's own container publishes for {@code containerPort}, empty when it is
     * not published, Floci is not in a container, or the container cannot be inspected. Every
     * successful inspection is cached, including an absent binding: a running container's port bindings never change.
     * Inspection failures propagate to the caller so they are not cached and Docker recovery can be retried.
     */
    private OptionalInt detectPublishedPort(int containerPort) {
        if (!containerDetector.isRunningInContainer()) {
            return OptionalInt.empty();
        }

        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            LOG.debug("Could not determine current Docker container id");
            return OptionalInt.empty();
        }

        InspectContainerResponse inspect = dockerClients.client().inspectContainerCmd(containerId).exec();
        Ports ports = inspect.getNetworkSettings().getPorts();
        if (ports == null || ports.getBindings() == null) {
            return OptionalInt.empty();
        }

        Ports.Binding[] bindings = ports.getBindings().get(ExposedPort.tcp(containerPort));
        if (bindings == null || bindings.length == 0) {
            return OptionalInt.empty();
        }

        for (Ports.Binding binding : bindings) {
            if (binding == null) {
                continue;
            }
            String hostPort = binding.getHostPortSpec();
            if (hostPort != null && !hostPort.isBlank()) {
                return OptionalInt.of(Integer.parseInt(hostPort));
            }
        }
        return OptionalInt.empty();
    }

    private Optional<CurrentContainerNetwork> detect() {
        if (!containerDetector.isRunningInContainer()) {
            return Optional.empty();
        }

        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            LOG.debug("Could not determine current Docker container id");
            return Optional.empty();
        }

        try {
            InspectContainerResponse inspect = dockerClients.client().inspectContainerCmd(containerId).exec();
            Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
            if (networks == null || networks.isEmpty()) {
                return Optional.empty();
            }

            Optional<CurrentContainerNetwork> selected = selectNetwork(networks);
            selected.ifPresent(network -> LOG.infov(
                    "Detected current Docker network for spawned containers: {0} ({1})",
                    network.name(), network.ipAddress()));
            return selected;
        } catch (Exception e) {
            LOG.debugv("Could not inspect current Docker container {0}: {1}", containerId, e.getMessage());
            return Optional.empty();
        }
    }

    // Docker lists a container's networks by name. One the emulator made and joined, a virtual network's or a cluster's, is not
    // where its containers belong: a Floci that crashed is still on it when it starts again, and what it launches would
    // join that network, reaching what only its owner should. It is taken only when Floci is on no other.
    private Optional<CurrentContainerNetwork> selectNetwork(Map<String, ContainerNetwork> networks) {
        Map<String, Ownership> ownership = new HashMap<>();
        networks.forEach((name, network) -> {
            if (isUsable(network)) {
                ownership.put(name, inspectOwnership(name));
            }
        });
        return selectNetwork(networks, name -> ownership.get(name) == Ownership.EXTERNAL)
                .or(() -> selectNetwork(networks, name -> ownership.get(name) == Ownership.UNKNOWN))
                .or(() -> selectNetwork(networks, name -> ownership.get(name) == Ownership.EMULATOR));
    }

    // The first usable network eligible says, a user-defined one before the others.
    private Optional<CurrentContainerNetwork> selectNetwork(Map<String, ContainerNetwork> networks,
                                                            Predicate<String> eligible) {
        return networks.entrySet().stream()
                .filter(entry -> isUsable(entry.getValue()))
                .filter(entry -> isUserDefinedNetwork(entry.getKey()))
                .filter(entry -> eligible.test(entry.getKey()))
                .findFirst()
                .or(() -> networks.entrySet().stream()
                        .filter(entry -> isUsable(entry.getValue()))
                        .filter(entry -> eligible.test(entry.getKey()))
                        .findFirst())
                .map(entry -> new CurrentContainerNetwork(entry.getKey(), entry.getValue().getIpAddress()));
    }

    private boolean isUsable(ContainerNetwork network) {
        return network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank();
    }

    private boolean isUserDefinedNetwork(String networkName) {
        return !"bridge".equals(networkName) && !"host".equals(networkName) && !"none".equals(networkName);
    }

    // Unknown ownership stays distinct: prefer a confirmed external network, then an unknown one, then an owned one.
    private Ownership inspectOwnership(String networkName) {
        try {
            Map<String, String> labels = dockerClients.client().inspectNetworkCmd().withNetworkId(networkName).exec().getLabels();
            return networkOwnership.madeByEmulator(labels) ? Ownership.EMULATOR : Ownership.EXTERNAL;
        } catch (Exception e) {
            LOG.warnv(e, "Could not inspect Docker network {0}; its ownership is unknown: {1}", networkName,
                    e.getMessage());
            return Ownership.UNKNOWN;
        }
    }

    private enum Ownership {
        EXTERNAL, UNKNOWN, EMULATOR
    }

    String currentContainerId() {
        try {
            return Files.readString(Path.of(HOSTNAME_FILE)).trim();
        } catch (Exception e) {
            LOG.debugv("Could not read {0}: {1}", HOSTNAME_FILE, e.getMessage());
            return "";
        }
    }

    record CurrentContainerNetwork(String name, String ipAddress) {
    }
}
