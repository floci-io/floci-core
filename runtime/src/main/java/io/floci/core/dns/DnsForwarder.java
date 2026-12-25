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
     * EDNS0-capable resolvers (Node/c-ares, glibc) advertise UDP payloads well above the
     * legacy 512-byte limit; CDN-backed public names return larger responses. Receiving into
     * a 512-byte buffer silently truncates the datagram and corrupts the forwarded answer.
     */
    public static final int MAX_UDP_RESPONSE = 4096;
    /**
     * Per-target timeout. Bounded so trying every upstream stays under a typical 5s client
     * resolver timeout even in the worst case.
     */
    private static final int TIMEOUT_MS = 1500;

    private DnsForwarder() {
    }

    /** {@link #forward} to {@code upstreams} in order, all on {@code port}. */
    public static byte[] forwardToUpstreams(byte[] query, List<String> upstreams, int port) throws Exception {
        return forward(query, upstreams.stream().map(upstream -> new DnsTarget(upstream, port)).toList());
    }

    /**
     * Forwards the query to each target in order and returns the first valid UDP response. A datagram
     * that comes from elsewhere, or that does not answer this query, is dropped and the wait goes on.
     * Throws the last failure if every target times out or errors, so the caller can log a single warning.
     */
    public static byte[] forward(byte[] query, List<DnsTarget> targets) throws Exception {
        Exception last = null;
        for (DnsTarget target : targets) {
            try (DatagramSocket socket = new DatagramSocket()) {
                InetAddress address = InetAddress.getByName(target.address());
                socket.connect(address, target.port());
                socket.send(new DatagramPacket(query, query.length, address, target.port()));
                long deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
                byte[] buf = new byte[MAX_UDP_RESPONSE];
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
