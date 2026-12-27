package io.floci.core.lifecycle;

import io.floci.core.config.FlociCoreConfig;
import io.floci.core.lifecycle.InitLifecycleState.ScriptRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class InitializationHooksRunnerTest {

    @TempDir
    Path root;

    private final HookScriptExecutor executor = mock(HookScriptExecutor.class);
    private final InitLifecycleState state = new InitLifecycleState();
    private Path ready;

    @BeforeEach
    void createPhaseDirectory() throws IOException {
        ready = Files.createDirectories(root.resolve("ready.d"));
    }

    @Test
    void scriptsRunInFileNameOrderAndAreRecorded() throws Exception {
        File third = script(ready, "20-third.sh");
        File first = script(ready, "10-first.sh");
        File second = script(ready, "15-second.py");
        script(ready, "README.txt");

        linux().run(InitializationHook.READY);

        InOrder order = inOrder(executor);
        order.verify(executor).run(first);
        order.verify(executor).run(second);
        order.verify(executor).run(third);
        order.verifyNoMoreInteractions();
        assertEquals(List.of(successful(first), successful(second), successful(third)),
                state.getScripts(InitializationHook.READY));
    }

    @Test
    void bothStopDirectoriesAreRead() throws Exception {
        File stop = script(Files.createDirectories(root.resolve("stop.d")), "01-a.sh");
        File shutdown = script(Files.createDirectories(root.resolve("shutdown.d")), "02-b.sh");

        linux().run(InitializationHook.STOP);

        InOrder order = inOrder(executor);
        order.verify(executor).run(stop);
        order.verify(executor).run(shutdown);
    }

    @Test
    void theFirstFailureStopsThePhaseAndIsRecordedWithItsExitCode() throws Exception {
        File first = script(ready, "10-first.sh");
        File failing = script(ready, "20-failing.sh");
        File never = script(ready, "30-never-runs.sh");
        IllegalStateException failure = new IllegalStateException("Hook script failed: 20-failing.sh exited with code 127");
        doThrow(failure).when(executor).run(failing);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> linux().run(InitializationHook.READY)));

        verify(executor, never()).run(never);
        assertEquals(List.of(successful(first), new ScriptRecord(failing.getAbsolutePath(), "error", 127)),
                state.getScripts(InitializationHook.READY));
    }

    @Test
    void aTimeoutIsRecordedWithExitCodeOne() throws Exception {
        File slow = script(ready, "10-slow.sh");
        doThrow(new IllegalStateException("Hook script timed out after 30 seconds: 10-slow.sh")).when(executor).run(slow);

        assertThrows(IllegalStateException.class, () -> linux().run(InitializationHook.READY));

        assertEquals(List.of(new ScriptRecord(slow.getAbsolutePath(), "error", 1)),
                state.getScripts(InitializationHook.READY));
    }

    @Test
    void anIoFailureAndAnInterruptionPropagate() throws Exception {
        File script = script(ready, "10-bootstrap.sh");
        IOException io = new IOException("Cannot execute hook script");
        InterruptedException interrupted = new InterruptedException("Hook execution interrupted");
        doThrow(io).doThrow(interrupted).when(executor).run(script);

        assertSame(io, assertThrows(IOException.class, () -> linux().run(InitializationHook.READY)));
        assertSame(interrupted, assertThrows(InterruptedException.class, () -> linux().run(InitializationHook.READY)));
    }

    @Test
    void aScriptThatCannotStartIsRecorded() throws Exception {
        File script = script(ready, "10-bootstrap.sh");
        doThrow(new IOException("Cannot run program")).when(executor).run(script);

        assertThrows(IOException.class, () -> linux().run(InitializationHook.READY));

        assertEquals(List.of(new ScriptRecord(script.getAbsolutePath(), "error", 1)),
                state.getScripts(InitializationHook.READY));
    }

    @Test
    void aDirectoryNamedLikeAScriptIsIgnoredAndALinkToAScriptRuns(@TempDir Path elsewhere) throws Exception {
        Files.createDirectory(ready.resolve("10-nested.sh"));
        Path link = Files.createSymbolicLink(ready.resolve("20-link.sh"), script(elsewhere, "seed.sh").toPath());

        linux().run(InitializationHook.READY);

        verify(executor).run(link.toFile());
        verifyNoMoreInteractions(executor);
    }

    @Test
    void aPhaseWithoutScriptsRunsNothing() throws Exception {
        // ready.d is empty, boot.d does not exist, start.d is a file.
        Files.createFile(root.resolve("start.d"));

        for (InitializationHook hook : List.of(InitializationHook.READY, InitializationHook.BOOT, InitializationHook.START)) {
            assertFalse(linux().hasHooks(hook));
            linux().run(hook);
        }

        verifyNoInteractions(executor);
    }

    @Test
    void aPrimaryScriptShadowsTheCompatibilityOneOfTheSameName(@TempDir Path compat) throws Exception {
        File primary = script(ready, "01-seed.sh");
        script(compat, "01-seed.sh");
        File extra = script(compat, "02-extra.sh");
        InitializationHook hook = hook(List.of(ready.toFile()), List.of(compat.toFile()));

        linux().run(hook);

        InOrder order = inOrder(executor);
        order.verify(executor).run(primary);
        order.verify(executor).run(extra);
        order.verifyNoMoreInteractions();
    }

    @Test
    void aScriptInACompatibilityDirectoryAloneCounts(@TempDir Path compat) throws Exception {
        script(compat, "01-setup.sh");

        assertTrue(linux().hasHooks(hook(List.of(), List.of(compat.toFile()))));
    }

    @Test
    void windowsRunsNativeScriptsInAnyCaseAndSkipsShell() throws Exception {
        File powershell = script(ready, "01-seed.ps1");
        File batch = script(ready, "02-SETUP.BAT");
        File shell = script(ready, "03-seed.sh");

        runner("Windows 11", "/bin/sh").run(InitializationHook.READY);

        verify(executor).run(powershell);
        verify(executor).run(batch);
        verify(executor, never()).run(shell);
    }

    @Test
    void windowsRunsShellScriptsWithAConfiguredShell() throws Exception {
        File shell = script(ready, "01-seed.sh");

        runner("Windows 11", "C:/Program Files/Git/bin/bash.exe").run(InitializationHook.READY);

        verify(executor).run(shell);
    }

    @Test
    void unixIgnoresWindowsScripts() throws Exception {
        script(ready, "01-seed.ps1");

        linux().run(InitializationHook.READY);

        verifyNoInteractions(executor);
    }

    @Test
    void realScriptsRunInTheirDirectoryUntilOneFails() throws Exception {
        Files.writeString(ready.resolve("10-bootstrap.sh"), "echo bootstrap >> output.txt\n");
        Files.writeString(ready.resolve("20-create-queue.sh"), "exit 42\n");
        Files.writeString(ready.resolve("30-seed-data.sh"), "echo seed-data >> output.txt\n");
        FlociCoreConfig config = config("/bin/sh");
        InitializationHooksRunner runner = new InitializationHooksRunner(new HookScriptExecutor(config), state, config);

        assertThrows(IllegalStateException.class, () -> runner.run(InitializationHook.READY));

        assertEquals(List.of("bootstrap"), Files.readAllLines(ready.resolve("output.txt")));
        assertEquals(List.of(0, 42), state.getScripts(InitializationHook.READY).stream()
                .map(ScriptRecord::returnCode).toList());
    }

    private InitializationHooksRunner linux() {
        return runner("Linux", "/bin/sh");
    }

    private InitializationHooksRunner runner(String osName, String shell) {
        return new InitializationHooksRunner(executor, state, config(shell), osName);
    }

    private FlociCoreConfig config(String shell) {
        FlociCoreConfig config = mock(FlociCoreConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.initHooks().dir()).thenReturn(Optional.of(root.toString()));
        when(config.initHooks().shellExecutable()).thenReturn(shell);
        when(config.initHooks().timeoutSeconds()).thenReturn(30L);
        return config;
    }

    private static InitializationHook hook(List<File> primary, List<File> compat) {
        InitializationHook hook = mock(InitializationHook.class);
        when(hook.getName()).thenReturn("ready");
        when(hook.getPrimaryPaths(Mockito.anyString())).thenReturn(primary);
        when(hook.getCompatPaths()).thenReturn(compat);
        return hook;
    }

    private static File script(Path directory, String name) throws IOException {
        return Files.createFile(directory.resolve(name)).toFile();
    }

    private static ScriptRecord successful(File script) {
        return new ScriptRecord(script.getAbsolutePath(), "successful", 0);
    }
}
