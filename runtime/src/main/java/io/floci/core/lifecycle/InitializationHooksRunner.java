package io.floci.core.lifecycle;

import io.floci.core.config.FlociCoreConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.File;
import java.io.FilenameFilter;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the scripts of an init-hook phase in file-name order, stops at the first that fails, and records each in
 * {@link InitLifecycleState}. Which files count as scripts depends on the platform: {@code .sh} and {@code .py} on Linux
 * and macOS; {@code .ps1}, {@code .cmd}, {@code .bat} and {@code .py} on Windows, with {@code .sh} only when
 * {@code init-hooks.shell-executable} names another shell than {@code /bin/sh}.
 */
@ApplicationScoped
public class InitializationHooksRunner {

    private static final Logger LOG = Logger.getLogger(InitializationHooksRunner.class);

    private final HookScriptExecutor hookScriptExecutor;
    private final InitLifecycleState initLifecycleState;
    private final String hooksRoot;
    private final FilenameFilter scriptFileFilter;
    private final Set<String> warnedSkips = ConcurrentHashMap.newKeySet();

    @Inject
    public InitializationHooksRunner(final HookScriptExecutor hookScriptExecutor,
                                     final InitLifecycleState initLifecycleState,
                                     final FlociCoreConfig config) {
        this(hookScriptExecutor, initLifecycleState, config, System.getProperty("os.name", ""));
    }

    InitializationHooksRunner(final HookScriptExecutor hookScriptExecutor,
                              final InitLifecycleState initLifecycleState,
                              final FlociCoreConfig config,
                              final String osName) {
        this.hookScriptExecutor = hookScriptExecutor;
        this.initLifecycleState = initLifecycleState;
        this.hooksRoot = InitializationHook.root(config.initHooks());
        boolean windows = HookScripts.isWindows(osName);
        String shell = config.initHooks().shellExecutable();
        this.scriptFileFilter = (dir, name) -> runnable(dir, name, windows, shell);
    }

    /**
     * Whether a file in a hook directory runs here. Windows script types are ignored without a word
     * on Linux and macOS; a {@code .sh} hook Windows cannot run is warned about once per file, not
     * on every directory listing.
     */
    private boolean runnable(File dir, String name, boolean windows, String shell) {
        if (!HookScripts.isScript(name, windows) || !new File(dir, name).isFile()) {
            return false;
        }
        if (HookScripts.canRun(name, windows, shell)) {
            return true;
        }
        if (windows && warnedSkips.add(new File(dir, name).getAbsolutePath())) {
            LOG.warnv("Skipping hook script {0}: it cannot run on this platform (shell {1})", name, shell);
        }
        return false;
    }

    /** Whether the phase has a script to run. */
    public boolean hasHooks(final InitializationHook hook) {
        return !findMergedScripts(hook).isEmpty();
    }

    /**
     * Runs the phase's scripts, if any.
     *
     * @throws IllegalStateException when a script fails or times out; the ones after it do not run
     */
    public void run(final InitializationHook hook) throws IOException, InterruptedException {
        final List<File> scripts = findMergedScripts(hook);
        if (!scripts.isEmpty()) {
            LOG.infov("Running {0} hook with {1} script(s): {2}",
                    hook.getName(), scripts.size(),
                    scripts.stream().map(File::getAbsolutePath).toList());
            for (final File script : scripts) {
                LOG.infov("Executing {0} hook script: {1}", hook.getName(), script.getAbsolutePath());
                try {
                    hookScriptExecutor.run(script);
                    initLifecycleState.addScript(hook, script.getAbsolutePath(), "successful", 0);
                } catch (IllegalStateException e) {
                    initLifecycleState.addScript(hook, script.getAbsolutePath(), "error", parseExitCode(e));
                    throw e;
                } catch (IOException e) {
                    // The interpreter could not be started, so there is no exit code to report.
                    initLifecycleState.addScript(hook, script.getAbsolutePath(), "error", 1);
                    throw e;
                }
            }
        }
    }

    private static int parseExitCode(IllegalStateException e) {
        String msg = e.getMessage();
        if (msg != null && msg.contains("exited with code ")) {
            try {
                return Integer.parseInt(msg.substring(msg.lastIndexOf(' ') + 1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 1;
    }

    /**
     * Merges scripts from all primary paths and then the emulator's compatibility paths.
     * First occurrence of a filename wins; merged list is sorted lexicographically.
     */
    private List<File> findMergedScripts(final InitializationHook hook) {
        final Map<String, File> merged = new LinkedHashMap<>();
        for (final File dir : hook.getPrimaryPaths(hooksRoot)) {
            collectScripts(hook.getName(), dir, merged);
        }
        for (final File dir : hook.getCompatPaths()) {
            collectScripts(hook.getName(), dir, merged);
        }
        return merged.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();
    }

    private void collectScripts(final String hookName, final File dir,
                                       final Map<String, File> target) {
        if (!dir.exists()) {
            LOG.debugv("{0} hook directory does not exist: {1}", hookName, dir.getAbsolutePath());
            return;
        }
        if (!dir.isDirectory()) {
            LOG.warnv("{0} hook path is not a directory: {1}", hookName, dir.getAbsolutePath());
            return;
        }
        final File[] scripts = dir.listFiles(scriptFileFilter);
        if (scripts == null || scripts.length == 0) {
            LOG.debugv("No {0} hook scripts found in {1}", hookName, dir.getAbsolutePath());
            return;
        }
        for (final File script : scripts) {
            if (target.putIfAbsent(script.getName(), script) == null) {
                LOG.debugv("Found {0} hook script: {1}", hookName, script.getAbsolutePath());
            } else {
                LOG.debugv("Skipping {0} (shadowed by higher-priority path)", script.getAbsolutePath());
            }
        }
    }
}
