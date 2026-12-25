package io.floci.core.dns;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static io.floci.core.dns.DnsTestPackets.query;
import static io.floci.core.dns.DnsTestPackets.replyTo;
import static io.floci.core.dns.DnsTestPackets.withEdns;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DnsQueryTest {

    private static final byte[] PACKET = query("WWW.example.com", DnsRecord.TYPE_AAAA, 7);

    @Test
    void readsTheQuestion() {
        DnsQuery query = DnsQuery.parse(PACKET).orElseThrow();

        assertEquals("WWW.example.com", query.name());
        assertEquals(DnsRecord.TYPE_AAAA, query.type());
        assertTrue(query.isStandard());
    }

    @Test
    void aTypeAboveTheSignedRangeStaysPositive() {
        assertEquals(65280, DnsQuery.parse(query("example.com", 65280, 7)).orElseThrow().type());
    }

    @Test
    void aResponseIsNotAQuery() {
        assertTrue(DnsQuery.parse(replyTo(PACKET, PACKET.length)).isEmpty());
    }

    @Test
    void aPacketWithoutAQuestionIsNotAQuery() {
        assertTrue(DnsQuery.parse(with(5, 0)).isEmpty());
    }

    @Test
    void aPacketCutShortAnywhereIsNotAQuery() {
        for (int length = 0; length < PACKET.length; length++) {
            assertTrue(DnsQuery.parse(Arrays.copyOf(PACKET, length)).isEmpty(), "length " + length);
        }
    }

    @Test
    void anotherOpcodeClassFlagOrQuestionCountIsNotStandard() {
        assertFalse(DnsQuery.parse(with(2, 0x08)).orElseThrow().isStandard(), "opcode");
        assertFalse(DnsQuery.parse(with(3, 0x40)).orElseThrow().isStandard(), "reserved bit");
        assertFalse(DnsQuery.parse(with(5, 2)).orElseThrow().isStandard(), "two questions");
        assertFalse(DnsQuery.parse(with(PACKET.length - 1, 3)).orElseThrow().isStandard(), "class CH");
    }

    @Test
    void theReplySizeIs512UnlessAnOptRecordAsksForMore() {
        assertSize(512, false, PACKET);
        assertSize(1232, true, withEdns(PACKET, 1232));
        assertSize(512, true, withEdns(PACKET, 100));
        assertSize(4096, true, withEdns(PACKET, 65535));
    }

    @Test
    void anUnreadableOrNewerOptRecordIsIgnored() {
        byte[] edns = withEdns(PACKET, 1232);
        assertSize(512, false, Arrays.copyOf(edns, edns.length - 3));
        byte[] versionOne = edns.clone();
        versionOne[PACKET.length + 6] = 1;
        assertSize(512, false, versionOne);
    }

    private static void assertSize(int size, boolean edns, byte[] packet) {
        DnsQuery query = DnsQuery.parse(packet).orElseThrow();
        assertEquals(size, query.payloadSize());
        assertEquals(edns, query.hasEdns());
    }

    private static byte[] with(int index, int value) {
        byte[] packet = PACKET.clone();
        packet[index] = (byte) value;
        return packet;
    }
}
