package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

class PersistentStorageConcurrencyTest {

    @TempDir
    Path tempDir;

    private PersistentStorage<String, TestValue> storage() {
        return new PersistentStorage<>(tempDir.resolve("store.json"), new TypeReference<>() {});
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,false", "false,false,true", "false,true,false", "false,true,true",
        "true,false,false", "true,false,true", "true,true,false", "true,true,true"
    })
    void readsWaitForPutToCommitOrRollBack(boolean batch, boolean existing, boolean fail) throws Exception {
        var store = storage();
        var previous = new TestValue("old", null);
        if (existing) {
            store.put("key", previous);
        }
        var gate = new SerializationGate(fail);
        var next = new TestValue("new", gate);
        var writer = start(() -> {
            if (batch) {
                store.putAll(Map.of("key", next));
            } else {
                store.put("key", next);
            }
            return null;
        });
        try {
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS), "writer did not reach serialization");
            var get = start(() -> store.get("key").orElse(null));
            var keys = start(store::keys);
            var empty = start(store::isEmpty);
            var scan = start(() -> store.scan(key -> true));
            for (var reader : List.of(get, keys, empty, scan)) {
                awaitBlocked(reader);
            }
            gate.release.countDown();
            if (fail) {
                var failure = assertThrows(java.util.concurrent.ExecutionException.class, writer::result);
                assertInstanceOf(StorageException.class, failure.getCause());
            } else {
                writer.result();
            }
            TestValue expected = fail ? (existing ? previous : null) : next;
            assertSame(expected, get.result());
            assertEquals(expected == null ? Set.of() : Set.of("key"), keys.result());
            assertEquals(expected == null, empty.result());
            assertEquals(expected == null ? List.of() : List.of(expected), scan.result());
        } finally {
            gate.release.countDown();
        }
    }

    @Test
    void scanPredicateCanWaitForWriter() throws Exception {
        var store = storage();
        var previous = new TestValue("old", null);
        store.put("key", previous);
        var scan = start(() -> store.scan(key -> {
            var writer = start(() -> {
                store.put("key", new TestValue("new", null));
                return null;
            });
            try {
                writer.result();
            } catch (Exception e) {
                throw new AssertionError("predicate held the store lock", e);
            }
            return true;
        }));
        assertEquals(List.of(previous), scan.result());
        assertEquals("new", store.get("key").orElseThrow().getText());
    }

    @Test
    void applyKeepsOldSnapshotReadableUntilCommit() throws Exception {
        var store = storage();
        var previous = new TestValue("old", null);
        store.put("key", previous);
        var gate = new SerializationGate(false);
        var next = new TestValue("new", gate);
        var writer = start(() -> {
            store.apply(StorageBatch.of(Map.of("new", next), Set.of("key")));
            return null;
        });
        try {
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS), "writer did not reach serialization");
            var reader = start(() -> {
                assertSame(previous, store.get("key").orElseThrow());
                assertEquals(Set.of("key"), store.keys());
                assertFalse(store.isEmpty());
                assertEquals(List.of(previous), store.scan(key -> true));
                return null;
            });
            reader.result();
        } finally {
            gate.release.countDown();
        }
        writer.result();
        assertEquals(Set.of("new"), store.keys());
        assertSame(next, store.get("new").orElseThrow());
    }

    private static void awaitBlocked(Worker<?> worker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!worker.task().isDone() && worker.thread().getState() != Thread.State.BLOCKED
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertEquals(Thread.State.BLOCKED, worker.thread().getState(), "reader must wait for the writer");
    }

    private static <T> Worker<T> start(Callable<T> action) {
        var task = new FutureTask<>(action);
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return new Worker<>(thread, task);
    }

    private record Worker<T>(Thread thread, FutureTask<T> task) {
        T result() throws Exception {
            return task.get(5, TimeUnit.SECONDS);
        }
    }

    public static final class TestValue {
        private final String text;
        private final SerializationGate gate;

        private TestValue(String text, SerializationGate gate) {
            this.text = text;
            this.gate = gate;
        }

        public String getText() {
            if (gate != null) {
                gate.serialize();
            }
            return text;
        }
    }

    private static final class SerializationGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final boolean fail;

        private SerializationGate(boolean fail) {
            this.fail = fail;
        }

        private void serialize() {
            entered.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new AssertionError("serialization gate timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            if (fail) {
                throw new IllegalStateException("deliberate serialization failure");
            }
        }
    }
}
