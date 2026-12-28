package io.floci.core.docker;

import io.floci.core.config.FlociCoreConfig;
import io.floci.core.dns.ContainerDns;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.tls.ServedCertificate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Computes the emulator's base URL reachable from <em>inside</em> a Docker container that the emulator launches.
 *
 * <p>While the emulator runs a DNS server for its containers ({@link ContainerDns}), a container that has it as its
 * resolver reaches the emulator by the configured hostname, or the default DNS suffix. Otherwise the URL names the raw
 * Docker host address (e.g. {@code host.docker.internal} or a container IP) that {@link DockerHostResolver} resolves.
 */
@ApplicationScoped
public class ContainerReachableEndpoint {

    private final FlociCoreConfig config;
    private final DockerHostResolver dockerHostResolver;
    private final ContainerDns containerDns;
    private final ServedCertificate servedCertificate;
    private final int httpPort;

    @Inject
    public ContainerReachableEndpoint(FlociCoreConfig config,
                                      DockerHostResolver dockerHostResolver,
                                      ContainerDns containerDns,
                                      ServedCertificate servedCertificate,
                                      @ConfigProperty(name = "quarkus.http.port") int httpPort) {
        this.config = config;
        this.dockerHostResolver = dockerHostResolver;
        this.containerDns = containerDns;
        this.servedCertificate = servedCertificate;
        this.httpPort = httpPort;
    }

    /**
     * The {@code http://host:port} base URL reachable from inside a launched container that has the emulator's DNS
     * server as its resolver, when there is one.
     *
     * <p>The port is the one the emulator listens on, not the port in {@code base-url}: base-url advertises the
     * host-facing address, which differs under a port mapping such as {@code -p 4811:4566} and is refused inside the
     * Docker network. That is {@code quarkus.http.port}, which defaults to the emulator's {@code port} but can be
     * overridden on its own; with TLS enabled the HTTP server moves to a loopback-only internal port and the public
     * listener is the emulator's TLS proxy on {@code port}.
     */
    public String baseUrl() {
        return baseUrl(true);
    }

    /** Uses the Docker host when the container does not receive the emulator's DNS resolver. */
    public String baseUrl(boolean useEmbeddedDns) {
        return httpUrl(host(useEmbeddedDns, dockerHostResolver::resolve));
    }

    /**
     * {@link #baseUrl(boolean)} for a container on {@code network}. Where the URL names the Docker host, it is the
     * address {@link DockerHostResolver#resolveOn(String)} gives: Docker isolates one user-defined network from
     * another, so a container may not reach the emulator at its address on a network it is not on.
     */
    public String baseUrl(boolean useEmbeddedDns, String network) {
        return httpUrl(host(useEmbeddedDns, () -> dockerHostResolver.resolveOn(network)));
    }

    private String httpUrl(String host) {
        return "http://" + host + ":" + port();
    }

    private String host(boolean useEmbeddedDns, Supplier<String> dockerHost) {
        return useEmbeddedDns && containerDns.getServerIp().isPresent()
                ? config.hostname().orElse(EmulatorNamesResolver.DEFAULT_SUFFIX)
                : dockerHost.get();
    }

    /** The port of {@link #baseUrl()}: the one a launched container can reach the emulator on. */
    public int port() {
        return config.tls().enabled() ? config.port() : httpPort;
    }

    /**
     * {@link #baseUrl()} over https where {@link #httpsBaseUrl(boolean)} has a URL, over http otherwise. For a client
     * that prefers https but also works with http: https under a certificate that does not name the host would fail
     * where http works.
     */
    public String preferHttpsBaseUrl() {
        return httpsBaseUrl(true).orElseGet(this::baseUrl);
    }

    /**
     * {@link #baseUrl(boolean)} over https, when the emulator serves TLS under a certificate that names its host, so
     * a client that verifies the name accepts it. Empty otherwise: with TLS off, or for a host the certificate
     * does not name, such as an IP from {@code docker.host-override}, the container-IP fallback, or a
     * name a user-provided certificate was not issued for.
     */
    public Optional<String> httpsBaseUrl(boolean useEmbeddedDns) {
        return httpsUrl(useEmbeddedDns, dockerHostResolver::resolve);
    }

    /** {@link #httpsBaseUrl(boolean)} for a container on {@code network}, as {@link #baseUrl(boolean, String)}. */
    public Optional<String> httpsBaseUrl(boolean useEmbeddedDns, String network) {
        return httpsUrl(useEmbeddedDns, () -> dockerHostResolver.resolveOn(network));
    }

    private Optional<String> httpsUrl(boolean useEmbeddedDns, Supplier<String> dockerHost) {
        if (!config.tls().enabled()) {
            return Optional.empty();
        }
        String host = host(useEmbeddedDns, dockerHost);
        return servedCertificate.serves(host) ? Optional.of("https://" + host + ":" + port()) : Optional.empty();
    }
}
