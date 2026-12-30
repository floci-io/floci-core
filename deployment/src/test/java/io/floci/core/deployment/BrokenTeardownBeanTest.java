package io.floci.core.deployment;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.ContainerTeardowns;
import io.floci.core.identity.EmulatorIdentity;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Quarkus creates a singleton while its {@code Instance} is iterated and an application-scoped bean on its first call.
 * A teardown that cannot be created either way leaves the other containers' teardowns running.
 */
class BrokenTeardownBeanTest {

    private static final List<String> STOPPED = new CopyOnWriteArrayList<>();

    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(FlociCoreExtensionTest.AppIdentity.class, AppConfig.class,
                            BrokenSingleton.class, BrokenApplicationScoped.class, First.class, Second.class)
                    .addAsResource(new StringAsset(FlociCoreExtensionTest.AppIdentity.class.getName()),
                            "META-INF/services/" + EmulatorIdentity.class.getName()));

    @Inject
    Instance<ContainerTeardown> teardowns;

    @Test
    void theOtherTeardownsStillRun() {
        ContainerTeardowns.beginShutdown(teardowns, Logger.getLogger(BrokenTeardownBeanTest.class));
        ContainerTeardowns.stopAll(teardowns, Logger.getLogger(BrokenTeardownBeanTest.class));

        assertEquals(List.of("first", "second"), STOPPED);
    }

    @Singleton
    public static class BrokenSingleton implements ContainerTeardown {
        public BrokenSingleton() {
            throw new IllegalStateException("cannot be created");
        }

        @Override
        public void stopManagedContainers() {
            STOPPED.add("broken singleton");
        }
    }

    @ApplicationScoped
    public static class BrokenApplicationScoped implements ContainerTeardown {
        private final String name;

        BrokenApplicationScoped() {
            name = null;
        }

        @Inject
        public BrokenApplicationScoped(Logger ignored) {
            throw new IllegalStateException("cannot be created");
        }

        @Override
        public void stopManagedContainers() {
            STOPPED.add("broken application scoped " + name);
        }
    }

    @Singleton
    public static class First implements ContainerTeardown {
        @Override
        public void stopManagedContainers() {
            STOPPED.add("first");
        }
    }

    @ApplicationScoped
    public static class Second implements ContainerTeardown {
        @Override
        public void stopManagedContainers() {
            STOPPED.add("second");
        }

        @Override
        public int teardownOrder() {
            return 1;
        }
    }
}
