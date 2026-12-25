package io.floci.core.config;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.WithConverter;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/** {@code storage.*}: where and how the emulator keeps its state. Per-service settings stay in each emulator. */
public interface CoreStorageConfig {

    /** {@code storage.mode}: {@code memory}, {@code persistent}, {@code hybrid} or {@code wal}. */
    @WithDefault("memory")
    String mode();

    /** {@code storage.persistent-path}: the directory every file-backed store writes to. */
    @WithDefault("./data")
    String persistentPath();

    /**
     * {@code storage.host-persistent-path}: the same directory as the Docker host sees it, for containers that mount
     * it. No default here: each emulator defaults it to its own {@code ${<prefix>.storage.persistent-path}}.
     */
    String hostPersistentPath();

    /** {@code storage.prune-volumes-on-delete}: whether deleting a resource also deletes its Docker volumes. */
    @WithDefault("false")
    boolean pruneVolumesOnDelete();

    /** {@code storage.memory.*}. */
    Memory memory();

    /** {@code storage.wal.*}. */
    Wal wal();

    /** {@code storage.hybrid.*}. */
    Hybrid hybrid();

    /** {@code storage.memory.*}. */
    interface Memory {
        /**
         * {@code storage.memory.load-on-start}: read a memory store's initial state from its persistent/hybrid
         * {@code <name>.json} file. The file is read once and never written; WAL snapshots and logs are not read.
         */
        @WithDefault("false")
        boolean loadOnStart();
    }

    /** {@code storage.wal.*}. */
    interface Wal {
        /** {@code storage.wal.compaction-interval-ms}: how often, in milliseconds, a WAL store compacts. */
        @WithDefault("30000")
        long compactionIntervalMs();
    }

    /** {@code storage.hybrid.*}. */
    interface Hybrid {
        /**
         * {@code storage.hybrid.flush-interval}: how often a hybrid store writes its file, for a service that sets no
         * interval of its own. Accepts floci-az's {@code storage.hybrid.flush-interval-ms}.
         */
        @WithConverter(DurationConverter.class)
        @WithDefault("PT5S")
        Duration flushInterval();
    }
}
