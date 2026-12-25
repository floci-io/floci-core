package io.floci.core.deployment;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.FlociCoreConfig;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/** The root config of the test applications, with the defaults core leaves to each emulator. */
@ConfigMapping(prefix = "floci-app")
public interface AppConfig extends FlociCoreConfig {

    @Override
    @WithDefault("4500")
    int port();

    @Override
    @WithDefault("http://localhost:4500")
    String baseUrl();

    @Override
    Storage storage();

    @Override
    Docker docker();

    /** Storage with the emulator's host path default. */
    interface Storage extends CoreStorageConfig {
        @Override
        @WithDefault("./data")
        String hostPersistentPath();
    }

    /** Docker with the emulator's API timeout. */
    interface Docker extends CoreDockerConfig {
        @Override
        @WithDefault("PT30S")
        Duration apiTimeout();
    }
}
