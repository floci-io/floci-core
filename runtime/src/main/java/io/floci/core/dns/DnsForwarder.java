package io.floci.core.dns;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.List;

/** Sends a DNS query on to other resolvers over UDP. The calls block, so they belong on a worker thread. */
public final class DnsForwarder {

    private static final Logger LOG = Logger.getLogger(DnsForwarder.class);

    /**
     * The largest reply an emulator writes itself. A forwarded one may be larger, as large as the client that sent
     * the query says it accepts.
     */
    public static final int MAX_UDP_RESPONSE = 4096;
    /**
     * The largest UDP datagram. Receiving into a smaller buffer silently truncates a longer one and corrupts the
     * forwarded answer.
     */
    private static final int MAX_DATAGRAM = 65_535;
    /** The longest wait for one target. */
    private static final long TARGET_TIMEOUT_NS = 1_500_000_000L;
    /** The longest wait for all of them together, under a typical 5s client resolver timeout. */
    private static final long TOTAL_TIMEOUT_NS = 4_500_000_000L;

    private DnsForwarder() {
    }

    /** {@link #forward} to {@code upstreams} in order, all on {@code port}. */
    public static byte[] forwardToUpstreams(byte[] query, List<String> upstreams, int port) throws Exception {
        return forward(query, upstreams.stream().map(upstream -> new DnsTarget(upstream, port)).toList());
    }

    /**
     * Forwards the query to each target in order and returns the first valid UDP response. A datagram
     * that comes from elsewhere, or that does not answer this query, is dropped and the wait goes on.
     * Each target gets up to 1.5 seconds. When there are too many for that within 4.5 seconds, the ones left share
     * the time left, so the last one is still asked before the client gives up.
     * Throws the last failure if every target times out or errors, so the caller can log a single warning.
     */
    public static byte[] forward(byte[] query, List<DnsTarget> targets) throws Exception {
        Exception last = null;
        long end = System.nanoTime() + TOTAL_TIMEOUT_NS;
        int left = targets.size();
        for (DnsTarget target : targets) {
            long wait = Math.min(TARGET_TIMEOUT_NS, (end - System.nanoTime()) / left--);
            try (DatagramSocket socket = new DatagramSocket()) {
                InetAddress address = InetAddress.getByName(target.address());
                socket.connect(address, target.port());
                socket.send(new DatagramPacket(query, query.length, address, target.port()));
                long deadline = System.nanoTime() + wait;
                byte[] buf = new byte[MAX_DATAGRAM];
                DatagramPacket response = new DatagramPacket(buf, buf.length);
                while (true) {
                    long remainingNs = deadline - System.nanoTime();
                    if (remainingNs <= 0) {
                        throw new SocketTimeoutException("DNS forward timeout");
                    }
                    response.setLength(buf.length);
                    // setSoTimeout(0) means wait forever, so never let the rounding reach 0.
                    socket.setSoTimeout((int) Math.max(1, remainingNs / 1_000_000L));
                    socket.receive(response);
                    if (isValidResponse(query, response.getData(), response.getLength())) {
                        return Arrays.copyOf(response.getData(), response.getLength());
                    }
                }
            } catch (Exception e) {
                last = e;
                LOG.debugv("DNS forward to {0} failed: {1}", target.address(), e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no resolvers to forward to");
    }

    /**
     * True when the datagram answers this query: same transaction ID, QR bit set, the same question
     * count, and the query's question echoed back. The name is compared ignoring ASCII case, like
     * glibc and c-ares, since a resolver may echo it case-folded. Only the question is compared:
     * clients usually append an EDNS OPT record to the query, and the answer section takes its place
     * in the response.
     */
    private static boolean isValidResponse(byte[] query, byte[] response, int length) {
        int questionEnd = questionEnd(query);
        // Also stops the question comparison reading stale buffer bytes past a short datagram.
        if (questionEnd < 0 || length < questionEnd) {
            return false;
        }
        if (response[0] != query[0] || response[1] != query[1]) {
            return false;
        }
        if ((response[2] & 0x80) == 0) {
            return false;
        }
        if (response[4] != query[4] || response[5] != query[5]) {
            return false;
        }
        int nameEnd = questionEnd - 4;
        for (int i = 12; i < nameEnd; i++) {
            if (asciiLower(response[i]) != asciiLower(query[i])) {
                return false;
            }
        }
        return Arrays.equals(query, nameEnd, questionEnd, response, nameEnd, questionEnd);
    }

    /** Label length bytes are below 64, so lowering every byte of the name only touches letters. */
    private static byte asciiLower(byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b + ('a' - 'A')) : b;
    }

    /** End offset of the query's single question (name, type, class), or -1 if it is malformed. */
    private static int questionEnd(byte[] query) {
        int pos = 12;
        while (pos < query.length && query[pos] != 0) {
            pos += 1 + (query[pos] & 0xFF);
        }
        int end = pos + 1 + 4;
        return end <= query.length ? end : -1;
    }
}
