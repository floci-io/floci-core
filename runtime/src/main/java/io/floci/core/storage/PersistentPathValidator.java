package io.floci.core.storage;

import io.floci.core.config.FlociCoreConfig;
import io.floci.core.identity.EmulatorIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Checks at startup that the persistent path is writable when any store writes to disk, so a read-only or root-owned
 * volume fails the start with a message that says what to fix, instead of the first write failing much later.
 */
@ApplicationScoped
public class PersistentPathValidator {

    private static final Logger LOG = Logger.getLogger(PersistentPathValidator.class);

    private final FlociCoreConfig config;
    private final EmulatorIdentity identity;
    private final StoredServices services;

    @Inject
    public PersistentPathValidator(FlociCoreConfig config, EmulatorIdentity identity, StoredServices services) {
        this.config = config;
        this.identity = identity;
        this.services = services;
    }

    /**
     * Logs where state goes, and when any store writes to disk, writes and deletes a probe file in the persistent path
     * and in each directory those stores name, creating missing directories.
     *
     * @throws IllegalStateException when a directory cannot be written, naming it, the stores that need it and the
     *                               environment variable that moves it
     */
    public void validateAtBoot() {
        List<StoredServices.StoredService> persistent = services.storedServices().stream()
                .filter(StoredServices.StoredService::persistent)
                .toList();
        if (persistent.isEmpty()) {
            LOG.info("Storage mode: memory (state is NOT persisted across restarts)");
            return;
        }
        Path root = Path.of(config.storage().persistentPath());
        LOG.infov("Storage mode: persistent (state for {0} is written to {1})", describe(persistent),
                root.toAbsolutePath());
        validateWritable(root, persistent);
        for (StoredServices.StoredService service : persistent) {
            for (String directory : service.directories()) {
                validateWritable(root.resolve(directory), List.of(service));
            }
        }
    }

    private void validateWritable(Path directory, List<StoredServices.StoredService> persistent) {
        try {
            probeWritable(directory);
        } catch (IOException | SecurityException e) {
            throw new IllegalStateException(
                    "Persistent storage path '" + directory.toAbsolutePath()
                            + "' is not writable, but non-memory storage is enabled (" + describe(persistent)
                            + "). Fix the volume mount permissions (it may be read-only or root-owned),"
                            + " or point " + identity.envPrefix() + "STORAGE_PERSISTENT_PATH at a writable directory.",
                    e);
        }
    }

    private static String describe(List<StoredServices.StoredService> persistent) {
        return persistent.stream()
                .map(service -> service.storageKey() + "=" + service.storageMode())
                .distinct()
                .limit(8)
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    static void probeWritable(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path probe = Files.createTempFile(dir, ".floci-write-probe", null);
        try {
            Files.write(probe, new byte[] {0});
        } finally {
            try {
                Files.deleteIfExists(probe);
            } catch (IOException e) {
                // Cleanup must not mask a failed write or report a successful write as unwritable.
                probe.toFile().deleteOnExit();
            }
        }
    }
}
