package io.floci.core.docker;

import com.github.dockerjava.transport.DockerHttpClient.Request;
import com.github.dockerjava.transport.DockerHttpClient.Response;
import org.apache.hc.core5.http.ProtocolException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SshDockerHttpClientTest {

    @Test
    void rejectsNonSshDockerHost() {
        assertThrows(IllegalArgumentException.class, () -> new SshDockerHttpClient(
                URI.create("tcp://127.0.0.1:2375"), 4, Duration.ofSeconds(5), Duration.ofSeconds(5),
                Socket::new));
    }

    @Test
    void executesHttpGetAndReadsIdentityTransferEncodingResponse() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> requestLine = acceptOnce(server, out -> {
                out.write(("HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: identity\r\n"
                        + "Connection: close\r\n"
                        + "\r\n"
                        + "OK").getBytes(StandardCharsets.US_ASCII));
                out.flush();
            });

            try (SshDockerHttpClient client = testClient(server.getLocalPort())) {
                Request request = Request.builder()
                        .method(Request.Method.GET)
                        .path("/_ping")
                        .build();

                try (Response response = client.execute(request)) {
                    assertThat(response.getStatusCode()).isEqualTo(200);
                    assertThat(response.getHeader("Transfer-Encoding")).isEqualTo("identity");
                    assertThat(response.getHeaders()).containsKey("Transfer-Encoding");
                    assertThat(new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8))
                            .isEqualTo("OK");
                }
            }

            assertThat(requestLine.get(5, TimeUnit.SECONDS)).startsWith("GET /_ping HTTP/1.1");
        }
    }

    @Test
    void executesHttpPostWithByteArrayBody() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> captured = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try (Socket accepted = server.accept()) {
                    InputStream in = accepted.getInputStream();
                    String headers = readUntilBlankLine(in);
                    byte[] body = in.readNBytes(5);
                    captured.complete(headers + "::" + new String(body, StandardCharsets.UTF_8));
                    OutputStream out = accepted.getOutputStream();
                    out.write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (Exception e) {
                    captured.completeExceptionally(e);
                }
            });

            try (SshDockerHttpClient client = testClient(server.getLocalPort())) {
                Request request = Request.builder()
                        .method(Request.Method.POST)
                        .path("/containers/abc/start")
                        .putHeader("Content-Type", "application/json")
                        .bodyBytes("hello".getBytes(StandardCharsets.UTF_8))
                        .build();

                try (Response response = client.execute(request)) {
                    assertThat(response.getStatusCode()).isEqualTo(204);
                }
            }

            assertThat(captured.get(5, TimeUnit.SECONDS)).contains("POST /containers/abc/start HTTP/1.1")
                    .endsWith("::hello");
        }
    }

    @Test
    void executesHttpPostWithInputStreamBody() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> captured = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try (Socket accepted = server.accept()) {
                    InputStream in = accepted.getInputStream();
                    String headers = readUntilBlankLine(in);
                    String chunkedBody = readUntilTerminator(in, "0\r\n\r\n");
                    captured.complete(headers + "::" + chunkedBody);
                    OutputStream out = accepted.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (Exception e) {
                    captured.completeExceptionally(e);
                }
            });

            try (SshDockerHttpClient client = testClient(server.getLocalPort())) {
                Request request = Request.builder()
                        .method(Request.Method.POST)
                        .path("/containers/abc/archive")
                        .body(new ByteArrayInputStream("stream".getBytes(StandardCharsets.UTF_8)))
                        .build();

                try (Response response = client.execute(request)) {
                    assertThat(response.getStatusCode()).isEqualTo(200);
                }
            }

            assertThat(captured.get(5, TimeUnit.SECONDS))
                    .contains("POST /containers/abc/archive HTTP/1.1")
                    .contains("Transfer-Encoding: chunked")
                    .contains("stream");
        }
    }

    @Test
    void closeClosesPooledSockets() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket accepted = server.accept()) {
                    readUntilBlankLine(accepted.getInputStream());
                    OutputStream out = accepted.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    accepted.getInputStream().read();
                } catch (IOException ignored) {
                    // Server socket closes once the client shuts down its pool.
                }
            });

            List<Socket> opened = new ArrayList<>();
            SshDockerHttpClient client = new SshDockerHttpClient(
                    URI.create("ssh://remote-docker"),
                    4,
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(5),
                    () -> {
                        LoopbackTestSocket socket = new LoopbackTestSocket(server.getLocalPort());
                        opened.add(socket);
                        return socket;
                    });

            Request request = Request.builder().method(Request.Method.GET).path("/_ping").build();
            try (Response response = client.execute(request)) {
                assertThat(response.getStatusCode()).isEqualTo(200);
                assertThat(new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("OK");
            }
            assertThat(opened).hasSize(1);
            assertThat(opened.getFirst().isClosed()).isFalse();

            client.close();

            assertThat(opened.getFirst().isClosed()).isTrue();
        }
    }

    @Test
    void executesHijackedRequestWhenServerSwitchesProtocols() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> hijackedReceived = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try (Socket accepted = server.accept()) {
                    InputStream in = accepted.getInputStream();
                    String headers = readUntilBlankLine(in);
                    OutputStream out = accepted.getOutputStream();
                    out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Upgrade: tcp\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] stdinBytes = in.readNBytes(8);
                    out.write("from-daemon".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    hijackedReceived.complete(headers + "::" + new String(stdinBytes, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    hijackedReceived.completeExceptionally(e);
                }
            });

            try (SshDockerHttpClient client = testClient(server.getLocalPort())) {
                Request request = Request.builder()
                        .method(Request.Method.POST)
                        .path("/exec/123/start")
                        .hijackedInput(new ByteArrayInputStream("to-stdin".getBytes(StandardCharsets.UTF_8)))
                        .build();

                try (Response response = client.execute(request)) {
                    assertThat(response.getStatusCode()).isEqualTo(200);
                    assertThat(new String(response.getBody().readNBytes(11), StandardCharsets.UTF_8))
                            .isEqualTo("from-daemon");
                }
            }

            assertThat(hijackedReceived.get(5, TimeUnit.SECONDS))
                    .contains("Upgrade: tcp")
                    .endsWith("::to-stdin");
        }
    }

    @Test
    void hijackedRequestFailsWhenServerDoesNotSwitchProtocols() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            acceptOnce(server, out -> {
                out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
            });

            try (SshDockerHttpClient client = testClient(server.getLocalPort())) {
                Request request = Request.builder()
                        .method(Request.Method.POST)
                        .path("/exec/123/start")
                        .hijackedInput(new ByteArrayInputStream(new byte[0]))
                        .build();

                RuntimeException failure = assertThrows(RuntimeException.class, () -> client.execute(request));
                assertThat(failure).hasRootCauseInstanceOf(ProtocolException.class);
                assertThat(failure.getCause()).hasMessageContaining("Expected 101 Switching Protocols");
            }
        }
    }

    @Test
    void classifiesLongLivedStreamsAccurately() {
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.POST, "/v1.45/containers/1/wait")))
                .isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.POST, "/containers/1/attach")))
                .isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.POST, "/build"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.POST, "/images/create"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.POST, "/exec/e1/start"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(request(Request.Method.GET, "/events"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/1/logs?follow=1"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/1/logs?follow=true"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/1/logs?tail=100"))).isFalse();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/1/stats"))).isTrue();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/1/stats?stream=false"))).isFalse();
        assertThat(SshDockerHttpClient.isLongLivedStream(
                request(Request.Method.GET, "/containers/json"))).isFalse();

        Request hijacked = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/1/custom")
                .hijackedInput(new ByteArrayInputStream(new byte[0]))
                .build();
        assertThat(SshDockerHttpClient.isLongLivedStream(hijacked)).isTrue();
    }

    private static Request request(Request.Method method, String path) {
        return Request.builder().method(method).path(path).headers(Map.of()).build();
    }

    private static SshDockerHttpClient testClient(int port) {
        return new SshDockerHttpClient(
                URI.create("ssh://remote-docker"),
                4,
                Duration.ofSeconds(5),
                Duration.ofSeconds(5),
                () -> new LoopbackTestSocket(port));
    }

    private static CompletableFuture<String> acceptOnce(ServerSocket server, SocketResponder responder) {
        CompletableFuture<String> requestHeaders = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (Socket accepted = server.accept()) {
                requestHeaders.complete(readUntilBlankLine(accepted.getInputStream()));
                responder.respond(accepted.getOutputStream());
            } catch (Exception e) {
                requestHeaders.completeExceptionally(e);
            }
        });
        return requestHeaders;
    }

    private static String readUntilBlankLine(InputStream in) throws IOException {
        return readUntilTerminator(in, "\r\n\r\n");
    }

    private static String readUntilTerminator(InputStream in, String terminator) throws IOException {
        StringBuilder builder = new StringBuilder();
        while (true) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            builder.append((char) b);
            if (builder.length() >= terminator.length()
                    && builder.substring(builder.length() - terminator.length()).equals(terminator)) {
                break;
            }
        }
        return builder.toString();
    }

    @FunctionalInterface
    private interface SocketResponder {
        void respond(OutputStream out) throws IOException;
    }

    /** Connects when httpclient5 calls {@link Socket#connect(SocketAddress, int)}, avoiding double-connect errors. */
    private static final class LoopbackTestSocket extends Socket {

        private final int port;

        LoopbackTestSocket(int port) {
            this.port = port;
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            super.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeout);
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }
    }
}
