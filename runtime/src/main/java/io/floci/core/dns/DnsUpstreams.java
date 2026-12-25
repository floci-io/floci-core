package io.floci.core.dns;

import org.jboss.logging.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedSet;
import java.util.regex.Pattern;

/** The upstream resolvers an emulator forwards the names it does not answer to. */
public final class DnsUpstreams {

    private static final Logger LOG = Logger.getLogger(DnsUpstreams.class);

    private static final Path RESOLV_CONF = Path.of("/etc/resolv.conf");
    private static final Pattern COMMENT = Pattern.compile("[#;].*");
    /** Docker's embedded resolver. */
    private static final String DOCKER_RESOLVER = "127.0.0.11";

    private DnsUpstreams() {
    }

    /**
     * Builds the ordered, de-duplicated upstream list the forwarder tries in turn: the
     * resolver(s) from {@code /etc/resolv.conf} first (or Docker's embedded resolver as a
     * baseline when none are usable), then the configured public fallbacks. The fallbacks let
     * public names resolve even when the resolv.conf resolver does not answer, mirroring the
     * {@code --dns <emulator IP> --dns 8.8.8.8} workaround. An emulator whose fallbacks are turned
     * off passes an empty list.
     */
    public static List<String> compose(List<String> resolvConf, List<String> fallbacks) {
        SequencedSet<String> ordered = new LinkedHashSet<>();
        for (String server : resolvConf) {
            if (isUsable(server)) {
                ordered.add(server.trim());
            }
        }
        if (ordered.isEmpty()) {
            ordered.add(DOCKER_RESOLVER);
        }
        if (fallbacks != null) {
            for (String server : fallbacks) {
                if (isUsable(server)) {
                    ordered.add(server.trim());
                }
            }
        }
        return List.copyOf(ordered);
    }

    private static boolean isUsable(String server) {
        return server != null && !server.isBlank() && !server.trim().equals("127.0.0.1");
    }

    /** The {@code nameserver} entries of {@code /etc/resolv.conf}, in order; empty when it cannot be read. */
    public static List<String> resolvConfNameservers() {
        return nameservers(RESOLV_CONF);
    }

    static List<String> nameservers(Path resolvConf) {
        List<String> servers = new ArrayList<>();
        try {
            if (Files.exists(resolvConf)) {
                for (String line : Files.readAllLines(resolvConf)) {
                    String[] fields = COMMENT.matcher(line).replaceFirst("").trim().split("\\s+");
                    if (fields.length > 1 && fields[0].equals("nameserver")) {
                        servers.add(fields[1]);
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Could not read {0}: {1}", resolvConf, e.getMessage());
        }
        return servers;
    }
}
