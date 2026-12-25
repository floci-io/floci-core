package io.floci.core.dns;

import io.floci.core.config.FlociCoreConfig;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.SequencedSet;

/**
 * Answers the emulator's own names with its address, and leaves every other query to the upstream resolvers. Each
 * suffix covers the name itself and every subdomain. An own name has an IPv4 address only: asked for an IPv6 one, it
 * exists without it, since an upstream's answer could send a dual-stack client to a real host.
 */
public final class EmulatorNamesResolver implements DnsResolver {

    /**
     * The wildcard domain every emulator answers. It covers {@code localhost.floci.io} and
     * {@code *.localhost.floci.io}, not {@code *.floci.io}.
     */
    public static final String DEFAULT_SUFFIX = "localhost.floci.io";

    private final SequencedSet<String> suffixes;

    public EmulatorNamesResolver(Collection<String> suffixes) {
        this.suffixes = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(suffixes));
    }

    /** {@link #DEFAULT_SUFFIX}, the configured {@code hostname} and {@code dns.extra-suffixes}, in that order. */
    public static SequencedSet<String> configuredSuffixes(FlociCoreConfig config) {
        SequencedSet<String> suffixes = new LinkedHashSet<>();
        suffixes.add(DEFAULT_SUFFIX);
        config.hostname().ifPresent(suffixes::add);
        config.dns().extraSuffixes().ifPresent(suffixes::addAll);
        return suffixes;
    }

    /** The suffixes answered, in order. */
    public SequencedSet<String> suffixes() {
        return suffixes;
    }

    /** Whether {@code name} is one of the emulator's own. */
    public boolean matches(String name) {
        return name != null && !name.isEmpty() && DomainNames.isWithinAnyIgnoreCase(name, suffixes);
    }

    @Override
    public Outcome resolve(DnsQuery query, Client client) {
        if (matches(query.name())) {
            if (query.type() == DnsRecord.TYPE_A) {
                return new Answer(DnsResponse.address(client.emulatorAddress()));
            }
            if (query.type() == DnsRecord.TYPE_AAAA) {
                return new Answer(DnsResponse.noData());
            }
        }
        return Outcome.UPSTREAM;
    }

    /** The suffixes, for the startup log. */
    @Override
    public String toString() {
        return suffixes.toString();
    }
}
