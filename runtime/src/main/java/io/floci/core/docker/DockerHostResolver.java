package io.floci.core.docker;

import io.floci.core.config.FlociCoreConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Detects the hostname that containers should use to reach the Floci host.
 * Different on Linux native Docker vs Docker Desktop (macOS/Windows).
 */
@ApplicationScoped
public class DockerHostResolver {

    private static final Logger LOG = Logger.getLogger(DockerHostResolver.class);

    private static final String HOST_DOCKER_INTERNAL = "host.docker.internal";
    private static final String LINUX_DOCKER_BRIDGE = "172.17.0.1";

    private final FlociCoreConfig config;
    private final AtomicBoolean ufwHintLogged = new AtomicBoolean(false);

    private final ContainerDetector containerDetector;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;

    @Inject
    public DockerHostResolver(FlociCoreConfig config, ContainerDetector containerDetector,
                              CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        this.config = config;
        this.containerDetector = containerDetector;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
    }

    public DockerHostResolver(FlociCoreConfig config, ContainerDetector containerDetector) {
        this(config, containerDetector, null);
    }

    public String resolve() {
        Optional<String> override = config.docker().hostOverride();
        if (override.isPresent() && !override.get().isBlank()) {
            LOG.debugv("Using configured docker host override: {0}", override.get());
            return override.get();
        }
        if (containerDetector.isRunningInContainer()) {
            if (currentContainerNetworkResolver != null) {
                Optional<String> currentNetworkIp = currentContainerNetworkResolver.resolveContainerIp();
                if (currentNetworkIp.isPresent()) {
                    LOG.infov("Running in Docker: containers reach the emulator at its current network IP {0}",
                            currentNetworkIp.get());
                    return currentNetworkIp.get();
                }
            }
            // This container's own IP, so containers on the same network reach the endpoints the emulator binds on
            // every interface inside this container.
            try {
                String ip = InetAddress.getLocalHost().getHostAddress();
                LOG.infov("Running in Docker: containers reach the emulator at its container IP {0}", ip);
                return ip;
            } catch (Exception e) {
                LOG.warnv("Could not resolve local host address, falling back to bridge IP: {0}", e.getMessage());
                return LINUX_DOCKER_BRIDGE;
            }
        }
        // The emulator runs natively on the host, so containers use host.docker.internal:
        //   - On macOS and Windows (Docker Desktop) the alias is in every container's /etc/hosts and routes through
        //     the Docker VM to the host.
        //   - On native Linux Docker it is not, so the container builder adds host.docker.internal:host-gateway to
        //     each container's extra hosts.
        LOG.debugv("Emulator on the host ({0}): containers use host.docker.internal", System.getProperty("os.name"));
        if (isLinuxHost() && ufwHintLogged.compareAndSet(false, true)) {
            LOG.info("Containers reach the emulator through host.docker.internal (translated to the docker bridge "
                    + "gateway). On Linux hosts running UFW with the default 'INPUT DROP' policy this path is "
                    + "blocked and calls from containers time out. If you see that, run: "
                    + "'sudo ufw allow in on docker0'.");
        }
        return HOST_DOCKER_INTERNAL;
    }

    /**
     * The address a container on {@code network} reaches Floci at. Floci in a container answers on every network it is
     * on, and Docker isolates one user-defined network from another, so a container on one of them other than the one
     * {@link #resolve()} picks reaches Floci only at its address there. Otherwise, and with an override configured,
     * the address {@link #resolve()} gives.
     */
    public String resolveOn(String network) {
        Optional<String> override = config.docker().hostOverride();
        if ((override.isEmpty() || override.get().isBlank()) && currentContainerNetworkResolver != null
                && containerDetector.isRunningInContainer()) {
            Optional<String> address = currentContainerNetworkResolver.resolveContainerIpOn(network);
            if (address.isPresent()) {
                return address.get();
            }
        }
        return resolve();
    }

    /**
     * Floci's own address on {@code network} when Floci is on it, whatever the docker host override says: a container
     * there reaches it directly, and Floci sees the container's own address, which a service answering by its caller
     * (an instance metadata endpoint) needs. The override names Floci as other hosts reach it, through which a request
     * arrives from the Docker host instead. Empty when Floci isn't on the network.
     */
    public Optional<String> attachedAddressOn(String network) {
        if (network == null || currentContainerNetworkResolver == null) {
            return Optional.empty();
        }
        return currentContainerNetworkResolver.resolveContainerIpOn(network);
    }

    /** True when the emulator is running natively on a Linux host (not on Docker Desktop). */
    public boolean isLinuxHost() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("linux") || os.contains("nix") || os.contains("nux");
    }
}
