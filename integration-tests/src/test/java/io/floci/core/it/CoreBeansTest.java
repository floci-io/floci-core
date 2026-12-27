package io.floci.core.it;

import io.floci.core.config.FlociCoreConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.PortAllocator;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.storage.PersistentPathValidator;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The beans core provides are injectable without any setup by the application. */
@QuarkusTest
class CoreBeansTest {

    @Inject
    ContainerDetector containerDetector;

    @Inject
    InitLifecycleState initLifecycleState;

    @Inject
    FlociCoreConfig config;

    @Inject
    DockerHostResolver dockerHostResolver;

    @Inject
    PortAllocator portAllocator;

    @Inject
    InitializationHooksRunner initializationHooksRunner;

    @Inject
    PersistentPathValidator persistentPathValidator;

    @Test
    void theSharedBeansAreThere() {
        containerDetector.isRunningInContainer();
        assertFalse(initLifecycleState.isBootCompleted());
        // No Docker client in this application: the address and the port are worked out without one.
        assertFalse(dockerHostResolver.resolve().isBlank());
        int port = portAllocator.allocate(19900, 19999);
        assertFalse(portAllocator.markReserved(port));
        portAllocator.release(port);
        // The default stored services report the global mode, memory here: nothing is written.
        assertDoesNotThrow(persistentPathValidator::validateAtBoot);
        assertFalse(initializationHooksRunner.hasHooks(InitializationHook.BOOT));
        assertEquals(List.of(new File("/etc/floci-it/init/boot.d")),
                InitializationHook.BOOT.getPrimaryPaths(InitializationHook.root(config.initHooks())));
    }
}
