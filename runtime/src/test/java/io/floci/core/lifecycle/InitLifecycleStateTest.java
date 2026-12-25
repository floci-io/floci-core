package io.floci.core.lifecycle;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InitLifecycleStateTest {

    @Test
    void phasesAreMarkedAndScriptsKeptPerPhaseInOrder() {
        InitLifecycleState state = new InitLifecycleState();
        assertFalse(state.isBootCompleted());

        state.markBootCompleted();
        state.addScript(InitializationHook.READY, "/hooks/ready.d/a.sh", "SUCCESSFUL", 0);
        state.addScript(InitializationHook.READY, "/hooks/ready.d/b.sh", "ERROR", 2);

        assertTrue(state.isBootCompleted());
        assertFalse(state.isReadyCompleted());
        assertEquals(List.of(new InitLifecycleState.ScriptRecord("/hooks/ready.d/a.sh", "SUCCESSFUL", 0),
                new InitLifecycleState.ScriptRecord("/hooks/ready.d/b.sh", "ERROR", 2)),
                state.getScripts(InitializationHook.READY));
        assertEquals(List.of(), state.getScripts(InitializationHook.BOOT));
        assertThrows(UnsupportedOperationException.class,
                () -> state.getScripts(InitializationHook.READY).add(null));
    }
}
