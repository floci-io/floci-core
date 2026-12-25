package io.floci.core.dns;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static io.floci.core.dns.DnsTestPackets.query;
import static io.floci.core.dns.DnsTestPackets.replyTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class DnsForwarderTest {

    private static final byte[] QUERY = query("db.corp.internal", 7);

    private DatagramSocket resolver;

    @BeforeEach
    void openResolver() throws IOException {
        resolver = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
    }

    @AfterEach
    void closeResolver() {
        resolver.close();
    }

    @Test
    void aResponseLargerThan512BytesArrivesWhole() throws Exception {
        byte[] response = replyTo(QUERY, 1500);
        for (int i = QUERY.length; i < response.length; i++) {
            response[i] = (byte) i;
        }
        reply(resolver, response);

        assertArrayEquals(response,
                DnsForwarder.forwardToUpstreams(QUERY, List.of("127.0.0.1"), resolver.getLocalPort()));
    }

    @Test
    void aResponseLargerThan4096BytesArrivesWhole() throws Exception {
        byte[] response = replyTo(QUERY, 8000);
        response[7999] = 1;
        reply(resolver, response);

        assertArrayEquals(response, DnsForwarder.forward(QUERY, List.of(target())));
    }

    @Test
    void theLastOfManyTargetsIsAskedBeforeTheClientGivesUp() throws Exception {
        byte[] answer = replyTo(QUERY, QUERY.length);
        reply(resolver, answer);
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            DnsTarget dead = new DnsTarget("127.0.0.1", silent.getLocalPort());

            assertArrayEquals(answer, assertTimeout(Duration.ofMillis(4900),
                    () -> DnsForwarder.forward(QUERY, List.of(dead, dead, dead, dead, target()))));
        }
    }

    @Test
    void theNextTargetIsAskedWhenOneFails() throws Exception {
        byte[] answer = replyTo(QUERY, QUERY.length);
        reply(resolver, answer);

        // Nothing listens on port 1 of the loopback.
        assertArrayEquals(answer, DnsForwarder.forward(QUERY, List.of(new DnsTarget("127.0.0.1", 1), target())));
    }

    @Test
    void failsWhenNoTargetAnswers() {
        assertThrows(IOException.class, () -> DnsForwarder.forward(QUERY, List.of(new DnsTarget("127.0.0.1", 1))));
        assertThrows(IOException.class, () -> DnsForwarder.forward(QUERY, List.of()));
    }

    @Test
    void anAnswerFromAnotherPortIsDropped() throws Exception {
        byte[] answer = replyTo(QUERY, QUERY.length);
        byte[] forged = replyTo(QUERY, QUERY.length);
        forged[3] = 3; // NXDOMAIN
        try (DatagramSocket other = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            respond(resolver, request -> {
                send(other, request, forged);
                send(resolver, request, answer);
            });

            assertArrayEquals(answer, DnsForwarder.forward(QUERY, List.of(target())));
        }
    }

    @Test
    void anAnswerWithAnotherTransactionIdIsDropped() throws Exception {
        byte[] wrong = replyTo(QUERY, QUERY.length);
        wrong[1] ^= 0x01;
        assertDroppedBeforeTheAnswer(wrong);
    }

    @Test
    void anAnswerToAnotherQuestionIsDropped() throws Exception {
        byte[] other = query("xy.corp.internal", 7);
        assertDroppedBeforeTheAnswer(replyTo(other, other.length));
    }

    @Test
    void anAnswerWithoutAQuestionIsDropped() throws Exception {
        byte[] wrong = replyTo(QUERY, QUERY.length);
        wrong[5] = 0; // qdcount
        assertDroppedBeforeTheAnswer(wrong);
    }

    @Test
    void aDatagramThatIsNotAResponseOrIsCutShortIsDropped() throws Exception {
        assertDroppedBeforeTheAnswer(QUERY.clone(), replyTo(QUERY, 12));
    }

    @Test
    void theNameMayComeBackInAnotherCase() throws Exception {
        byte[] answer = replyTo(query("DB.CORP.INTERNAL", 7), QUERY.length);
        reply(resolver, answer);

        assertArrayEquals(answer, DnsForwarder.forward(QUERY, List.of(target())));
    }

    @Test
    void theOptRecordOfAnEdnsQueryIsNotComparedWithTheAnswer() throws Exception {
        byte[] edns = Arrays.copyOf(QUERY, QUERY.length + 11);
        edns[11] = 1; // arcount
        ByteBuffer.wrap(edns, QUERY.length, 11)
                .put((byte) 0).putShort((short) 41).putShort((short) 4096).putInt(0).putShort((short) 0);
        byte[] answer = replyTo(QUERY, QUERY.length);
        reply(resolver, answer);

        assertArrayEquals(answer, DnsForwarder.forward(edns, List.of(target())));
    }

    private void assertDroppedBeforeTheAnswer(byte[]... dropped) throws Exception {
        byte[] answer = replyTo(QUERY, QUERY.length);
        byte[][] replies = Arrays.copyOf(dropped, dropped.length + 1);
        replies[dropped.length] = answer;
        reply(resolver, replies);

        assertArrayEquals(answer, DnsForwarder.forward(QUERY, List.of(target())));
    }

    private DnsTarget target() {
        return new DnsTarget("127.0.0.1", resolver.getLocalPort());
    }

    private static void reply(DatagramSocket socket, byte[]... replies) {
        respond(socket, request -> {
            for (byte[] reply : replies) {
                send(socket, request, reply);
            }
        });
    }

    private static void send(DatagramSocket from, DatagramPacket request, byte[] reply) throws IOException {
        from.send(new DatagramPacket(reply, reply.length, request.getAddress(), request.getPort()));
    }

    /** Runs {@code responder} on the first datagram {@code socket} receives. */
    private static void respond(DatagramSocket socket, Responder responder) {
        Thread.ofVirtual().start(() -> {
            try {
                DatagramPacket request = new DatagramPacket(new byte[4096], 4096);
                socket.receive(request);
                responder.respond(request);
            } catch (SocketException ignored) {
                // The test closed its resolver.
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private interface Responder {
        void respond(DatagramPacket request) throws IOException;
    }
}
