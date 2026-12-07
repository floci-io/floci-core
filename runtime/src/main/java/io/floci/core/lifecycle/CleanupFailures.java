package io.floci.core.lifecycle;

/** Collects cleanup failures while preserving the first one. */
public final class CleanupFailures {
    private CleanupFailures() {
    }

    public static RuntimeException append(RuntimeException first, RuntimeException next) {
        if (first == null) {
            return next;
        }
        if (first != next) {
            first.addSuppressed(next);
        }
        return first;
    }
}
