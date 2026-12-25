package io.floci.core.storage;

import io.floci.core.identity.EmulatorIdentities;
import io.floci.core.identity.EmulatorIdentity;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * What {@link StorageFactory} reads from an emulator's configuration. Each member is named after the canonical
 * floci-core config key it stands for, relative to the emulator's prefix ({@code floci}, {@code floci-az},
 * {@code floci-gcp}, {@code floci-oci}). The emulator implements it from its own config until floci-core has config
 * groups of its own.
 */
public interface StorageSettings {

    /** Storage modes the factory knows: {@code memory}, {@code persistent}, {@code hybrid} and {@code wal}. */
    String MEMORY = "memory";
    String PERSISTENT = "persistent";
    String HYBRID = "hybrid";
    String WAL = "wal";

    /** The flush interval of a hybrid store when nothing else sets one, as every emulator uses today. */
    Duration DEFAULT_FLUSH_INTERVAL = Duration.ofMillis(5000);

    /** {@code storage.persistent-path}: the directory every file-backed store writes to. */
    String persistentPath();

    /** {@code storage.mode}: the storage mode of a service that sets none of its own. */
    String mode();

    /**
     * {@code storage.services.<service>.mode}: the storage mode of {@code service}, when it overrides
     * {@link #mode()}. Empty by default (floci-gcp has no per-service override).
     */
    default Optional<String> serviceMode(String service) {
        return Optional.empty();
    }

    /**
     * {@code storage.hybrid.flush-interval}: how often a hybrid store writes its file, for a service that sets no
     * interval of its own. Defaults to {@link #DEFAULT_FLUSH_INTERVAL}.
     */
    default Duration hybridFlushInterval() {
        return DEFAULT_FLUSH_INTERVAL;
    }

    /**
     * {@code storage.services.<service>.flush-interval}: how often a hybrid store of {@code service} writes its
     * file, when it overrides {@link #hybridFlushInterval()}. Empty by default.
     */
    default Optional<Duration> serviceFlushInterval(String service) {
        return Optional.empty();
    }

    /**
     * {@code storage.memory.load-on-start}: whether a {@code memory} store starts from the {@code <name>.json}
     * file a persistent/hybrid store left under {@link #persistentPath()}. The store reads that file once, when it
     * opens, and never writes it. WAL snapshots and logs are not seed inputs. False by default: a memory store
     * starts empty.
     */
    default boolean memoryLoadOnStart() {
        return false;
    }

    /** {@code storage.wal.compaction-interval-ms}: how often, in milliseconds, a WAL store compacts. */
    long walCompactionIntervalMs();

    /**
     * Not a config key: the {@link WalDialect} of the logs the emulator wrote before it used floci-core
     * ({@link WalDialect#AWS_CBOR} for floci-aws, {@link WalDialect#AZURE_BINARY} for floci-az,
     * {@link WalDialect#PUT_DELETE} for floci-gcp and floci-oci). By default the emulator's
     * {@link EmulatorIdentity#walDialect()}.
     */
    default WalDialect walDialect() {
        return EmulatorIdentities.current().walDialect();
    }

    /**
     * Not a config key: the stored map's type of every store {@link StorageFactory#create(String)} opens, for an
     * emulator whose stores all hold one value type (floci-az's {@code StoredObject}). Empty by default, and then
     * {@code create(String)} throws.
     */
    default Optional<TypeReference<? extends Map<String, ?>>> defaultValueType() {
        return Optional.empty();
    }

    /**
     * Not a config key: the emulator's config prefix ({@code floci}, {@code floci-az}, {@code floci-gcp},
     * {@code floci-oci}). It names the data directory's lock file, {@code .<prefix>.lock}, and the
     * {@code storage.persistent-path} environment variable in the lock's error messages. By default the emulator's
     * {@link EmulatorIdentity#configPrefix()}.
     */
    default String configPrefix() {
        return EmulatorIdentities.current().configPrefix();
    }
}
