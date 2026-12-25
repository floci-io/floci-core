package io.floci.core.dns;

/** A resolver a query is forwarded to. */
public record DnsTarget(String address, int port) {

    public static final int DEFAULT_PORT = 53;

    public DnsTarget(String address) {
        this(address, DEFAULT_PORT);
    }
}
