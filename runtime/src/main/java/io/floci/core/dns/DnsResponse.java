package io.floci.core.dns;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A reply to a {@link DnsQuery}, before it is written: the header flags, the answer records and, for a negative
 * answer, the zone's SOA. Which flags a name is answered with is the emulator's choice, as its cloud answers it.
 *
 * @param flags the header flags to add to QR, response code included; TC is set by {@link #encode} when needed
 * @param answers the answer section, in order
 * @param authority the authority section's only record, or null
 */
public record DnsResponse(int flags, List<Entry> answers, Entry authority) {

    /** The reply is authoritative. */
    public static final int AUTHORITATIVE = 0x0400;
    public static final int RECURSION_DESIRED = 0x0100;
    public static final int RECURSION_AVAILABLE = 0x0080;

    public static final int NO_ERROR = 0;
    public static final int SERVER_FAILURE = 2;
    public static final int NAME_ERROR = 3;
    public static final int REFUSED = 5;

    /** The TTL a name is published with when nothing declares one. */
    public static final int DEFAULT_TTL_SECONDS = 60;

    private static final int RESPONSE = 0x8000;
    private static final int TRUNCATED = 0x0200;
    /** Opcode and RD, the header bits a reply repeats from the query. */
    private static final int ECHOED = 0x7900;
    private static final int TYPE_OPT = 41;
    private static final int OPT_LENGTH = 11;
    /** A pointer to the question's name. */
    private static final byte[] QUESTION_NAME = {(byte) 0xC0, DnsQuery.HEADER_LENGTH};

    /**
     * One record of a section.
     *
     * @param owner the record's name, or null for the name asked for, which is written as a pointer to the question
     */
    public record Entry(String owner, int ttlSeconds, DnsRecord record) {

        public Entry {
            // A TTL is an unsigned 31-bit field; RFC 2181 has a resolver read anything with the top
            // bit set as zero. A source picks its own fallback rather than putting one on the wire.
            if (ttlSeconds < 0) {
                throw new IllegalArgumentException("DNS TTL must not be negative: " + ttlSeconds);
            }
        }

        /** A record of the name asked for. */
        public Entry(int ttlSeconds, DnsRecord record) {
            this(null, ttlSeconds, record);
        }

        private byte[] encode() {
            byte[] name = owner == null ? QUESTION_NAME : DnsPackets.encodeName(owner);
            byte[] data = record.data();
            return ByteBuffer.allocate(name.length + 10 + data.length)
                    .put(name).putShort((short) record.type()).putShort((short) 1).putInt(ttlSeconds)
                    .putShort((short) data.length).put(data).array();
        }
    }

    public DnsResponse {
        answers = List.copyOf(answers);
    }

    /** The reply for a name the emulator answers with {@code address}, an IPv4 one. */
    public static DnsResponse address(String address) {
        return new DnsResponse(RECURSION_DESIRED | RECURSION_AVAILABLE,
                List.of(new Entry(DEFAULT_TTL_SECONDS, new DnsRecord.Address(DnsRecord.TYPE_A, address))), null);
    }

    /** The reply for a name that exists without a record of the type asked for. */
    public static DnsResponse noData() {
        return new DnsResponse(RECURSION_DESIRED | RECURSION_AVAILABLE, List.of(), null);
    }

    /** The reply to a query the emulator will not answer, repeating the query's opcode and RD flag. */
    public static DnsResponse refused(DnsQuery query) {
        return new DnsResponse(echoedFlags(query) | REFUSED, List.of(), null);
    }

    /** The reply to a query that was to be forwarded and that no resolver answered. Not authoritative. */
    static DnsResponse serverFailure() {
        return new DnsResponse(RECURSION_DESIRED | RECURSION_AVAILABLE | SERVER_FAILURE, List.of(), null);
    }

    /** The opcode and RD flag of {@code query}, for a reply that repeats them. */
    public static int echoedFlags(DnsQuery query) {
        return query.flags() & ECHOED;
    }

    /**
     * The packet that answers {@code query}: its transaction id and question, the records that fit the size the
     * client accepts, and an OPT record when it sent one. When a record does not fit, it and the ones after it are
     * left out and TC is set, so the client asks again over TCP.
     *
     * @throws IllegalArgumentException when a record cannot be written
     */
    public byte[] encode(DnsQuery query) {
        int questionLength = query.questionEnd() - DnsQuery.HEADER_LENGTH;
        int length = query.questionEnd() + (query.hasEdns() ? OPT_LENGTH : 0);
        List<byte[]> records = new ArrayList<>();
        boolean truncated = false;
        for (Entry answer : answers) {
            byte[] encoded = answer.encode();
            if (length + encoded.length > query.payloadSize()) {
                truncated = true;
                break;
            }
            records.add(encoded);
            length += encoded.length;
        }
        int answerCount = records.size();
        if (authority != null && !truncated) {
            byte[] encoded = authority.encode();
            if (length + encoded.length > query.payloadSize()) {
                truncated = true;
            } else {
                records.add(encoded);
                length += encoded.length;
            }
        }

        ByteBuffer packet = ByteBuffer.allocate(length);
        packet.put(query.packet(), 0, 2);
        packet.putShort((short) (RESPONSE | flags | (truncated ? TRUNCATED : 0)));
        packet.putShort((short) 1);
        packet.putShort((short) answerCount);
        packet.putShort((short) (records.size() - answerCount));
        packet.putShort((short) (query.hasEdns() ? 1 : 0));
        packet.put(query.packet(), DnsQuery.HEADER_LENGTH, questionLength);
        records.forEach(packet::put);
        if (query.hasEdns()) {
            packet.put((byte) 0).putShort((short) TYPE_OPT).putShort((short) query.payloadSize())
                    .putInt(0).putShort((short) 0);
        }
        return packet.array();
    }
}
