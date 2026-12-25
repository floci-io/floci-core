package io.floci.core.dns;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DnsRecordTest {

    @Test
    void addressesAreFourOrSixteenBytes() {
        assertEquals("c0000201", hex(new DnsRecord.Address(DnsRecord.TYPE_A, "192.0.2.1")));
        assertEquals("20010db8000000000000000000000001", hex(new DnsRecord.Address(DnsRecord.TYPE_AAAA, "2001:db8::1")));
    }

    @Test
    void anIpv6AddressThatHoldsAnIpv4OneKeepsItsForm() {
        assertEquals("00000000000000000000ffffc0000201",
                hex(new DnsRecord.Address(DnsRecord.TYPE_AAAA, "::ffff:192.0.2.1")));
        assertEquals("000000000000000000000000c0000201",
                hex(new DnsRecord.Address(DnsRecord.TYPE_AAAA, "::192.0.2.1")));
    }

    @Test
    void anAddressOfTheOtherFamilyIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new DnsRecord.Address(DnsRecord.TYPE_A, "2001:db8::1"));
        assertThrows(IllegalArgumentException.class, () -> new DnsRecord.Address(DnsRecord.TYPE_AAAA, "192.0.2.1"));
        assertThrows(IllegalArgumentException.class, () -> new DnsRecord.Address(DnsRecord.TYPE_A, "example.com"));
    }

    @Test
    void cnameAndNsHoldAName() {
        assertArrayEquals(DnsPackets.encodeName("a.example"), new DnsRecord.Cname("a.example.").data());
        assertArrayEquals(DnsPackets.encodeName("a.example"), new DnsRecord.Ns("a.example").data());
    }

    @Test
    void soaHoldsTwoNamesAndFiveUnsignedIntegers() {
        DnsRecord.Soa soa = new DnsRecord.Soa("ns.example. admin.example. 1 7200 900 1209600 4294967295");
        byte[] data = soa.data();
        ByteBuffer packet = ByteBuffer.wrap(data);

        assertEquals("ns.example", DnsPackets.readName(packet, data));
        assertEquals("admin.example", DnsPackets.readName(packet, data));
        assertEquals(1, packet.getInt());
        assertEquals(7200, packet.getInt());
        assertEquals(900, packet.getInt());
        assertEquals(1209600, packet.getInt());
        assertEquals(-1, packet.getInt());
        assertEquals(4294967295L, soa.minimum());
    }

    @Test
    void aMalformedSoaIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new DnsRecord.Soa("ns.example. admin.example. 1").data());
        assertThrows(IllegalArgumentException.class,
                () -> new DnsRecord.Soa("ns.example. admin.example. 1 2 3 4 4294967296").data());
    }

    private static String hex(DnsRecord record) {
        return HexFormat.of().formatHex(record.data());
    }
}
