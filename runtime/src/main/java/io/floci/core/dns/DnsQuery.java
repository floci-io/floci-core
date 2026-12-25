package io.floci.core.dns;

import java.nio.ByteBuffer;
import java.util.Optional;

/** One DNS query packet: its header, its first question and the reply size its sender accepts. */
public final class DnsQuery {

    static final int HEADER_LENGTH = 12;
    private static final int LEGACY_PAYLOAD = 512;
    private static final int TYPE_OPT = 41;

    private final byte[] packet;
    private final int flags;
    private final int questionCount;
    private final String name;
    private final int type;
    private final int questionClass;
    private final int questionEnd;
    private final int payloadSize;
    private final boolean edns;

    private DnsQuery(byte[] packet, int flags, int questionCount, String name, int type, int questionClass,
                     int questionEnd) {
        this.packet = packet;
        this.flags = flags;
        this.questionCount = questionCount;
        this.name = name;
        this.type = type;
        this.questionClass = questionClass;
        this.questionEnd = questionEnd;
        int advertised = advertisedPayload(packet, questionEnd);
        this.edns = advertised >= 0;
        this.payloadSize = edns
                ? Math.max(LEGACY_PAYLOAD, Math.min(advertised, DnsForwarder.MAX_UDP_RESPONSE)) : LEGACY_PAYLOAD;
    }

    /** The query in {@code packet}; empty when it is a response, asks nothing or is cut short. */
    public static Optional<DnsQuery> parse(byte[] packet) {
        if (packet.length < HEADER_LENGTH) {
            return Optional.empty();
        }
        ByteBuffer buf = ByteBuffer.wrap(packet);
        int flags = Short.toUnsignedInt(buf.getShort(2));
        int questionCount = Short.toUnsignedInt(buf.getShort(4));
        if ((flags & 0x8000) != 0 || questionCount < 1) {
            return Optional.empty();
        }
        buf.position(HEADER_LENGTH);
        String name = DnsPackets.readName(buf, packet);
        if (buf.remaining() < 4) {
            return Optional.empty();
        }
        int type = Short.toUnsignedInt(buf.getShort());
        int questionClass = Short.toUnsignedInt(buf.getShort());
        return Optional.of(new DnsQuery(packet, flags, questionCount, name, type, questionClass, buf.position()));
    }

    /** The name asked for, without a trailing dot and in the case the client sent. */
    public String name() {
        return name;
    }

    /** The wire type asked for, such as {@link DnsRecord#TYPE_A}. */
    public int type() {
        return type;
    }

    /** Whether this is one question of class IN, with the QUERY opcode and the reserved header bit clear. */
    public boolean isStandard() {
        return questionCount == 1 && questionClass == 1 && (flags & 0x7840) == 0;
    }

    /** The two flag bytes of the header, as an unsigned 16-bit value. */
    int flags() {
        return flags;
    }

    /** The packet as it arrived, to forward it. */
    byte[] packet() {
        return packet;
    }

    int questionEnd() {
        return questionEnd;
    }

    /** The longest reply the client accepts. */
    int payloadSize() {
        return payloadSize;
    }

    /** Whether the query carries an EDNS version 0 OPT record, which the reply then carries too. */
    boolean hasEdns() {
        return edns;
    }

    /** The UDP payload size of the query's EDNS version 0 OPT record, or -1 without a readable one. */
    private static int advertisedPayload(byte[] query, int questionEnd) {
        ByteBuffer packet = ByteBuffer.wrap(query);
        if (packet.getShort(4) != 1 || packet.getShort(6) != 0 || packet.getShort(8) != 0) {
            return -1;
        }
        int additionalCount = Short.toUnsignedInt(packet.getShort(10));
        packet.position(questionEnd);
        for (int i = 0; i < additionalCount; i++) {
            DnsPackets.readName(packet, query);
            if (packet.remaining() < 10) {
                return -1;
            }
            int type = Short.toUnsignedInt(packet.getShort());
            int size = Short.toUnsignedInt(packet.getShort());
            int ttl = packet.getInt();
            int dataLength = Short.toUnsignedInt(packet.getShort());
            if (packet.remaining() < dataLength) {
                return -1;
            }
            packet.position(packet.position() + dataLength);
            if (type == TYPE_OPT && ((ttl >>> 16) & 0xFF) == 0) {
                return size;
            }
        }
        return -1;
    }
}
