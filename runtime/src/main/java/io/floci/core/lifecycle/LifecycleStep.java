package io.floci.core.lifecycle;

import java.util.Comparator;
import java.util.Objects;

/**
 * One step of the startup, the shutdown or the work after the HTTP server started: where it runs, the name it is known
 * by, and what it does.
 *
 * @param order where the step runs, ascending; a {@link StartupOrder} or {@link ShutdownOrder} value, or an offset from
 *     one
 * @param name breaks a tie between two steps of one order, and names the step in the log when it fails
 * @param action the work
 */
public record LifecycleStep(int order, String name, Runnable action) {

    /** The order steps run in: by {@link #order()}, then by {@link #name()}. */
    static final Comparator<LifecycleStep> RUN_ORDER =
            Comparator.comparingInt(LifecycleStep::order).thenComparing(LifecycleStep::name);

    public LifecycleStep {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(action, "action");
    }
}
