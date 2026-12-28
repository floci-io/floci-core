package io.floci.core.docker;

import io.floci.core.config.CoreTlsConfig;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.dns.ContainerDns;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.tls.ServedCertificate;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Launched containers talk to the Floci process directly, so the port must be the one Floci
 * listens on ({@code quarkus.http.port}, or {@code port} under TLS where the proxy owns the
 * public port), not the host-facing port advertised in {@code base-url}.
 * With {@code docker run -p 4811:4566 -e FLOCI_BASE_URL=http://localhost:4811}, port 4811 exists
 * only on the host; inside the Docker network Floci answers on 4566.
 */
class ContainerReachableEndpointTest {

    private final FlociCoreConfig config = mock(FlociCoreConfig.class);
    private final DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
    private final ContainerDns containerDns = mock(ContainerDns.class);
    private final CoreTlsConfig tls = mock(CoreTlsConfig.class);
    private final ServedCertificate servedCertificate = mock(ServedCertificate.class);
    private final ContainerReachableEndpoint endpoint = endpoint(4566);

    private ContainerReachableEndpoint endpoint(int httpPort) {
        when(config.tls()).thenReturn(tls);
        return new ContainerReachableEndpoint(config, dockerHostResolver, containerDns, servedCertificate, httpPort);
    }

    private void hostMappedTo4811() {
        lenient().when(config.port()).thenReturn(4566);
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4811");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
    }

    @Test
    void embeddedDnsUsesListenPortNotAdvertisedPort() {
        hostMappedTo4811();
        when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));

        assertEquals("http://" + EmulatorNamesResolver.DEFAULT_SUFFIX + ":4566", endpoint.baseUrl());
    }

    @Test
    void explicitDnsUsesDockerHostEvenWhenEmbeddedDnsIsRunning() {
        hostMappedTo4811();
        lenient().when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.9");

        assertEquals("http://172.18.0.9:4566", endpoint.baseUrl(false));
    }

    @Test
    void dockerHostFallbackUsesListenPortNotAdvertisedPort() {
        hostMappedTo4811();
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");

        assertEquals("http://172.18.0.2:4566", endpoint.baseUrl());
    }

    @Test
    void customListenPortAndHostnameAreHonoured() {
        // Listen port, advertised port and the emulator's port all differ, so only quarkus.http.port can
        // yield 4900.
        lenient().when(config.port()).thenReturn(4566);
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4811");
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));

        assertEquals("http://floci:4900", endpoint(4900).baseUrl());
    }

    @Test
    void httpPortOverriddenAloneIsTheListenPort() {
        // QUARKUS_HTTP_PORT=4811 FLOCI_BASE_URL=http://localhost:4811 with the emulator's port left at 4566:
        // the server listens on 4811, so that is where containers must call.
        lenient().when(config.port()).thenReturn(4566);
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4811");
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");

        assertEquals("http://172.18.0.2:4811", endpoint(4811).baseUrl());
        assertEquals("http://172.18.0.2:4811", endpoint(4811).baseUrl(false));
    }

    @Test
    void tlsUsesPublicProxyPortNotInternalHttpPort() {
        // TLS pins quarkus.http.port to a loopback-only backend (4510); the emulator's TLS proxy
        // serves its port, the only one a container can reach.
        when(tls.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");

        assertEquals("http://172.18.0.2:4566", endpoint(4510).baseUrl());
        assertEquals("http://172.18.0.2:4566", endpoint(4510).baseUrl(false));
    }

    @Test
    void preferredUrlIsHttpsForAHostTheCertificateNames() {
        when(tls.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(config.hostname()).thenReturn(Optional.empty());
        when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(servedCertificate.serves(EmulatorNamesResolver.DEFAULT_SUFFIX)).thenReturn(true);

        assertEquals("https://" + EmulatorNamesResolver.DEFAULT_SUFFIX + ":4566",
                endpoint(4510).preferHttpsBaseUrl());
    }

    @Test
    void preferredUrlStaysHttpForAnIpTheCertificateDoesNotName() {
        // The container-IP fallback when the embedded DNS server cannot start, or an IP set as
        // docker.host-override: the leaf does not name it, so a client verifying the certificate
        // would refuse https where http works.
        when(tls.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");
        when(servedCertificate.serves("172.18.0.2")).thenReturn(false);

        assertEquals("http://172.18.0.2:4566", endpoint(4510).preferHttpsBaseUrl());
    }

    @Test
    void httpsBaseUrlWithoutEmbeddedDnsNamesTheDockerHostTheCertificateNames() {
        // A container that cannot use Floci's DNS server reaches Floci on the Docker host, which
        // the self-signed certificate names when Floci runs natively.
        when(tls.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        lenient().when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(dockerHostResolver.resolve()).thenReturn("host.docker.internal");
        when(servedCertificate.serves("host.docker.internal")).thenReturn(true);

        assertEquals(Optional.of("https://host.docker.internal:4566"), endpoint(4510).httpsBaseUrl(false));
    }

    @Test
    void httpsBaseUrlIsEmptyForAHostTheCertificateDoesNotName() {
        when(tls.enabled()).thenReturn(true);
        when(config.hostname()).thenReturn(Optional.empty());
        when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");
        when(servedCertificate.serves(EmulatorNamesResolver.DEFAULT_SUFFIX)).thenReturn(false);
        when(servedCertificate.serves("172.18.0.2")).thenReturn(false);

        assertEquals(Optional.empty(), endpoint(4510).httpsBaseUrl(true));
        assertEquals(Optional.empty(), endpoint(4510).httpsBaseUrl(false));
    }

    @Test
    void httpsBaseUrlIsEmptyWithTlsOff() {
        when(tls.enabled()).thenReturn(false);

        assertEquals(Optional.empty(), endpoint(4566).httpsBaseUrl(true));
        verifyNoInteractions(servedCertificate);
    }

    @Test
    void preferredUrlIsHttpWithoutTls() {
        hostMappedTo4811();
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");

        assertEquals("http://172.18.0.2:4566", endpoint(4566).preferHttpsBaseUrl());
    }

    @Test
    void aContainerOnAnotherNetworkGetsTheAddressThere() {
        hostMappedTo4811();
        lenient().when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        lenient().when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");
        when(dockerHostResolver.resolveOn("vpc-net")).thenReturn("172.30.0.5");

        assertEquals("http://172.30.0.5:4566", endpoint.baseUrl(false, "vpc-net"));
        assertEquals("http://172.18.0.2:4566", endpoint.baseUrl(false));
    }

    @Test
    void theNetworkDoesNotChangeTheNameUsedWithEmbeddedDns() {
        hostMappedTo4811();
        when(containerDns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));

        assertEquals("http://" + EmulatorNamesResolver.DEFAULT_SUFFIX + ":4566", endpoint.baseUrl(true, "vpc-net"));
        verifyNoInteractions(dockerHostResolver);
    }

    @Test
    void theNetworkIsUsedWhenEmbeddedDnsIsNotRunning() {
        hostMappedTo4811();
        when(containerDns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolveOn("vpc-net")).thenReturn("172.30.0.5");

        assertEquals("http://172.30.0.5:4566", endpoint.baseUrl(true, "vpc-net"));
    }

    @Test
    void httpsOnANetworkNeedsACertificateThatNamesTheAddressThere() {
        when(tls.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");
        when(dockerHostResolver.resolveOn("vpc-net")).thenReturn("172.30.0.5");
        when(dockerHostResolver.resolveOn("other-net")).thenReturn("172.31.0.5");
        when(servedCertificate.serves("172.18.0.2")).thenReturn(true);
        when(servedCertificate.serves("172.30.0.5")).thenReturn(true);

        assertEquals(Optional.of("https://172.30.0.5:4566"), endpoint(4510).httpsBaseUrl(false, "vpc-net"));
        assertEquals(Optional.empty(), endpoint(4510).httpsBaseUrl(false, "other-net"));
    }

    @Test
    void httpsOnANetworkIsEmptyWithTlsOff() {
        when(tls.enabled()).thenReturn(false);

        assertEquals(Optional.empty(), endpoint(4566).httpsBaseUrl(false, "vpc-net"));
        verifyNoInteractions(servedCertificate);
    }
}
