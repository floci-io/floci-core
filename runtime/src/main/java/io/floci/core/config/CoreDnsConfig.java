package io.floci.core.config;

import io.smallrye.config.WithDefault;

import java.util.List;
import java.util.Optional;

/** {@code dns.*}: the embedded DNS server containers started by the emulator use. */
public interface CoreDnsConfig {

    /** {@code dns.extra-suffixes}: further domain suffixes the server answers with the emulator's address. */
    Optional<List<String>> extraSuffixes();

    /** {@code dns.container-fallback-enabled}: whether names the server does not own are forwarded upstream. */
    @WithDefault("true")
    boolean containerFallbackEnabled();

    /** {@code dns.container-fallback-servers}: the upstream servers names are forwarded to. */
    @WithDefault("8.8.8.8,8.8.4.4")
    List<String> containerFallbackServers();
}
