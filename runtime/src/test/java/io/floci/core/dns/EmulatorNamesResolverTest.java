package io.floci.core.dns;

import io.floci.core.config.CoreDnsConfig;
import io.floci.core.config.FlociCoreConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmulatorNamesResolverTest {

    private static final int TYPE_TXT = 16;
    private static final DnsResolver.Client CLIENT = new DnsResolver.Client("10.0.0.9", "10.0.0.2");

    private final EmulatorNamesResolver resolver = new EmulatorNamesResolver(List.of("localhost.floci.io", "floci"));

    @Test
    void anOwnNameHasTheEmulatorsIpv4Address() {
        assertEquals(new DnsResolver.Answer(DnsResponse.address("10.0.0.2")),
                resolve("bucket.LOCALHOST.floci.io", DnsRecord.TYPE_A));
        assertEquals(new DnsResolver.Answer(DnsResponse.address("10.0.0.2")), resolve("floci", DnsRecord.TYPE_A));
    }

    @Test
    void anOwnNameHasNoIpv6Address() {
        assertEquals(new DnsResolver.Answer(DnsResponse.noData()), resolve("floci", DnsRecord.TYPE_AAAA));
    }

    @Test
    void otherTypesAndOtherNamesGoUpstream() {
        assertSame(DnsResolver.Outcome.UPSTREAM, resolve("floci", TYPE_TXT));
        assertSame(DnsResolver.Outcome.UPSTREAM, resolve("example.com", DnsRecord.TYPE_A));
        assertSame(DnsResolver.Outcome.UPSTREAM, resolve("example.com", DnsRecord.TYPE_AAAA));
        assertSame(DnsResolver.Outcome.UPSTREAM, resolve("s3.floci.io", DnsRecord.TYPE_A));
    }

    @Test
    void anEmptyNameIsNotAnOwnName() {
        assertFalse(resolver.matches(null));
        assertFalse(resolver.matches(""));
        assertTrue(resolver.matches("floci"));
    }

    @Test
    void theConfiguredSuffixesFollowTheBuiltInOne() {
        CoreDnsConfig dns = mock(CoreDnsConfig.class);
        FlociCoreConfig config = mock(FlociCoreConfig.class);
        when(config.dns()).thenReturn(dns);
        when(config.hostname()).thenReturn(Optional.of("emulator"));
        when(dns.extraSuffixes()).thenReturn(Optional.of(List.of("one.test", "emulator")));

        assertEquals(List.of("localhost.floci.io", "emulator", "one.test"),
                List.copyOf(EmulatorNamesResolver.configuredSuffixes(config)));

        when(config.hostname()).thenReturn(Optional.empty());
        when(dns.extraSuffixes()).thenReturn(Optional.empty());
        assertEquals(List.of("localhost.floci.io"), List.copyOf(EmulatorNamesResolver.configuredSuffixes(config)));
    }

    private DnsResolver.Outcome resolve(String name, int type) {
        return resolver.resolve(DnsQuery.parse(DnsTestPackets.query(name, type, 1)).orElseThrow(), CLIENT);
    }
}
