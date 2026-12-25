package io.floci.core.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A backend of an emulator's own that runs a background worker, as a registered store may, and records the lifecycle
 * calls it gets.
 */
final class WorkerBackend extends InMemoryStorage<String, String> implements StorageWorkers {

    /** How {@link #stopWorkers()} answers. */
    enum Stop {
        /** Stops the worker. */
        STOPS,
        /** Leaves the worker running and reports that it still runs. */
        REFUSES,
        /** Leaves the worker running and throws. */
        THROWS,
        /** Leaves the worker running and throws an {@link Error}. */
        THROWS_ERROR,
        /** Leaves the worker running and throws the load failure again, the same instance. */
        RETHROWS_LOAD_FAILURE
    }

    final List<String> calls = new ArrayList<>();
    final AtomicInteger runs = new AtomicInteger();
    private final ScheduledExecutorService worker =
            StorageFiles.scheduleEvery("test-registered-worker", 10L, runs::incrementAndGet);
    private final Throwable loadFailure;
    private volatile Stop stop;
    private volatile boolean statusFails;
    private String equalityKey;

    WorkerBackend(Stop stop) {
        this(stop, null);
    }

    /** A backend whose load throws {@code loadFailure}, a {@link RuntimeException} or an {@link Error}. */
    WorkerBackend(Stop stop, Throwable loadFailure) {
        this.stop = stop;
        this.loadFailure = loadFailure;
    }

    /** Changes how later {@link #stopWorkers()} calls answer, so a test can free what it held. */
    void stopAs(Stop stop) {
        this.stop = stop;
    }

    /** Makes {@link #workersStopped()} throw until {@code fails} is false again. */
    void statusFails(boolean fails) {
        this.statusFails = fails;
    }

    /** Makes this backend equal to every other one given the same {@code key}, as a value-like backend may be. */
    WorkerBackend equalTo(String key) {
        this.equalityKey = key;
        return this;
    }

    @Override
    public void load() {
        calls.add("load");
        if (loadFailure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (loadFailure instanceof Error error) {
            throw error;
        }
    }

    @Override
    public void flush() {
        calls.add("flush");
    }

    @Override
    public boolean stopWorkers() {
        calls.add("stopWorkers");
        return switch (stop) {
            case STOPS -> StorageFiles.stop(worker);
            case REFUSES -> false;
            case THROWS -> throw new IllegalStateException("synthetic stop failure");
            case THROWS_ERROR -> throw new AssertionError("synthetic stop error");
            case RETHROWS_LOAD_FAILURE -> throw (RuntimeException) loadFailure;
        };
    }

    @Override
    public boolean workersStopped() {
        if (statusFails) {
            throw new IllegalStateException("synthetic status failure");
        }
        return worker.isTerminated();
    }

    @Override
    public boolean equals(Object other) {
        if (equalityKey == null) {
            return this == other;
        }
        return other instanceof WorkerBackend backend && equalityKey.equals(backend.equalityKey);
    }

    @Override
    public int hashCode() {
        return equalityKey == null ? System.identityHashCode(this) : Objects.hash(equalityKey);
    }
}
