package io.floci.core.lifecycle;

import io.floci.core.config.CoreInitHooksConfig;
import io.floci.core.identity.EmulatorIdentities;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The phases init-hook scripts run in, and the directories each phase reads them from. The directories are
 * sub-directories of {@code init-hooks.dir} ({@link #root(CoreInitHooksConfig)}), then of the emulator's compatibility
 * roots ({@link io.floci.core.identity.EmulatorIdentity#compatInitHookRoots()}); the first script of a given file name
 * wins.
 */
public enum InitializationHook {

    BOOT("boot", "boot", List.of("boot.d"), List.of("boot.d")),
    START("startup", "start", List.of("start.d"), List.of("start.d")),
    READY("ready", "ready", List.of("ready.d"), List.of("ready.d")),
    STOP("shutdown", "shutdown", List.of("stop.d", "shutdown.d"), List.of("shutdown.d"));

    private final String name;
    private final String responseKey;
    private final List<String> primarySubdirs;
    private final List<String> compatSubdirs;

    InitializationHook(String name, String responseKey, List<String> primarySubdirs, List<String> compatSubdirs) {
        this.name = name;
        this.responseKey = responseKey;
        this.primarySubdirs = primarySubdirs;
        this.compatSubdirs = compatSubdirs;
    }

    /**
     * The init-hook root: {@code init-hooks.dir} when set, else the emulator's
     * {@link io.floci.core.identity.EmulatorIdentity#defaultInitHookRoot()}.
     */
    public static String root(CoreInitHooksConfig config) {
        return config.dir().orElseGet(() -> EmulatorIdentities.current().defaultInitHookRoot().toString());
    }

    /** The phase's name in log lines and script states. */
    public String getName() {
        return name;
    }

    /** The phase's key in the {@code /_floci/init} response body. */
    public String getResponseKey() {
        return responseKey;
    }

    /** The directories of this phase under {@code root}, in the order they are read. */
    public List<File> getPrimaryPaths(String root) {
        return primarySubdirs.stream().map(dir -> Path.of(root, dir).toFile()).toList();
    }

    /**
     * The directories of this phase under the emulator's compatibility roots, read only for file names not already
     * found in {@link #getPrimaryPaths(String)}. None for an emulator without compatibility roots.
     */
    public List<File> getCompatPaths() {
        List<File> paths = new ArrayList<>();
        for (Path compatRoot : EmulatorIdentities.current().compatInitHookRoots()) {
            for (String dir : compatSubdirs) {
                paths.add(compatRoot.resolve(dir).toFile());
            }
        }
        return List.copyOf(paths);
    }
}
