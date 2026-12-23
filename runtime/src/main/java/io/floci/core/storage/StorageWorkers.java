package io.floci.core.storage;

/**
 * A backend that runs background workers, such as a periodic flush or compaction, which write to the data directory
 * on their own.
 *
 * <p>{@link StorageFactory} stops them, without a final write, when a backend it created or
 * {@linkplain StorageFactory#register registered} fails to load, and when it
 * {@linkplain StorageFactory#releaseDataDirectory() releases the data directory}. The directory stays locked until
 * this process exits if one of them does not stop, so no worker of one factory writes into a directory another
 * emulator may own. {@link StorageFactory#workersStopped()} reports on every such backend.
 *
 * <p>{@link HybridStorage} and {@link WalStorage} implement it. A backend an emulator builds and registers itself
 * implements it when it starts workers of its own; its {@code shutdown} callback still runs after the final flush of
 * {@link StorageFactory#shutdownAll()}, which then stops its workers too. A backend also closes in
 * {@link #stopWorkers()} the files it would otherwise write, as {@link WalStorage} does its log: after a release its
 * {@code shutdown} callback does not run.
 */
public interface StorageWorkers {

    /**
     * Stops the background workers without a final write, letting a run in progress finish for a bounded time. Safe
     * to call more than once, and after the backend was shut down. A file-backed implementation must also fence
     * further writes and close its files before returning true: the factory can release the directory immediately.
     * A final flush belongs to graceful shutdown, before this method runs.
     *
     * @return whether every worker has exited, so none can still write
     */
    boolean stopWorkers();

    /** Whether every background worker has exited; true when none was started. */
    boolean workersStopped();
}
