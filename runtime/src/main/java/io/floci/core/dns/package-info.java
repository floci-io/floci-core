/**
 * The parts of the emulators' embedded DNS servers that are shared so far: comparing names by domain
 * ({@link io.floci.core.dns.DomainNames}), reading a name from a packet ({@link io.floci.core.dns.DnsPackets}), the
 * upstream resolvers a query goes to ({@link io.floci.core.dns.DnsUpstreams}) and sending it to them
 * ({@link io.floci.core.dns.DnsForwarder}). What an emulator answers itself stays in the emulator.
 */
package io.floci.core.dns;
