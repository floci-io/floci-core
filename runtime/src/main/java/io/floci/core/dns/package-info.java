/**
 * The emulators' embedded DNS server. {@link io.floci.core.dns.DnsServer} listens, forwards and replies; a
 * {@link io.floci.core.dns.DnsResolver} decides what happens to each {@link io.floci.core.dns.DnsQuery}, answering with
 * a {@link io.floci.core.dns.DnsResponse}. {@link io.floci.core.dns.EmulatorNamesResolver} answers the emulator's own
 * names; zones, routing rules and provider endpoint names stay in the emulator, in a resolver of its own.
 *
 * <p>The pieces under it are usable alone: comparing names by domain ({@link io.floci.core.dns.DomainNames}), names in
 * packets ({@link io.floci.core.dns.DnsPackets}), the upstream resolvers ({@link io.floci.core.dns.DnsUpstreams}) and
 * sending a query to them ({@link io.floci.core.dns.DnsForwarder}).
 *
 * <p>An emulator that gives its containers this server provides a {@link io.floci.core.dns.ContainerDns} bean, so the
 * URLs handed to them can use its names.
 */
package io.floci.core.dns;
