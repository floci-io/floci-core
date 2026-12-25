package io.floci.core.identity;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/** Makes the emulator's {@link EmulatorIdentity} injectable; it is the same instance code before CDI sees. */
@Singleton
public class EmulatorIdentityProducer {

    @Produces
    @Singleton
    EmulatorIdentity emulatorIdentity() {
        return EmulatorIdentities.current();
    }

    /**
     * Forgets the identity when the application stops. In dev mode floci-core outlives a reload, and the next start
     * finds the reloaded application's identity instead of keeping the old one and its class loader.
     */
    void forget(@Observes ShutdownEvent event) {
        EmulatorIdentities.reset();
    }
}
