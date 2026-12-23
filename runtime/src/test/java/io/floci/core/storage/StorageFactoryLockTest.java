package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The data-directory lock {@link StorageFactory} takes before its first store that writes to disk: a second process
 * or factory on the same directory fails fast with the directory in the message, and the directory is free again
 * after a stop.
 */
class StorageFactoryLockTest {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final String GCP = "floci-gcp";

    @TempDir
    Path tempDir;

    @Test
    void secondFactoryOnTheSameDirectoryFailsWithTheDirectoryInTheMessage() {
        StorageFactory first = factory("persistent", tempDir);
        first.create("gcs", "gcs-buckets.json", STRING_MAP);
        try {
            StorageFactory second = factory("persistent", tempDir);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> second.create("gcs", "gcs-buckets.json", STRING_MAP));
            assertTrue(e.getMessage().contains(tempDir.toAbsolutePath().toString()), e.getMessage());
            assertTrue(e.getMessage().contains("already in use"), e.getMessage());
            assertTrue(e.getMessage().contains("FLOCI_GCP_STORAGE_PERSISTENT_PATH"), e.getMessage());
        } finally {
            first.shutdownAll();
        }
    }

    @Test
    void directoryIsReusableAfterShutdown() {
        StorageFactory first = factory("hybrid", tempDir);
        first.create("gcs", "gcs-buckets.json", STRING_MAP).put("bucket", "a");
        first.shutdownAll();

        StorageFactory restarted = factory("hybrid", tempDir);
        try {
            assertEquals("a", restarted.create("gcs", "gcs-buckets.json", STRING_MAP)
                    .get("bucket").orElseThrow());
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void preDestroyStopsTheWorkersBeforeReleasingTheDirectory() {
        StorageFactory first = factory("wal", tempDir, 200L);
        first.create("gcs", "gcs-buckets.json", STRING_MAP).put("first", "1");
        StorageFactory hybrid = factory("hybrid", tempDir.resolve("hybrid"));
        hybrid.create("gcs", "gcs-buckets.json", STRING_MAP);
        first.releaseDataDirectory();
        hybrid.releaseDataDirectory();
        assertTrue(first.workersStopped());
        assertTrue(hybrid.workersStopped());

        StorageFactory second = factory("wal", tempDir, 200L);
        second.create("gcs", "gcs-buckets.json", STRING_MAP).put("second", "2");
        second.shutdownAll();

        StorageFactory third = factory("wal", tempDir, 200L);
        try {
            StorageBackend<String, String> store = third.create("gcs", "gcs-buckets.json", STRING_MAP);
            assertEquals("1", store.get("first").orElseThrow());
            assertEquals("2", store.get("second").orElseThrow());
        } finally {
            third.shutdownAll();
        }
    }

    @Test
    void rejectedSameJvmStartupKeepsTheDirectoryLockedForOtherProcesses() throws Exception {
        StorageFactory first = factory("persistent", tempDir);
        first.create("gcs", "gcs-buckets.json", STRING_MAP);
        try {
            StorageFactory second = factory("persistent", tempDir);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> second.create("gcs", "gcs-buckets.json", STRING_MAP));
            assertTrue(e.getMessage().contains("in this JVM"), e.getMessage());

            assertEquals("REFUSED", runChild(TryLock.class));
        } finally {
            first.shutdownAll();
        }
        assertEquals("ACQUIRED", runChild(TryLock.class));
    }

    @Test
    void memoryModeNeverTakesTheLock() {
        StorageFactory first = factory("memory", tempDir);
        StorageFactory second = factory("memory", tempDir);
        first.create("gcs", "gcs-buckets.json", STRING_MAP);
        second.create("gcs", "gcs-buckets.json", STRING_MAP);

        assertFalse(Files.exists(tempDir.resolve(DataDirectoryLock.lockFileName(GCP))));
    }

    @Test
    void separateDirectoriesRunSideBySide() {
        StorageFactory a = factory("persistent", tempDir.resolve("a"));
        StorageFactory b = factory("persistent", tempDir.resolve("b"));
        try {
            a.create("gcs", "gcs-buckets.json", STRING_MAP);
            b.create("gcs", "gcs-buckets.json", STRING_MAP);
        } finally {
            a.shutdownAll();
            b.shutdownAll();
        }
    }

    @Test
    void lockHeldByAnotherProcessBlocksStartup() throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                HoldLock.class.getName(), tempDir.toString())
                .redirectErrorStream(true)
                .start();
        try {
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
            CompletableFuture<String> ready = CompletableFuture.supplyAsync(() -> {
                try {
                    return out.readLine();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            assertEquals("LOCKED", ready.get(30, TimeUnit.SECONDS));

            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> DataDirectoryLock.acquire(tempDir, GCP));
            assertTrue(e.getMessage().contains("another floci-gcp process"), e.getMessage());

            StorageFactory factory = factory("wal", tempDir);
            IllegalStateException fromFactory = assertThrows(IllegalStateException.class,
                    () -> factory.create("gcs", "gcs-buckets.json", STRING_MAP));
            assertTrue(fromFactory.getMessage().contains(tempDir.toAbsolutePath().toString()),
                    fromFactory.getMessage());
        } finally {
            child.getOutputStream().close();
            if (!child.waitFor(10, TimeUnit.SECONDS)) {
                child.destroyForcibly();
            }
        }

        DataDirectoryLock.acquire(tempDir, GCP).close();
    }

    /** The lock file holds the owner's process id, so an operator can see who has the directory. */
    @Test
    void theLockFileNamesTheOwningProcess() throws IOException {
        StorageFactory factory = factory("persistent", tempDir);
        try {
            factory.create("gcs", "gcs-buckets.json", STRING_MAP);
            assertEquals(ProcessHandle.current().pid() + "\n",
                    Files.readString(tempDir.resolve(".floci-gcp.lock"), StandardCharsets.US_ASCII));
        } finally {
            factory.shutdownAll();
        }
    }

    /** Each emulator's lock file and persistent-path variable come from its config prefix. */
    @Test
    void theLockFileAndTheVariableFollowTheConfigPrefix() {
        assertEquals(".floci.lock", DataDirectoryLock.lockFileName("floci"));
        assertEquals(".floci-az.lock", DataDirectoryLock.lockFileName("floci-az"));
        assertEquals(".floci-gcp.lock", DataDirectoryLock.lockFileName("floci-gcp"));
        assertEquals(".floci-oci.lock", DataDirectoryLock.lockFileName("floci-oci"));
        assertEquals("FLOCI_STORAGE_PERSISTENT_PATH", DataDirectoryLock.persistentPathVariable("floci"));
        assertEquals("FLOCI_AZ_STORAGE_PERSISTENT_PATH", DataDirectoryLock.persistentPathVariable("floci-az"));
        assertEquals("FLOCI_OCI_STORAGE_PERSISTENT_PATH", DataDirectoryLock.persistentPathVariable("floci-oci"));

        StorageFactory first = new StorageFactory(
                TestStorageSettings.of("wal", tempDir).withEmulator("floci", WalDialect.AWS_CBOR));
        first.create("sqs", "sqs-queues.json", STRING_MAP);
        try {
            assertTrue(Files.exists(tempDir.resolve(".floci.lock")));
            StorageFactory second = new StorageFactory(
                    TestStorageSettings.of("wal", tempDir).withEmulator("floci", WalDialect.AWS_CBOR));
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> second.create("sqs", "sqs-queues.json", STRING_MAP));
            assertTrue(e.getMessage().contains("another floci instance in this JVM"), e.getMessage());
            assertTrue(e.getMessage().contains("FLOCI_STORAGE_PERSISTENT_PATH"), e.getMessage());
        } finally {
            first.shutdownAll();
        }
    }

    /**
     * With memory as the global mode and one service on disk, the lock is taken by the first store that writes to
     * disk, not before.
     */
    @Test
    void theFirstStoreOnDiskTakesTheLock() {
        StorageFactory factory = new StorageFactory(
                TestStorageSettings.of("memory", tempDir).withServiceMode("acm", "persistent"));
        try {
            factory.create("sqs", "sqs-queues.json", STRING_MAP);
            assertFalse(Files.exists(tempDir.resolve(".floci-gcp.lock")));

            factory.create("acm", "acm-certificates.json", STRING_MAP);
            assertTrue(Files.exists(tempDir.resolve(".floci-gcp.lock")));
            StorageFactory second = factory("persistent", tempDir);
            assertThrows(IllegalStateException.class, () -> second.create("gcs", "gcs-buckets.json", STRING_MAP));
        } finally {
            factory.shutdownAll();
        }
    }

    /** A backend the emulator builds itself and registers writes to the directory too, so it takes the lock. */
    @Test
    void aRegisteredBackendTakesTheLock() {
        StorageFactory factory = factory("memory", tempDir);
        try {
            InMemoryStorage<String, String> own = new InMemoryStorage<>();
            assertSame(own, factory.register(tempDir.resolve("own"), () -> own, backend -> { }));
            assertTrue(Files.exists(tempDir.resolve(".floci-gcp.lock")));
        } finally {
            factory.shutdownAll();
        }
        assertFalse(isLockedByThisJvm());
    }

    /** A registered backend's workers write to the directory too, so releasing it stops them first. */
    @Test
    void releaseStopsTheWorkersOfARegisteredBackend() {
        StorageFactory factory = factory("memory", tempDir);
        WorkerBackend own = new WorkerBackend(WorkerBackend.Stop.STOPS);
        factory.register(tempDir.resolve("own"), () -> own, backend -> { });
        assertFalse(factory.workersStopped());

        factory.releaseDataDirectory();

        assertTrue(own.workersStopped());
        assertTrue(factory.workersStopped());
        StorageFactory second = factory("persistent", tempDir);
        try {
            second.create("gcs", "gcs-buckets.json", STRING_MAP).put("bucket", "a");
        } finally {
            second.shutdownAll();
            factory.shutdownAll();
        }
    }

    /** A registered backend whose workers do not stop, or fail to, keeps the directory locked, as hybrid and WAL do. */
    @Test
    void aRegisteredBackendWhoseWorkersDoNotStopKeepsTheDirectoryLocked() {
        for (WorkerBackend.Stop stop : List.of(WorkerBackend.Stop.REFUSES, WorkerBackend.Stop.THROWS)) {
            StorageFactory factory = factory("memory", tempDir);
            WorkerBackend own = new WorkerBackend(stop);
            factory.register(tempDir.resolve("own"), () -> own, backend -> { });
            try {
                factory.releaseDataDirectory();

                assertEquals(List.of("load", "stopWorkers"), own.calls, stop.name());
                assertFalse(factory.workersStopped(), stop.name());
                assertTrue(isLockedByThisJvm(), stop.name());
                StorageFactory second = factory("persistent", tempDir);
                IllegalStateException e = assertThrows(IllegalStateException.class,
                        () -> second.create("gcs", "gcs-buckets.json", STRING_MAP), stop.name());
                assertTrue(e.getMessage().contains("already in use"), e.getMessage());
            } finally {
                own.stopAs(WorkerBackend.Stop.STOPS);
                factory.releaseDataDirectory();
            }
            assertTrue(own.workersStopped(), stop.name());
            assertFalse(isLockedByThisJvm(), stop.name());
        }
    }

    /**
     * A worker that does not stop stays tracked through {@link StorageFactory#shutdownAll()}, so the disposer's later
     * release still keeps the directory locked.
     */
    @Test
    void aWorkerThatDoesNotStopKeepsTheDirectoryLockedThroughShutdownAll() {
        StorageFactory factory = factory("memory", tempDir);
        WorkerBackend own = new WorkerBackend(WorkerBackend.Stop.REFUSES);
        factory.register(tempDir.resolve("own"), () -> own, backend -> { });
        try {
            factory.shutdownAll();
            factory.releaseDataDirectory();

            assertFalse(factory.workersStopped());
            assertTrue(isLockedByThisJvm());
        } finally {
            own.stopAs(WorkerBackend.Stop.STOPS);
            factory.releaseDataDirectory();
        }
        assertTrue(factory.workersStopped());
        assertFalse(isLockedByThisJvm());
    }

    /**
     * A registered backend whose load fails and whose workers then do not stop, or fail to, stays tracked: the
     * directory stays locked, and why is attached to the load failure.
     */
    @Test
    void aFailedLoadWhoseWorkersDoNotStopKeepsTheDirectoryLocked() {
        for (WorkerBackend.Stop stop : List.of(WorkerBackend.Stop.REFUSES, WorkerBackend.Stop.THROWS)) {
            StorageFactory factory = factory("memory", tempDir);
            IllegalStateException failure = new IllegalStateException("synthetic load failure");
            WorkerBackend broken = new WorkerBackend(stop, failure);
            try {
                IllegalStateException thrown = assertThrows(IllegalStateException.class,
                        () -> factory.register(tempDir.resolve("own"), () -> broken, backend -> { }), stop.name());

                assertSame(failure, thrown, stop.name());
                assertEquals(1, thrown.getSuppressed().length, stop.name());
                String expected = stop == WorkerBackend.Stop.REFUSES ? "did not stop" : "synthetic stop failure";
                assertTrue(thrown.getSuppressed()[0].getMessage().contains(expected), stop.name());
                factory.releaseDataDirectory();
                assertFalse(factory.workersStopped(), stop.name());
                assertTrue(isLockedByThisJvm(), stop.name());
            } finally {
                broken.stopAs(WorkerBackend.Stop.STOPS);
                factory.releaseDataDirectory();
            }
            assertTrue(factory.workersStopped(), stop.name());
            assertFalse(isLockedByThisJvm(), stop.name());
        }
    }

    /** A stop that throws the load failure itself again leaves that failure as thrown, and the store tracked. */
    @Test
    void aStopThatRethrowsTheLoadFailureKeepsItAndTheLock() {
        StorageFactory factory = factory("memory", tempDir);
        IllegalStateException failure = new IllegalStateException("synthetic load failure");
        WorkerBackend broken = new WorkerBackend(WorkerBackend.Stop.RETHROWS_LOAD_FAILURE, failure);
        try {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> factory.register(tempDir.resolve("own"), () -> broken, backend -> { }));

            assertSame(failure, thrown);
            assertEquals(0, thrown.getSuppressed().length);
            assertFalse(factory.workersStopped());
            assertTrue(isLockedByThisJvm());
        } finally {
            broken.stopAs(WorkerBackend.Stop.STOPS);
            factory.releaseDataDirectory();
        }
        assertFalse(isLockedByThisJvm());
    }

    /**
     * A failed backend that compares equal to one already tracked is still tracked on its own, so its workers that do
     * not stop keep the directory locked.
     */
    @Test
    void aFailedBackendEqualToATrackedOneStillKeepsTheLock() {
        StorageFactory factory = factory("memory", tempDir);
        WorkerBackend first = new WorkerBackend(WorkerBackend.Stop.STOPS).equalTo("same");
        IllegalStateException failure = new IllegalStateException("synthetic load failure");
        WorkerBackend second = new WorkerBackend(WorkerBackend.Stop.REFUSES, failure).equalTo("same");
        factory.register(tempDir.resolve("first"), () -> first, backend -> { });
        try {
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> factory.register(tempDir.resolve("second"), () -> second, backend -> { })));

            factory.releaseDataDirectory();

            assertTrue(first.workersStopped());
            assertFalse(factory.workersStopped());
            assertTrue(isLockedByThisJvm());
        } finally {
            second.stopAs(WorkerBackend.Stop.STOPS);
            factory.releaseDataDirectory();
        }
        assertFalse(isLockedByThisJvm());
    }

    /** An {@link Error} from one store's stop is logged, and every other store's workers are still stopped. */
    @Test
    void anErrorFromOneStopStillStopsTheOthersAndKeepsTheLock() {
        StorageFactory factory = factory("memory", tempDir);
        WorkerBackend failing = new WorkerBackend(WorkerBackend.Stop.THROWS_ERROR);
        WorkerBackend other = new WorkerBackend(WorkerBackend.Stop.STOPS);
        factory.register(tempDir.resolve("failing"), () -> failing, backend -> { });
        factory.register(tempDir.resolve("other"), () -> other, backend -> { });
        try {
            assertDoesNotThrow(factory::releaseDataDirectory);

            assertTrue(other.workersStopped());
            assertFalse(factory.workersStopped());
            assertTrue(isLockedByThisJvm());
        } finally {
            failing.stopAs(WorkerBackend.Stop.STOPS);
            factory.releaseDataDirectory();
        }
        assertFalse(isLockedByThisJvm());
    }

    /**
     * A WAL store closes its log when the directory is released: a later write through it throws, and neither it nor
     * the factory's later shutdown changes a byte the next owner replays.
     */
    @Test
    void aWalWriteAfterReleaseLeavesTheReleasedLogUntouched() throws IOException {
        StorageFactory first = factory("wal", tempDir);
        StorageBackend<String, String> released = first.create("gcs", "gcs-buckets.json", STRING_MAP);
        released.put("before", "1");
        Path log = first.walFile("gcs-buckets.json");
        byte[] logBeforeRelease = Files.readAllBytes(log);
        first.releaseDataDirectory();

        StorageException e = assertThrows(StorageException.class, () -> released.put("after", "2"));
        assertEquals("WAL writer is not open", e.getMessage());
        assertTrue(e.getCause().getMessage().contains("released"), e.getCause().getMessage());
        first.shutdownAll();
        assertArrayEquals(logBeforeRelease, Files.readAllBytes(log));
        assertFalse(Files.exists(first.snapshotFile("gcs-buckets.json")));

        StorageFactory second = factory("wal", tempDir);
        try {
            StorageBackend<String, String> store = second.create("gcs", "gcs-buckets.json", STRING_MAP);
            assertEquals("1", store.get("before").orElseThrow());
            assertEquals(Set.of("before"), store.keys());
        } finally {
            second.shutdownAll();
        }
    }

    /**
     * A release that succeeds forgets the stores, as {@link StorageFactory#shutdownAll()} does: a later create of the
     * same file opens it afresh from disk and takes the directory again, and the released store stays fenced.
     */
    @Test
    void aCreateAfterReleaseOpensTheFileAfresh() {
        StorageFactory factory = factory("wal", tempDir);
        StorageBackend<String, String> released = factory.create("gcs", "gcs-buckets.json", STRING_MAP);
        released.put("before", "1");
        factory.releaseDataDirectory();
        assertFalse(isLockedByThisJvm());
        try {
            StorageBackend<String, String> reopened = factory.create("gcs", "gcs-buckets.json", STRING_MAP);

            assertNotSame(released, reopened);
            assertTrue(isLockedByThisJvm());
            assertEquals("1", reopened.get("before").orElseThrow());
            reopened.put("after", "2");
            assertThrows(StorageException.class, () -> released.put("stale", "3"));
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = factory("wal", tempDir);
        try {
            assertEquals(Set.of("before", "after"),
                    restarted.create("gcs", "gcs-buckets.json", STRING_MAP).keys());
        } finally {
            restarted.shutdownAll();
        }
    }

    /**
     * A reset after a release no longer counts the released stores as live, so it deletes their files instead of
     * clearing them in memory only, and a restart starts empty.
     */
    @Test
    void aResetAfterReleaseDeletesTheReleasedStoresFiles() {
        StorageFactory factory = factory("wal", tempDir);
        factory.create("gcs", "gcs-buckets.json", STRING_MAP).put("bucket", "a");
        factory.releaseDataDirectory();
        try {
            factory.clearAll(Set.of());

            assertFalse(Files.exists(factory.walFile("gcs-buckets.json")));
            assertFalse(Files.exists(factory.snapshotFile("gcs-buckets.json")));
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = factory("wal", tempDir);
        try {
            assertTrue(restarted.create("gcs", "gcs-buckets.json", STRING_MAP).isEmpty());
        } finally {
            restarted.shutdownAll();
        }
    }

    private boolean isLockedByThisJvm() {
        try {
            DataDirectoryLock.acquire(tempDir, GCP).close();
            return false;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    private String runChild(Class<?> main) throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                main.getName(), tempDir.toString())
                .redirectErrorStream(true)
                .start();
        try {
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
            CompletableFuture<String> line = CompletableFuture.supplyAsync(() -> {
                try {
                    return out.readLine();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return line.get(30, TimeUnit.SECONDS);
        } finally {
            if (!child.waitFor(10, TimeUnit.SECONDS)) {
                child.destroyForcibly();
            }
        }
    }

    private static StorageFactory factory(String mode, Path dir) {
        return factory(mode, dir, 60_000L);
    }

    private static StorageFactory factory(String mode, Path dir, long compactionIntervalMs) {
        return new StorageFactory(TestStorageSettings.of(mode, dir).withWalCompactionIntervalMs(compactionIntervalMs));
    }

    /** Child-process entry point: reports whether it could take the lock, then exits. */
    public static final class TryLock {
        public static void main(String[] args) {
            try (DataDirectoryLock ignored = DataDirectoryLock.acquire(Path.of(args[0]), GCP)) {
                System.out.println("ACQUIRED");
            } catch (IllegalStateException e) {
                System.out.println("REFUSED");
            }
        }
    }

    /** Child-process entry point: holds the lock until its stdin closes. */
    public static final class HoldLock {
        public static void main(String[] args) throws IOException {
            try (DataDirectoryLock ignored = DataDirectoryLock.acquire(Path.of(args[0]), GCP)) {
                System.out.println("LOCKED");
                System.out.flush();
                while (System.in.read() != -1) {
                    // Wait for the parent to close stdin.
                }
            }
        }
    }
}
