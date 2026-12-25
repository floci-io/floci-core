package io.floci.core.dns;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static io.floci.core.dns.DnsTestPackets.encodeName;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DnsPacketsTest {

    @Test
    void readsAName() {
        assertEquals("my-bucket.localhost.floci.io", read(encodeName("my-bucket.localhost.floci.io")));
        assertEquals("floci", read(encodeName("floci")));
        assertEquals("", read(new byte[] {0}));
    }

    @Test
    void leavesTheBufferAfterTheName() {
        byte[] data = Arrays.copyOf(encodeName("floci.io"), 20);
        ByteBuffer buf = ByteBuffer.wrap(data);

        DnsPackets.readName(buf, data);

        assertEquals(encodeName("floci.io").length, buf.position());
    }

    @Test
    void followsACompressionPointer() {
        byte[] data = new byte[20];
        data[0] = (byte) 0xC0;
        data[1] = 4;
        byte[] name = encodeName("floci.io");
        System.arraycopy(name, 0, data, 4, name.length);
        ByteBuffer buf = ByteBuffer.wrap(data);

        assertEquals("floci.io", DnsPackets.readName(buf, data));
        assertEquals(2, buf.position());
    }

    @Test
    void aPointerToItselfEnds() {
        assertEquals("", read(new byte[] {(byte) 0xC0, 0}));
    }

    @Test
    void aPointerOutsideThePacketEndsTheName() {
        assertEquals("a", read(new byte[] {1, 'a', (byte) 0xC0, 50}));
    }

    @Test
    void aPointerCutShortEndsTheName() {
        assertEquals("a", read(new byte[] {1, 'a', (byte) 0xC0}));
    }

    @Test
    void aLabelLongerThanThePacketEndsTheName() {
        assertEquals("a", read(new byte[] {1, 'a', 9, 'b'}));
    }

    @Test
    void writesANameWithOrWithoutItsTrailingDot() {
        assertArrayEquals(encodeName("www.floci.io"), DnsPackets.encodeName("www.floci.io"));
        assertArrayEquals(encodeName("www.floci.io"), DnsPackets.encodeName("www.floci.io."));
    }

    @Test
    void refusesANameThatHasNoWireForm() {
        for (String name : new String[] {"", ".", "a..b", "\u00e9.io", "a".repeat(64) + ".io", "a.".repeat(127) + "a"}) {
            assertThrows(IllegalArgumentException.class, () -> DnsPackets.encodeName(name), name);
        }
    }

    private static String read(byte[] data) {
        return DnsPackets.readName(ByteBuffer.wrap(data), data);
    }
}
