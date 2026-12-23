package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReleasedStorageTest {
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid"})
    void oldHandleCannotEraseReopenedStoresWrites(String mode) throws Exception {
        StorageFactory factory = factory(mode);
        StorageBackend<String, String> old = factory.create("svc", "data.json", TYPE);
        old.put("seed", "seed");
        old.flush();
        factory.releaseDataDirectory();
        StorageBackend<String, String> fresh = factory.create("svc", "data.json", TYPE);
        try {
            fresh.put("new", "must-survive");
            fresh.flush();
            byte[] before = Files.readAllBytes(directory.resolve("data.json"));
            assertThrows(StorageException.class, () -> old.put("stale", "writer"));
            assertThrows(StorageException.class, () -> old.putAll(Map.of("stale", "writer")));
            assertThrows(StorageException.class, () -> old.apply(StorageBatch.of(Map.of("stale", "writer"), List.of())));
            assertThrows(StorageException.class, old::checkpoint);
            assertThrows(StorageException.class, old::load);
            old.delete("seed");
            assertThrows(StorageException.class, () -> old.deleteDurably("new"));
            old.clear();
            old.flush();
            if (old instanceof HybridStorage<?, ?> hybrid) {
                hybrid.shutdown();
            }
            assertArrayEquals(before, Files.readAllBytes(directory.resolve("data.json")));
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = factory(mode);
        try {
            assertEquals("must-survive", restarted.create("svc", "data.json", TYPE).get("new").orElseThrow());
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void legacyRegisteredCleanupKeepsTheLockUntilGracefulShutdown() {
        StorageFactory owner = factory("memory");
        AtomicInteger callbacks = new AtomicInteger();
        owner.register(directory.resolve("legacy"), InMemoryStorage<String, String>::new,
                backend -> callbacks.incrementAndGet());
        owner.releaseDataDirectory();
        assertFalse(owner.workersStopped());
        StorageFactory other = factory("persistent");
        assertThrows(IllegalStateException.class, () -> other.create("svc", "data.json", TYPE));
        owner.shutdownAll();
        owner.shutdownAll();
        assertEquals(1, callbacks.get());
        try {
            other.create("svc", "data.json", TYPE);
        } finally {
            other.shutdownAll();
        }
    }

    @Test
    void failedLegacyLoadRetainsCleanupAndLock() {
        StorageFactory owner = factory("memory");
        AtomicBoolean closed = new AtomicBoolean();
        InMemoryStorage<String, String> broken = new InMemoryStorage<>() {
            @Override
            public void load() {
                throw new IllegalStateException("injected load failure");
            }
        };
        assertThrows(IllegalStateException.class, () -> owner.register(directory.resolve("broken"), () -> broken,
                backend -> closed.set(true)));
        owner.releaseDataDirectory();
        assertFalse(owner.workersStopped());
        assertFalse(closed.get());
        owner.shutdownAll();
        assertTrue(closed.get());
        assertTrue(owner.workersStopped());
    }

    @Test
    void failedLegacyShutdownRetainsCleanupForRetry() {
        StorageFactory owner = factory("memory");
        AtomicInteger calls = new AtomicInteger();
        owner.register(directory.resolve("legacy"), InMemoryStorage<String, String>::new, backend -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("injected close failure");
            }
        });
        assertThrows(IllegalStateException.class, owner::shutdownAll);
        assertFalse(owner.workersStopped());
        owner.shutdownAll();
        owner.shutdownAll();
        assertEquals(2, calls.get());
        assertTrue(owner.workersStopped());
    }

    @Test
    void failedFileCloseRetainsCleanupEvenWhenWorkersReportStopped() {
        class PendingClose extends InMemoryStorage<String, String> implements StorageWorkers {
            private boolean closed;

            @Override
            public void load() {
                throw new IllegalStateException("injected load failure");
            }

            @Override
            public boolean stopWorkers() {
                if (!closed) {
                    throw new IllegalStateException("injected file close failure");
                }
                return true;
            }

            @Override
            public boolean workersStopped() {
                return true;
            }
        }
        PendingClose backend = new PendingClose();
        StorageFactory owner = factory("memory");
        assertThrows(IllegalStateException.class, () -> owner.register(directory.resolve("pending-close"),
                () -> backend, own -> own.closed = true));
        owner.shutdownAll();
        assertTrue(backend.closed, "terminated workers do not prove that failed file cleanup succeeded");
    }

    private StorageFactory factory(String mode) {
        return new StorageFactory(TestStorageSettings.of(mode, directory)
                .withHybridFlushInterval(Duration.ofHours(1)));
    }
}
