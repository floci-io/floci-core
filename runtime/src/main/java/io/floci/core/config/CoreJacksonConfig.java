package io.floci.core.config;

import io.floci.core.json.CoreJackson;
import io.smallrye.config.WithDefault;

/** {@code jackson.*}: limits of the request mappers ({@link CoreJackson}). */
public interface CoreJacksonConfig {

    /**
     * {@code jackson.max-string-length}: the longest string a large-payload mapper reads, in bytes. floci-az sets
     * 536870912 (512 MiB) for blob uploads.
     */
    @WithDefault("100000000")
    int maxStringLength();
}
