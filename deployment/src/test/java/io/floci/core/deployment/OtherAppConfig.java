package io.floci.core.deployment;

import io.smallrye.config.ConfigMapping;

/** A second root config, for the case of two. */
@ConfigMapping(prefix = "floci-other")
public interface OtherAppConfig extends AppConfig {
}
