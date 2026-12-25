package io.floci.core.dns;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Reads DNS wire-format packets. */
public final class DnsPackets {

    private static final int MAX_POINTER_DEPTH = 16;
    private static final int MAX_LABELS = 128;

    private DnsPackets() {
    }

    /**
     * Reads the name at {@code buf}'s position, following compression pointers into {@code data}, the whole packet.
     * The labels are joined with dots, without a trailing one, in the case the packet has them. {@code buf} is left
     * after the name. A name that is cut short, or whose pointers loop or lead outside the packet, gives the labels
     * read so far, so a malformed packet cannot make this throw or recurse without end.
     */
    public static String readName(ByteBuffer buf, byte[] data) {
        return readName(buf, data, 0);
    }

    private static String readName(ByteBuffer buf, byte[] data, int depth) {
        if (depth > MAX_POINTER_DEPTH) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int safety = 0;
        while (buf.hasRemaining() && safety++ < MAX_LABELS) {
            int len = buf.get() & 0xFF;
            if (len == 0) {
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                // compression pointer
                if (!buf.hasRemaining()) {
                    break;
                }
                int offset = ((len & 0x3F) << 8) | (buf.get() & 0xFF);
                if (offset >= data.length) {
                    break;
                }
                ByteBuffer ptr = ByteBuffer.wrap(data);
                ptr.position(offset);
                if (sb.length() > 0) {
                    sb.append('.');
                }
                sb.append(readName(ptr, data, depth + 1));
                return sb.toString();
            }
            if (buf.remaining() < len) {
                buf.position(buf.limit());
                break;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            byte[] label = new byte[len];
            buf.get(label);
            sb.append(new String(label, StandardCharsets.US_ASCII));
        }
        return sb.toString();
    }
}
