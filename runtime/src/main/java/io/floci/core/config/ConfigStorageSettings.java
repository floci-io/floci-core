package io.floci.core.config;

import io.floci.core.storage.StorageSettings;

import java.time.Duration;

/**
 * The {@link StorageSettings} core's config groups already hold: the storage mode, the data directory, the hybrid
 * flush interval, memory seeding and the WAL compaction interval, with the config prefix and WAL dialect from the
 * emulator's identity.
 * An emulator extends it for what stays its own, the per-service mode and flush interval, and produces it as its
 * {@code StorageSettings} bean; it is not a bean itself, so it never competes with the emulator's.
 */
public class ConfigStorageSettings implements StorageSettings {

    private final FlociCoreConfig config;

    public ConfigStorageSettings(FlociCoreConfig config) {
        this.config = config;
    }

    @Override
    public String persistentPath() {
        return config.storage().persistentPath();
    }

    @Override
    public String mode() {
        return config.storage().mode();
    }

    @Override
    public boolean memoryLoadOnStart() {
        return config.storage().memory().loadOnStart();
    }

    @Override
    public Duration hybridFlushInterval() {
        return config.storage().hybrid().flushInterval();
    }

    @Override
    public long walCompactionIntervalMs() {
        return config.storage().wal().compactionIntervalMs();
    }

    /** The root config this reads, for a subclass that adds the emulator's own keys. */
    protected FlociCoreConfig config() {
        return config;
    }
}
