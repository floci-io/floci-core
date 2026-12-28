package io.floci.core.dns;

import java.util.Optional;

/**
 * The DNS server the emulator gives the containers it starts, which resolves the emulator's own names for them. An
 * emulator that runs one provides it as a bean; the extension's default is none.
 */
public interface ContainerDns {

    /** The address containers query the server at. Empty when no server is running for them. */
    Optional<String> getServerIp();
}
