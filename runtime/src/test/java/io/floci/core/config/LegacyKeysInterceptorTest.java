package io.floci.core.config;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyKeysInterceptorTest {

    /** An emulator with the kinds of rows the four have. */
    static final EmulatorIdentity IDENTITY = new EmulatorIdentity() {
        @Override
        public String configPrefix() {
            return "floci-x";
        }

        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/etc/floci-x/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }

        @Override
        public List<LegacyKey> legacyKeys() {
            return List.of(
                    new LegacyKey("tls.aws-https-port", "tls.https-port"),
                    new LegacyKey("services.functions.docker-host-override", "docker.host-override"),
                    new LegacyKey("services.lambda.docker-host-override", "docker.host-override"),
                    new LegacyKey("docker.api-timeout-seconds", "docker.api-timeout",
                            LegacyKey.Conversion.SECONDS_TO_DURATION),
                    new LegacyKey("storage.services.*.flush-interval-ms", "storage.services.*.flush-interval",
                            LegacyKey.Conversion.MILLIS_TO_DURATION));
        }
    };

    @BeforeEach
    void forgetWarnings() {
        LegacyKeys.resetWarnings();
    }

    @Test
    void aLegacyKeyAnswersAnUnsetCanonicalKeyAndIsReportedOnce() {
        SmallRyeConfig config = config(Map.of("floci-x.tls.aws-https-port", "8443"), 100, Map.of(), 0);

        assertEquals(Optional.of("8443"), config.getOptionalValue("floci-x.tls.https-port", String.class));
        assertEquals(Optional.of("8443"), config.getOptionalValue("floci-x.tls.https-port", String.class));
        assertTrue(LegacyKeys.warned("floci-x.tls.aws-https-port"));
    }

    @Test
    void aCanonicalKeyAtTheSameOrdinalWins() {
        SmallRyeConfig config = config(
                Map.of("floci-x.tls.aws-https-port", "8443", "floci-x.tls.https-port", "9443"), 100, Map.of(), 0);

        assertEquals("9443", config.getValue("floci-x.tls.https-port", String.class));
        assertFalse(LegacyKeys.warned("floci-x.tls.aws-https-port"));
    }

    @Test
    void aLegacyKeyFromAHigherOrdinalSourceWins() {
        SmallRyeConfig config = config(Map.of("floci-x.tls.https-port", "9443"), 100,
                Map.of("floci-x.tls.aws-https-port", "8443"), 300);

        assertEquals("8443", config.getValue("floci-x.tls.https-port", String.class));
    }

    @Test
    void theFirstDeclaredLegacyKeyThatIsSetIsUsed() {
        SmallRyeConfig config = config(Map.of("floci-x.services.lambda.docker-host-override", "10.0.0.2"), 100,
                Map.of(), 0);

        assertEquals("10.0.0.2", config.getValue("floci-x.docker.host-override", String.class));
    }

    @Test
    void aLaterAliasAtAHigherOrdinalWinsWithoutACanonicalValue() {
        SmallRyeConfig config = competingAliases(Map.of(), 250, 400);

        assertEquals("second", config.getValue("floci-x.docker.host-override", String.class));
        assertTrue(LegacyKeys.warned("floci-x.services.lambda.docker-host-override"));
        assertFalse(LegacyKeys.warned("floci-x.services.functions.docker-host-override"));
    }

    @Test
    void aLaterAliasBeatsACanonicalValueFromAnIntermediateSource() {
        SmallRyeConfig config = competingAliases(Map.of("floci-x.docker.host-override", "canonical"), 250, 400);

        assertEquals("second", config.getValue("floci-x.docker.host-override", String.class));
    }

    @Test
    void aCanonicalValueWinsATieWithTheHighestOrdinalAlias() {
        SmallRyeConfig config = competingAliases(Map.of("floci-x.docker.host-override", "canonical"), 400, 400);

        assertEquals("canonical", config.getValue("floci-x.docker.host-override", String.class));
        assertFalse(LegacyKeys.warned("floci-x.services.functions.docker-host-override"));
        assertFalse(LegacyKeys.warned("floci-x.services.lambda.docker-host-override"));
    }

    @Test
    void equallyRankedAliasesKeepTheirDeclarationOrder() {
        SmallRyeConfig config = competingAliases(Map.of(), 250, 100);

        assertEquals("first", config.getValue("floci-x.docker.host-override", String.class));
    }

    private static SmallRyeConfig competingAliases(Map<String, String> canonical, int canonicalOrdinal,
                                                   int secondOrdinal) {
        return new SmallRyeConfigBuilder()
                .withInterceptors(new LegacyKeysInterceptor(LegacyKeys.of(IDENTITY)))
                .withSources(new PropertiesConfigSource(Map.of("floci-x.services.functions.docker-host-override",
                                "first"), "first", 100),
                        new PropertiesConfigSource(canonical, "canonical", canonicalOrdinal),
                        new PropertiesConfigSource(Map.of("floci-x.services.lambda.docker-host-override", "second"),
                                "second", secondOrdinal))
                .build();
    }

    @Test
    void secondsAndMillisecondsBecomeDurations() {
        SmallRyeConfig config = config(Map.of(
                "floci-x.docker.api-timeout-seconds", "300",
                "floci-x.storage.services.sqs.flush-interval-ms", "2500"), 100, Map.of(), 0);

        assertEquals(Duration.ofMinutes(5), config.getValue("floci-x.docker.api-timeout", Duration.class));
        assertEquals(Duration.ofMillis(2500),
                config.getValue("floci-x.storage.services.sqs.flush-interval", Duration.class));
    }

    @Test
    void theSharedRowsApplyToEveryEmulator() {
        SmallRyeConfig config = config(Map.of("floci-x.services.docker-network", "floci-net"), 100, Map.of(), 0);

        assertEquals("floci-net", config.getValue("floci-x.docker.network", String.class));
    }

    @Test
    void namesAreListedUnderTheirCanonicalKey() {
        SmallRyeConfig config = config(Map.of(
                "floci-x.tls.aws-https-port", "8443",
                "floci-x.storage.services.sqs.flush-interval-ms", "2500",
                "other.tls.aws-https-port", "1"), 100, Map.of(), 0);

        Set<String> names = StreamSupport.stream(config.getPropertyNames().spliterator(), false)
                .collect(Collectors.toSet());
        assertTrue(names.contains("floci-x.tls.https-port"), names.toString());
        assertTrue(names.contains("floci-x.storage.services.sqs.flush-interval"), names.toString());
        assertFalse(names.contains("floci-x.tls.aws-https-port"), names.toString());
        assertTrue(names.contains("other.tls.aws-https-port"), "another prefix is left alone: " + names);
    }

    @Test
    void anExpressionInALegacyValueIsExpandedBeforeItsUnitIsConverted() {
        SmallRyeConfig config = withDefaults(Map.of(
                "floci-x.storage.services.sqs.flush-interval-ms", "${FLOCI_X_UNSET_FLUSH_MS:5000}"), null);

        assertEquals(Duration.ofSeconds(5),
                config.getValue("floci-x.storage.services.sqs.flush-interval", Duration.class));
    }

    @Test
    void aProfilesLegacyKeyAnswersTheProfilesCanonicalKey() {
        SmallRyeConfig config = withDefaults(Map.of("%dev.floci-x.tls.aws-https-port", "4567"), "dev");

        assertEquals(Optional.of("4567"), config.getOptionalValue("floci-x.tls.https-port", String.class));
    }

    @Test
    void anExpressionNamingTheCanonicalKeySeesTheLegacyValue() {
        SmallRyeConfig config = withDefaults(Map.of("floci-x.tls.aws-https-port", "4567",
                "other.port", "${floci-x.tls.https-port}"), null);

        assertEquals("4567", config.getValue("other.port", String.class));
    }

    @Test
    void aBlankLegacyValueLeavesTheCanonicalValue() {
        SmallRyeConfig config = config(Map.of("floci-x.tls.https-port", "443"), 250,
                Map.of("floci-x.tls.aws-https-port", " "), 300);

        assertEquals("443", config.getValue("floci-x.tls.https-port", String.class));
    }

    /** With SmallRye's own expression and profile interceptors, as Quarkus runs it. */
    private static SmallRyeConfig withDefaults(Map<String, String> properties, String profile) {
        SmallRyeConfigBuilder builder = new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withInterceptors(new LegacyKeysInterceptor(LegacyKeys.of(IDENTITY)))
                .withSources(new PropertiesConfigSource(properties, "test", 250));
        if (profile != null) {
            builder.withProfile(profile);
        }
        return builder.build();
    }

    private static SmallRyeConfig config(Map<String, String> low, int lowOrdinal, Map<String, String> high,
                                         int highOrdinal) {
        return new SmallRyeConfigBuilder()
                .withInterceptors(new LegacyKeysInterceptor(LegacyKeys.of(IDENTITY)))
                .withSources(new PropertiesConfigSource(low, "low", lowOrdinal),
                        new PropertiesConfigSource(high, "high", highOrdinal))
                .build();
    }
}
