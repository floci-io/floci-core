package io.floci.core.storage;

import java.util.List;
import java.util.Objects;

/**
 * The emulator's stores and the storage mode each runs in, for {@link PersistentPathValidator}. The extension's default
 * reports one entry, the global {@code storage.mode}; an emulator with per-service modes provides its own bean.
 */
public interface StoredServices {

    /**
     * One store: its storage key, its mode, and directories under the persistent path that it writes to and that are
     * checked as well when they exist (an emulator's object store, for instance).
     */
    record StoredService(String storageKey, String storageMode, List<String> directories) {

        public StoredService {
            Objects.requireNonNull(storageKey, "storageKey");
            Objects.requireNonNull(storageMode, "storageMode");
            directories = List.copyOf(directories);
        }

        public StoredService(String storageKey, String storageMode) {
            this(storageKey, storageMode, List.of());
        }

        /** Whether this store writes to disk. */
        public boolean persistent() {
            return !StorageSettings.MEMORY.equals(storageMode);
        }
    }

    /** The enabled stores. */
    List<StoredService> storedServices();
}
