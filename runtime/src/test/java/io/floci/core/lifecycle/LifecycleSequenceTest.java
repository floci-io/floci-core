package io.floci.core.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Stubber;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LifecycleSequenceTest {

    /** Everything that ran, in order. */
    private final List<String> calls = new ArrayList<>();
    private final Logger log = mock(Logger.class);
    private final StorageFactory storage = mock(StorageFactory.class);
    private final PersistentPathValidator pathValidator = mock(PersistentPathValidator.class);
    private final InitializationHooksRunner scripts = mock(InitializationHooksRunner.class);
    private final InitLifecycleState state = new InitLifecycleState();

    private final List<ContainerTeardown> teardowns = new ArrayList<>();
    private final List<BannerContributor> banners = new ArrayList<>();
    private final List<StartupHook> startupHooks = new ArrayList<>();
    private final List<HttpStartedHook> httpStartedHooks = new ArrayList<>();
    private final List<ShutdownHook> shutdownHooks = new ArrayList<>();

    private LifecycleSequence sequence;

    @BeforeEach
    void setUp() throws Exception {
        recording("load").when(storage).loadAll();
        recording("flush").when(storage).flushAll();
        recording("storage shutdown").when(storage).shutdownAll();
        recording("path check").when(pathValidator).validateAtBoot();
        doAnswer(call -> calls.add("scripts " + call.getArgument(0))).when(scripts).run(any());
        doAnswer(call -> calls.add("log " + call.getArgument(0))).when(log).info(anyString());
        sequence = new LifecycleSequence(log, storage, pathValidator, scripts, state, beans(teardowns), beans(banners),
                beans(startupHooks), beans(httpStartedHooks), beans(shutdownHooks), () -> calls.add("ready"),
                () -> calls.add("exit"));
    }

    @Test
    void startsInPhaseOrderWhateverOrderCdiListsTheHooksIn() {
        startupHooks.add(startupHook("server", StartupOrder.SERVERS));
        startupHooks.add(startupHook("restore b", StartupOrder.RUNTIME_RESTORE));
        startupHooks.add(startupHook("restore a", StartupOrder.RUNTIME_RESTORE));
        startupHooks.add(startupHook("early", StartupOrder.BOOT + 15));
        banners.add(banner("second", 20, "second 1", "second 2"));
        banners.add(banner("first", 10, "first"));

        sequence.start(List.of(step("own seeding", StartupOrder.STATE_RECOVERY),
                step("own boot", StartupOrder.BOOT + 30)));

        assertEquals(List.of("log first", "log second 1", "log second 2", "scripts BOOT", "early", "path check",
                "own boot", "load", "own seeding", "restore a", "restore b", "server", "ready"), calls);
        assertTrue(state.isBootCompleted());
        assertTrue(state.isStartCompleted());
        assertTrue(state.isReadyCompleted());
    }

    @Test
    void aFailingStartupStepFailsTheStartupBeforeTheLaterSteps() {
        IllegalStateException failure = new IllegalStateException("boom");
        doThrow(failure).when(storage).loadAll();
        startupHooks.add(startupHook("restore", StartupOrder.RUNTIME_RESTORE));

        assertSame(failure, assertThrows(IllegalStateException.class, () -> sequence.start(List.of())));

        assertEquals(List.of("scripts BOOT", "path check"), calls);
        assertFalse(state.isReadyCompleted());
    }

    @Test
    void aFailingBootScriptFailsTheStartupBeforeStorageLoads() throws Exception {
        doThrow(new IOException("no shell")).when(scripts).run(InitializationHook.BOOT);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> sequence.start(List.of()));

        assertEquals("Boot hook execution failed", failure.getMessage());
        assertEquals(List.of(), calls);
        assertFalse(state.isBootCompleted());
    }

    @Test
    void anInterruptedBootScriptFailsTheStartupAndKeepsTheInterrupt() throws Exception {
        doThrow(new InterruptedException()).when(scripts).run(InitializationHook.BOOT);

        assertThrows(IllegalStateException.class, () -> sequence.start(List.of()));

        assertTrue(Thread.interrupted());
    }

    @Test
    void waitsForTheHttpServerWhenThereAreStartOrReadyScripts() {
        when(scripts.hasHooks(InitializationHook.READY)).thenReturn(true);
        httpStartedHooks.add(httpStartedHook("late", 20));
        httpStartedHooks.add(httpStartedHook("soon", 10));

        sequence.start(List.of());
        assertFalse(state.isReadyCompleted());
        calls.clear();
        sequence.httpStarted();

        assertEquals(List.of("scripts READY", "ready", "soon", "late"), calls);
        assertTrue(state.isStartCompleted());
        assertTrue(state.isReadyCompleted());
    }

    @Test
    void runsTheStartScriptsBeforeTheReadyOnes() {
        when(scripts.hasHooks(InitializationHook.START)).thenReturn(true);
        when(scripts.hasHooks(InitializationHook.READY)).thenReturn(true);

        sequence.httpStarted();

        assertEquals(List.of("scripts START", "scripts READY", "ready"), calls);
    }

    @Test
    void onlyRunsTheHttpStartedHooksWhenTheStartupWasAlreadyReady() {
        httpStartedHooks.add(httpStartedHook("restore", 10));

        sequence.start(List.of());
        calls.clear();
        sequence.httpStarted();

        assertEquals(List.of("restore"), calls);
    }

    @Test
    void aFailingStartScriptShutsTheEmulatorDown() throws Exception {
        when(scripts.hasHooks(InitializationHook.START)).thenReturn(true);
        doThrow(new IllegalStateException("exited with code 1")).when(scripts).run(InitializationHook.START);
        httpStartedHooks.add(httpStartedHook("restore", 10));

        sequence.httpStarted();

        assertEquals(List.of("exit"), calls);
        assertFalse(state.isStartCompleted());
    }

    @Test
    void anInterruptedReadyScriptShutsTheEmulatorDownAndKeepsTheInterrupt() throws Exception {
        when(scripts.hasHooks(InitializationHook.READY)).thenReturn(true);
        doThrow(new InterruptedException()).when(scripts).run(InitializationHook.READY);

        sequence.httpStarted();

        assertTrue(Thread.interrupted());
        assertEquals(List.of("exit"), calls);
        assertFalse(state.isReadyCompleted());
    }

    @Test
    void aFailingOrUnreadableHttpStartedHookLeavesTheOthersRunning() {
        HttpStartedHook unreadable = mock(HttpStartedHook.class);
        when(unreadable.httpStartedOrder()).thenThrow(new IllegalStateException("bean creation failed"));
        HttpStartedHook failing = mock(HttpStartedHook.class);
        when(failing.httpStartedHookName()).thenReturn("failing");
        doThrow(new IllegalStateException("boom")).when(failing).onHttpStarted();
        httpStartedHooks.addAll(List.of(unreadable, failing, httpStartedHook("last", 10)));

        sequence.httpStarted();

        assertEquals(List.of("last"), calls);
    }

    @Test
    void marksTheShutdownAndRunsTheStopScripts() {
        sequence.beginShutdown();

        assertTrue(state.isShutdownStarted());
        assertEquals(List.of("scripts STOP"), calls);
    }

    @Test
    void noStopScriptFailureReachesTheCaller() throws Exception {
        for (Exception failure : List.of(new IOException("no shell"), new IllegalStateException("exited with code 1"),
                new InterruptedException())) {
            doThrow(failure).when(scripts).run(InitializationHook.STOP);

            sequence.beginShutdown();

            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Test
    void stopsInPhaseOrderWithTheFlushBeforeTheContainers() {
        shutdownHooks.add(shutdownHook("backend", ShutdownOrder.BACKENDS));
        shutdownHooks.add(shutdownHook("proxy", ShutdownOrder.SIDECAR_PROXIES));
        shutdownHooks.add(shutdownHook("consumer", ShutdownOrder.STREAM_CONSUMERS));
        teardowns.add(teardown("tasks"));

        sequence.stop();

        assertEquals(List.of("consumer", "flush", "mark tasks", "prepare tasks", "proxy", "stop tasks", "backend",
                "storage shutdown"), calls);
    }

    @Test
    void aFailingFlushOrShutdownHookLeavesTheRemainingStepsRunning() {
        doThrow(new IllegalStateException("disk full")).when(storage).flushAll();
        ShutdownHook unreadable = mock(ShutdownHook.class);
        when(unreadable.shutdownOrder()).thenThrow(new IllegalStateException("bean creation failed"));
        ShutdownHook failing = mock(ShutdownHook.class);
        when(failing.shutdownOrder()).thenReturn(ShutdownOrder.SERVERS);
        when(failing.shutdownHookName()).thenReturn("failing");
        doThrow(new IllegalStateException("boom")).when(failing).onShutdown();
        shutdownHooks.addAll(List.of(unreadable, failing));
        teardowns.add(teardown("tasks"));

        sequence.stop();

        assertEquals(List.of("mark tasks", "prepare tasks", "stop tasks", "storage shutdown"), calls);
    }

    @Test
    void aShutdownHookThatCannotBeCreatedLeavesTheCleanupRunning() {
        shutdownHooks.add(null);
        shutdownHooks.add(shutdownHook("proxy", ShutdownOrder.SIDECAR_PROXIES));
        teardowns.add(null);
        teardowns.add(teardown("tasks"));

        sequence.stop();

        assertEquals(List.of("flush", "mark tasks", "prepare tasks", "proxy", "stop tasks", "storage shutdown"), calls);
    }

    @Test
    void anHttpStartedHookThatCannotBeCreatedLeavesTheEmulatorRunning() {
        httpStartedHooks.add(null);
        httpStartedHooks.add(httpStartedHook("restore", 10));

        sequence.httpStarted();
        assertEquals(List.of("restore"), calls);

        calls.clear();
        when(scripts.hasHooks(InitializationHook.READY)).thenReturn(true);
        sequence.httpStarted();
        assertEquals(List.of("scripts READY", "ready", "restore"), calls);
    }

    @Test
    void becomesReadyWhenTheScriptsItWaitedForAreGone() {
        when(scripts.hasHooks(InitializationHook.READY)).thenReturn(true, false);
        httpStartedHooks.add(httpStartedHook("restore", 10));

        sequence.start(List.of());
        assertFalse(state.isReadyCompleted());
        calls.clear();
        sequence.httpStarted();

        assertEquals(List.of("ready", "restore"), calls);
        assertTrue(state.isStartCompleted());
        assertTrue(state.isReadyCompleted());
    }

    private Stubber recording(String call) {
        return doAnswer(ignored -> calls.add(call));
    }

    private LifecycleStep step(String name, int order) {
        return new LifecycleStep(order, name, () -> calls.add(name));
    }

    private StartupHook startupHook(String name, int order) {
        return new StartupHook() {
            @Override
            public String startupHookName() {
                return name;
            }

            @Override
            public int startupOrder() {
                return order;
            }

            @Override
            public void onStartup() {
                calls.add(name);
            }
        };
    }

    private HttpStartedHook httpStartedHook(String name, int order) {
        return new HttpStartedHook() {
            @Override
            public String httpStartedHookName() {
                return name;
            }

            @Override
            public int httpStartedOrder() {
                return order;
            }

            @Override
            public void onHttpStarted() {
                calls.add(name);
            }
        };
    }

    private ShutdownHook shutdownHook(String name, int order) {
        return new ShutdownHook() {
            @Override
            public String shutdownHookName() {
                return name;
            }

            @Override
            public int shutdownOrder() {
                return order;
            }

            @Override
            public void onShutdown() {
                calls.add(name);
            }
        };
    }

    private static BannerContributor banner(String name, int order, String... lines) {
        return new BannerContributor() {
            @Override
            public String bannerContributorName() {
                return name;
            }

            @Override
            public int bannerOrder() {
                return order;
            }

            @Override
            public List<String> bannerLines() {
                return List.of(lines);
            }
        };
    }

    private ContainerTeardown teardown(String name) {
        return new ContainerTeardown() {
            @Override
            public void beginShutdown() {
                calls.add("mark " + name);
            }

            @Override
            public void beginTeardown() {
                calls.add("prepare " + name);
            }

            @Override
            public void stopManagedContainers() {
                calls.add("stop " + name);
            }
        };
    }

    /** As Quarkus lists them: a bean it cannot create, null here, fails in next() after the iterator moved on. */
    @SuppressWarnings("unchecked")
    private static <T> Instance<T> beans(List<T> beans) {
        Instance<T> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(ignored -> {
            Iterator<T> all = beans.iterator();
            return new Iterator<T>() {
                @Override
                public boolean hasNext() {
                    return all.hasNext();
                }

                @Override
                public T next() {
                    T bean = all.next();
                    if (bean == null) {
                        throw new IllegalStateException("cannot be created");
                    }
                    return bean;
                }
            };
        });
        return instance;
    }
}
