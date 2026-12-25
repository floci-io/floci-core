package io.floci.core.dns;

import io.netty.util.NetUtil;

import java.net.InetAddress;
import java.nio.ByteBuffer;

/**
 * A DNS record's wire type and uncompressed rdata. The records every cloud writes the same way are here; an emulator
 * implements the interface for the others, such as TXT, whose escapes the clouds read differently.
 */
public interface DnsRecord {

    int TYPE_A = 1;
    int TYPE_NS = 2;
    int TYPE_CNAME = 5;
    int TYPE_SOA = 6;
    int TYPE_AAAA = 28;

    int type();

    /** The rdata. Throws {@link IllegalArgumentException} when the value cannot be written. */
    byte[] data();

    /** An A or AAAA record. */
    record Address(int type, String value) implements DnsRecord {

        public Address {
            if (!(type == TYPE_A && NetUtil.isValidIpV4Address(value))
                    && !(type == TYPE_AAAA && NetUtil.isValidIpV6Address(value))) {
                throw new IllegalArgumentException("Invalid DNS address: " + value);
            }
        }

        @Override
        public byte[] data() {
            return type == TYPE_AAAA ? ipv6Bytes(value) : NetUtil.createByteArrayFromIpAddressString(value);
        }

        /**
         * The 16 bytes of an IPv6 literal. An IPv4-mapped address ({@code ::ffff:192.0.2.1}) stays 16
         * bytes, where the JDK parses it to an {@code Inet4Address} and Netty's parser also rewrites an
         * IPv4-compatible one ({@code ::192.0.2.1}) as mapped.
         */
        public static byte[] ipv6Bytes(String literal) {
            byte[] bytes = InetAddress.ofLiteral(literal).getAddress();
            if (bytes.length == 16) {
                return bytes;
            }
            byte[] mapped = new byte[16];
            mapped[10] = (byte) 0xFF;
            mapped[11] = (byte) 0xFF;
            System.arraycopy(bytes, 0, mapped, 12, 4);
            return mapped;
        }
    }

    record Cname(String target) implements DnsRecord {

        @Override
        public int type() {
            return TYPE_CNAME;
        }

        @Override
        public byte[] data() {
            return DnsPackets.encodeName(target);
        }
    }

    record Ns(String target) implements DnsRecord {

        @Override
        public int type() {
            return TYPE_NS;
        }

        @Override
        public byte[] data() {
            return DnsPackets.encodeName(target);
        }
    }

    /** An SOA in presentation form: two names, then serial, refresh, retry, expire and minimum. */
    record Soa(String value) implements DnsRecord {

        @Override
        public int type() {
            return TYPE_SOA;
        }

        /** The MINIMUM field, which with the SOA's own TTL bounds how long a negative answer is cached (RFC 2308). */
        public long minimum() {
            return unsignedInteger(fields()[6]);
        }

        @Override
        public byte[] data() {
            String[] fields = fields();
            byte[] primary = DnsPackets.encodeName(fields[0]);
            byte[] mailbox = DnsPackets.encodeName(fields[1]);
            ByteBuffer result = ByteBuffer.allocate(primary.length + mailbox.length + 20);
            result.put(primary).put(mailbox);
            for (int i = 2; i < fields.length; i++) {
                result.putInt((int) unsignedInteger(fields[i]));
            }
            return result.array();
        }

        private String[] fields() {
            String[] fields = value.trim().split("\\s+");
            if (fields.length != 7) {
                throw new IllegalArgumentException("SOA requires two names and five unsigned integers");
            }
            return fields;
        }

        private static long unsignedInteger(String value) {
            long number = Long.parseLong(value);
            if (number < 0 || number > 0xFFFFFFFFL) {
                throw new IllegalArgumentException("SOA integer must fit an unsigned 32-bit field");
            }
            return number;
        }
    }
}
