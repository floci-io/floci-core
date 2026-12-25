package io.floci.core.dns;

import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.core.dns.DnsTestPackets.query;
import static io.floci.core.dns.DnsTestPackets.replyTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DnsServerTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final DnsResolver OWN_NAMES = new EmulatorNamesResolver(List.of("floci"));

    private Vertx vertx;
    // Vert.x and the JDK both name their UDP socket DatagramSocket.
    private java.net.DatagramSocket upstream;

    @BeforeEach
    void open() throws IOException {
        vertx = Vertx.vertx();
        upstream = new java.net.DatagramSocket(0, InetAddress.getByName(LOOPBACK));
    }

    @AfterEach
    void close() throws Exception {
        upstream.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void answersOwnNamesWithTheAddressItListensOn() throws Exception {
        byte[] packet = query("bucket.floci", 7);

        assertArrayEquals(DnsResponse.address(LOOPBACK).encode(DnsQuery.parse(packet).orElseThrow()),
                ask(listen(OWN_NAMES, true), packet));
    }

    @Test
    void passesOtherNamesToTheUpstreamAndItsAnswerBack() throws Exception {
        byte[] packet = query("example.com", 7);
        byte[] answer = replyTo(packet, 900);
        answerUpstream(answer);

        assertArrayEquals(answer, ask(listen(OWN_NAMES, true), packet));
    }

    @Test
    void theHostListenerRefusesOtherNames() throws Exception {
        assertEquals(DnsResponse.REFUSED, responseCode(ask(listen(OWN_NAMES, false), query("example.com", 7))));
    }

    @Test
    void sendsAQueryToTheResolversChosenForIt() throws Exception {
        byte[] packet = query("corp.example", 7);
        byte[] answer = replyTo(packet, packet.length);
        answerUpstream(answer);
        DnsResolver.Outcome chosen = new DnsResolver.Forward(List.of(target()));

        // A listener that refuses unknown names still forwards those a resolver sends somewhere.
        assertArrayEquals(answer, ask(listen((query, client) -> chosen, false), packet));
    }

    @Test
    void reportsAServerFailureWhenNoChosenResolverAnswers() throws Exception {
        // Nothing listens on port 1 of the loopback.
        DnsResolver.Outcome chosen = new DnsResolver.Forward(List.of(new DnsTarget(LOOPBACK, 1)));

        assertEquals(DnsResponse.SERVER_FAILURE,
                responseCode(ask(listen((query, client) -> chosen, true), query("corp.example", 7))));
    }

    @Test
    void tellsTheResolverWhoAsks() throws Exception {
        AtomicReference<DnsResolver.Client> asking = new AtomicReference<>();
        ask(listen((query, client) -> {
            asking.set(client);
            return new DnsResolver.Answer(DnsResponse.noData());
        }, true), query("floci", 7));

        assertEquals(new DnsResolver.Client(LOOPBACK, LOOPBACK), asking.get());
    }

    @Test
    void aFailedLookupOrAPacketThatIsNoQueryDoesNotStopTheListener() throws Exception {
        DatagramSocket listener = listen((query, client) -> {
            if (query.name().equals("bad")) {
                throw new IllegalStateException("storage");
            }
            return OWN_NAMES.resolve(query, client);
        }, true);

        try (java.net.DatagramSocket client = client(listener)) {
            client.send(new DatagramPacket(new byte[] {1, 2, 3}, 3));
            byte[] bad = query("bad", 8);
            client.send(new DatagramPacket(bad, bad.length));
            client.setSoTimeout(300);
            assertThrows(SocketTimeoutException.class, () -> receive(client));
        }
        assertEquals(DnsResponse.NO_ERROR, responseCode(ask(listener, query("floci", 7))));
    }

    @Test
    void aSlowLookupDoesNotHoldUpTheNextQuery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        DatagramSocket listener = listen((query, client) -> {
            if (query.name().equals("slow.floci")) {
                started.countDown();
                await(release);
            }
            return OWN_NAMES.resolve(query, client);
        }, true);

        try (java.net.DatagramSocket client = client(listener)) {
            byte[] slow = query("slow.floci", 8);
            client.send(new DatagramPacket(slow, slow.length));
            assertTrue(started.await(5, TimeUnit.SECONDS));

            assertEquals(DnsResponse.NO_ERROR, responseCode(ask(listener, query("fast.floci", 7))));

            release.countDown();
            assertEquals(8, receive(client)[1]);
        } finally {
            release.countDown();
        }
    }

    @Test
    void handsOutTheContainerAddressOnlyOnceItIsBound() throws Exception {
        DnsServer server = new DnsServer(vertx, List.of(), OWN_NAMES);
        assertEquals(Optional.empty(), server.containerAddress());

        assertThrows(Exception.class, () -> server.listenForContainers(LOOPBACK, upstream.getLocalPort())
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(Optional.empty(), server.containerAddress());

        server.listenForContainers(LOOPBACK, 0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Optional.of(LOOPBACK), server.containerAddress());
    }

    @Test
    void theHostListenerIsNotGivenToContainers() throws Exception {
        int port;
        try (java.net.DatagramSocket free = new java.net.DatagramSocket(0, InetAddress.getByName(LOOPBACK))) {
            port = free.getLocalPort();
        }
        DnsServer server = new DnsServer(vertx, OWN_NAMES, List.of());
        server.listenForHost(0);
        server.listenForHost(65536);
        server.listenForHost(port);

        assertEquals(Optional.empty(), server.containerAddress());
    }

    private DnsTarget target() {
        return new DnsTarget(LOOPBACK, upstream.getLocalPort());
    }

    private DatagramSocket listen(DnsResolver resolver, boolean forwardsUnknownNames) throws Exception {
        return new DnsServer(vertx, List.of(target()), resolver).listen(LOOPBACK, 0, forwardsUnknownNames)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private void answerUpstream(byte[] answer) {
        Thread.ofVirtual().start(() -> {
            try {
                DatagramPacket request = new DatagramPacket(new byte[4096], 4096);
                upstream.receive(request);
                upstream.send(new DatagramPacket(answer, answer.length, request.getSocketAddress()));
            } catch (SocketException ignored) {
                // The test closed its upstream.
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static byte[] ask(DatagramSocket listener, byte[] packet) throws IOException {
        try (java.net.DatagramSocket client = client(listener)) {
            client.send(new DatagramPacket(packet, packet.length));
            return receive(client);
        }
    }

    private static java.net.DatagramSocket client(DatagramSocket listener) throws IOException {
        java.net.DatagramSocket client = new java.net.DatagramSocket(0, InetAddress.getByName(LOOPBACK));
        client.connect(InetAddress.getByName(LOOPBACK), listener.localAddress().port());
        client.setSoTimeout(5000);
        return client;
    }

    private static byte[] receive(java.net.DatagramSocket client) throws IOException {
        DatagramPacket reply = new DatagramPacket(new byte[4096], 4096);
        client.receive(reply);
        return Arrays.copyOf(reply.getData(), reply.getLength());
    }

    private static int responseCode(byte[] reply) {
        return ByteBuffer.wrap(reply).getShort(2) & 0xF;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
