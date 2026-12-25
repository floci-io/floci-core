package io.floci.core.it;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.config.FlociCoreConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The application's root config exposes the opt-in through core's injectable view and storage adapter. */
@QuarkusTest
@TestProfile(SeededMemoryConfigTest.Enabled.class)
class SeededMemoryConfigTest {

    @Inject
    FlociCoreConfig config;

    @Test
    void theApplicationsOptInReachesCoreStorageSettings() {
        assertTrue(config.storage().memory().loadOnStart());
        assertTrue(new ConfigStorageSettings(config).memoryLoadOnStart());
    }

    public static class Enabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-it.storage.memory.load-on-start", "true");
        }
    }
}
