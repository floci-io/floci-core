package io.floci.core.lifecycle;

import io.floci.core.config.CoreInitHooksConfig;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InitializationHookTest {

    @Test
    void theRootIsTheConfiguredDirectoryOrTheEmulatorsDefault() {
        assertEquals("/srv/hooks", InitializationHook.root(hooks(Optional.of("/srv/hooks"))));
        assertEquals(new File("/etc/floci-test/init").getPath(), InitializationHook.root(hooks(Optional.empty())));
    }

    @Test
    void eachPhaseReadsItsSubdirectoriesUnderTheRoot() {
        assertEquals(List.of(new File("/srv/hooks/boot.d")), InitializationHook.BOOT.getPrimaryPaths("/srv/hooks"));
        assertEquals(List.of(new File("/srv/hooks/stop.d"), new File("/srv/hooks/shutdown.d")),
                InitializationHook.STOP.getPrimaryPaths("/srv/hooks"));
        assertEquals("startup", InitializationHook.START.getName());
        assertEquals("start", InitializationHook.START.getResponseKey());
    }

    @Test
    void compatibilityRootsComeFromTheEmulatorsIdentity() {
        assertEquals(List.of(new File("/etc/compat/init/shutdown.d")), InitializationHook.STOP.getCompatPaths());
        assertEquals(List.of(new File("/etc/compat/init/ready.d")), InitializationHook.READY.getCompatPaths());
    }

    private static CoreInitHooksConfig hooks(Optional<String> dir) {
        return new CoreInitHooksConfig() {
            @Override
            public Optional<String> dir() {
                return dir;
            }

            @Override
            public String shellExecutable() {
                return "/bin/sh";
            }

            @Override
            public long timeoutSeconds() {
                return 30;
            }

            @Override
            public long shutdownGracePeriodSeconds() {
                return 2;
            }
        };
    }
}
