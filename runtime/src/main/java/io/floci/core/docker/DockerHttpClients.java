package io.floci.core.docker;

import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.transport.SSLConfig;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Factory for {@link DockerHttpClient}: creates {@link SshDockerHttpClient} for {@code ssh://} Docker hosts and
 * delegates every other scheme ({@code unix://}, {@code npipe://}, {@code tcp://}) to docker-java's
 * {@link ApacheDockerHttpClient}.
 */
public final class DockerHttpClients {

    private DockerHttpClients() {
    }

    /** Returns an empty builder configured through {@link Builder#dockerHost(URI)}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Returns a builder pre-populated with {@code config}'s Docker host and SSL config. */
    public static Builder builder(DefaultDockerClientConfig config) {
        Objects.requireNonNull(config, "config");
        return new Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig());
    }

    /** Builder mirroring {@link ApacheDockerHttpClient.Builder} with {@code ssh://} support. */
    public static final class Builder {

        private URI dockerHost;
        private SSLConfig sslConfig;
        private int maxConnections = Integer.MAX_VALUE;
        private Duration connectionTimeout;
        private Duration responseTimeout;

        private Builder() {
        }

        public Builder dockerHost(URI value) {
            this.dockerHost = Objects.requireNonNull(value, "dockerHost");
            return this;
        }

        public Builder sslConfig(SSLConfig value) {
            this.sslConfig = value;
            return this;
        }

        public Builder maxConnections(int value) {
            this.maxConnections = value;
            return this;
        }

        public Builder connectionTimeout(Duration value) {
            this.connectionTimeout = value;
            return this;
        }

        public Builder responseTimeout(Duration value) {
            this.responseTimeout = value;
            return this;
        }

        public DockerHttpClient build() {
            Objects.requireNonNull(dockerHost, "dockerHost");
            if (SshDockerEndpoint.isSshHost(dockerHost.toString())) {
                return new SshDockerHttpClient(dockerHost, maxConnections, connectionTimeout, responseTimeout);
            }
            return new ApacheDockerHttpClient.Builder()
                    .dockerHost(dockerHost)
                    .sslConfig(sslConfig)
                    .maxConnections(maxConnections)
                    .connectionTimeout(connectionTimeout)
                    .responseTimeout(responseTimeout)
                    .build();
        }
    }
}
