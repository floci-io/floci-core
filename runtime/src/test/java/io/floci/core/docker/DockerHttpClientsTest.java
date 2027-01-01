package io.floci.core.docker;

import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.SSLConfig;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DockerHttpClientsTest {

    @Test
    void build_selectsSshClientForSshUri() throws IOException {
        try (DockerHttpClient client = DockerHttpClients.builder()
                .dockerHost(URI.create("ssh://ubuntu@remote-docker"))
                .maxConnections(10)
                .connectionTimeout(Duration.ofSeconds(30))
                .responseTimeout(Duration.ofMinutes(5))
                .build()) {
            assertThat(client).isInstanceOf(SshDockerHttpClient.class);
        }
    }

    @Test
    void build_selectsApacheClientForStandardSchemes() throws IOException {
        for (String host : new String[] {
                "unix:///var/run/docker.sock",
                "npipe:////./pipe/docker_engine",
                "tcp://127.0.0.1:2375"
        }) {
            try (DockerHttpClient client = DockerHttpClients.builder()
                    .dockerHost(URI.create(host))
                    .maxConnections(10)
                    .connectionTimeout(Duration.ofSeconds(30))
                    .responseTimeout(Duration.ofMinutes(5))
                    .build()) {
                assertThat(client).isInstanceOf(ApacheDockerHttpClient.class);
            }
        }
    }

    @Test
    void builderFromConfig_transfersHostAndSslConfig() throws Exception {
        SSLConfig sslConfig = mock(SSLConfig.class);
        when(sslConfig.getSSLContext()).thenReturn(SSLContext.getDefault());
        DefaultDockerClientConfig config = new DefaultDockerClientConfig.Builder()
                .withDockerHost("tcp://127.0.0.1:2376")
                .withCustomSslConfig(sslConfig)
                .build();

        try (DockerHttpClient client = DockerHttpClients.builder(config)
                .maxConnections(20)
                .connectionTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(30))
                .build()) {
            assertThat(client).isInstanceOf(ApacheDockerHttpClient.class);
        }
        verify(sslConfig).getSSLContext();
    }

    @Test
    void build_rejectsInvalidSshUriEagerly() {
        for (String invalid : new String[] {"ssh:///no-host", "ssh://-oProxyCommand=id"}) {
            assertThrows(IllegalArgumentException.class, () -> DockerHttpClients.builder()
                    .dockerHost(URI.create(invalid))
                    .build(), invalid);
        }
    }

    @Test
    void build_requiresDockerHost() {
        assertThrows(NullPointerException.class, () -> DockerHttpClients.builder().build());
    }
}
