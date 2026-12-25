package io.floci.core.it;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.FlociCoreConfig;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/** The test application's root config, shaped as each emulator's: it extends core's and adds keys of its own. */
@ConfigMapping(prefix = "floci-it")
public interface ItConfig extends FlociCoreConfig {

    @Override
    @WithDefault("4500")
    int port();

    @Override
    @WithDefault("http://localhost:4500")
    String baseUrl();

    @Override
    StorageConfig storage();

    @Override
    DockerConfig docker();

    /** A key only this application has. */
    @WithDefault("hello")
    String greeting();

    /** Core's storage keys plus one of the application's. */
    interface StorageConfig extends CoreStorageConfig {
        @Override
        @WithDefault("${floci-it.storage.persistent-path}")
        String hostPersistentPath();

        @WithDefault("false")
        boolean compressSnapshots();
    }

    /** Core's Docker keys with this application's default timeout. */
    interface DockerConfig extends CoreDockerConfig {
        @Override
        @WithDefault("PT45S")
        Duration apiTimeout();
    }
}
