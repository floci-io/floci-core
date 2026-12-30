package io.floci.core.storage;

import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Creates each service's {@link StorageBackend} in the storage mode its {@link StorageSettings} give it, and owns
 * those backends' lifecycle and the data directory they write to.
 *
 * <p><b>Not a CDI bean.</b> The emulator constructs it from its own configuration in a producer of its own, for
 * example {@code @Produces @Singleton StorageFactory storage(EmulatorConfig c) { return new
 * StorageFactory(new EmulatorStorageSettings(c)); }}, and calls the lifecycle methods from its own startup and
 * shutdown: {@link #loadAll()}, {@link #flushAll()} or {@link #checkpointAll()}, {@link #shutdownAll()} at a graceful
 * stop, and {@link #releaseDataDirectory()} from the producer's disposer, which also covers a failed startup.
 * Produce it {@code @Singleton}, not {@code @ApplicationScoped}: a normal scope injects a client proxy, which needs
 * a no-arg constructor this class does not have, so it works only where the container adds one by transforming the
 * class (Quarkus's {@code quarkus.arc.transform-unproxyable-classes}). {@code @Singleton} injects the instance
 * itself, created once and with no proxy, which is all a factory created at startup needs.
 *
 * <p><b>Stores.</b> {@link #create} and {@link #createGlobal} return the store behind the view the emulator's
 * {@link StoreScoping} for that call builds (its subclass of {@link ScopedStorageBackend}, say), given to the
 * {@linkplain #StorageFactory(StorageSettings, StoreScoping, StoreScoping) constructor}; without one, the store
 * itself, whose keys are stored as given. Both are declared to return a {@link StorageBackend}, so a call to them
 * passed straight to an overloaded constructor or method resolves as it would for any other store. An emulator
 * whose services declare its own view type subclasses this factory and overrides both with that return type, for
 * example {@code @Override public <V> AccountStore<V> create(String service, String fileName,
 * TypeReference<Map<String, V>> type) { return (AccountStore<V>) super.create(service, fileName, type); }}, which is
 * safe because its scoping builds that type; {@link #createScoped(String, String, TypeReference, Function)} returns
 * the view's own type without a subclass. Each emulator decides what the two calls mean: floci-aws scopes
 * {@code create} by account, floci-gcp {@code create} by project and leaves {@code createGlobal} unscoped, floci-oci
 * scopes {@code create} by tenancy and Region and {@code createGlobal} by tenancy, floci-az scopes neither.
 * {@link #createUnscoped} always returns the store itself, and {@link #createScoped} the store behind a view built for
 * that call. A file is one logical store: a second request for the same file returns the view the first one
 * created, so no stale duplicate can flush over it at shutdown. Callers sharing a file must agree on its value type
 * and on its scoping; requesting a file with another scoping than it was opened with throws. Every store is loaded
 * once, when it is created.
 *
 * <p><b>Files</b>, under {@link StorageSettings#persistentPath()}, for a store named {@code <name>.json}:
 * <ul>
 *   <li>{@code memory}: none. With {@link StorageSettings#memoryLoadOnStart()}, {@code <name>.json} is read once,
 *   when the store opens, and never written.</li>
 *   <li>{@code persistent}: {@code <name>.json}, rewritten on every change.</li>
 *   <li>{@code hybrid}: {@code <name>.json}, rewritten on the service's flush interval.</li>
 *   <li>{@code wal}: the snapshot {@code <name>-snapshot.json} and the log {@code <name>.wal}, compacted on
 *   {@link StorageSettings#walCompactionIntervalMs()}; a headerless log is read in
 *   {@link StorageSettings#walDialect()}.</li>
 * </ul>
 * Each rewrite goes through a {@code .tmp} sibling and an atomic move.
 *
 * <p><b>Data directory lock.</b> Before it creates the first store that writes to disk, the factory takes the data
 * directory with an OS file lock on {@code .<config prefix>.lock} in it ({@link #lockFileName(String)},
 * {@link #lockFile()}), so a second emulator process (or a second
 * factory in this JVM) on the same directory fails at once with an {@link IllegalStateException} naming the
 * directory, instead of overwriting this one's files. A factory whose stores are all in memory never takes it.
 * {@link #shutdownAll()} and {@link #releaseDataDirectory()} release it; a killed process leaves no stale lock.
 */
public class StorageFactory {

    private static final Logger LOG = Logger.getLogger(StorageFactory.class);

    /** Marks a file opened through {@link #createScoped}, which builds its view for that call. */
    private static final Object SCOPED = new Object();
    /** Marks a path brought in through {@link #register}. */
    private static final Object REGISTERED = new Object();
    private static final Pattern EMULATOR_LOCK_FILE = Pattern.compile("\\.floci(-[A-Za-z0-9-]+)?\\.lock");

    /**
     * The directory under the data directory where every emulator keeps its TLS certificate, key and certificate
     * metadata ({@code Path.of(persistentPath, "tls")} in each). An emulator-wide reset always keeps it.
     */
    static final String TLS_DIRECTORY = "tls";

    private final StorageSettings settings;
    private final Path dataPath;
    private final StoreScoping scoping;
    private final StoreScoping globalScoping;
    private final List<StorageBackend<?, ?>> allBackends = new ArrayList<>();
    private final Map<Path, Store> storesByPath = new HashMap<>();
    private final List<HybridStorage<?, ?>> hybridBackends = new ArrayList<>();
    private final List<WalStorage<?, ?>> walBackends = new ArrayList<>();
    // Every backend that runs workers of its own, created or registered: stopped when the directory is released. By
    // identity, so a backend that compares equal to another is still tracked on its own.
    private final Set<StorageWorkers> workerBackends = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final class RegisteredShutdown implements Runnable {
        private final StorageBackend<?, ?> backend;
        private final Runnable action;
        private boolean done;
        private boolean attempted;

        private RegisteredShutdown(StorageBackend<?, ?> backend, Runnable action) {
            this.backend = backend;
            this.action = action;
        }

        @Override
        public void run() {
            if (!done) {
                attempted = true;
                action.run();
                done = true;
            }
        }
    }

    private final List<RegisteredShutdown> otherShutdowns = new ArrayList<>();
    // create() loads each backend exactly once and loadAll() only picks up backends that were never loaded, so
    // neither path replays a store that is already live or opens a second WAL writer on top of the first.
    private final Set<StorageBackend<?, ?>> loadedBackends = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Runnable> afterLoadHooks = new ArrayList<>();
    private DataDirectoryLock dataDirectoryLock;
    private boolean closing;

    /**
     * How a file was opened, and the view its callers get. {@code opener} is the {@link StoreScoping} that built the
     * view, or {@link #SCOPED} or {@link #REGISTERED}; a later request with another opener throws.
     */
    private record Store(StorageBackend<?, ?> view, Object opener, String label, List<Path> files) {
    }

    /** A factory whose {@link #create} and {@link #createGlobal} both return unscoped stores. */
    public StorageFactory(StorageSettings settings) {
        this(settings, StoreScoping.unscoped(), StoreScoping.unscoped());
    }

    /**
     * A factory whose {@link #create} returns the stores {@code scoping} scopes and whose {@link #createGlobal}
     * returns the stores {@code globalScoping} scopes.
     *
     * @param settings      the emulator's storage configuration
     * @param scoping       the scoping of {@link #create}; {@link StoreScoping#unscoped()} for none
     * @param globalScoping the scoping of {@link #createGlobal}; {@link StoreScoping#unscoped()} for none
     */
    public StorageFactory(StorageSettings settings, StoreScoping scoping, StoreScoping globalScoping) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.scoping = Objects.requireNonNull(scoping, "scoping");
        this.globalScoping = Objects.requireNonNull(globalScoping, "globalScoping");
        this.dataPath = Path.of(settings.persistentPath());
    }

    /** An isolated in-memory store, for service tests that run without an emulator configuration. */
    public static <K, V> StorageBackend<K, V> createInMemory() {
        return new InMemoryStorage<>();
    }

    /**
     * The store of {@code service} named {@code fileName}, behind the view the emulator's {@code create} scoping
     * builds (the store itself without one). An emulator whose services declare the view's own type overrides
     * this with that return type (see the class description).
     *
     * @param service       the service whose storage mode and flush interval apply ({@code sqs}, {@code gcs}, ...)
     * @param fileName      the store's file name, {@code <name>.json}
     * @param typeReference the stored map's type
     * @param <V>           the value type
     * @throws IllegalArgumentException when the service's storage mode is not one the factory knows
     * @throws IllegalStateException    when the store writes to disk and another process or factory owns the data
     *                                  directory, or when the file is already open with another scoping
     */
    public synchronized <V> StorageBackend<String, V> create(String service, String fileName,
                                                             TypeReference<Map<String, V>> typeReference) {
        return cast(openWith(service, fileName, typeReference, scoping, "create-scoped"));
    }

    /**
     * The store {@code name}: {@link #create(String, String, TypeReference)} for the service {@code name}, in the file
     * {@code <name>.json}, holding the emulator's {@link StorageSettings#defaultValueType()}. The same store as that
     * call returns for the file, so a service may use either form. {@code V} is not checked: it must be the
     * default value type's, as every store of an emulator with a default type holds that type.
     *
     * @param name the service whose storage mode and flush interval apply, and the store's file name without
     *             {@code .json}
     * @param <V>  the value type, the default value type's
     * @throws IllegalStateException    when the emulator sets no default value type, or as for {@link #create}
     * @throws IllegalArgumentException as for {@link #create}
     */
    @SuppressWarnings("unchecked")
    public synchronized <V> StorageBackend<String, V> create(String name) {
        TypeReference<? extends Map<String, ?>> type = settings.defaultValueType().orElseThrow(() ->
                new IllegalStateException("create(\"" + name + "\") needs a default value type, and "
                        + settings.configPrefix() + " sets none: name the file and type with create(service, "
                        + "fileName, typeReference)"));
        return create(name, name + ".json", (TypeReference<Map<String, V>>) type);
    }

    /**
     * As {@link #create}, behind the view the emulator's {@code createGlobal} scoping builds: for resources that
     * belong to a wider scope than {@link #create}'s, or to none (Cloud Storage buckets, OCI compartments).
     *
     * @throws IllegalArgumentException as for {@link #create}
     * @throws IllegalStateException    as for {@link #create}
     * @see #create(String, String, TypeReference)
     */
    public synchronized <V> StorageBackend<String, V> createGlobal(String service, String fileName,
                                                                   TypeReference<Map<String, V>> typeReference) {
        return cast(openWith(service, fileName, typeReference, globalScoping, "createGlobal-scoped"));
    }

    /**
     * The store of {@code service} named {@code fileName} itself, whatever the emulator's scopings: its keys are
     * stored as given, for an emulator that puts any scope into the keys itself. The same store as {@link #create}
     * or {@link #createGlobal} return for the file where that call is unscoped.
     *
     * @throws IllegalArgumentException as for {@link #create}
     * @throws IllegalStateException    as for {@link #create}
     * @see #create(String, String, TypeReference)
     */
    public synchronized <V> StorageBackend<String, V> createUnscoped(String service, String fileName,
                                                                     TypeReference<Map<String, V>> typeReference) {
        return cast(openWith(service, fileName, typeReference, StoreScoping.unscoped(), "global"));
    }

    /**
     * A store for {@code service} whose keys are kept apart by scope: {@code codec} writes the scope into each key,
     * {@code currentScope} gives the scope of the current call, and {@code defaultScope} is the scope legacy entries
     * belong to where the codec says so.
     *
     * @throws IllegalStateException when the file is already open through another call, or as for {@link #create}
     * @see #create(String, String, TypeReference)
     */
    public synchronized <V> ScopedStorageBackend<V> createScoped(String service, String fileName,
                                                                 TypeReference<Map<String, V>> typeReference,
                                                                 ScopeKeyCodec codec, ScopeSupplier currentScope,
                                                                 String defaultScope) {
        return createScoped(service, fileName, typeReference,
                backend -> new ScopedStorageBackend<>(backend, codec, currentScope, defaultScope));
    }

    /**
     * A store for {@code service} behind the scoping view {@code scoping} builds over the backend, for an emulator
     * with its own subclass of {@link ScopedStorageBackend}. The view is built once per file, after the backend has
     * loaded; later requests for the file return that view.
     *
     * @throws IllegalStateException when the file is already open through another call, or as for {@link #create}
     * @see #create(String, String, TypeReference)
     */
    public synchronized <V, S extends StorageBackend<String, V>> S createScoped(
            String service, String fileName, TypeReference<Map<String, V>> typeReference,
            Function<? super StorageBackend<String, V>, ? extends S> scoping) {
        Path file = file(fileName);
        Store existing = existing(file, SCOPED, "scoped", service);
        if (existing != null) {
            return cast(existing.view());
        }
        StorageBackend<String, V> backend = open(service, fileName, typeReference);
        S view;
        try {
            view = Objects.requireNonNull(scoping.apply(backend), "the scoping view");
        } catch (RuntimeException e) {
            stopAfterFailure(backend, e);
            throw e;
        }
        track(file, backend, view, SCOPED, "scoped");
        return view;
    }

    /**
     * Brings a backend the emulator builds itself (one this factory has no mode for) under the factory's lifecycle:
     * the data directory is locked first, the backend is loaded once and then flushed, checkpointed, cleared and shut
     * down with the others. A later call for the same {@code path} returns the first backend.
     *
     * @param path    the file or directory the backend owns, which identifies it
     * @param backend builds the backend; called only when {@code path} has none yet
     * @param shutdown stops what the backend runs (background writers, open files), after the final flush; a
     *                 {@link HybridStorage} or {@link WalStorage} is stopped by the factory itself. A backend that
     *                 implements {@link StorageWorkers} also has its workers stopped, without a final write, when its
     *                 load fails and when the data directory is released
     * @throws IllegalStateException when another process or factory owns the data directory, or {@code path} is
     *                               already open as a store this factory created
     */
    public synchronized <B extends StorageBackend<?, ?>> B register(Path path, Supplier<? extends B> backend,
                                                                    Consumer<? super B> shutdown) {
        Store existing = existing(path, REGISTERED, "registered", path.toString());
        if (existing != null) {
            return cast(existing.view());
        }
        lockDataDirectory();
        B created = Objects.requireNonNull(backend.get(), "backend");
        RegisteredShutdown cleanup = null;
        if (!(created instanceof HybridStorage<?, ?>) && !(created instanceof WalStorage<?, ?>)) {
            cleanup = new RegisteredShutdown(created, () -> shutdown.accept(created));
            otherShutdowns.add(cleanup);
        }
        try {
            loadNew(created);
        } catch (RuntimeException | Error failure) {
            if (cleanup != null && created instanceof StorageWorkers workers && !workerBackends.contains(workers)) {
                cleanup.done = true;
            }
            if (cleanup != null && !cleanup.done) {
                closing = true;
            }
            throw failure;
        }
        track(path, created, created, REGISTERED, "registered");
        return created;
    }

    /** The storage mode of {@code service}: its own override, or the global mode. */
    public String mode(String service) {
        return settings.serviceMode(service).orElseGet(settings::mode);
    }

    /** The flush interval of a hybrid store of {@code service}, in milliseconds. */
    public long flushIntervalMs(String service) {
        return settings.serviceFlushInterval(service).orElseGet(settings::hybridFlushInterval).toMillis();
    }

    /** The data directory, {@link StorageSettings#persistentPath()}. */
    public Path dataPath() {
        return dataPath;
    }

    /** The file a {@code persistent} or {@code hybrid} store named {@code fileName} writes. */
    public Path file(String fileName) {
        return dataPath.resolve(fileName);
    }

    /** The snapshot of a {@code wal} store named {@code fileName}: {@code <name>-snapshot.json}. */
    public Path snapshotFile(String fileName) {
        return dataPath.resolve(fileName.replace(".json", "-snapshot.json"));
    }

    /** The log of a {@code wal} store named {@code fileName}: {@code <name>.wal}. */
    public Path walFile(String fileName) {
        return dataPath.resolve(fileName.replace(".json", ".wal"));
    }

    /**
     * The name of the file the factory locks the data directory with, for an emulator with config prefix
     * {@code configPrefix} ({@link StorageSettings#configPrefix()}): {@code .<config prefix>.lock}, so
     * {@code .floci-gcp.lock} for {@code floci-gcp}. It holds the owner's process id. For emulator tests that
     * check the lock, and for tools that must leave the file alone.
     */
    public static String lockFileName(String configPrefix) {
        return DataDirectoryLock.lockFileName(Objects.requireNonNull(configPrefix, "configPrefix"));
    }

    /** The lock file of this factory's data directory: {@link #lockFileName(String)} in {@link #dataPath()}. */
    public Path lockFile() {
        return dataPath.resolve(lockFileName(settings.configPrefix()));
    }

    /**
     * Runs {@code hook} now, over the data loaded when its stores were created, and again after every
     * {@link #loadAll}, for a one-time data migration that must also cover stores loaded later. Hooks run in
     * registration order and must be idempotent.
     */
    public synchronized void afterLoad(Runnable hook) {
        hook.run();
        afterLoadHooks.add(hook);
    }

    /** Loads every store that has not been loaded yet, then runs the {@link #afterLoad} hooks. Safe to repeat. */
    public synchronized void loadAll() {
        for (StorageBackend<?, ?> backend : allBackends) {
            loadOnce(backend);
        }
        for (Runnable hook : afterLoadHooks) {
            hook.run();
        }
    }

    /**
     * Flushes every store, best-effort as {@link StorageBackend#flush()} is. Every store is flushed even when one
     * fails; the first failure is then thrown, with the others attached as suppressed.
     */
    public synchronized void flushAll() {
        List<RuntimeException> failures = new ArrayList<>();
        for (StorageBackend<?, ?> backend : allBackends) {
            runCollecting(backend::flush, failures);
        }
        throwFirst(failures);
    }

    /**
     * Checkpoints every store ({@link StorageBackend#checkpoint()}): once this returns, every store's current
     * contents survive a process crash. Every store is tried even when one fails; the first failure, usually a
     * {@link StorageException}, is then thrown with the others attached as suppressed.
     */
    public synchronized void checkpointAll() {
        List<RuntimeException> failures = new ArrayList<>();
        for (StorageBackend<?, ?> backend : allBackends) {
            runCollecting(backend::checkpoint, failures);
        }
        throwFirst(failures);
    }

    /**
     * Clears every store, then flushes them all. Every store is cleared even when one fails, so a reset does not stop
     * part way; the first failure is then thrown, with the others attached as suppressed.
     */
    public synchronized void clearAll() {
        List<RuntimeException> failures = new ArrayList<>();
        for (StorageBackend<?, ?> backend : allBackends) {
            runCollecting(backend::clear, failures);
        }
        runCollecting(this::flushAll, failures);
        throwFirst(failures);
    }

    /**
     * Checks for another emulator's lock file before reset teardown, even if that emulator has stopped.
     * A missing data directory passes. This check does not create files or acquire a lock.
     * {@link #clearAll(Set)} checks again before clearing because another lock file may appear after this check.
     *
     * @throws StorageException if another emulator's lock file is present or the directory cannot be inspected
     */
    public synchronized void checkResetAllowed() {
        Path root = dataDirectoryLock == null ? dataPath : dataDirectoryLock.root();
        if (!Files.notExists(root)) {
            refuseSharedDataDirectory(root);
        }
    }

    /**
     * Clears live stores and deletes unopened JSON stores, WALs and their temporary and migrated files.
     * The TLS directory ({@code tls} under the data directory) and the paths the emulator preserves stay intact, so
     * a reset never deletes a generated certificate's metadata. Matching symbolic links are unlinked
     * without following their targets; links to directories stay, since a live store path may pass through one. Live
     * backends keep ownership of their files, so an open WAL writer is never unlinked. Kept paths are resolved before
     * anything is cleared, so a path that cannot be resolved fails the reset with every store unchanged.
     *
     * <p>The reset is refused, with every store unchanged, when the data directory holds another emulator's lock
     * file ({@code .floci-az.lock} in a floci-gcp directory). Lock files stay after an emulator stops, and so do its
     * stores, so a stopped emulator's lock file blocks the reset as well.
     */
    public synchronized void clearAll(Set<Path> preservedPaths) {
        Objects.requireNonNull(preservedPaths, "preservedPaths");
        if (Files.notExists(dataPath)) {
            clearAll();
            return;
        }
        lockDataDirectory();
        refuseSharedDataDirectory(dataDirectoryLock.root());
        Set<Path> protectedPaths = new HashSet<>();
        try {
            // The entry itself, never its target: a tls link to the data directory must not shield the whole tree.
            // The sweep does not follow links, so a tls link to elsewhere is kept as it is.
            protectedPaths.add(dataDirectoryLock.root().resolve(TLS_DIRECTORY));
            for (Path path : preservedPaths) {
                addProtectedPaths(path, protectedPaths);
            }
            for (Map.Entry<Path, Store> entry : storesByPath.entrySet()) {
                Store store = entry.getValue();
                if (store.opener() == REGISTERED) {
                    addProtectedPaths(entry.getKey(), protectedPaths);
                }
                for (Path file : store.files()) {
                    addProtectedPaths(file, protectedPaths);
                    addProtectedPaths(file.resolveSibling(file.getFileName() + ".tmp"), protectedPaths);
                }
            }
        } catch (IOException e) {
            throw new StorageException("Failed to resolve the paths to keep in " + dataPath, e);
        }
        clearAll();
        try {
            Path root = dataDirectoryLock.root();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                private boolean isProtected(Path path) {
                    return protectedPaths.stream().anyMatch(path::startsWith);
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return isProtected(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink() && Files.isDirectory(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = file.getFileName().toString();
                    if ((attrs.isRegularFile() || attrs.isSymbolicLink()) && !isProtected(file)
                            && (name.endsWith(".json") || name.endsWith(".wal")
                            || name.endsWith(".json.tmp") || name.endsWith(".wal.tmp")
                            || name.endsWith(".json.migrated") || name.endsWith(".wal.migrated"))) {
                        Files.delete(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new StorageException("Failed to clear unopened stores in " + dataPath, e);
        }
    }

    private void refuseSharedDataDirectory(Path root) {
        String ownLockFile = lockFileName(settings.configPrefix());
        List<String> otherLockFiles;
        try (Stream<Path> entries = Files.list(root)) {
            otherLockFiles = entries
                    .filter(entry -> {
                        String name = entry.getFileName().toString();
                        return EMULATOR_LOCK_FILE.matcher(name).matches() && !name.equals(ownLockFile)
                                && !Files.isDirectory(entry);
                    })
                    .map(entry -> entry.getFileName().toString())
                    .sorted()
                    .toList();
        } catch (IOException | UncheckedIOException e) {
            throw new StorageException("Failed to check " + dataPath + " for other emulators' lock files", e);
        }
        if (!otherLockFiles.isEmpty()) {
            throw new StorageException("Refusing to reset " + dataPath + ": it holds another emulator's lock file "
                    + String.join(", ", otherLockFiles) + ", so the reset could delete that emulator's stores."
                    + " Give each emulator its own data directory; set "
                    + DataDirectoryLock.persistentPathVariable(settings.configPrefix()) + " to a separate path.");
        }
    }

    private static void addProtectedPaths(Path path, Set<Path> protectedPaths) throws IOException {
        Path absolute = path.toAbsolutePath();
        if (Files.isSymbolicLink(absolute)) {
            Path entry = resolveMissingPath(absolute.getParent()).resolve(absolute.getFileName());
            protectedPaths.add(entry);
            try {
                protectedPaths.add(absolute.toRealPath());
            } catch (NoSuchFileException ignored) {
                // A broken link has no target to protect.
            }
            return;
        }
        protectedPaths.add(resolveMissingPath(absolute));
    }

    private static Path resolveMissingPath(Path path) throws IOException {
        try {
            return path.toRealPath();
        } catch (NoSuchFileException e) {
            Path parent = path.getParent();
            if (parent == null) {
                throw e;
            }
            return resolveMissingPath(parent).resolve(path.getFileName());
        }
    }

    /**
     * The graceful stop: flushes every store, stops their background writers, closes the WAL writers, then releases
     * the data directory. The final flush runs first: a WAL flush compacts and reopens the writer, so flushing after
     * the stop would leave a writer open that nothing closes. Every step runs even when one fails; the first failure
     * is then thrown, with the others attached as suppressed. A store whose background workers do not stop, or fail
     * to, is logged rather than thrown, and keeps the directory locked (see {@link #releaseDataDirectory()}). The
     * factory forgets its stores only after release succeeds. Pending callbacks and workers keep the directory
     * locked, and new store opens are rejected until cleanup completes. A repeated call retries incomplete cleanup
     * without invoking callbacks that already succeeded.
     */
    public synchronized void shutdownAll() {
        closing = true;
        List<RuntimeException> failures = new ArrayList<>();
        runCollecting(this::flushAll, failures);
        for (HybridStorage<?, ?> hybrid : hybridBackends) {
            runCollecting(hybrid::shutdown, failures);
        }
        for (WalStorage<?, ?> wal : walBackends) {
            runCollecting(wal::shutdown, failures);
        }
        for (Runnable shutdown : otherShutdowns) {
            runCollecting(shutdown, failures);
        }
        runCollecting(this::releaseDataDirectory, failures);
        forgetStores();
        throwFirst(failures);
    }

    /**
     * Releases the data directory without a final write, for a stop where {@link #shutdownAll()} never ran (a failed
     * startup, the producer's disposer). The background workers of every store that runs them stop first (the
     * hybrid and WAL stores, and any registered {@link StorageWorkers}), and the directory stays locked until this
     * process exits if one of them does not, so no writer of this factory writes into a directory another emulator
     * may own. Once the directory is released the factory forgets its stores, as {@link #shutdownAll()} does: a later
     * {@link #create} opens the file afresh, a reset no longer keeps a released store's files, and a registered
     * backend's {@code shutdown} callback, which runs after the final flush, no longer runs. A registered backend
     * without {@link StorageWorkers} keeps the lock and its callback until graceful shutdown completes its cleanup.
     * Safe to repeat.
     */
    public synchronized void releaseDataDirectory() {
        if (dataDirectoryLock == null) {
            return;
        }
        // A legacy registered backend offers only a writing shutdown callback. Keep ownership until graceful
        // shutdown invokes it; dropping it here could leave a worker or open file behind an unlocked directory.
        if (cleanupPending()) {
            LOG.errorv("Cleanup for registered storage in {0} is pending; the directory stays locked", dataPath);
            return;
        }
        closing = true;
        boolean stopped = true;
        for (StorageWorkers workers : workerBackends) {
            try {
                stopped &= workers.stopWorkers();
            } catch (RuntimeException | Error e) {
                // Logged, not thrown, so every other store's workers are still stopped.
                LOG.errorv(e, "A store's workers in {0} failed to stop", dataPath);
                stopped = false;
            }
        }
        if (!stopped) {
            LOG.errorv("Storage workers for {0} did not stop; the directory stays locked until this process exits",
                    dataPath);
            return;
        }
        dataDirectoryLock.close();
        dataDirectoryLock = null;
        forgetStores();
    }

    /**
     * Forgets stores only after the directory is released. Pending cleanup and workers remain tracked while the
     * lock is held; successful registered callbacks are removed so a retry does not invoke them twice.
     */
    private void forgetStores() {
        if (dataDirectoryLock != null) {
            otherShutdowns.removeIf(cleanup -> cleanup.done);
            return;
        }
        closing = false;
        allBackends.clear();
        storesByPath.clear();
        hybridBackends.clear();
        walBackends.clear();
        workerBackends.removeIf(this::reportsStopped);
        otherShutdowns.clear();
        loadedBackends.clear();
    }

    /**
     * Whether the background workers of every store this factory created or registered that runs them (see
     * {@link StorageWorkers}) have exited, so none of them can still write; true for a factory with none. For
     * emulator tests of {@link #shutdownAll()} and {@link #releaseDataDirectory()}. A registered backend without
     * {@link StorageWorkers} counts as pending until its graceful cleanup succeeds.
     */
    public synchronized boolean workersStopped() {
        return !cleanupPending() && workerBackends.stream().allMatch(this::reportsStopped);
    }

    /**
     * The view {@code opener} builds over the store of {@code fileName}, opening and loading the store first when
     * the file has none yet, then running the scoping's once-per-file {@link StoreScoping#created} step.
     */
    private <V> StorageBackend<?, ?> openWith(String service, String fileName,
                                              TypeReference<Map<String, V>> typeReference, StoreScoping opener,
                                              String requestedAs) {
        Path file = file(fileName);
        String label = opener == StoreScoping.unscoped() ? "global" : requestedAs;
        Store existing = existing(file, opener, label, service);
        if (existing != null) {
            return existing.view();
        }
        StorageBackend<String, V> backend = open(service, fileName, typeReference);
        StoreFile store = new StoreFile(service, fileName);
        StorageBackend<String, ?> view;
        try {
            view = Objects.requireNonNull(opener.scope(backend, store), "the scoping view");
        } catch (RuntimeException e) {
            stopAfterFailure(backend, e);
            throw e;
        }
        track(file, backend, view, opener, label);
        try {
            opener.created(this, view, store);
        } catch (RuntimeException e) {
            untrack(file, backend);
            stopAfterFailure(backend, e);
            throw e;
        }
        return view;
    }

    private <V> StorageBackend<String, V> open(String service, String fileName,
                                               TypeReference<Map<String, V>> typeReference) {
        String mode = mode(service);
        Path file = file(fileName);
        LOG.debugv("Creating {0} storage for service {1} (file: {2})", mode, service, file);
        StorageBackend<String, V> backend = switch (mode) {
            case StorageSettings.MEMORY -> settings.memoryLoadOnStart()
                    ? new InMemoryStorage<>(file, typeReference)
                    : new InMemoryStorage<>();
            case StorageSettings.PERSISTENT -> {
                lockDataDirectory();
                yield new PersistentStorage<>(file, typeReference);
            }
            case StorageSettings.HYBRID -> {
                lockDataDirectory();
                yield new HybridStorage<>(file, typeReference, flushIntervalMs(service));
            }
            case StorageSettings.WAL -> {
                lockDataDirectory();
                yield new WalStorage<>(snapshotFile(fileName), walFile(fileName), typeReference,
                        settings.walCompactionIntervalMs(), settings.walDialect());
            }
            default -> throw new IllegalArgumentException("Unknown storage mode: " + mode);
        };
        // The factory owns the initial load. Services are often created lazily, after the lifecycle's loadAll(), so
        // a backend not loaded here would serve an empty store and, for a WAL, never open its writer.
        loadNew(backend);
        return backend;
    }

    /**
     * Takes ownership of the data directory before the first store that writes to disk loads from it, so a second
     * process pointed at the same directory fails at startup instead of overwriting this one's files.
     */
    private void lockDataDirectory() {
        if (dataDirectoryLock == null) {
            dataDirectoryLock = DataDirectoryLock.acquire(dataPath, settings.configPrefix());
        }
    }

    /**
     * The store already open on {@code path}, or null. Handing out a second backend bound to the same file would
     * create a duplicate in-memory store, and at shutdown the stale duplicate would flush after the live one and
     * overwrite what it persisted.
     */
    private Store existing(Path path, Object opener, String label, String service) {
        if (closing) {
            throw new IllegalStateException("Storage cleanup is pending for " + dataPath
                    + "; complete shutdownAll() before opening stores");
        }
        Store existing = storesByPath.get(path);
        if (existing == null) {
            return null;
        }
        if (existing.opener() != opener) {
            throw new IllegalStateException("Storage file " + path + " is already open as a " + existing.label()
                    + " store; it cannot also be opened as a " + label + " one");
        }
        LOG.debugv("Reusing existing storage for service {0} (file: {1})", service, path);
        return existing;
    }

    private void track(Path path, StorageBackend<?, ?> backend, StorageBackend<?, ?> view, Object opener,
                       String label) {
        allBackends.add(backend);
        if (backend instanceof HybridStorage<?, ?> hybrid) {
            hybridBackends.add(hybrid);
        } else if (backend instanceof WalStorage<?, ?> wal) {
            walBackends.add(wal);
        }
        if (backend instanceof StorageWorkers workers) {
            workerBackends.add(workers);
        }
        boolean unseededMemory = backend instanceof InMemoryStorage<?, ?> memory && !memory.hasSeedFile();
        List<Path> files = backend instanceof WalStorage<?, ?> wal ? wal.files()
                : unseededMemory && opener != REGISTERED ? List.of() : List.of(path);
        storesByPath.put(path, new Store(view, opener, label, files));
    }

    /** Forgets a store {@link #track} added, for a creation that failed after it. */
    private void untrack(Path path, StorageBackend<?, ?> backend) {
        storesByPath.remove(path);
        allBackends.remove(backend);
        hybridBackends.remove(backend);
        walBackends.remove(backend);
        workerBackends.remove(backend);
        loadedBackends.remove(backend);
    }

    private void loadOnce(StorageBackend<?, ?> backend) {
        if (loadedBackends.contains(backend)) {
            return;
        }
        backend.load();
        loadedBackends.add(backend);
    }

    /** Loads a backend not tracked yet; when that fails, stops its background workers before passing it on. */
    private void loadNew(StorageBackend<?, ?> backend) {
        try {
            loadOnce(backend);
        } catch (RuntimeException | Error e) {
            stopAfterFailure(backend, e);
            throw e;
        }
    }

    /**
     * Stops the background workers of a backend that failed to open with {@code failure}. A backend whose workers do
     * not stop, or fail to, stays tracked, so {@link #releaseDataDirectory()} keeps the directory locked and
     * {@link #workersStopped()} reports it; why is attached to {@code failure} as suppressed.
     */
    private void stopAfterFailure(StorageBackend<?, ?> backend, Throwable failure) {
        if (!(backend instanceof StorageWorkers workers)) {
            return;
        }
        try {
            if (workers.stopWorkers()) {
                return;
            }
            failure.addSuppressed(new IllegalStateException("Storage workers did not stop after the store failed to "
                    + "open; the data directory " + dataPath + " stays locked until this process exits"));
        } catch (RuntimeException | Error stopFailure) {
            if (stopFailure != failure) {
                // A stop that throws the failure itself again would otherwise replace it, as it cannot suppress itself.
                failure.addSuppressed(stopFailure);
            }
        }
        workerBackends.add(workers);
        closing = true;
    }

    private boolean cleanupPending() {
        return otherShutdowns.stream().anyMatch(cleanup -> !cleanup.done
                && (cleanup.attempted || !(cleanup.backend instanceof StorageWorkers)));
    }

    /** Whether {@code workers} reports its workers stopped; a status that throws counts as still running. */
    private boolean reportsStopped(StorageWorkers workers) {
        try {
            return workers.workersStopped();
        } catch (RuntimeException | Error e) {
            LOG.errorv(e, "A store's workers in {0} could not report whether they stopped", dataPath);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object backend) {
        return (T) backend;
    }

    private static void runCollecting(Runnable step, List<RuntimeException> failures) {
        try {
            step.run();
        } catch (RuntimeException e) {
            failures.add(e);
        }
    }

    private static void throwFirst(List<RuntimeException> failures) {
        if (failures.isEmpty()) {
            return;
        }
        RuntimeException first = failures.getFirst();
        for (RuntimeException other : failures.subList(1, failures.size())) {
            if (other != first) {
                // A failure thrown again by a later step is the same instance, which cannot suppress itself.
                first.addSuppressed(other);
            }
        }
        throw first;
    }
}
