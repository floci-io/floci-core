package io.floci.core.config;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreCdiConfigTest {

    @BeforeEach
    void forgetWarnings() {
        LegacyKeys.resetWarnings();
    }

    @Test
    void aSystemPropertyWinsOverTheEnvironment() {
        PreCdiConfig config = config(Map.of("floci-x.tls.https-port", "9443"),
                Map.of("FLOCI_X_TLS_HTTPS_PORT", "7443"));

        assertEquals(Optional.of("9443"), config.get("tls.https-port"));
    }

    @Test
    void theEnvironmentIsSpelledAsSmallRyeSpellsIt() {
        PreCdiConfig config = config(Map.of(), Map.of("FLOCI_X_TLS_HTTPS_PORT", "7443"));

        assertEquals("7443", config.get("tls.https-port", "443"));
        assertEquals("FLOCI_X_STORAGE_PERSISTENT_PATH", PreCdiConfig.environmentName("floci-x.storage.persistent-path"));
    }

    @Test
    void aLegacyKeyAnswersWhenTheCanonicalKeyIsUnset() {
        PreCdiConfig config = config(Map.of(), Map.of("FLOCI_X_TLS_AWS_HTTPS_PORT", "8443"));

        assertEquals(Optional.of("8443"), config.get("tls.https-port"));
        assertTrue(LegacyKeys.warned("floci-x.tls.aws-https-port"));
    }

    @Test
    void aLegacyValueIsConverted() {
        PreCdiConfig config = config(Map.of("floci-x.docker.api-timeout-seconds", "30"), Map.of());

        assertEquals(Optional.of("PT30S"), config.get("docker.api-timeout"));
    }

    @Test
    void aLegacySystemPropertyWinsOverACanonicalEnvironmentVariable() {
        PreCdiConfig config = config(Map.of("floci-x.tls.aws-https-port", "4567"),
                Map.of("FLOCI_X_TLS_HTTPS_PORT", "443"));

        assertEquals(Optional.of("4567"), config.get("tls.https-port"));
    }

    @Test
    void aBlankValueCountsAsUnset() {
        PreCdiConfig config = config(Map.of("floci-x.tls.https-port", " "), Map.of("FLOCI_X_TLS_HTTPS_PORT", "7443"));

        assertEquals(Optional.of("7443"), config.get("tls.https-port"));
        assertEquals("443", config(Map.of(), Map.of("FLOCI_X_TLS_HTTPS_PORT", "")).get("tls.https-port", "443"));
    }

    @Test
    void anUnsetKeyFallsBackToTheDefault() {
        PreCdiConfig config = config(Map.of(), Map.of());

        assertEquals("443", config.get("tls.https-port", "443"));
        assertEquals("floci-x.tls.https-port", config.name("tls.https-port"));
    }

    @Test
    void aCustomEnvironmentPrefixReadsCanonicalKeysWithoutUsingTheDerivedPrefix() {
        PreCdiConfig config = customEnvironment(Map.of(), Map.of("CUSTOM_TLS_HTTPS_PORT", "7443",
                "FLOCI_X_TLS_HTTPS_PORT", "9999"));

        assertEquals(Optional.of("7443"), config.get("tls.https-port"));
        assertEquals("floci-x.tls.https-port", config.name("tls.https-port"));
    }

    @Test
    void aCustomEnvironmentPrefixReadsLegacyKeysAndConvertsTheirUnits() {
        PreCdiConfig config = customEnvironment(Map.of(), Map.of("CUSTOM_TLS_AWS_HTTPS_PORT", "8443",
                "CUSTOM_DOCKER_API_TIMEOUT_SECONDS", "30"));

        assertEquals(Optional.of("8443"), config.get("tls.https-port"));
        assertEquals(Optional.of("PT30S"), config.get("docker.api-timeout"));
    }

    @Test
    void aLegacyPropertyStillBeatsACanonicalCustomEnvironmentValue() {
        PreCdiConfig config = customEnvironment(Map.of("floci-x.tls.aws-https-port", "4567"),
                Map.of("CUSTOM_TLS_HTTPS_PORT", "443"));

        assertEquals(Optional.of("4567"), config.get("tls.https-port"));
    }

    private static PreCdiConfig customEnvironment(Map<String, String> properties, Map<String, String> environment) {
        EmulatorIdentity identity = new EmulatorIdentity() {
            @Override
            public String configPrefix() {
                return LegacyKeysInterceptorTest.IDENTITY.configPrefix();
            }

            @Override
            public String envPrefix() {
                return "CUSTOM_";
            }

            @Override
            public Path defaultInitHookRoot() {
                return LegacyKeysInterceptorTest.IDENTITY.defaultInitHookRoot();
            }

            @Override
            public WalDialect walDialect() {
                return WalDialect.PUT_DELETE;
            }

            @Override
            public List<LegacyKey> legacyKeys() {
                return LegacyKeysInterceptorTest.IDENTITY.legacyKeys();
            }
        };
        return new PreCdiConfig(identity, properties::get, environment::get);
    }

    private static PreCdiConfig config(Map<String, String> properties, Map<String, String> environment) {
        return new PreCdiConfig(LegacyKeysInterceptorTest.IDENTITY, properties::get, environment::get);
    }
}
