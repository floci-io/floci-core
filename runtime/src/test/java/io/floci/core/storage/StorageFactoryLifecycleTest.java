package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lifecycle contract of {@link StorageFactory}: {@code create()} owns the initial load of each
 * backend, {@code loadAll()} never reloads a live backend, and {@code shutdownAll()} performs the
 * final flush and then leaves no open WAL writer behind.
 */
class StorageFactoryLifecycleTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    private static final String ACCOUNT = "000000000000";

    @TempDir
    Path tempDir;

    @Test
    void loadAllDoesNotReplayABackendThatCreateAlreadyLoaded() {
        StorageFactory factory = newFactory("hybrid");
        ScopedStorageBackend<String> backend = accountStore(factory);
        backend.put("seed", "v1");
        factory.flushAll();
        backend.put("unflushed", "v2");

        // Boot calls loadAll() once; a second call must be just as harmless. A reload of the
        // hybrid store would clear it and drop the write that has not been flushed yet.
        factory.loadAll();
        factory.loadAll();

        assertEquals(Optional.of("v1"), backend.get("seed"));
        assertEquals(Optional.of("v2"), backend.get("unflushed"));
        factory.shutdownAll();
    }

    @Test
    void createLoadsPersistedStateForBackendsRegisteredAfterLoadAll() {
        StorageFactory first = newFactory("wal");
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();

        // Lazily instantiated services register their backend after the lifecycle's loadAll().
        StorageFactory second = newFactory("wal");
        second.loadAll();
        ScopedStorageBackend<String> late = accountStore(second);
        assertEquals(Optional.of("v1"), late.get("persisted"));
        late.put("written-late", "v2");
        second.shutdownAll();

        StorageFactory third = newFactory("wal");
        ScopedStorageBackend<String> reloaded = accountStore(third);
        assertEquals(Optional.of("v1"), reloaded.get("persisted"));
        assertEquals(Optional.of("v2"), reloaded.get("written-late"));
        third.shutdownAll();
    }

    @Test
    void shutdownFlushesAndLeavesNoOpenWalWriter() throws IOException {
        StorageFactory factory = newFactory("wal");
        ScopedStorageBackend<String> backend = accountStore(factory);
        backend.put("before", "v1");
        factory.loadAll();
        factory.flushAll();
        factory.loadAll();

        factory.shutdownAll();

        assertTrue(Files.readString(tempDir.resolve("svc-snapshot.json")).contains("before"),
                "final shutdown must flush the store into the snapshot");
        long walSizeAfterShutdown = walSize();
        assertThrows(StorageException.class, () -> backend.put("after", "v2"));
        assertEquals(Optional.empty(), backend.get("after"), "a rejected write must not change memory");
        assertEquals(walSizeAfterShutdown, walSize(), "no WAL writer may be open after shutdown");
    }

    @Test
    void shutdownIsSafeAfterACompletedFlushAndCanBeRepeated() throws IOException {
        StorageFactory factory = newFactory("wal");
        ScopedStorageBackend<String> backend = accountStore(factory);
        backend.put("before", "v1");
        factory.flushAll();

        factory.shutdownAll();
        assertDoesNotThrow(factory::shutdownAll);

        long walSizeAfterShutdown = walSize();
        assertThrows(StorageException.class, () -> backend.put("after", "v2"));
        assertEquals(Optional.empty(), backend.get("after"), "a rejected write must not change memory");
        assertEquals(walSizeAfterShutdown, walSize(), "no WAL writer may be open after shutdown");

        StorageFactory reloaded = newFactory("wal");
        ScopedStorageBackend<String> again = accountStore(reloaded);
        assertEquals(Optional.of("v1"), again.get("before"));
        assertEquals(Optional.empty(), again.get("after"));
        reloaded.shutdownAll();
    }

    /** A hybrid store on a long flush interval is on disk once checkpointAll returns, before any stop. */
    @Test
    void checkpointAllPutsEveryStoreOnDisk() {
        StorageFactory factory = new StorageFactory(TestStorageSettings.of("hybrid", tempDir)
                .withHybridFlushInterval(Duration.ofHours(1)));
        try {
            factory.create("gcs", "gcs-buckets.json", TYPE).put("bucket", "a");
            factory.create("pubsub", "pubsub-topics.json", TYPE).put("topic", "t");
            assertFalse(Files.exists(tempDir.resolve("gcs-buckets.json")));

            factory.checkpointAll();

            assertEquals(Map.of("bucket", "a"), readFile(tempDir.resolve("gcs-buckets.json")));
            assertEquals(Map.of("topic", "t"), readFile(tempDir.resolve("pubsub-topics.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    /** Every store is checkpointed even when one fails, and the failure is thrown. */
    @Test
    void checkpointAllTriesEveryStoreAndThrowsTheFailure() throws IOException {
        StorageFactory factory = new StorageFactory(TestStorageSettings.of("hybrid", tempDir)
                .withHybridFlushInterval(Duration.ofHours(1)));
        try {
            factory.create("gcs", "gcs-buckets.json", TYPE).put("bucket", "a");
            factory.create("pubsub", "pubsub-topics.json", TYPE).put("topic", "t");
            Files.createDirectories(tempDir.resolve("gcs-buckets.json.tmp").resolve("child"));

            assertThrows(StorageException.class, factory::checkpointAll);

            assertEquals(Map.of("topic", "t"), readFile(tempDir.resolve("pubsub-topics.json")));
        } finally {
            Files.delete(tempDir.resolve("gcs-buckets.json.tmp").resolve("child"));
            Files.delete(tempDir.resolve("gcs-buckets.json.tmp"));
            factory.shutdownAll();
        }
    }

    @Test
    void clearAllEmptiesEveryStoreAndItsFile() {
        StorageFactory factory = newFactory("persistent");
        try {
            ScopedStorageBackend<String> scoped = accountStore(factory);
            StorageBackend<String, String> global = factory.create("other", "other.json", TYPE);
            scoped.put("a", "1");
            global.put("b", "2");

            factory.clearAll();

            assertTrue(scoped.keys().isEmpty());
            assertTrue(global.keys().isEmpty());
            assertEquals(Map.of(), readFile(tempDir.resolve("svc.json")));
            assertEquals(Map.of(), readFile(tempDir.resolve("other.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    /** A hook runs at once over the loaded data and again after every loadAll, in registration order. */
    @Test
    void afterLoadHooksRunNowAndAfterEveryLoadAll() {
        StorageFactory factory = newFactory("memory");
        List<String> runs = new ArrayList<>();
        factory.afterLoad(() -> runs.add("first"));
        factory.afterLoad(() -> runs.add("second"));
        assertEquals(List.of("first", "second"), runs);

        factory.loadAll();
        factory.loadAll();

        assertEquals(List.of("first", "second", "first", "second", "first", "second"), runs);
    }

    /** A reset does not stop part way: every store is cleared even when one fails, and the failure is thrown. */
    @Test
    void clearAllClearsEveryStoreWhenOneFails() {
        StorageFactory factory = newFactory("persistent");
        try {
            IllegalStateException failure = new IllegalStateException("synthetic clear failure");
            factory.register(tempDir.resolve("own"), () -> new InMemoryStorage<String, String>() {
                @Override
                public void clear() {
                    throw failure;
                }
            }, backend -> { });
            StorageBackend<String, String> other = factory.create("other", "other.json", TYPE);
            other.put("b", "2");

            assertSame(failure, assertThrows(IllegalStateException.class, factory::clearAll));

            assertTrue(other.keys().isEmpty());
            assertEquals(Map.of(), readFile(tempDir.resolve("other.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    /** A backend the emulator builds itself is loaded once and flushed and shut down with the others. */
    @Test
    void aRegisteredBackendJoinsTheLifecycle() {
        StorageFactory factory = newFactory("memory");
        RecordingBackend own = new RecordingBackend();
        List<String> shutdowns = new ArrayList<>();
        assertEquals(own, factory.register(tempDir.resolve("own"), () -> own, backend -> shutdowns.add("own")));
        assertEquals(own, factory.register(tempDir.resolve("own"), RecordingBackend::new, backend -> { }));
        factory.loadAll();
        factory.flushAll();
        factory.checkpointAll();

        factory.shutdownAll();

        assertEquals(List.of("load", "flush", "checkpoint", "flush"), own.calls);
        assertEquals(List.of("own"), shutdowns);
    }

    private long walSize() throws IOException {
        Path wal = tempDir.resolve("svc.wal");
        return Files.exists(wal) ? Files.size(wal) : 0L;
    }

    private static ScopedStorageBackend<String> accountStore(StorageFactory factory) {
        return factory.createScoped("svc", "svc.json", TYPE, AwsAccountKeys.INSTANCE, ScopeSupplier.fixed(ACCOUNT),
                ACCOUNT);
    }

    private StorageFactory newFactory(String mode) {
        return new StorageFactory(TestStorageSettings.of(mode, tempDir)
                .withEmulator("floci", WalDialect.AWS_CBOR)
                .withHybridFlushInterval(Duration.ofMillis(60_000)));
    }

    private static Map<String, String> readFile(Path file) {
        PersistentStorage<String, String> reader = new PersistentStorage<>(file, TYPE);
        reader.load();
        Map<String, String> contents = new HashMap<>();
        for (String key : reader.keys()) {
            contents.put(key, reader.get(key).orElseThrow());
        }
        return contents;
    }

    /** A backend of the emulator's own that records the lifecycle calls it gets. */
    private static final class RecordingBackend extends InMemoryStorage<String, String> {
        private final List<String> calls = new ArrayList<>();

        @Override
        public void load() {
            calls.add("load");
        }

        @Override
        public void flush() {
            calls.add("flush");
        }

        @Override
        public void checkpoint() {
            calls.add("checkpoint");
        }
    }
}
