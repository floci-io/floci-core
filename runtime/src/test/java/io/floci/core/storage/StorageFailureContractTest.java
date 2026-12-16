package io.floci.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The failure table in the {@link StorageBackend} Javadoc, run against every file backend, bare and behind the scoping
 * decorator: each operation is called while the file behind the store cannot be written.
 */
class StorageFailureContractTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private static final String ACCOUNT = "111111111111";

    enum Mode { PERSISTENT, WAL, HYBRID }

    @TempDir
    Path directory;

    private Fixture fixture;

    static Stream<Arguments> backends() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
    }

    @AfterEach
    void stop() throws IOException {
        if (fixture != null) {
            fixture.unblock();
            fixture.shutdown();
        }
    }

    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aPutThatCannotBeWrittenFailsLoudlyExceptInHybridMode(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("key", "old");
        fixture.block();

        if (mode == Mode.HYBRID) {
            assertDoesNotThrow(() -> store.put("key", "new"));
            assertEquals("new", store.get("key").orElseThrow());
        } else {
            assertThrows(StorageException.class, () -> store.put("key", "new"));
            assertThrows(StorageException.class, () -> store.putAll(Map.of("key", "new", "added", "value")));
            assertEquals("old", store.get("key").orElseThrow());
            assertTrue(store.get("added").isEmpty());
        }
    }

    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aBatchThatCannotBeWrittenFailsLoudlyExceptInHybridMode(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("key", "old");
        fixture.block();

        StorageBatch<String, String> batch = StorageBatch.of(Map.of("added", "value"), Set.of("key"));
        if (mode == Mode.HYBRID) {
            assertDoesNotThrow(() -> store.apply(batch));
            assertTrue(store.get("key").isEmpty());
        } else {
            assertThrows(StorageException.class, () -> store.apply(batch));
            assertEquals("old", store.get("key").orElseThrow());
            assertTrue(store.get("added").isEmpty());
        }
    }

    /** A revoked credential must stay revoked, in memory and after the next write that succeeds. */
    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aDeleteThatCannotBeWrittenIsKeptAndSavedByTheNextWrite(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("revoked", "credential");
        store.put("other", "value");
        store.flush();
        fixture.block();

        assertDoesNotThrow(() -> store.delete("revoked"));
        assertTrue(store.get("revoked").isEmpty());

        fixture.unblock();
        store.put("next", "value");
        store.checkpoint();
        Map<String, String> reloaded = fixture.reload();
        assertFalse(reloaded.keySet().stream().anyMatch(key -> key.endsWith("revoked")), reloaded.toString());
        assertTrue(reloaded.keySet().stream().anyMatch(key -> key.endsWith("next")), reloaded.toString());
    }

    /** A revocation that must not answer success for a removal a restart would undo. */
    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aDurableDeleteThatCannotBeSavedThrowsAndStaysRemoved(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("revoked", "credential");
        store.put("other", "value");
        store.flush();
        fixture.block();

        assertThrows(StorageException.class, () -> store.deleteDurably("revoked"));
        assertTrue(store.get("revoked").isEmpty());

        fixture.unblock();
        store.put("next", "value");
        store.checkpoint();
        Map<String, String> reloaded = fixture.reload();
        assertFalse(reloaded.keySet().stream().anyMatch(key -> key.endsWith("revoked")), reloaded.toString());
    }

    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aDurableDeleteIsOnDiskWhenItReturns(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("revoked", "credential");
        store.put("other", "value");
        store.checkpoint();
        byte[] snapshot = mode == Mode.WAL ? Files.readAllBytes(directory.resolve("snapshot.json")) : null;

        store.deleteDurably("revoked");

        assertTrue(store.get("revoked").isEmpty());
        Map<String, String> reloaded = fixture.reload();
        assertFalse(reloaded.keySet().stream().anyMatch(key -> key.endsWith("revoked")), reloaded.toString());
        assertTrue(reloaded.keySet().stream().anyMatch(key -> key.endsWith("other")), reloaded.toString());
        if (mode == Mode.WAL) {
            // The DELETE record carries the removal, so the store is not compacted for it.
            assertArrayEquals(snapshot, Files.readAllBytes(directory.resolve("snapshot.json")));
        }
    }

    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aClearThatCannotBeWrittenIsKept(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("key", "value");
        fixture.block();

        assertDoesNotThrow(store::clear);
        assertTrue(store.keys().isEmpty());
    }

    @ParameterizedTest(name = "{0}, scoped {1}")
    @MethodSource("backends")
    void aFlushThatCannotBeWrittenIsLoggedAndACheckpointThrows(Mode mode, boolean scoped) throws IOException {
        StorageBackend<String, String> store = open(mode, scoped);
        store.put("key", "value");
        fixture.block();

        assertDoesNotThrow(store::flush);
        assertThrows(StorageException.class, store::checkpoint);
        assertEquals("value", store.get("key").orElseThrow());
    }

    private StorageBackend<String, String> open(Mode mode, boolean scoped) {
        StorageBackend<String, String> raw = fixture(mode);
        if (!scoped) {
            return raw;
        }
        return new ScopedStorageBackend<>(raw, AwsAccountKeys.INSTANCE, ScopeSupplier.fixed(ACCOUNT), ACCOUNT);
    }

    private StorageBackend<String, String> fixture(Mode mode) {
        fixture = switch (mode) {
            case PERSISTENT -> new FileFixture(new PersistentStorage<>(directory.resolve("store.json"), STRINGS),
                    directory.resolve("store.json"));
            case HYBRID -> new FileFixture(new HybridStorage<>(directory.resolve("store.json"), STRINGS, Long.MAX_VALUE),
                    directory.resolve("store.json"));
            case WAL -> new WalFixture(new WalStorage<>(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                    STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR), directory);
        };
        fixture.backend().load();
        return fixture.backend();
    }

    private interface Fixture {
        StorageBackend<String, String> backend();

        /** Makes every write of the store's files fail until {@link #unblock()}. */
        void block() throws IOException;

        void unblock() throws IOException;

        /** What a fresh store reads from the files. */
        Map<String, String> reload();

        void shutdown();
    }

    /** Persistent and hybrid: a directory where the temporary file of the atomic write goes. */
    private record FileFixture(StorageBackend<String, String> backend, Path file) implements Fixture {

        private Path blocker() {
            return file.resolveSibling(file.getFileName() + ".tmp");
        }

        @Override
        public void block() throws IOException {
            Files.createDirectories(blocker().resolve("child"));
        }

        @Override
        public void unblock() throws IOException {
            Files.deleteIfExists(blocker().resolve("child"));
            Files.deleteIfExists(blocker());
        }

        @Override
        public Map<String, String> reload() {
            PersistentStorage<String, String> fresh = new PersistentStorage<>(file, STRINGS);
            fresh.load();
            return Map.copyOf(fresh.keys().stream()
                    .collect(Collectors.toMap(key -> key, key -> fresh.get(key).orElseThrow())));
        }

        @Override
        public void shutdown() {
            if (backend instanceof HybridStorage<String, String> hybrid) {
                hybrid.shutdown();
            }
        }
    }

    /** WAL: the log replaced by a directory, so an append fails, and a directory where the snapshot's temporary file goes. */
    private static final class WalFixture implements Fixture {
        private final WalStorage<String, String> backend;
        private final Path log;
        private final Path snapshot;
        private final Path savedLog;
        private boolean blocked;

        WalFixture(WalStorage<String, String> backend, Path directory) {
            this.backend = backend;
            this.log = directory.resolve("data.wal");
            this.snapshot = directory.resolve("snapshot.json");
            this.savedLog = directory.resolve("saved.wal");
        }

        @Override
        public StorageBackend<String, String> backend() {
            return backend;
        }

        @Override
        public void block() throws IOException {
            Files.move(log, savedLog);
            Files.createDirectory(log);
            Files.createDirectories(snapshot.resolveSibling("snapshot.json.tmp").resolve("child"));
            blocked = true;
        }

        @Override
        public void unblock() throws IOException {
            if (!blocked) {
                return;
            }
            Files.delete(log);
            Files.move(savedLog, log);
            Files.deleteIfExists(snapshot.resolveSibling("snapshot.json.tmp").resolve("child"));
            Files.deleteIfExists(snapshot.resolveSibling("snapshot.json.tmp"));
            blocked = false;
        }

        @Override
        public Map<String, String> reload() {
            return WalStorage.readContents(snapshot, log, STRINGS, WalDialect.AWS_CBOR);
        }

        @Override
        public void shutdown() {
            backend.shutdown();
        }
    }
}
