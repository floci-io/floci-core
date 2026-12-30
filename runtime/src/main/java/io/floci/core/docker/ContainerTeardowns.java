package io.floci.core.docker;

import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs every {@link ContainerTeardown} implementation, tolerating a failure in one so it doesn't block the others or
 * whatever cleanup the caller runs next. Both the shutdown and a state reset stop containers through it.
 */
public final class ContainerTeardowns {

    private ContainerTeardowns() {
    }

    public static void stopAll(Instance<ContainerTeardown> teardowns, Logger log) {
        stopPrepared(prepareAll(teardowns, log), log);
    }

    /** Calls {@link ContainerTeardown#beginShutdown()} on every teardown, tolerating a failure in one. */
    public static void beginShutdown(Instance<ContainerTeardown> teardowns, Logger log) {
        for (ContainerTeardown teardown : obtainAll(teardowns, log)) {
            try {
                teardown.beginShutdown();
            } catch (Exception e) {
                log.warnv(e, "Marking the shutdown failed for {0}; its teardown may wait for uses still active",
                        teardown.getClass().getSimpleName());
            }
        }
    }

    public static List<ContainerTeardown> prepareAll(Instance<ContainerTeardown> teardowns, Logger log) {
        Map<ContainerTeardown, Integer> orders = new IdentityHashMap<>();
        List<ContainerTeardown> ordered = obtainAll(teardowns, log);
        for (ContainerTeardown teardown : ordered) {
            orders.put(teardown, orderOf(teardown, log));
        }
        ordered.sort(Comparator.comparingInt(orders::get));
        for (ContainerTeardown teardown : ordered) {
            try {
                teardown.beginTeardown();
            } catch (Exception e) {
                log.warnv(e, "Container teardown preparation failed for {0}; producers may still be active during "
                                + "best-effort cleanup", teardown.getClass().getSimpleName());
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * The teardown beans, without the ones that cannot be created. Creating a bean can fail in {@code next()}, which
     * has moved on to the following bean by then.
     */
    private static List<ContainerTeardown> obtainAll(Instance<ContainerTeardown> teardowns, Logger log) {
        List<ContainerTeardown> obtained = new ArrayList<>();
        Iterator<ContainerTeardown> beans = teardowns.iterator();
        while (beans.hasNext()) {
            try {
                obtained.add(beans.next());
            } catch (RuntimeException e) {
                log.warnv(e, "A container teardown could not be created; continuing with the others");
            }
        }
        return obtained;
    }

    /** A teardown whose order cannot be read still gets its turn, at the default order. */
    private static int orderOf(ContainerTeardown teardown, Logger log) {
        try {
            return teardown.teardownOrder();
        } catch (RuntimeException e) {
            log.warnv(e, "The teardown order of {0} could not be read; using the default",
                    teardown.getClass().getSimpleName());
            return 0;
        }
    }

    public static void stopPrepared(List<ContainerTeardown> ordered, Logger log) {
        for (ContainerTeardown teardown : ordered) {
            try {
                teardown.stopManagedContainers();
            } catch (Exception e) {
                log.warnv(e, "Container teardown failed for {0}", teardown.getClass().getSimpleName());
            }
        }
    }

    /**
     * Reset can clear storage only after each stop succeeds. Await every attempt and aggregate
     * failures so another reset can retry the handles that were not removed.
     */
    public static <T> void stopForReset(List<T> resources, Consumer<T> stop) {
        if (resources.isEmpty()) {
            return;
        }
        try (ExecutorService executor = Executors.newFixedThreadPool(Math.min(8, resources.size()),
                Thread.ofVirtual().name("reset-teardown-", 0).factory())) {
            List<CompletableFuture<Void>> stops = resources.stream()
                    .map(resource -> CompletableFuture.runAsync(() -> stop.accept(resource), executor))
                    .toList();
            IllegalStateException failure = new IllegalStateException("Could not stop all runtimes during state reset");
            for (CompletableFuture<Void> task : stops) {
                try {
                    task.join();
                } catch (CompletionException stopFailure) {
                    failure.addSuppressed(stopFailure.getCause());
                }
            }
            if (failure.getSuppressed().length != 0) {
                throw failure;
            }
        }
    }

    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log) {
        stopInParallel(resources, stop, log, System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
    }

    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log,
                                         long deadlineNanos) {
        if (resources.isEmpty()) {
            return;
        }
        long remaining = Math.max(0, deadlineNanos - System.nanoTime());
        if (remaining == 0) {
            log.warnv("Container drain deadline expired with {0} resource(s) pending", resources.size());
            return;
        }
        // Every owned container must receive its stop within the same deadline. A fixed worker
        // queue lets slow Docker calls consume that budget before later containers can even stop.
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("container-teardown-", 0).factory());
        try {
            List<Callable<Void>> tasks = new ArrayList<>(resources.size());
            for (T resource : resources) {
                tasks.add(() -> {
                    stop.accept(resource);
                    return null;
                });
            }
            for (Future<Void> task : executor.invokeAll(tasks,
                    Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                if (task.isCancelled()) {
                    log.warn("Container drain did not finish before the shared deadline");
                } else {
                    try {
                        task.get();
                    } catch (ExecutionException failure) {
                        log.warnv(failure.getCause(), "Container drain failed");
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Container drain interrupted");
        } finally {
            executor.shutdownNow();
        }
    }
}
