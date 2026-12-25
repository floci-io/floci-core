package io.floci.core.dns;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class DnsTestPackets {

    private DnsTestPackets() {
    }

    static byte[] encodeName(String name) {
        ByteBuffer encoded = ByteBuffer.allocate(255);
        for (String label : name.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            encoded.put((byte) bytes.length).put(bytes);
        }
        encoded.put((byte) 0);
        return Arrays.copyOf(encoded.array(), encoded.position());
    }

    /** A recursive query for {@code name}'s IPv4 addresses. */
    static byte[] query(String name, int transactionId) {
        return query(name, DnsRecord.TYPE_A, transactionId);
    }

    static byte[] query(String name, int type, int transactionId) {
        byte[] encoded = encodeName(name);
        return ByteBuffer.allocate(12 + encoded.length + 4)
                .putShort((short) transactionId).putShort((short) 0x0100).putShort((short) 1)
                .putShort((short) 0).putShort((short) 0).putShort((short) 0)
                .put(encoded).putShort((short) type).putShort((short) 1).array();
    }

    /** A response to {@code query}: same transaction id and question, QR bit set, zero-padded to {@code length}. */
    static byte[] replyTo(byte[] query, int length) {
        byte[] reply = Arrays.copyOf(query, length);
        reply[2] |= (byte) 0x80;
        return reply;
    }

    /** {@code query} with an EDNS OPT record that accepts replies of {@code payload} bytes. */
    static byte[] withEdns(byte[] query, int payload) {
        byte[] edns = Arrays.copyOf(query, query.length + 11);
        edns[11] = 1; // arcount
        ByteBuffer.wrap(edns, query.length, 11)
                .put((byte) 0).putShort((short) 41).putShort((short) payload).putInt(0).putShort((short) 0);
        return edns;
    }
}
