package io.floci.core.config;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LegacyKeyTest {

    @Test
    void aPlainRowMapsOneNameEachWay() {
        LegacyKey row = new LegacyKey("tls.aws-https-port", "tls.https-port");

        assertEquals(Optional.of("tls.aws-https-port"), row.legacyFor("tls.https-port"));
        assertEquals(Optional.of("tls.https-port"), row.canonicalFor("tls.aws-https-port"));
        assertEquals(Optional.empty(), row.legacyFor("tls.enabled"));
    }

    @Test
    void aWildcardStandsForTheSameSegmentOnBothSides() {
        LegacyKey row = new LegacyKey("storage.services.*.flush-interval-ms", "storage.services.*.flush-interval",
                LegacyKey.Conversion.MILLIS_TO_DURATION);

        assertEquals(Optional.of("storage.services.sqs.flush-interval-ms"),
                row.legacyFor("storage.services.sqs.flush-interval"));
        assertEquals(Optional.of("storage.services.cosmos-db.flush-interval"),
                row.canonicalFor("storage.services.cosmos-db.flush-interval-ms"));
        assertEquals(Optional.empty(), row.canonicalFor("storage.services.a.b.flush-interval-ms"));
    }

    @Test
    void unitsAreConvertedToAnIsoDuration() {
        assertEquals("PT5S", LegacyKey.Conversion.MILLIS_TO_DURATION.apply("5000"));
        assertEquals("PT0.25S", LegacyKey.Conversion.MILLIS_TO_DURATION.apply("250"));
        assertEquals("PT5M", LegacyKey.Conversion.SECONDS_TO_DURATION.apply(" 300 "));
        assertEquals("soon", LegacyKey.Conversion.SECONDS_TO_DURATION.apply("soon"));
        assertEquals("5000", LegacyKey.Conversion.NONE.apply("5000"));
    }

    @Test
    void bothNamesHaveTheSameWildcards() {
        assertThrows(IllegalArgumentException.class, () -> new LegacyKey("services.*.mode", "storage.mode"));
    }
}
