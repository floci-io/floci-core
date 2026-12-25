package io.floci.core.docker;

/**
 * Implemented by services that start Docker containers whose lifetime is bound to the emulator process (function
 * runtimes, tasks, instances, build or job containers). The emulator runs every implementation on shutdown, before the
 * final storage flush, so state changed while stopping is still saved, and on a state reset, which wipes the state those
 * containers were started against. A {@code @PreDestroy} alone is not enough for shutdown: bean destruction runs after
 * the shutdown observers, when the storage flush has already stopped.
 *
 * <p>Implementations must be idempotent; they may also be called from {@code @PreDestroy} as a fallback. One that shuts
 * down its own executor here must also implement {@link io.floci.core.lifecycle.Resettable} and replace that executor in
 * {@code afterReset()}, because a reset runs this hook too.
 */
public interface ContainerTeardown {

    /**
     * Tells this teardown that the coming {@link #beginTeardown()} and {@link #stopManagedContainers()} are the
     * process shutdown, not a reset: nothing can end a use that is still running once the process exits. Called on
     * every teardown before any of them is prepared.
     */
    default void beginShutdown() {
    }

    /** Prevents new work before any service starts draining its containers. */
    default void beginTeardown() {
    }

    /** Stops the containers this service started. */
    void stopManagedContainers();

    /**
     * Where this teardown runs among the others: in ascending order, those of one order as CDI lists them. One whose
     * containers others' containers use runs after them, so theirs are stopped first and do not fail against it.
     */
    default int teardownOrder() {
        return 0;
    }
}
