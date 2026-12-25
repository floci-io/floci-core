package io.floci.core.dns;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DnsUpstreamsTest {

    @TempDir
    Path directory;

    @Test
    void resolvConfComesFirstThenTheFallbacks() {
        assertEquals(List.of("192.168.65.7", "8.8.8.8", "8.8.4.4"),
                DnsUpstreams.compose(List.of("192.168.65.7"), List.of("8.8.8.8", "8.8.4.4")));
    }

    @Test
    void dockersResolverIsTheBaselineWithoutAUsableResolvConf() {
        assertEquals(List.of("127.0.0.11", "8.8.8.8"), DnsUpstreams.compose(List.of(), List.of("8.8.8.8")));
    }

    @Test
    void loopbackAndBlankEntriesAreSkipped() {
        assertEquals(List.of("10.0.0.2", "8.8.8.8"),
                DnsUpstreams.compose(List.of("127.0.0.1", "  ", "10.0.0.2"), List.of("", "8.8.8.8")));
    }

    @Test
    void aServerIsListedOnce() {
        assertEquals(List.of("8.8.8.8", "8.8.4.4"),
                DnsUpstreams.compose(List.of("8.8.8.8"), List.of("8.8.8.8", "8.8.4.4")));
    }

    @Test
    void noFallbacksLeaveOnlyTheResolvConfServers() {
        assertEquals(List.of("10.0.0.2"), DnsUpstreams.compose(List.of("10.0.0.2"), null));
        assertEquals(List.of("10.0.0.2"), DnsUpstreams.compose(List.of("10.0.0.2"), List.of()));
    }

    @Test
    void readsTheNameserversOfResolvConf() throws IOException {
        Path file = Files.writeString(directory.resolve("resolv.conf"),
                "# comment\nsearch lan\nnameserver 10.0.0.2\n  nameserver 10.0.0.3 \noptions ndots:0\n");

        assertEquals(List.of("10.0.0.2", "10.0.0.3"), DnsUpstreams.nameservers(file));
    }

    @Test
    void readsTabsAndSkipsComments() throws IOException {
        Path file = Files.writeString(directory.resolve("resolv.conf"),
                "nameserver\t10.0.0.2\nnameserver 10.0.0.3 # office\nnameserver 10.0.0.4;x\n"
                        + "#nameserver 10.0.0.5\n;nameserver 10.0.0.6\nnameserver\nnameservers 10.0.0.7\n");

        assertEquals(List.of("10.0.0.2", "10.0.0.3", "10.0.0.4"), DnsUpstreams.nameservers(file));
    }

    @Test
    void aMissingOrUnreadableResolvConfHasNoNameservers() {
        assertEquals(List.of(), DnsUpstreams.nameservers(directory.resolve("missing")));
        assertEquals(List.of(), DnsUpstreams.nameservers(directory));
    }
}
