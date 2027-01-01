/*
 * Adapted from docker-java 3.7.1, docker-java-transport-httpclient5,
 * com.github.dockerjava.httpclient5.ApacheDockerHttpClient and ApacheDockerHttpClientImpl.
 * Copyright docker-java contributors, licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). Changes: dedicated ssh:// transport over
 * SshStdioSocket with idle-connection validation, idle eviction, and unlimited response
 * timeout on long-lived streams.
 */
package io.floci.core.docker;

import com.github.dockerjava.transport.DockerHttpClient;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.ContentLengthStrategy;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpMessage;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.impl.DefaultContentLengthStrategy;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.EmptyInputStream;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.apache.hc.core5.net.URIAuthority;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@link DockerHttpClient} over Apache HttpClient 5 for {@code ssh://} Docker daemons, opening each connection via
 * {@link SshStdioSocket} and {@link SshDockerEndpoint#dialStdioCommand(URI)}.
 */
final class SshDockerHttpClient implements DockerHttpClient {

    static final TimeValue VALIDATE_AFTER_INACTIVITY = TimeValue.ofSeconds(1);
    static final TimeValue EVICT_IDLE_AFTER = TimeValue.ofSeconds(30);
    private static final DnsResolver LOOPBACK_DNS_RESOLVER = new DnsResolver() {
        @Override
        public InetAddress[] resolve(String host) {
            return new InetAddress[] {InetAddress.getLoopbackAddress()};
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return InetAddress.getLoopbackAddress().getHostAddress();
        }
    };

    private final CloseableHttpClient httpClient;
    private final HttpHost host;
    private final RequestConfig streamRequestConfig;

    SshDockerHttpClient(URI dockerHost, int maxConnections, Duration connectionTimeout, Duration responseTimeout) {
        this(dockerHost, maxConnections, connectionTimeout, responseTimeout,
                dialSocketSupplier(dockerHost));
    }

    private static SocketSupplier dialSocketSupplier(URI dockerHost) {
        Objects.requireNonNull(dockerHost, "dockerHost");
        if (!SshDockerEndpoint.isSshHost(dockerHost.toString())) {
            throw new IllegalArgumentException("Expected ssh:// Docker host, got: " + dockerHost);
        }
        List<String> dialCommand = List.copyOf(SshDockerEndpoint.dialStdioCommand(dockerHost));
        return () -> SshStdioSocket.open(dialCommand);
    }

    SshDockerHttpClient(URI dockerHost, int maxConnections, Duration connectionTimeout, Duration responseTimeout,
                        SocketSupplier socketSupplier) {
        Objects.requireNonNull(dockerHost, "dockerHost");
        Objects.requireNonNull(socketSupplier, "socketSupplier");
        if (!SshDockerEndpoint.isSshHost(dockerHost.toString())) {
            throw new IllegalArgumentException("Expected ssh:// Docker host, got: " + dockerHost);
        }

        this.host = new HttpHost("ssh", "localhost", 2375);

        HttpClientConnectionOperator connectionOperator = new DefaultHttpClientConnectionOperator(
                socksProxy -> socketSupplier.open(),
                DefaultSchemePortResolver.INSTANCE,
                LOOPBACK_DNS_RESOLVER,
                name -> null);

        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager(
                connectionOperator, null, null, null,
                new ManagedHttpClientConnectionFactory(null, null, null, null,
                        SshDockerHttpClient::determineLength, null));
        connectionManager.setDefaultSocketConfig(SocketConfig.copy(SocketConfig.DEFAULT)
                .setSoTimeout(Timeout.ZERO_MILLISECONDS)
                .build());
        connectionManager.setMaxTotal(maxConnections);
        connectionManager.setDefaultMaxPerRoute(maxConnections);
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setValidateAfterInactivity(VALIDATE_AFTER_INACTIVITY)
                .setConnectTimeout(connectionTimeout != null
                        ? Timeout.of(connectionTimeout.toNanos(), TimeUnit.NANOSECONDS) : null)
                .build();
        connectionManager.setDefaultConnectionConfig(connectionConfig);

        RequestConfig requestConfig = RequestConfig.custom()
                .setResponseTimeout(responseTimeout != null
                        ? Timeout.of(responseTimeout.toNanos(), TimeUnit.NANOSECONDS) : null)
                .build();
        this.streamRequestConfig = RequestConfig.copy(requestConfig).setResponseTimeout(Timeout.DISABLED).build();

        this.httpClient = HttpClients.custom()
                .setRequestExecutor(new HijackingHttpRequestExecutor(null))
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .evictIdleConnections(EVICT_IDLE_AFTER)
                .disableConnectionState()
                .build();
    }

    private static long determineLength(HttpMessage message) throws HttpException {
        Header transferEncoding = message.getFirstHeader(HttpHeaders.TRANSFER_ENCODING);
        if (transferEncoding != null && "identity".equalsIgnoreCase(transferEncoding.getValue())) {
            return ContentLengthStrategy.UNDEFINED;
        }
        return DefaultContentLengthStrategy.INSTANCE.determineLength(message);
    }

    @Override
    public Response execute(Request request) {
        HttpContext context = new HttpCoreContext();
        HttpUriRequestBase httpRequest = new HttpUriRequestBase(request.method(), URI.create(request.path()));
        httpRequest.setScheme(host.getSchemeName());
        httpRequest.setAuthority(new URIAuthority(host.getHostName(), host.getPort()));

        request.headers().forEach(httpRequest::addHeader);

        byte[] bodyBytes = request.bodyBytes();
        if (bodyBytes != null) {
            httpRequest.setEntity(new ByteArrayEntity(bodyBytes, null));
        } else if (request.body() != null) {
            httpRequest.setEntity(new InputStreamEntity(request.body(), null));
        }

        if (isLongLivedStream(request)) {
            httpRequest.setConfig(streamRequestConfig);
        }

        if (request.hijackedInput() != null) {
            context.setAttribute(HijackingHttpRequestExecutor.HIJACKED_INPUT_ATTRIBUTE, request.hijackedInput());
            httpRequest.setHeader("Upgrade", "tcp");
            httpRequest.setHeader("Connection", "Upgrade");
        }

        try {
            ClassicHttpResponse response = httpClient.executeOpen(host, httpRequest, context);
            return new SshResponse(httpRequest, response);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void close() throws IOException {
        httpClient.close();
    }

    static boolean isLongLivedStream(Request request) {
        if (request.hijackedInput() != null) {
            return true;
        }
        String path = request.path();
        int queryStart = path.indexOf('?');
        String route = queryStart < 0 ? path : path.substring(0, queryStart);
        String query = queryStart < 0 ? "" : path.substring(queryStart + 1);
        return switch (request.method()) {
            case "POST" -> route.endsWith("/wait")
                    || route.endsWith("/attach")
                    || route.endsWith("/build")
                    || route.endsWith("/images/create")
                    || (route.contains("/exec/") && route.endsWith("/start"));
            case "GET" -> route.endsWith("/events")
                    || (route.endsWith("/logs") && queryFlag(query, "follow", false))
                    || (route.endsWith("/stats") && queryFlag(query, "stream", true));
            default -> false;
        };
    }

    private static boolean queryFlag(String query, String name, boolean defaultValue) {
        for (String param : query.split("&")) {
            if (param.startsWith(name + "=")) {
                String value = param.substring(name.length() + 1);
                return "1".equals(value) || "true".equalsIgnoreCase(value);
            }
        }
        return defaultValue;
    }

    @FunctionalInterface
    interface SocketSupplier {
        Socket open() throws IOException;
    }

    private static final class SshResponse implements Response {

        private static final Logger LOG = Logger.getLogger(SshResponse.class);

        private final HttpUriRequestBase request;
        private final ClassicHttpResponse response;
        private InputStream body;

        SshResponse(HttpUriRequestBase request, ClassicHttpResponse response) {
            this.request = request;
            this.response = response;
        }

        @Override
        public int getStatusCode() {
            return response.getCode();
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            return Stream.of(response.getHeaders()).collect(Collectors.groupingBy(
                    NameValuePair::getName,
                    Collectors.mapping(NameValuePair::getValue, Collectors.toList())));
        }

        @Override
        public String getHeader(String name) {
            Header header = response.getFirstHeader(name);
            return header != null ? header.getValue() : null;
        }

        @Override
        public InputStream getBody() {
            try {
                if (body == null) {
                    body = response.getEntity() != null
                            ? response.getEntity().getContent() : EmptyInputStream.INSTANCE;
                }
                return body;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void close() {
            try {
                request.abort();
            } catch (Exception e) {
                LOG.debugv(e, "Failed to abort the Docker request");
            }
            try {
                response.close();
            } catch (ConnectionClosedException e) {
                LOG.tracev(e, "Docker response already closed");
            } catch (Exception e) {
                LOG.debugv(e, "Failed to close the Docker response");
            }
        }
    }
}
