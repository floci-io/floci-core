package io.floci.core.it;

import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A key the application sets under its legacy name is read under the canonical one, as an emulator's users rely on. */
@QuarkusTest
class LegacyKeysTest {

    @Test
    void theLegacyKeyAnswersTheCanonicalOne() {
        assertEquals("legacy-net", ConfigProvider.getConfig().getValue("floci-it.docker.network", String.class));
    }
}
