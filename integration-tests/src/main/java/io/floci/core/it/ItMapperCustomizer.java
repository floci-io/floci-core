package io.floci.core.it;

import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** An emulator's own customizer at the default priority: it runs after core's and can undo one of its settings. */
@Singleton
public class ItMapperCustomizer implements JsonMapperBuilderCustomizer {

    @Override
    public void customize(JsonMapper.Builder builder) {
        builder.enable(MapperFeature.DETECT_PARAMETER_NAMES);
    }
}
