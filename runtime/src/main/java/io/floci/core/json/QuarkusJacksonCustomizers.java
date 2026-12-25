package io.floci.core.json;

import io.quarkus.jackson.JsonFactoryBuilderCustomizer;
import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The customizers of the mapper Quarkus manages (Quarkus REST bodies), registered by the extension. The settings
 * Quarkus has a {@code quarkus.jackson.*} key for stay in each emulator's {@code application.yml}, because Quarkus
 * applies its own configuration to them.
 *
 * <p>Quarkus applies customizers from the highest priority to the lowest. These run at {@link #PRIORITY}, above the
 * default, so an emulator's own customizer at the default priority runs after them and can change any setting (floci-aws
 * keeps {@code DETECT_PARAMETER_NAMES} on, for instance).
 */
public final class QuarkusJacksonCustomizers {

    /** The priority of both customizers: before an emulator's own customizers at the default priority. */
    public static final int PRIORITY = JsonMapperBuilderCustomizer.DEFAULT_PRIORITY + 1000;

    private QuarkusJacksonCustomizers() {
    }

    /** Jackson 2 stream defaults and the large-payload string limit. */
    @Singleton
    public static class FactoryCustomizer implements JsonFactoryBuilderCustomizer {

        @Override
        public int priority() {
            return PRIORITY;
        }

        @Override
        public void customize(JsonFactoryBuilder builder) {
            builder.configureForJackson2()
                    .streamReadConstraints(CoreJackson.largePayloadConstraints(CoreJackson.maxStringLength()))
                    .streamWriteConstraints(CoreJackson.jackson2WriteConstraints());
        }
    }

    /** The Jackson 2 defaults Quarkus has no {@code quarkus.jackson.*} key for. */
    @Singleton
    public static class MapperCustomizer implements JsonMapperBuilderCustomizer {

        @Override
        public int priority() {
            return PRIORITY;
        }

        @Override
        public void customize(JsonMapper.Builder builder) {
            Jackson2Compatibility.configureMapperFeatures(builder)
                    .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                    .disable(MapperFeature.DETECT_PARAMETER_NAMES)
                    .disable(MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX)
                    .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
                    .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
                    .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .disable(DateTimeFeature.ONE_BASED_MONTHS)
                    .enable(DateTimeFeature.WRITE_UTC_AS_OFFSET);
        }
    }
}
