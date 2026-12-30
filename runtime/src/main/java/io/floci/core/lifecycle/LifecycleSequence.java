package io.floci.core.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.ContainerTeardowns;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.Quarkus;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The startup and shutdown every Floci emulator goes through: the init-hook phases, the storage load and flush, the
 * container teardown, and the steps services add as {@link StartupHook}, {@link HttpStartedHook}, {@link ShutdownHook}
 * and {@link BannerContributor} beans.
 *
 * <p>Each emulator keeps a bean of its own that observes the Quarkus lifecycle events, logs its banner, and calls:
 *
 * <ol>
 *   <li>{@link #start(List)} on the {@code StartupEvent}, after its own banner lines;</li>
 *   <li>{@link #httpStarted()} once the HTTP server the start and ready scripts call listens;</li>
 *   <li>{@link #beginShutdown()} on the {@code ShutdownDelayInitiatedEvent}, while the server still answers;</li>
 *   <li>{@link #stop()} on the {@code ShutdownEvent}.</li>
 * </ol>
 *
 * <p>It logs to the emulator's logger, so the lines keep the category of the emulator's own lifecycle class.
 */
public final class LifecycleSequence {

    private final Logger log;
    private final StorageFactory storageFactory;
    private final PersistentPathValidator persistentPathValidator;
    private final InitializationHooksRunner initializationHooksRunner;
    private final InitLifecycleState initLifecycleState;
    private final Instance<ContainerTeardown> containerTeardowns;
    private final Instance<BannerContributor> bannerContributors;
    private final Instance<StartupHook> startupHooks;
    private final Instance<HttpStartedHook> httpStartedHooks;
    private final Instance<ShutdownHook> shutdownHooks;
    private final Runnable logReady;
    private final Runnable exit;
    /** Whether {@link #start} left the readiness mark to {@link #httpStarted}, which runs on another thread. */
    private volatile boolean readinessDeferred;

    /**
     * @param log the logger of the emulator's lifecycle class
     * @param logReady logs the emulator's ready banner; runs once, when the emulator is ready
     */
    public LifecycleSequence(Logger log, StorageFactory storageFactory,
                             PersistentPathValidator persistentPathValidator,
                             InitializationHooksRunner initializationHooksRunner,
                             InitLifecycleState initLifecycleState,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<BannerContributor> bannerContributors,
                             Instance<StartupHook> startupHooks,
                             Instance<HttpStartedHook> httpStartedHooks,
                             Instance<ShutdownHook> shutdownHooks,
                             Runnable logReady) {
        this(log, storageFactory, persistentPathValidator, initializationHooksRunner, initLifecycleState,
                containerTeardowns, bannerContributors, startupHooks, httpStartedHooks, shutdownHooks, logReady,
                Quarkus::asyncExit);
    }

    /** For tests, which cannot let a failed hook exit the JVM. */
    LifecycleSequence(Logger log, StorageFactory storageFactory, PersistentPathValidator persistentPathValidator,
                      InitializationHooksRunner initializationHooksRunner, InitLifecycleState initLifecycleState,
                      Instance<ContainerTeardown> containerTeardowns, Instance<BannerContributor> bannerContributors,
                      Instance<StartupHook> startupHooks, Instance<HttpStartedHook> httpStartedHooks,
                      Instance<ShutdownHook> shutdownHooks, Runnable logReady, Runnable exit) {
        this.log = log;
        this.storageFactory = storageFactory;
        this.persistentPathValidator = persistentPathValidator;
        this.initializationHooksRunner = initializationHooksRunner;
        this.initLifecycleState = initLifecycleState;
        this.containerTeardowns = containerTeardowns;
        this.bannerContributors = bannerContributors;
        this.startupHooks = startupHooks;
        this.httpStartedHooks = httpStartedHooks;
        this.shutdownHooks = shutdownHooks;
        this.logReady = logReady;
        this.exit = exit;
    }

    /**
     * Logs the lines the {@link BannerContributor} beans add, then runs the startup steps in {@link StartupOrder}: the
     * boot init hooks, the persistent path check, the storage load and the readiness mark, merged with
     * {@code emulatorSteps} and the {@link StartupHook} beans.
     *
     * <p>A step's failure fails the startup; the steps that must not stop the emulator, such as a restore that fails in
     * the background, catch and log their own failures. A hook bean that cannot be created fails the startup too, since
     * the service behind it would have failed the same way when its step ran.
     *
     * @param emulatorSteps the steps the emulator's lifecycle class runs itself; one inside {@link StartupOrder#BOOT}
     *     takes an offset from 30, after the boot hooks (10) and the persistent path check (20)
     */
    public void start(List<LifecycleStep> emulatorSteps) {
        for (String line : contributedBannerLines()) {
            log.info(line);
        }
        for (LifecycleStep step : startupSteps(emulatorSteps)) {
            step.action().run();
        }
    }

    private List<String> contributedBannerLines() {
        List<BannerContributor> contributors = new ArrayList<>();
        for (BannerContributor contributor : bannerContributors) {
            contributors.add(contributor);
        }
        contributors.sort(Comparator.comparingInt(BannerContributor::bannerOrder)
                .thenComparing(BannerContributor::bannerContributorName));
        List<String> lines = new ArrayList<>();
        for (BannerContributor contributor : contributors) {
            lines.addAll(contributor.bannerLines());
        }
        return lines;
    }

    private List<LifecycleStep> startupSteps(List<LifecycleStep> emulatorSteps) {
        List<LifecycleStep> steps = new ArrayList<>(emulatorSteps);
        // Boot hooks run before the services start, so their scripts cannot call the emulator yet.
        steps.add(new LifecycleStep(StartupOrder.BOOT + 10, "BOOT hooks", this::runBootHooks));
        steps.add(new LifecycleStep(StartupOrder.BOOT + 20, "persistent path validation",
                persistentPathValidator::validateAtBoot));
        steps.add(new LifecycleStep(StartupOrder.STORAGE_LOAD, "storage load", storageFactory::loadAll));
        steps.add(new LifecycleStep(StartupOrder.READY, "readiness", () -> {
            readinessDeferred = hasStartOrReadyHooks();
            if (!readinessDeferred) {
                initLifecycleState.markStartCompleted();
                initLifecycleState.markReadyCompleted();
                logReady.run();
            }
        }));
        for (StartupHook hook : startupHooks) {
            steps.add(new LifecycleStep(hook.startupOrder(), hook.startupHookName(), hook::onStartup));
        }
        steps.sort(LifecycleStep.RUN_ORDER);
        return steps;
    }

    private void runBootHooks() {
        try {
            initializationHooksRunner.run(InitializationHook.BOOT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Boot hook execution interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("Boot hook execution failed", e);
        }
        initLifecycleState.markBootCompleted();
    }

    private boolean hasStartOrReadyHooks() {
        boolean hasStart = initializationHooksRunner.hasHooks(InitializationHook.START);
        boolean hasReady = initializationHooksRunner.hasHooks(InitializationHook.READY);
        return hasStart || hasReady;
    }

    /**
     * Runs the start and ready init hooks, marks the emulator ready, then runs the {@link HttpStartedHook} beans. With
     * no start or ready script the emulator was marked ready at the end of {@link #start(List)}, so only the beans run.
     *
     * <p>A script that fails, or an interrupt while one runs, shuts the emulator down. A bean's failure is logged and
     * the others still run. The caller makes sure it is the server the scripts call that started, and that
     * {@link #start(List)} has finished: the HTTP server's event is asynchronous and one is fired per server.
     */
    public void httpStarted() {
        boolean hasStart = initializationHooksRunner.hasHooks(InitializationHook.START);
        boolean hasReady = initializationHooksRunner.hasHooks(InitializationHook.READY);
        // Scripts found at startup may be gone by now; the readiness they deferred is still owed.
        boolean ready = !hasStart && !hasReady && !readinessDeferred;
        if (ready || runStartAndReadyScripts(hasStart, hasReady)) {
            runHttpStartedHooks();
        }
    }

    /** Whether the emulator is ready; on a failure it is shutting down. */
    private boolean runStartAndReadyScripts(boolean hasStart, boolean hasReady) {
        try {
            if (hasStart) {
                initializationHooksRunner.run(InitializationHook.START);
            }
            initLifecycleState.markStartCompleted();
            if (hasReady) {
                initializationHooksRunner.run(InitializationHook.READY);
            }
            initLifecycleState.markReadyCompleted();
            logReady.run();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Startup hook execution interrupted — shutting down", e);
            exit.run();
        } catch (Exception e) {
            log.error("Startup hook execution failed — shutting down", e);
            exit.run();
        }
        return false;
    }

    private void runHttpStartedHooks() {
        for (LifecycleStep step : httpStartedSteps()) {
            try {
                step.action().run();
            } catch (RuntimeException e) {
                log.errorv(e, "Post-start step failed for {0}; the emulator keeps running", step.name());
            }
        }
    }

    private List<LifecycleStep> httpStartedSteps() {
        List<LifecycleStep> steps = new ArrayList<>();
        Iterator<HttpStartedHook> hooks = httpStartedHooks.iterator();
        while (hooks.hasNext()) {
            String name = HttpStartedHook.class.getSimpleName();
            try {
                HttpStartedHook hook = hooks.next();
                name = hook.getClass().getSimpleName();
                steps.add(new LifecycleStep(hook.httpStartedOrder(), hook.httpStartedHookName(), hook::onHttpStarted));
            } catch (RuntimeException e) {
                log.errorv(e, "Post-start step failed for {0}; the emulator keeps running", name);
            }
        }
        steps.sort(LifecycleStep.RUN_ORDER);
        return steps;
    }

    /**
     * Marks the shutdown as started and runs the stop init hooks. Every failure is logged only, so {@link #stop()}
     * still runs. An interrupt is not restored on the thread either: the proxies, containers and storage that
     * {@code stop()} shuts down must not see an interrupted thread.
     */
    public void beginShutdown() {
        initLifecycleState.markShutdownStarted();
        try {
            initializationHooksRunner.run(InitializationHook.STOP);
        } catch (InterruptedException e) {
            log.error("Shutdown hook execution interrupted", e);
        } catch (IOException e) {
            log.error("Shutdown hook execution failed", e);
        } catch (RuntimeException e) {
            log.error("Shutdown hook script failed", e);
        }
    }

    /**
     * Runs the shutdown steps in {@link ShutdownOrder}: the storage flush, the container teardown and the storage
     * shutdown, merged with the {@link ShutdownHook} beans. A step's failure is logged and the remaining steps run.
     *
     * <p>Persisted state is flushed before the containers stop. Stopping them can take long enough to use up the
     * SIGTERM grace period, and a SIGKILL would then lose the state still in memory. The storage shutdown at the end
     * stops the flush schedulers and saves what the steps in between changed.
     */
    public void stop() {
        for (LifecycleStep step : shutdownSteps()) {
            try {
                step.action().run();
            } catch (RuntimeException e) {
                logShutdownFailure(step.name(), e);
            }
        }
    }

    private List<LifecycleStep> shutdownSteps() {
        AtomicReference<List<ContainerTeardown>> prepared = new AtomicReference<>(List.of());
        List<LifecycleStep> steps = new ArrayList<>();
        steps.add(new LifecycleStep(ShutdownOrder.STORAGE_FLUSH, "storage flush", storageFactory::flushAll));
        steps.add(new LifecycleStep(ShutdownOrder.CONTAINER_TEARDOWN_PREPARE, "container teardown preparation", () -> {
            ContainerTeardowns.beginShutdown(containerTeardowns, log);
            prepared.set(ContainerTeardowns.prepareAll(containerTeardowns, log));
        }));
        steps.add(new LifecycleStep(ShutdownOrder.CONTAINER_TEARDOWN, "container teardown",
                () -> ContainerTeardowns.stopPrepared(prepared.get(), log)));
        steps.add(new LifecycleStep(ShutdownOrder.STORAGE_SHUTDOWN, "storage shutdown", storageFactory::shutdownAll));
        Iterator<ShutdownHook> hooks = shutdownHooks.iterator();
        while (hooks.hasNext()) {
            String name = ShutdownHook.class.getSimpleName();
            // Read once here: the order and name of a bean that cannot be created are unknown, so it is skipped. A bean
            // without a client proxy is created in next(), which has moved on to the following bean if that fails.
            try {
                ShutdownHook hook = hooks.next();
                name = hook.getClass().getSimpleName();
                steps.add(new LifecycleStep(hook.shutdownOrder(), hook.shutdownHookName(), hook::onShutdown));
            } catch (RuntimeException e) {
                logShutdownFailure(name, e);
            }
        }
        steps.sort(LifecycleStep.RUN_ORDER);
        return steps;
    }

    private void logShutdownFailure(String step, RuntimeException failure) {
        log.warnv(failure, "Shutdown cleanup failed for {0}; continuing with the remaining steps", step);
    }
}
