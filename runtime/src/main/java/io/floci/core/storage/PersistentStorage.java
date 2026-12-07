package io.floci.core.storage;

import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JSON file-backed persistent storage.
 * Loads all data into memory on startup for fast reads.
 * Write-through on every put/delete.
 * Uses atomic writes (temp file + rename) for safety.
 *
 * <p>Ordinary writes throw {@link StorageException} on failure and readers see only committed entries.
 * {@link #deleteBestEffort} keeps the live deletion when persistence fails.
 */
public class PersistentStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(PersistentStorage.class);

    private ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;

    public PersistentStorage(Path filePath, TypeReference<Map<K, V>> typeReference) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }

    /** @throws StorageException when the file cannot be written; the write is undone */
    @Override
    public synchronized void put(K key, V value) {
        V previous = store.put(key, value);
        commitOrUndo(() -> restore(key, previous));
    }

    /**
     * Writes the file once for the whole group.
     *
     * @throws StorageException when the file cannot be written; the whole group is undone
     */
    @Override
    public synchronized void putAll(Map<K, V> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Map<K, V> previous = new HashMap<>();
        entries.forEach((key, value) -> {
            Objects.requireNonNull(value);
            previous.put(key, store.get(key));
        });
        store.putAll(entries);
        commitOrUndo(() -> previous.forEach(this::restore));
    }

    @Override
    public synchronized void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        // Applied in Map.copyOf / Set.copyOf order, so the file written from the map is laid out as before.
        candidate.keySet().removeAll(Set.copyOf(batch.deletes()));
        candidate.putAll(Map.copyOf(batch.puts()));
        try {
            writeFile(candidate);
        } catch (JacksonException | IOException exception) {
            String what = batch.puts().isEmpty() ? "atomic deletions" : "atomic batch";
            throw new StorageException("Failed to commit " + what + " to " + filePath,
                    JacksonExceptions.asIOException(exception));
        }
        store = candidate;
    }

    @Override
    public synchronized Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        V previous = store.remove(key);
        commitOrUndo(() -> restore(key, previous));
    }

    @Override
    public synchronized void deleteBestEffort(K key) {
        store.remove(key);
        persistToDisk();
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        List<Map.Entry<K, V>> entries;
        synchronized (this) {
            entries = new ArrayList<>(store.entrySet());
        }
        return entries.stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public synchronized Set<K> keys() {
        return Set.copyOf(store.keySet());
    }

    @Override
    public synchronized boolean isEmpty() {
        return store.isEmpty();
    }

    @Override
    public void flush() {
        persistToDisk();
    }

    /**
     * Writes the whole store to its file now, through a {@code .tmp} sibling and an atomic move, so once this
     * returns the file holds every write made before it and survives a process crash (there is no fsync, so not a
     * power loss).
     *
     * @throws StorageException when the file cannot be written; the file keeps what it held before
     */
    @Override
    public synchronized void checkpoint() {
        try {
            writeFile(store);
        } catch (JacksonException | IOException e) {
            throw new StorageException("Failed to persist data to " + filePath, e);
        }
    }

    @Override
    public synchronized void load() {
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            store.clear();
            store.putAll(data);
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            // Starting empty here silently drops all persisted state for this store, which can leave
            // other services referencing resources that now appear missing. Quarantine the unreadable
            // file and log loudly so the data loss is detectable rather than masquerading as an empty store.
            StorageQuarantine.quarantine(filePath, JacksonExceptions.asIOException(e), LOG);
        }
    }

    @Override
    public synchronized void clear() {
        try {
            writeFile(Map.of());
        } catch (JacksonException | IOException exception) {
            throw new StorageException("Failed to clear data at " + filePath, exception);
        }
        store.clear();
    }

    /**
     * Writes the store to its file; when that fails, runs {@code undo} to take the change back out of the store and
     * throws, so the entries again match the file.
     */
    private void commitOrUndo(Runnable undo) {
        try {
            writeFile(store);
        } catch (JacksonException | IOException exception) {
            undo.run();
            throw new StorageException("Failed to persist data to " + filePath,
                    JacksonExceptions.asIOException(exception));
        }
    }

    /** Sets {@code key} back to {@code previous}, removing it when it had no value. */
    private void restore(K key, V previous) {
        if (previous == null) {
            store.remove(key);
        } else {
            store.put(key, previous);
        }
    }

    /** Best effort, for {@link #flush} and {@link #deleteBestEffort}: a failure is logged. */
    private synchronized void persistToDisk() {
        try {
            writeFile(store);
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to persist data to {0}", filePath);
        }
    }

    private void writeFile(Map<K, V> entries) throws IOException {
        StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), entries));
    }
}
