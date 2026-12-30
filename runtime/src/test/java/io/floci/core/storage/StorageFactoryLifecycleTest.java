package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void resetKeepsTheTlsDirectoryWithoutBeingAsked(String mode) throws IOException {
        StorageFactory first = newFactory(mode);
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();
        Path tls = Files.createDirectories(tempDir.resolve("tls"));
        Files.writeString(tls.resolve("floci-server.metadata.json"), "keep-metadata");
        Files.writeString(tls.resolve("floci-server.json"), "keep-json");

        StorageFactory second = newFactory(mode);
        try {
            second.clearAll(Set.of());
        } finally {
            second.shutdownAll();
        }

        assertEquals("keep-metadata", Files.readString(tls.resolve("floci-server.metadata.json")));
        assertEquals("keep-json", Files.readString(tls.resolve("floci-server.json")));
        StorageFactory third = newFactory(mode);
        try {
            assertEquals(Optional.empty(), accountStore(third).get("persisted"));
        } finally {
            third.shutdownAll();
        }
    }

    @Test
    void aTlsLinkToTheDataDirectoryDoesNotShieldItFromTheReset() throws IOException {
        StorageFactory first = newFactory("persistent");
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();
        Files.createSymbolicLink(tempDir.resolve("tls"), tempDir);

        StorageFactory second = newFactory("persistent");
        try {
            second.clearAll(Set.of());
        } finally {
            second.shutdownAll();
        }

        assertTrue(Files.isSymbolicLink(tempDir.resolve("tls")));
        StorageFactory third = newFactory("persistent");
        try {
            assertEquals(Optional.empty(), accountStore(third).get("persisted"));
        } finally {
            third.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void resetBeforeFirstUseDoesNotRestorePersistedState(String mode) throws IOException {
        StorageFactory first = newFactory(mode);
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();
        Path tls = Files.createDirectories(tempDir.resolve("tls"));
        Files.writeString(tls.resolve("floci-root-ca.key"), "keep-key");
        Files.writeString(tls.resolve("floci-server.metadata.json"), "keep-metadata");

        StorageFactory second = newFactory(mode);
        try {
            second.clearAll(Set.of(tls));
        } finally {
            second.shutdownAll();
        }

        StorageFactory third = newFactory(mode);
        try {
            ScopedStorageBackend<String> store = accountStore(third);
            assertEquals(Optional.empty(), store.get("persisted"));
            store.put("after-reset", "v2");
            assertEquals("keep-key", Files.readString(tls.resolve("floci-root-ca.key")));
            assertEquals("keep-metadata", Files.readString(tls.resolve("floci-server.metadata.json")));
        } finally {
            third.shutdownAll();
        }
        StorageFactory fourth = newFactory(mode);
        try {
            assertEquals(Optional.of("v2"), accountStore(fourth).get("after-reset"));
        } finally {
            fourth.shutdownAll();
        }
    }

    @Test
    void resetClearsUnopenedNestedStoresWithoutFollowingLinks() throws IOException {
        Path nested = Files.createDirectories(tempDir.resolve("partitioned/key"));
        Files.writeString(nested.resolve("shard.json"), "{\"stale\":\"value\"}");
        Files.writeString(nested.resolve("journal.wal"), "stale journal");
        Files.writeString(nested.resolve("shard.json.tmp"), "stale write");
        Files.writeString(nested.resolve("shard.json.migrated"), "stale migration");
        Path outside = Files.createTempFile(tempDir.getParent(), "floci-reset-outside-", ".json");
        Path link = tempDir.resolve("linked.json");
        try {
            Files.writeString(outside, "{\"stale\":\"value\"}");
            Files.createSymbolicLink(link, outside);
            StorageFactory factory = newFactory("memory");
            try {
                factory.clearAll(Set.of());
                assertFalse(Files.exists(nested.resolve("shard.json")));
                assertFalse(Files.exists(nested.resolve("journal.wal")));
                assertFalse(Files.exists(nested.resolve("shard.json.tmp")));
                assertFalse(Files.exists(nested.resolve("shard.json.migrated")));
                assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
                assertEquals("{\"stale\":\"value\"}", Files.readString(outside));
                PersistentStorage<String, String> reloaded = new PersistentStorage<>(link, TYPE);
                reloaded.load();
                assertEquals(Optional.empty(), reloaded.get("stale"));
            } finally {
                factory.shutdownAll();
            }
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void resetUsesTheRealRootWhenTheConfiguredDirectoryIsASymlink() throws IOException {
        Path actual = Files.createDirectories(tempDir.resolve("actual"));
        Path alias = tempDir.resolve("alias");
        Files.createSymbolicLink(alias, actual);
        Path unopened = actual.resolve("unopened.json");
        Files.writeString(unopened, "{\"stale\":\"value\"}");

        StorageFactory factory = newFactory("memory", alias);
        try {
            factory.clearAll(Set.of());
            assertFalse(Files.exists(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetPreservesPathsResolvedThroughSymlinkedParents() throws IOException {
        Path tls = Files.createDirectories(tempDir.resolve("tls"));
        Path certificate = tls.resolve("certificate.json");
        Files.writeString(certificate, "{\"keep\":\"value\"}");
        Path alias = tempDir.resolve("tls-alias");
        Files.createSymbolicLink(alias, tls);

        StorageFactory factory = newFactory("memory");
        try {
            factory.clearAll(Set.of(alias));
            assertEquals("{\"keep\":\"value\"}", Files.readString(certificate));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetResolvesDotDotAfterASymlinkBeforeWalking() throws IOException {
        Path target = Files.createDirectories(tempDir.resolve("target-parent/child"));
        Path alias = tempDir.resolve("alias");
        Files.createSymbolicLink(alias, target);
        Path configured = alias.resolve("..").resolve("sweep");
        Path actualRoot = target.getParent().resolve("sweep");
        Path lexicalRoot = tempDir.resolve("sweep");
        Files.createDirectories(actualRoot);
        Files.createDirectories(lexicalRoot);
        Path actualStore = actualRoot.resolve("actual.json");
        Path lexicalStore = lexicalRoot.resolve("lexical.json");
        Files.writeString(actualStore, "{\"stale\":\"value\"}");
        Files.writeString(lexicalStore, "{\"keep\":\"value\"}");

        StorageFactory factory = newFactory("memory", configured);
        try {
            factory.clearAll(Set.of());
            assertFalse(Files.exists(actualStore));
            assertTrue(Files.exists(lexicalStore));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetProtectsLiveWalFilesOpenedThroughASymlinkedRoot() throws IOException {
        Path actual = Files.createDirectories(tempDir.resolve("actual"));
        Path alias = tempDir.resolve("alias");
        Files.createSymbolicLink(alias, actual);
        StorageFactory factory = newFactory("wal", alias);
        try {
            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("before-reset", "v1");

            factory.clearAll(Set.of());

            assertEquals(Optional.empty(), store.get("before-reset"));
            store.put("after-reset", "v2");
        } finally {
            factory.shutdownAll();
        }

        StorageFactory reloaded = newFactory("wal", actual);
        try {
            assertEquals(Optional.of("v2"), accountStore(reloaded).get("after-reset"));
        } finally {
            reloaded.shutdownAll();
        }
    }

    @Test
    void resetKeepsADirectoryLinkThatALiveWalPathPassesThrough() throws IOException {
        Path actual = Files.createDirectories(tempDir.resolve("actual"));
        Files.createSymbolicLink(tempDir.resolve("alias.wal"), actual);
        StorageFactory factory = newFactory("wal");
        try {
            ScopedStorageBackend<String> store = factory.createScoped("svc", "alias.wal/svc.json", TYPE,
                    AwsAccountKeys.INSTANCE, ScopeSupplier.fixed(ACCOUNT), ACCOUNT);
            store.put("before-reset", "v1");

            factory.clearAll(Set.of());

            assertTrue(Files.isSymbolicLink(tempDir.resolve("alias.wal")));
            store.put("after-reset", "v2");
        } finally {
            factory.shutdownAll();
        }

        StorageFactory reloaded = newFactory("wal");
        try {
            ScopedStorageBackend<String> store = reloaded.createScoped("svc", "alias.wal/svc.json", TYPE,
                    AwsAccountKeys.INSTANCE, ScopeSupplier.fixed(ACCOUNT), ACCOUNT);
            assertEquals(Optional.empty(), store.get("before-reset"));
            assertEquals(Optional.of("v2"), store.get("after-reset"));
        } finally {
            reloaded.shutdownAll();
        }
    }

    @Test
    void resetChangesNothingWhenAKeptPathCannotBeResolved() throws IOException {
        Path loop = tempDir.resolve("loop-a");
        Files.createSymbolicLink(loop, tempDir.resolve("loop-b"));
        Files.createSymbolicLink(tempDir.resolve("loop-b"), loop);
        Path unopened = tempDir.resolve("unopened.json");
        Files.writeString(unopened, "{\"stale\":\"value\"}");
        StorageFactory factory = newFactory("persistent");
        try {
            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("live", "v1");

            assertThrows(StorageException.class, () -> factory.clearAll(Set.of(loop)));

            assertEquals(Optional.of("v1"), store.get("live"));
            assertTrue(Files.exists(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetKeepsRegisteredWalDirectoryUnderBackendControl() throws IOException {
        Path directory = Files.createDirectories(tempDir.resolve("registered-wal"));
        Path snapshot = directory.resolve("store-snapshot.json");
        Path wal = directory.resolve("store.wal");
        Path sidecar = directory.resolve("backend-sidecar.json");
        Files.writeString(sidecar, "{\"keep\":\"value\"}");
        StorageFactory factory = newFactory("memory");
        try {
            WalStorage<String, String> store = factory.register(directory,
                    () -> new WalStorage<>(snapshot, wal, TYPE, 60_000L, WalDialect.PUT_DELETE), backend -> { });
            store.put("before-reset", "v1");

            factory.clearAll(Set.of());

            assertEquals("{\"keep\":\"value\"}", Files.readString(sidecar));
            store.put("after-reset", "v2");
        } finally {
            factory.shutdownAll();
        }
        WalStorage<String, String> reloaded = new WalStorage<>(snapshot, wal, TYPE, 60_000L,
                WalDialect.PUT_DELETE);
        try {
            reloaded.load();
            assertEquals(Optional.of("v2"), reloaded.get("after-reset"));
        } finally {
            reloaded.shutdown();
        }
    }

    @Test
    void memoryResetDoesNotCreateAMissingDataDirectory() {
        Path missing = tempDir.resolve("missing-data");
        StorageFactory factory = newFactory("memory", missing);
        try {
            StorageBackend<String, String> store = factory.create("svc", "svc.json", TYPE);
            store.put("before-reset", "v1");

            factory.clearAll(Set.of());

            assertTrue(store.keys().isEmpty());
            assertFalse(Files.exists(missing));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid"})
    void resetDeletesStaleWalFilesWhenALiveStoreUsesAnotherMode(String mode) {
        StorageFactory first = newFactory("wal");
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();

        StorageFactory second = newFactory(mode);
        try {
            accountStore(second);
            second.clearAll(Set.of());
            assertFalse(Files.exists(tempDir.resolve("svc-snapshot.json")));
            assertFalse(Files.exists(tempDir.resolve("svc.wal")));
        } finally {
            second.shutdownAll();
        }
        StorageFactory third = newFactory("wal");
        try {
            assertEquals(Optional.empty(), accountStore(third).get("persisted"));
        } finally {
            third.shutdownAll();
        }
    }

    @Test
    void resetDeletesStaleJsonWhenALiveStoreUsesMemory() {
        StorageFactory first = newFactory("persistent");
        accountStore(first).put("persisted", "v1");
        first.shutdownAll();
        StorageFactory second = newFactory("memory");
        try {
            accountStore(second);
            second.clearAll(Set.of());
            assertFalse(Files.exists(tempDir.resolve("svc.json")));
        } finally {
            second.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void resetKeepsLiveStoresWritable(String mode) {
        StorageFactory factory = newFactory(mode);
        try {
            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("before-reset", "v1");
            factory.clearAll(Set.of());
            assertEquals(Optional.empty(), store.get("before-reset"));
            store.put("after-reset", "v2");
        } finally {
            factory.shutdownAll();
        }
        StorageFactory reloaded = newFactory(mode);
        try {
            assertEquals(Optional.of("v2"), accountStore(reloaded).get("after-reset"));
        } finally {
            reloaded.shutdownAll();
        }
    }

    @Test
    void resetCannotDeleteFilesOwnedByAnotherFactory() {
        StorageFactory owner = newFactory("persistent");
        StorageFactory resetter = newFactory("memory");
        try {
            accountStore(owner).put("persisted", "v1");
            assertThrows(IllegalStateException.class, () -> resetter.clearAll(Set.of()));
            assertFalse(readFile(tempDir.resolve("svc.json")).isEmpty());
        } finally {
            resetter.shutdownAll();
            owner.shutdownAll();
        }
    }

    @Test
    void resetPreflightDoesNotCreateMissingDataDirectory() {
        Path missing = tempDir.resolve("missing");
        StorageFactory factory = new StorageFactory(TestStorageSettings.of("persistent", missing));

        assertDoesNotThrow(factory::checkResetAllowed);

        assertFalse(Files.exists(missing));
    }

    @Test
    void resetRechecksForLockFilesAfterReadOnlyPreflight() throws IOException {
        Path unopened = tempDir.resolve("unopened.json");
        String contents = "{\"stale\":\"value\"}";
        Files.writeString(unopened, contents);
        StorageFactory factory = newFactory("persistent");
        try {
            assertDoesNotThrow(factory::checkResetAllowed);
            assertFalse(Files.exists(tempDir.resolve(".floci.lock")));
            assertEquals(contents, Files.readString(unopened));

            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("live", "v1");
            assertDoesNotThrow(factory::checkResetAllowed);
            assertEquals(Optional.of("v1"), store.get("live"));

            Files.createFile(tempDir.resolve(".floci-gcp.lock"));
            assertThrows(StorageException.class, () -> factory.clearAll(Set.of()));
            assertEquals(Optional.of("v1"), store.get("live"));
            assertEquals(contents, Files.readString(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resetRefusesWhileAnotherEmulatorHoldsTheDirectory(boolean symlink) throws IOException {
        Path unopened = tempDir.resolve("unopened.json");
        Files.writeString(unopened, "{\"stale\":\"value\"}");
        Path lockFile = tempDir.resolve(".floci-gcp.lock");
        if (symlink) {
            Files.createSymbolicLink(lockFile, Files.createFile(tempDir.resolve("lock-target")));
        }
        StorageFactory factory = newFactory("persistent");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("live", "v1");

            StorageException preflight = assertThrows(StorageException.class, factory::checkResetAllowed);
            StorageException refused = assertThrows(StorageException.class, () -> factory.clearAll(Set.of()));

            assertEquals(refused.getMessage(), preflight.getMessage());
            assertTrue(refused.getMessage().contains(".floci-gcp.lock"));
            assertEquals(Optional.of("v1"), store.get("live"));
            assertTrue(Files.exists(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".floci.lock", ".floci-az.lock"})
    void resetRefusesWhenAStoppedEmulatorLeftItsLockFile(String lockFile) throws IOException {
        Path unopened = tempDir.resolve("other-emulator.json");
        Files.writeString(unopened, "{\"stale\":\"value\"}");
        Files.writeString(tempDir.resolve(lockFile), "12345\n");
        StorageFactory factory = new StorageFactory(TestStorageSettings.of("persistent", tempDir));
        try {
            StorageException preflight = assertThrows(StorageException.class, factory::checkResetAllowed);
            assertFalse(Files.exists(tempDir.resolve(".floci-gcp.lock")));
            ScopedStorageBackend<String> store = accountStore(factory);
            store.put("live", "v1");

            StorageException refused = assertThrows(StorageException.class, () -> factory.clearAll(Set.of()));

            assertEquals(refused.getMessage(), preflight.getMessage());
            assertTrue(refused.getMessage().contains(lockFile));
            assertTrue(refused.getMessage().contains("FLOCI_GCP_STORAGE_PERSISTENT_PATH"));
            assertEquals(Optional.of("v1"), store.get("live"));
            assertTrue(Files.exists(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetIgnoresUnrelatedLockEntries() throws IOException {
        Path unopened = tempDir.resolve("unopened.json");
        Files.writeString(unopened, "{\"stale\":\"value\"}");
        Files.writeString(tempDir.resolve(".other.lock"), "");
        Path lockNamedDirectory = Files.createDirectory(tempDir.resolve(".floci-az.lock"));
        Files.createSymbolicLink(tempDir.resolve(".floci-oci.lock"), lockNamedDirectory);
        Files.createDirectories(tempDir.resolve("nested"));
        Files.writeString(tempDir.resolve("nested").resolve(".floci-gcp.lock"), "");
        StorageFactory factory = newFactory("persistent");
        try {
            factory.clearAll(Set.of());

            assertFalse(Files.exists(unopened));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void resetLeavesRegisteredDirectoriesUnderTheirBackendsControl() throws IOException {
        Path directory = Files.createDirectories(tempDir.resolve("registered"));
        Path file = directory.resolve("shard.json");
        StorageFactory factory = newFactory("persistent");
        try {
            PersistentStorage<String, String> store = factory.register(directory,
                    () -> new PersistentStorage<>(file, TYPE), backend -> { });
            store.put("before-reset", "v1");

            factory.clearAll(Set.of());

            assertEquals(Map.of(), readFile(file));
            store.put("after-reset", "v2");
        } finally {
            factory.shutdownAll();
        }
        assertEquals(Map.of("after-reset", "v2"), readFile(file));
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

    /** A registered backend's workers stop after its own shutdown, which runs after the final flush. */
    @Test
    void aRegisteredBackendsWorkersStopAfterItsShutdown() {
        StorageFactory factory = newFactory("memory");
        WorkerBackend own = new WorkerBackend(WorkerBackend.Stop.STOPS);
        factory.register(tempDir.resolve("own"), () -> own, backend -> backend.calls.add("shutdown"));

        factory.shutdownAll();

        assertEquals(List.of("load", "flush", "shutdown", "stopWorkers"), own.calls);
        assertTrue(own.workersStopped());
    }

    /** A registered backend whose load fails has its workers stopped, and the path stays free for a new one. */
    @Test
    void aRegisteredBackendWhoseLoadFailsHasItsWorkersStopped() {
        StorageFactory factory = newFactory("memory");
        try {
            IllegalStateException failure = new IllegalStateException("synthetic load failure");
            WorkerBackend broken = new WorkerBackend(WorkerBackend.Stop.STOPS, failure);
            Path path = tempDir.resolve("own");

            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> factory.register(path, () -> broken, backend -> { })));

            assertEquals(List.of("load", "stopWorkers"), broken.calls);
            assertTrue(broken.workersStopped());
            assertTrue(factory.workersStopped());
            WorkerBackend replacement = new WorkerBackend(WorkerBackend.Stop.STOPS);
            assertSame(replacement, factory.register(path, () -> replacement, backend -> { }));
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A registered backend whose {@code workersStopped()} throws does not cut {@link StorageFactory#shutdownAll()}
     * short: its shutdown callback runs once, and the backend stays tracked as still running.
     */
    @Test
    void aStatusThatThrowsDoesNotCutShutdownAllShort() {
        StorageFactory factory = newFactory("memory");
        WorkerBackend own = new WorkerBackend(WorkerBackend.Stop.STOPS);
        List<String> shutdowns = new ArrayList<>();
        factory.register(tempDir.resolve("own"), () -> own, backend -> shutdowns.add("own"));
        own.statusFails(true);

        assertDoesNotThrow(factory::shutdownAll);
        assertDoesNotThrow(factory::shutdownAll);

        assertEquals(List.of("own"), shutdowns);
        assertFalse(factory.workersStopped());
        own.statusFails(false);
        assertTrue(factory.workersStopped());
    }

    /** A load that throws an {@link Error}, not only a {@link RuntimeException}, still has the workers stopped. */
    @Test
    void aLoadThatThrowsAnErrorStillHasItsWorkersStopped() {
        StorageFactory factory = newFactory("memory");
        try {
            LinkageError failure = new LinkageError("synthetic load error");
            WorkerBackend broken = new WorkerBackend(WorkerBackend.Stop.STOPS, failure);

            assertSame(failure, assertThrows(LinkageError.class,
                    () -> factory.register(tempDir.resolve("own"), () -> broken, backend -> { })));

            assertEquals(List.of("load", "stopWorkers"), broken.calls);
            assertTrue(broken.workersStopped());
        } finally {
            factory.shutdownAll();
        }
    }

    /** A failure to stop the workers of a backend whose load failed is attached to the load failure. */
    @Test
    void aStopFailureAfterAFailedLoadIsSuppressedOnTheLoadFailure() {
        StorageFactory factory = newFactory("memory");
        try {
            IllegalStateException failure = new IllegalStateException("synthetic load failure");
            WorkerBackend broken = new WorkerBackend(WorkerBackend.Stop.THROWS, failure);
            try {
                IllegalStateException thrown = assertThrows(IllegalStateException.class,
                        () -> factory.register(tempDir.resolve("own"), () -> broken, backend -> { }));

                assertSame(failure, thrown);
                assertEquals(1, thrown.getSuppressed().length);
                assertEquals("synthetic stop failure", thrown.getSuppressed()[0].getMessage());
            } finally {
                broken.stopAs(WorkerBackend.Stop.STOPS);
                broken.stopWorkers();
            }
        } finally {
            factory.shutdownAll();
        }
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
        return newFactory(mode, tempDir);
    }

    private StorageFactory newFactory(String mode, Path path) {
        return new StorageFactory(TestStorageSettings.of(mode, path)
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
