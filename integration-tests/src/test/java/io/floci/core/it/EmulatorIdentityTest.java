package io.floci.core.it;

import io.floci.core.identity.EmulatorIdentities;
import io.floci.core.identity.EmulatorIdentity;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The application's identity is injectable, and it is the instance code running before CDI sees. */
@QuarkusTest
class EmulatorIdentityTest {

    @Inject
    EmulatorIdentity identity;

    @Test
    void theIdentityIsTheApplicationsOwn() {
        assertEquals("floci-it", identity.configPrefix());
        assertEquals("FLOCI_IT_", identity.envPrefix());
        assertSame(EmulatorIdentities.current().getClass(), identity.getClass());
    }
}
