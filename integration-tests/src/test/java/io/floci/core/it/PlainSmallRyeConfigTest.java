package io.floci.core.it;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Emulators' unit tests build their root config with plain SmallRye Config, outside Quarkus, from the values in their
 * {@code application.yml}: core's duration keys read Quarkus's short form ({@code 2s}) there too.
 */
class PlainSmallRyeConfigTest {

    @Test
    void durationKeysReadTheShortFormWithoutQuarkus() {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(ItConfig.class)
                .withSources(new PropertiesConfigSource(Map.of("floci-it.storage.hybrid.flush-interval", "2s"), "yml", 250))
                .build();

        assertEquals(Duration.ofSeconds(2), config.getConfigMapping(ItConfig.class).storage().hybrid().flushInterval());
    }
}
