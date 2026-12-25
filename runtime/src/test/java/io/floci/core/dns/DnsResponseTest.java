package io.floci.core.dns;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import static io.floci.core.dns.DnsTestPackets.query;
import static io.floci.core.dns.DnsTestPackets.withEdns;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DnsResponseTest {

    private static final byte[] PACKET = query("a.io", 7);
    private static final DnsQuery QUERY = DnsQuery.parse(PACKET).orElseThrow();
    private static final String QUESTION = "0161" + "02696f" + "00" + "0001" + "0001";
    private static final DnsResponse.Entry SOA = new DnsResponse.Entry("io", 30,
            new DnsRecord.Soa("n.io. h.io. 1 2 3 4 5"));

    @Test
    void anAddressAnswer() {
        assertPacket("0007" + "8180" + "0001" + "0001" + "0000" + "0000" + QUESTION
                + "c00c" + "0001" + "0001" + "0000003c" + "0004" + "0a000002", DnsResponse.address("10.0.0.2"));
    }

    @Test
    void answersWithoutRecords() {
        assertPacket("0007" + "8180" + "0001" + "0000" + "0000" + "0000" + QUESTION, DnsResponse.noData());
        assertPacket("0007" + "8182" + "0001" + "0000" + "0000" + "0000" + QUESTION, DnsResponse.serverFailure());
        assertPacket("0007" + "8105" + "0001" + "0000" + "0000" + "0000" + QUESTION, DnsResponse.refused(QUERY));
    }

    @Test
    void aRefusalRepeatsTheOpcodeAndRecursionDesired() {
        byte[] packet = PACKET.clone();
        packet[2] = 0x10; // opcode 2, no RD
        DnsQuery status = DnsQuery.parse(packet).orElseThrow();

        assertEquals(0x9005, flags(DnsResponse.refused(status).encode(status)));
    }

    @Test
    void aNegativeAnswerCarriesTheSoa() {
        assertPacket("0007" + "8403" + "0001" + "0000" + "0001" + "0000" + QUESTION
                + "02696f00" + "0006" + "0001" + "0000001e" + "0020"
                + "016e02696f00" + "016802696f00" + "0000000100000002000000030000000400000005",
                new DnsResponse(DnsResponse.AUTHORITATIVE | DnsResponse.NAME_ERROR, List.of(), SOA));
    }

    @Test
    void aRecordWithItsOwnNameIsWrittenUnderIt() {
        DnsResponse chain = new DnsResponse(0, List.of(new DnsResponse.Entry(5, new DnsRecord.Cname("b.io")),
                new DnsResponse.Entry("b.io", 6, new DnsRecord.Address(DnsRecord.TYPE_A, "10.0.0.3"))), null);

        assertPacket("0007" + "8000" + "0001" + "0002" + "0000" + "0000" + QUESTION
                + "c00c" + "0005" + "0001" + "00000005" + "0006" + "016202696f00"
                + "016202696f00" + "0001" + "0001" + "00000006" + "0004" + "0a000003", chain);
    }

    @Test
    void anEdnsQueryGetsAnOptRecord() {
        DnsQuery edns = DnsQuery.parse(withEdns(PACKET, 1232)).orElseThrow();

        assertEquals("0007" + "8180" + "0001" + "0000" + "0000" + "0001" + QUESTION
                + "00" + "0029" + "04d0" + "00000000" + "0000",
                HexFormat.of().formatHex(DnsResponse.noData().encode(edns)));
    }

    @Test
    void recordsThatDoNotFitAreLeftOutAndTheReplyIsTruncated() {
        DnsResponse many = new DnsResponse(0, Collections.nCopies(100,
                new DnsResponse.Entry(60, new DnsRecord.Address(DnsRecord.TYPE_A, "10.0.0.2"))), SOA);

        byte[] legacy = many.encode(QUERY);
        assertTrue(legacy.length <= 512);
        assertEquals(0x8200, flags(legacy));
        assertEquals((512 - PACKET.length) / 16, ByteBuffer.wrap(legacy).getShort(6));
        assertEquals(0, ByteBuffer.wrap(legacy).getShort(8), "no authority after truncated answers");

        byte[] large = many.encode(DnsQuery.parse(withEdns(PACKET, 4096)).orElseThrow());
        assertEquals(0x8000, flags(large));
        assertEquals(100, ByteBuffer.wrap(large).getShort(6));
        assertEquals(1, ByteBuffer.wrap(large).getShort(8));
    }

    @Test
    void aNegativeTtlIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new DnsResponse.Entry(-1, new DnsRecord.Cname("b.io")));
    }

    private static void assertPacket(String hex, DnsResponse response) {
        assertEquals(hex, HexFormat.of().formatHex(response.encode(QUERY)));
    }

    private static int flags(byte[] packet) {
        return Short.toUnsignedInt(ByteBuffer.wrap(packet).getShort(2));
    }
}
