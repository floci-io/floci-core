/**
 * Who the emulator running on floci-core is: its config and environment prefixes, its default init-hook directory and
 * the format of the files it wrote before it used floci-core.
 *
 * <p>Each emulator implements {@link EmulatorIdentity} once and lists the class in
 * {@code META-INF/services/io.floci.core.identity.EmulatorIdentity}. It is found with {@link java.util.ServiceLoader}
 * rather than CDI, because some of core's code runs before CDI starts (configuration sources and interceptors); CDI
 * code injects the same instance.
 */
package io.floci.core.identity;
