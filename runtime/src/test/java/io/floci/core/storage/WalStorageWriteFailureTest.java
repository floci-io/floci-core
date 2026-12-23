package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalStorageWriteFailureTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<Map<String, PausingValue>> PAUSING = new TypeReference<>() {};

    @TempDir
    Path directory;

    /** The writes that fail loudly; a delete is best effort (see the delete tests below). */
    enum Mutation { PUT, PUT_ALL }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aMissingWriterRejectsMutations(Mutation mutation) {
        WalStorage<String, String> store = store();
        try {
            assertThrows(StorageException.class, () -> mutate(store, mutation));
            assertTrue(store.keys().isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aWriterFlushFailureDoesNotPublishTheMutation(Mutation mutation) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        try {
            store.put("keep", "old");
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void flush() throws IOException {
                    throw new IOException("synthetic flush failure");
                }
            });
            assertThrows(StorageException.class, () -> mutate(store, mutation));
            assertOldValue(store);
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void anUnwritableLogDoesNotPublishAndCanBeRetried(Mutation mutation) throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Path savedLog = directory.resolve("retained.wal");
        try {
            store.put("keep", "old");
            Files.move(log, savedLog);
            Files.createDirectory(log);
            try {
                assertThrows(StorageException.class, () -> mutate(store, mutation));
                assertOldValue(store);
            } finally {
                Files.delete(log);
                Files.move(savedLog, log);
            }
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aClosedWriterDoesNotPublishAndCanBeRetried(Mutation mutation) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("keep", "old");
            currentWriter(store).close();
            assertThrows(StorageException.class, () -> mutate(store, mutation));
            assertOldValue(store);
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    /** A revoked credential must stay revoked when its removal cannot be logged. */
    @Test
    void aDeleteThatCannotBeLoggedIsKeptAndLoggedAheadOfTheNextWrite() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            currentWriter(store).close();
            assertDoesNotThrow(() -> store.delete("revoked"));
            assertTrue(store.get("revoked").isEmpty());
            assertEquals(Map.of("revoked", "credential"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));

            store.put("other", "value");
            assertEquals(Map.of("other", "value"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aDeleteThatCannotBeLoggedIsSavedByTheNextCompaction() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            currentWriter(store).close();
            store.delete("revoked");
            store.flush();
            assertTrue(WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR).isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anUnloggedDeleteSurvivesACompactionThatCannotDeleteTheOldLog() throws Exception {
        AtomicBoolean failLogDelete = new AtomicBoolean(true);
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR) {
            @Override
            void deleteLog() throws IOException {
                if (failLogDelete.getAndSet(false)) {
                    throw new IOException("log could not be deleted");
                }
                super.deleteLog();
            }
        };
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("revoked", "credential");
            currentWriter(store).close();
            store.delete("revoked");
            assertThrows(StorageException.class, store::checkpoint);
            store.put("other", "value");
            assertEquals(Map.of("other", "value"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anEntryPutBackAfterAnUnloggedDeleteKeepsItsNewValue() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("key", "old");
            currentWriter(store).close();
            store.delete("key");
            store.put("key", "new");
            assertEquals(Map.of("key", "new"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aDeleteOnAStoreWithNoWriterIsStillApplied() {
        WalStorage<String, String> store = store();
        try {
            assertDoesNotThrow(() -> store.delete("absent"));
            assertTrue(store.keys().isEmpty());
        } finally {
            store.shutdown();
        }
    }

    /**
     * After {@code stopWorkers()}, as when the factory releases the data directory, the files may belong to another
     * emulator: every write that must reach them throws, and none changes them.
     */
    @Test
    void writesAfterStopWorkersThrowAndLeaveTheFilesAlone() throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("keep", "old");
            byte[] logAtStop = Files.readAllBytes(log);
            assertTrue(store.stopWorkers());

            List<Executable> writes = List.of(() -> store.put("keep", "new"),
                    () -> store.putAll(Map.of("keep", "new", "added", "value")),
                    () -> store.apply(StorageBatch.puts(Map.of("added", "value"))),
                    () -> store.apply(StorageBatch.deletes(Set.of("keep"))), store::checkpoint, store::load);
            for (Executable write : writes) {
                assertReleased(assertThrows(StorageException.class, write));
                assertOldValue(store);
            }
            assertReleased(assertThrows(StorageException.class, () -> store.deleteDurably("keep")));
            assertTrue(store.get("keep").isEmpty());
            assertArrayEquals(logAtStop, Files.readAllBytes(log));
            assertTrue(Files.notExists(directory.resolve("snapshot.json")));
        } finally {
            store.shutdown();
        }
    }

    /**
     * Deletes after {@code stopWorkers()} are applied in memory, as delete promises, and nothing is written. The first
     * is logged at error as removed from memory only, since no later write will save it, and the rest at debug.
     */
    @Test
    void deletesAfterStopWorkersAreAppliedInMemoryLoggedOnceAndNotWritten() throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Logger logger = Logger.getLogger(WalStorage.class.getName());
        Level level = logger.getLevel();
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                records.add(logRecord);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        try {
            store.put("revoked", "credential");
            store.put("expired", "credential");
            byte[] logAtStop = Files.readAllBytes(log);
            assertTrue(store.stopWorkers());

            logger.setLevel(Level.FINE);
            logger.addHandler(handler);
            assertDoesNotThrow(() -> store.delete("revoked"));
            assertDoesNotThrow(() -> store.delete("expired"));

            assertTrue(store.isEmpty());
            List<LogRecord> removals = records.stream()
                    .filter(logRecord -> logRecord.getMessage().contains("from memory only"))
                    .toList();
            String messages = records.stream().map(LogRecord::getMessage).toList().toString();
            assertEquals(2, removals.size(), messages);
            assertTrue(removals.get(0).getLevel().intValue() >= Level.SEVERE.intValue(), messages);
            assertTrue(removals.get(0).getThrown() instanceof StorageException failure
                    && failure.getCause().getMessage().contains("released"), messages);
            assertTrue(removals.get(1).getLevel().intValue() < Level.INFO.intValue(), messages);
            assertArrayEquals(logAtStop, Files.readAllBytes(log));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(level);
            store.shutdown();
        }
    }

    /**
     * After {@code stopWorkers()} the log's writer is closed once, and neither a flush (the compaction the
     * background worker runs), a clear nor the shutdown writes the snapshot, reopens the log or closes it again.
     */
    @Test
    void aCompactionAfterStopWorkersWritesNothing() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        store.put("keep", "old");
        byte[] logAtStop = Files.readAllBytes(log);
        AtomicInteger closes = new AtomicInteger();
        replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
            @Override
            public void close() {
                closes.incrementAndGet();
            }
        });

        assertTrue(store.stopWorkers());
        assertTrue(store.workersStopped());
        assertEquals(1, closes.get());
        store.flush();
        store.clear();
        store.shutdown();
        assertTrue(store.stopWorkers());

        assertTrue(store.isEmpty());
        assertEquals(1, closes.get());
        assertArrayEquals(logAtStop, Files.readAllBytes(log));
        assertTrue(Files.notExists(directory.resolve("snapshot.json")));
        assertEquals(Map.of("keep", "old"), WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                WalDialect.AWS_CBOR));
    }

    /**
     * The workers stop while a compaction has already passed its checks and emptied the log: the reopen at its end is
     * refused, so the log is not created again for a store whose files another emulator may own.
     */
    @Test
    void aReopenAfterStopWorkersIsRefused() throws Exception {
        Path log = directory.resolve("data.wal");
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"), log, STRINGS,
                Long.MAX_VALUE, WalDialect.AWS_CBOR) {
            @Override
            void deleteLog() throws IOException {
                super.deleteLog();
                assertTrue(stopWorkers());
            }
        };
        store.load();
        try {
            store.put("keep", "old");

            assertReleased(assertThrows(StorageException.class, store::checkpoint));

            assertNull(currentWriter(store));
            assertTrue(Files.notExists(log));
        } finally {
            store.shutdown();
        }
    }

    /**
     * A {@code stopWorkers()} attempted while {@code load()} is paused at its first read, before it writes anything,
     * waits for the whole load: the load's tail cut, legacy rewrite and writer reopen all come before the release.
     */
    @Test
    void aStopDuringLoadWaitsForTheLoadToFinish() throws Exception {
        Path snapshot = directory.resolve("snapshot.json");
        Files.writeString(snapshot, "{\"key\":{\"value\":\"v\"}}");
        WalStorage<String, PausingValue> store = new WalStorage<>(snapshot, directory.resolve("data.wal"), PAUSING,
                Long.MAX_VALUE, WalDialect.AWS_CBOR);
        ReentrantReadWriteLock lock = compactionLock(store);
        PausingValue.paused = new CountDownLatch(1);
        PausingValue.resume = new CountDownLatch(1);
        AtomicReference<Throwable> loadFailure = new AtomicReference<>();
        AtomicBoolean stopped = new AtomicBoolean();
        Thread loading = new Thread(() -> {
            try {
                store.load();
            } catch (RuntimeException | Error failure) {
                loadFailure.set(failure);
            }
        });
        Thread stopping = new Thread(() -> stopped.set(store.stopWorkers()));
        loading.setDaemon(true);
        stopping.setDaemon(true);
        try {
            loading.start();
            assertTrue(PausingValue.paused.await(30, TimeUnit.SECONDS));
            stopping.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!lock.hasQueuedThread(stopping) && stopping.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertTrue(lock.hasQueuedThread(stopping), "stopWorkers() did not wait for the load to finish");
        } finally {
            PausingValue.resume.countDown();
        }
        loading.join(30_000);
        stopping.join(30_000);
        assertNull(loadFailure.get());
        assertTrue(stopped.get());
        assertEquals("v", store.get("key").orElseThrow().getValue());
        assertNull(currentWriter(store));
    }

    @Test
    void aFailedBufferedRollbackRejectsLaterWritesAndPreservesTheRecoveryLog() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Path retained = directory.resolve("retained.wal");
        try {
            store.put("keep", "old");
            byte[] committedLog = Files.readAllBytes(log);
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    Files.move(log, retained);
                    Files.createDirectory(log);
                    throw new IOException("synthetic write failure with unavailable rollback path");
                }
            });
            StorageException failure = assertThrows(StorageException.class, () -> store.put("keep", "new"));
            assertEquals(1, failure.getCause().getSuppressed().length);
            assertOldValue(store);
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
            store.flush();
            assertTrue(Files.notExists(directory.resolve("snapshot.json")));
            assertArrayEquals(committedLog, Files.readAllBytes(retained));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aRepeatedWriterExceptionStillPropagatesTheOriginalFailure() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        IOException original = new IOException("synthetic repeated writer failure");
        try {
            store.put("keep", "old");
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    throw original;
                }

                @Override
                public void close() throws IOException {
                    throw original;
                }
            });
            StorageException failure = assertThrows(StorageException.class, () -> store.put("keep", "new"));
            assertSame(original, failure.getCause());
            assertOldValue(store);
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anUnserializableValueIsNotPublished() {
        WalStorage<String, Object> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), new TypeReference<>() {}, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        store.load();
        try {
            assertThrows(StorageException.class, () -> store.put("bad", new BrokenValue()));
            assertTrue(store.keys().isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void anUnserializableBatchPublishesNoneOfItsValues() {
        WalStorage<String, Object> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), new TypeReference<>() {}, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        store.load();
        try {
            store.put("keep", "old");
            assertThrows(StorageException.class,
                    () -> store.apply(StorageBatch.puts(Map.of("keep", "new", "bad", new BrokenValue()))));
            assertEquals("old", store.get("keep").orElseThrow());
            assertTrue(store.get("bad").isEmpty());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void ordinaryWritesKeepTheLegacyRecordLayout() throws IOException {
        WalStorage<String, String> store = store();
        store.load();
        try {
            store.put("a", "1");
            store.put("b", "2");
            store.put("c", "3");
            store.delete("a");
            List<Integer> operations = new ArrayList<>();
            try (DataInputStream input = new DataInputStream(Files.newInputStream(directory.resolve("data.wal")))) {
                assertArrayEquals(WalFormat.header(), input.readNBytes(WalFormat.HEADER_LENGTH));
                while (input.available() > 0) {
                    int operation = input.readUnsignedByte();
                    operations.add(operation);
                    input.skipNBytes(input.readInt());
                    if (operation == 1) {
                        input.skipNBytes(input.readInt());
                    }
                }
            }
            assertEquals(List.of(1, 1, 1, 2), operations);
            assertEquals(Map.of("b", "2", "c", "3"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), directory.resolve("data.wal"), STRINGS,
                            WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aPartialBufferedWriteRollsBackAndAllowsARetry(Mutation mutation) throws Exception {
        assertBufferedFailureRollsBack(mutation, false);
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    void aFlushFailureRollsBackAndAllowsARetry(Mutation mutation) throws Exception {
        assertBufferedFailureRollsBack(mutation, true);
    }

    private void assertBufferedFailureRollsBack(Mutation mutation, boolean failFlush) throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        try {
            store.put("keep", "old");
            byte[] committedLog = Files.readAllBytes(log);
            AtomicBoolean failNext = new AtomicBoolean(true);
            OutputStream output = Files.newOutputStream(log, StandardOpenOption.APPEND);
            replaceWriter(store, new DataOutputStream(new BufferedOutputStream(new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    output.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (!failFlush && failNext.getAndSet(false)) {
                        output.write(bytes, offset, Math.min(3, length));
                        throw new IOException("synthetic partial buffered write failure");
                    }
                    output.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    assertOldValue(store);
                    output.flush();
                    if (failFlush && failNext.getAndSet(false)) {
                        throw new IOException("synthetic flush failure after writing the record");
                    }
                }

                @Override
                public void close() throws IOException {
                    output.close();
                }
            })));
            StorageException failure = assertThrows(StorageException.class, () -> mutate(store, mutation));
            assertTrue(failure.getCause().getMessage().contains("synthetic"));
            assertOldValue(store);
            assertArrayEquals(committedLog, Files.readAllBytes(log));
            assertEquals(Map.of("keep", "old"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
            mutate(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR);
            assertEquals("new", replayed.get("keep"));
        } finally {
            store.shutdown();
        }
    }

    enum AtomicMutation { PUT_ALL, DELETE_ALL }

    @ParameterizedTest
    @EnumSource(AtomicMutation.class)
    void aFailedAtomicSyncRollsBackTheLogAndAllowsARetry(AtomicMutation mutation) throws IOException {
        AtomicBoolean failNext = new AtomicBoolean();
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failNext.getAndSet(false)) {
                        throw new IOException("synthetic sync failure");
                    }
                    channel.force(true);
                });
        store.load();
        try {
            store.put("keep", "old");
            long committedLength = Files.size(directory.resolve("data.wal"));
            failNext.set(true);
            assertThrows(StorageException.class, () -> mutateAtomically(store, mutation));
            assertOldValue(store);
            assertEquals(committedLength, Files.size(directory.resolve("data.wal")));
            assertEquals(Map.of("keep", "old"), WalStorage.readContents(directory.resolve("snapshot.json"),
                    directory.resolve("data.wal"), STRINGS, WalDialect.AWS_CBOR));
            mutateAtomically(store, mutation);
            Map<String, String> replayed = WalStorage.readContents(directory.resolve("snapshot.json"),
                    directory.resolve("data.wal"), STRINGS, WalDialect.AWS_CBOR);
            if (mutation == AtomicMutation.DELETE_ALL) {
                assertTrue(replayed.isEmpty());
            } else {
                assertEquals("new", replayed.get("keep"));
            }
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aFailedRollbackRejectsLaterWritesAndPreservesTheRecoveryLog() throws IOException {
        AtomicBoolean failSync = new AtomicBoolean();
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic disk failure during sync and rollback");
                    }
                    channel.force(true);
                });
        store.load();
        try {
            store.put("keep", "old");
            byte[] committedLog = Files.readAllBytes(directory.resolve("data.wal"));
            failSync.set(true);
            StorageException failure = assertThrows(StorageException.class,
                    () -> store.apply(StorageBatch.puts(Map.of("keep", "new"))));
            assertEquals(1, failure.getCause().getSuppressed().length);
            assertOldValue(store);
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
            store.flush();
            assertArrayEquals(committedLog, Files.readAllBytes(directory.resolve("data.wal")));
            assertTrue(Files.notExists(directory.resolve("snapshot.json")));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aDurableDeleteRecoversAnUncertainLogWithoutPublishingTheFailedPut() throws IOException {
        AtomicBoolean failSync = new AtomicBoolean();
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic sync and rollback failure");
                    }
                    channel.force(true);
                });
        store.load();
        try {
            store.put("revoked", "credential");
            store.put("keep", "old");
            store.checkpoint();
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("keep", "failed"))));
            failSync.set(false);
            assertDoesNotThrow(() -> store.deleteDurably("revoked"));
            assertEquals(Map.of("keep", "old"), WalStorage.readContents(directory.resolve("snapshot.json"),
                    directory.resolve("data.wal"), STRINGS, WalDialect.AWS_CBOR));
            store.put("later", "accepted");
            assertEquals(Map.of("keep", "old", "later", "accepted"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                            STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void recoveredRemovalsSurviveACompactionFailureAndRetainTheUncertainLog() throws Exception {
        AtomicBoolean failSync = new AtomicBoolean();
        AtomicBoolean failDelete = new AtomicBoolean();
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic sync and rollback failure");
                    }
                    channel.force(true);
                }) {
            @Override
            void deleteLog() throws IOException {
                if (failDelete.get()) {
                    throw new IOException("compaction cannot delete log");
                }
                super.deleteLog();
            }
        };
        store.load();
        try {
            store.put("revoked", "credential");
            store.checkpoint();
            store.put("keep", "old");
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("keep", "failed"))));
            byte[] uncertain = Files.readAllBytes(directory.resolve("data.wal"));
            store.delete("revoked");
            failSync.set(false);
            failDelete.set(true);
            assertThrows(StorageException.class, store::checkpoint);
            assertEquals(Map.of("keep", "old"), WalStorage.readContents(directory.resolve("snapshot.json"),
                    directory.resolve("data.wal"), STRINGS, WalDialect.AWS_CBOR));
            try (Stream<Path> files = Files.list(directory)) {
                List<Path> retained = files.filter(path -> path.getFileName().toString().contains(".recovery-")).toList();
                assertEquals(1, retained.size());
                assertArrayEquals(uncertain, Files.readAllBytes(retained.getFirst()));
            }
        } finally {
            failDelete.set(false);
            store.shutdown();
        }
    }

    @Test
    void aFailedRecoveryPublicationLeavesTheOldFilesAndAllowsRetry() throws IOException {
        AtomicBoolean failSync = new AtomicBoolean();
        AtomicBoolean failRecovery = new AtomicBoolean(true);
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic sync and rollback failure");
                    }
                    channel.force(true);
                }) {
            @Override
            void replaceRecoveryLog(byte[] payload) throws IOException {
                if (failRecovery.get()) {
                    throw new IOException("recovery publication unavailable");
                }
                super.replaceRecoveryLog(payload);
            }
        };
        store.load();
        try {
            store.put("revoked", "credential");
            store.checkpoint();
            byte[] snapshot = Files.readAllBytes(directory.resolve("snapshot.json"));
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("failed", "value"))));
            store.delete("revoked");
            byte[] uncertain = Files.readAllBytes(directory.resolve("data.wal"));
            failSync.set(false);
            for (int retry = 0; retry < 3; retry++) {
                assertThrows(StorageException.class, store::checkpoint);
            }
            try (Stream<Path> files = Files.list(directory)) {
                assertEquals(1, files.filter(path -> path.getFileName().toString().contains(".recovery-")).count());
            }
            assertArrayEquals(snapshot, Files.readAllBytes(directory.resolve("snapshot.json")));
            assertArrayEquals(uncertain, Files.readAllBytes(directory.resolve("data.wal")));
            assertThrows(StorageException.class, () -> store.put("later", "unsafe"));
            failRecovery.set(false);
            store.checkpoint();
            assertTrue(WalStorage.readContents(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                    STRINGS, WalDialect.AWS_CBOR).isEmpty());
            store.put("revoked", "again");
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("failed", "again"))));
            store.delete("revoked");
            failSync.set(false);
            store.checkpoint();
            try (Stream<Path> files = Files.list(directory)) {
                assertEquals(2, files.filter(path -> path.getFileName().toString().contains(".recovery-")).count());
            }
        } finally {
            failRecovery.set(false);
            store.shutdown();
        }
    }

    @Test
    void recoveryLogReplaysCorrectlyBeforeTheSnapshotIsReplaced() throws IOException {
        AtomicBoolean failSync = new AtomicBoolean();
        AtomicBoolean interruptAfterPublication = new AtomicBoolean(true);
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic sync and rollback failure");
                    }
                    channel.force(true);
                }) {
            @Override
            void replaceRecoveryLog(byte[] payload) throws IOException {
                super.replaceRecoveryLog(payload);
                if (interruptAfterPublication.get()) {
                    throw new IOException("interrupted after atomic log publication");
                }
            }
        };
        store.load();
        try {
            store.put("revoked", "credential");
            store.put("keep", "old");
            store.checkpoint();
            byte[] snapshot = Files.readAllBytes(directory.resolve("snapshot.json"));
            store.put("added", "value");
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("keep", "failed"))));
            store.delete("revoked");
            failSync.set(false);
            assertThrows(StorageException.class, store::checkpoint);
            assertArrayEquals(snapshot, Files.readAllBytes(directory.resolve("snapshot.json")));
            assertEquals(Map.of("keep", "old", "added", "value"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                            STRINGS, WalDialect.AWS_CBOR));
            interruptAfterPublication.set(false);
            store.checkpoint();
        } finally {
            interruptAfterPublication.set(false);
            store.shutdown();
        }
    }

    @Test
    void recoveryDiscardsAnUnpublishedPutEvenWhenItsCompleteRecordReachedTheLog() throws Exception {
        WalStorage<String, String> store = store();
        store.load();
        Path log = directory.resolve("data.wal");
        Path retained = directory.resolve("in-flight.wal");
        try {
            store.put("keep", "old");
            store.put("revoked", "credential");
            store.checkpoint();
            replaceWriter(store, new DataOutputStream(OutputStream.nullOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    Files.write(log, Arrays.copyOfRange(bytes, offset, offset + length),
                            StandardOpenOption.APPEND);
                    Files.move(log, retained);
                    Files.createDirectory(log);
                    throw new IOException("complete record written but rollback path unavailable");
                }
            });
            assertThrows(StorageException.class, () -> store.put("keep", "failed"));
            Files.delete(log);
            Files.move(retained, log);
            assertEquals("old", store.get("keep").orElseThrow());
            assertEquals("failed", WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS,
                    WalDialect.AWS_CBOR).get("keep"));
            store.deleteDurably("revoked");
            assertEquals(Map.of("keep", "old"),
                    WalStorage.readContents(directory.resolve("snapshot.json"), log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "directory", "null", "malformed"})
    void recoveryDistinguishesAMissingSnapshotFromAnUnreadableOne(String kind) throws IOException {
        AtomicBoolean failSync = new AtomicBoolean();
        Path snapshot = directory.resolve("snapshot.json");
        Path log = directory.resolve("data.wal");
        WalStorage<String, String> store = new WalStorage<>(snapshot, log, STRINGS, Long.MAX_VALUE,
                WalDialect.AWS_CBOR, channel -> {
                    if (failSync.get()) {
                        throw new IOException("synthetic sync and rollback failure");
                    }
                    channel.force(true);
                });
        store.load();
        try {
            store.put("keep", "old");
            store.put("revoked", "credential");
            failSync.set(true);
            assertThrows(StorageException.class, () -> store.apply(StorageBatch.puts(Map.of("keep", "failed"))));
            store.delete("revoked");
            failSync.set(false);
            byte[] uncertain = Files.readAllBytes(log);
            if (!kind.equals("missing")) {
                if (kind.equals("directory")) {
                    Files.createDirectory(snapshot);
                } else {
                    Files.writeString(snapshot, kind.equals("null") ? "null" : "not JSON");
                }
                assertThrows(StorageException.class, store::checkpoint);
                assertArrayEquals(uncertain, Files.readAllBytes(log));
                Files.delete(snapshot);
            }
            store.checkpoint();
            assertEquals(Map.of("keep", "old"), WalStorage.readContents(snapshot, log, STRINGS, WalDialect.AWS_CBOR));
        } finally {
            store.shutdown();
        }
    }

    @Test
    void ordinaryWritesReuseTheBufferedWriterWhileAtomicBatchesForceTheLog() throws Exception {
        AtomicInteger syncs = new AtomicInteger();
        WalStorage<String, String> store = new WalStorage<>(directory.resolve("snapshot.json"),
                directory.resolve("data.wal"), STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR, channel -> {
                    channel.force(true);
                    syncs.incrementAndGet();
                });
        store.load();
        try {
            DataOutputStream writer = currentWriter(store);
            store.put("keep", "old");
            assertEquals(0, syncs.get());
            store.put("keep", "new");
            store.put("added", "value");
            assertEquals(0, syncs.get());
            store.delete("added");
            assertEquals(0, syncs.get());
            assertSame(writer, currentWriter(store));
            store.apply(StorageBatch.puts(Map.of("batch", "value")));
            assertEquals(1, syncs.get());
            store.apply(StorageBatch.deletes(Set.of("batch")));
            assertEquals(2, syncs.get());
        } finally {
            store.shutdown();
        }
    }

    private void mutateAtomically(WalStorage<String, String> store, AtomicMutation mutation) {
        switch (mutation) {
            case PUT_ALL -> store.apply(StorageBatch.puts(Map.of("keep", "new", "added", "value")));
            case DELETE_ALL -> store.apply(StorageBatch.deletes(Set.of("keep")));
        }
    }

    private WalStorage<String, String> store() {
        return new WalStorage<>(directory.resolve("snapshot.json"), directory.resolve("data.wal"),
                STRINGS, Long.MAX_VALUE, WalDialect.AWS_CBOR);
    }

    private void mutate(WalStorage<String, String> store, Mutation mutation) {
        switch (mutation) {
            case PUT -> store.put("keep", "new");
            case PUT_ALL -> store.putAll(Map.of("keep", "new", "added", "value"));
        }
    }

    private void assertOldValue(WalStorage<String, String> store) {
        assertEquals("old", store.get("keep").orElseThrow());
        assertTrue(store.get("added").isEmpty());
    }

    private static void assertReleased(StorageException failure) {
        assertEquals("WAL writer is not open", failure.getMessage());
        assertTrue(failure.getCause().getMessage().contains("released"), failure.getCause().getMessage());
    }

    private DataOutputStream currentWriter(WalStorage<?, ?> store) throws Exception {
        Field field = WalStorage.class.getDeclaredField("walWriter");
        field.setAccessible(true);
        return (DataOutputStream) field.get(store);
    }

    private void replaceWriter(WalStorage<?, ?> store, DataOutputStream replacement) throws Exception {
        Field field = WalStorage.class.getDeclaredField("walWriter");
        field.setAccessible(true);
        ((DataOutputStream) field.get(store)).close();
        field.set(store, replacement);
    }

    private ReentrantReadWriteLock compactionLock(WalStorage<?, ?> store) throws Exception {
        Field field = WalStorage.class.getDeclaredField("compactionLock");
        field.setAccessible(true);
        return (ReentrantReadWriteLock) field.get(store);
    }

    /** A value whose deserialization pauses until the test resumes it, so a test can hold a load at its first read. */
    public static class PausingValue {
        static volatile CountDownLatch paused = new CountDownLatch(0);
        static volatile CountDownLatch resume = new CountDownLatch(0);
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) throws InterruptedException {
            paused.countDown();
            resume.await(30, TimeUnit.SECONDS);
            this.value = value;
        }
    }

    public static class BrokenValue {
        public String getValue() {
            throw new IllegalStateException("synthetic serialization failure");
        }
    }
}
