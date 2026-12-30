package io.floci.core.lifecycle;

/**
 * The phases of the emulator's startup, as {@link StartupHook#startupOrder()} values in ascending order.
 *
 * <p>Each phase owns the values from its constant up to the next one. The lifecycle's own steps sit at fixed values
 * ({@link #STORAGE_LOAD}, {@link #READY}, and offsets of 10 inside {@link #BOOT}), so a hook placed with these
 * constants runs at a known point relative to them. Steps inside a phase are spaced by 10 to leave room for later
 * ones.
 */
public final class StartupOrder {

    /** BOOT init hooks, then the checks that must pass before any persisted state is read. */
    public static final int BOOT = 1_000;

    /** Loads persisted state from disk into every store. */
    public static final int STORAGE_LOAD = 2_000;

    /** In-process repair of the loaded state: indexes, orphaned sessions, abandoned executions. */
    public static final int STATE_RECOVERY = 3_000;

    /** Backends that state is read from, started before anything consumes them. */
    public static final int BACKENDS = 4_000;

    /** Consumers that read a backend or a queue and resume from their stored checkpoints. */
    public static final int STREAM_CONSUMERS = 5_000;

    /**
     * Brings back the runtime behind persisted resources: containers, proxies, data planes. A resource
     * that registers with another one restores after it, such as container tasks that register as load balancer
     * targets, after the load balancers. A server those containers need while they start also starts here, right
     * before them.
     */
    public static final int RUNTIME_RESTORE = 6_000;

    /** The side servers containers call into, such as a credentials server. */
    public static final int SERVERS = 7_000;

    /**
     * Marks the emulator ready, unless start or ready init hooks defer that to the HTTP server's start. Always last.
     */
    public static final int READY = 8_000;

    private StartupOrder() {
    }
}
