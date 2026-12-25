package io.floci.core.lifecycle;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Which init-hook phases have completed, and the scripts each ran, for the {@code /_floci/init} endpoint. */
@ApplicationScoped
public class InitLifecycleState {

    /** One script a phase ran: its path, its final state and its exit code. */
    public record ScriptRecord(String script, String state, int returnCode) {
    }

    private volatile boolean bootCompleted;
    private volatile boolean startCompleted;
    private volatile boolean readyCompleted;
    private volatile boolean shutdownStarted;

    private final Map<InitializationHook, List<ScriptRecord>> scriptsByPhase = new EnumMap<>(InitializationHook.class);

    public void markBootCompleted() {
        bootCompleted = true;
    }

    public void markStartCompleted() {
        startCompleted = true;
    }

    public void markReadyCompleted() {
        readyCompleted = true;
    }

    public void markShutdownStarted() {
        shutdownStarted = true;
    }

    public boolean isBootCompleted() {
        return bootCompleted;
    }

    public boolean isStartCompleted() {
        return startCompleted;
    }

    public boolean isReadyCompleted() {
        return readyCompleted;
    }

    public boolean isShutdownStarted() {
        return shutdownStarted;
    }

    /** Records a script {@code hook} ran. */
    public synchronized void addScript(InitializationHook hook, String scriptPath, String state, int returnCode) {
        scriptsByPhase.computeIfAbsent(hook, k -> new ArrayList<>()).add(new ScriptRecord(scriptPath, state, returnCode));
    }

    /** The scripts {@code hook} ran, in order. */
    public synchronized List<ScriptRecord> getScripts(InitializationHook hook) {
        return List.copyOf(scriptsByPhase.getOrDefault(hook, List.of()));
    }
}
