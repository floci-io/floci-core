package io.floci.core.config;

import io.quarkus.runtime.configuration.ConfigBuilder;
import io.smallrye.config.SmallRyeConfigBuilder;

/** Installs aliases once Quarkus can load the compiled application's identity provider. */
public final class LegacyKeysConfigBuilder implements ConfigBuilder {

    @Override
    public SmallRyeConfigBuilder configBuilder(SmallRyeConfigBuilder builder) {
        return builder.withInterceptors(new LegacyKeysInterceptor());
    }
}
