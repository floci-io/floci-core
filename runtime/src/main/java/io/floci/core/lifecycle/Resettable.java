package io.floci.core.lifecycle;

/**
 * Services with runtime state cleared by an emulator reset. Storage is wiped before {@link #clear()}, so
 * {@code clear()} can recreate bootstrap data. Background publishers may additionally quiesce before the wipe and
 * resume afterwards. Hooks must release their locks before returning: the reset never holds the storage factory's
 * monitor while calling them.
 */
public interface Resettable {

    /**
     * Throw to refuse an emulator-wide reset. Runs on every service before anything is stopped or cleared, so a
     * refusal leaves all state intact.
     */
    default void checkReset() {
    }

    /** Releases reservations made by {@link #checkReset()} if this or a later check refuses the reset. */
    default void cancelResetCheck() {
    }

    /** Stops accepting work and drains active writes before any storage is cleared. */
    default void beforeReset() {
    }

    /** Clears this service's runtime state. */
    void clear();

    /**
     * Resumes after a reset, including when a storage or {@code clear()} step failed or an earlier service's
     * {@link #beforeReset()} threw, so this may run without a preceding {@code beforeReset()} call.
     */
    default void afterReset() {
    }
}
