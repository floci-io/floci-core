package io.floci.core.dns;

import java.util.List;

/**
 * Decides what {@link DnsServer} does with a query. An emulator that answers more than its own names, such as the
 * records of the DNS zones it holds, implements it and leaves the rest to {@link EmulatorNamesResolver}.
 *
 * <p>It runs on a worker thread, outside any request context, so it may read storage. A query it throws for gets no
 * reply.
 */
@FunctionalInterface
public interface DnsResolver {

    /** What happens to {@code query}, sent from {@code client}. */
    Outcome resolve(DnsQuery query, Client client);

    /**
     * Where a query came from.
     *
     * @param address the sender's address
     * @param emulatorAddress the emulator's own address for this client, the one its names are answered with
     */
    record Client(String address, String emulatorAddress) {
    }

    /** What happens to a query. */
    sealed interface Outcome {

        /** Not a name the emulator holds: the upstream resolvers are asked. */
        Outcome UPSTREAM = new Upstream();
    }

    /** The emulator answers. */
    record Answer(DnsResponse response) implements Outcome {
    }

    /**
     * The query goes to these resolvers, in order, instead of upstream. When none answers, the client gets a server
     * failure and not an upstream's answer.
     */
    record Forward(List<DnsTarget> targets) implements Outcome {

        public Forward {
            if (targets.isEmpty()) {
                throw new IllegalArgumentException("Forwarding requires a target");
            }
            targets = List.copyOf(targets);
        }
    }

    /** See {@link Outcome#UPSTREAM}. */
    record Upstream() implements Outcome {
    }
}
