package io.floci.core.it;

import io.floci.core.config.FlociCoreConfig;
import io.floci.core.json.CoreJackson;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The application's string limit reaches the mappers it builds and the one Quarkus manages. */
@QuarkusTest
class JacksonTest {

    @Inject
    ObjectMapper quarkusMapper;

    @Inject
    FlociCoreConfig config;

    @Test
    void anApplicationsOwnCustomizerRunsAfterCoresAndWins() {
        assertTrue(quarkusMapper.isEnabled(MapperFeature.DETECT_PARAMETER_NAMES));
        assertFalse(quarkusMapper.isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY));
    }

    @Test
    void theConfiguredLimitIsEverywhere() {
        assertEquals(12_345_678, config.jackson().maxStringLength());
        assertEquals(12_345_678, CoreJackson.maxStringLength());
        assertEquals(12_345_678, quarkusMapper.tokenStreamFactory().streamReadConstraints().getMaxStringLength());
        assertEquals(CoreJackson.JACKSON2_MAX_NESTING_DEPTH,
                quarkusMapper.tokenStreamFactory().streamReadConstraints().getMaxNestingDepth());
    }
    @Test
    void theInjectedMapperKeepsLegacyNamesAndViewInclusion() {
        assertEquals("{\"etag\":\"legacy\"}",
                quarkusMapper.writerWithView(AView.class).writeValueAsString(new LegacyBean()));
    }

    public static class AView {
    }

    public static class LegacyBean {
        public String getETag() {
            return "legacy";
        }

        public Void getNothing() {
            return null;
        }
    }

}
