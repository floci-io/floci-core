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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Hybrid storage: in-memory reads with async flush to disk.
 * Writes go to memory immediately, then flushed to disk periodically.
 */
public class HybridStorage<K, V> implements StorageBackend<K, V>, StorageWorkers {

    private static final Logger LOG = Logger.getLogger(HybridStorage.class);

    private volatile boolean released;
    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ScheduledExecutorService scheduler;
    private final Object flushLock = new Object();
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    public HybridStorage(Path filePath, TypeReference<Map<K, V>> typeReference, long flushIntervalMs) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.scheduler = StorageFiles.scheduleEvery("hybrid-storage-flush", flushIntervalMs, this::flushIfDirty);
    }

    @Override
    public synchronized void put(K key, V value) {
        requireOpen();
        store.put(key, value);
        dirty.set(true);
    }

    @Override
    public synchronized void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        // Applied in Map.copyOf / Set.copyOf order, so the file written from the map is laid out as before.
        candidate.keySet().removeAll(Set.copyOf(batch.deletes()));
        candidate.putAll(Map.copyOf(batch.puts()));
        store = candidate;
        dirty.set(true);
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        store.remove(key);
        dirty.set(true);
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Set.copyOf(store.keySet());
    }

    @Override
    public boolean isEmpty() {
        return store.isEmpty();
    }

    @Override
    public void flush() {
        persistToDisk();
    }

    /**
     * Writes the whole store to its file now, without waiting for the flush interval, through a {@code .tmp} sibling
     * and an atomic move, so once this returns the file holds every write made before it and survives a process
     * crash (there is no fsync, so not a power loss). A write made while the file is written stays pending for the
     * next flush.
     *
     * @throws StorageException when the file cannot be written; the store stays pending for the next flush
     */
    @Override
    public void checkpoint() {
        synchronized (flushLock) {
            requireOpen();
            try {
                writeFile(store);
            } catch (JacksonException | IOException e) {
                dirty.set(true);
                throw new StorageException("Failed to persist data to " + filePath, e);
            }
        }
    }

    @Override
    public synchronized void load() {
        requireOpen();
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
            StorageQuarantine.quarantine(filePath, JacksonExceptions.asIOException(e), LOG);
        }
    }

    /**
     * Empties the store and writes the empty file now, as the persistent and WAL backends do, rather than leaving it
     * to the flush interval: a caller that clears is usually resetting, and may stop the emulator straight after, so a
     * deferred write would let the next load bring back the data the reset removed. A failed write marks the store
     * dirty, so the background flush retries.
     */
    @Override
    public synchronized void clear() {
        store.clear();
        persistToDisk();
    }

    public void shutdown() {
        boolean stopped = StorageFiles.stop(scheduler);
        try {
            flush();
        } finally {
            if (stopped) {
                fenceWrites();
            }
        }
    }

    /**
     * Stops the background flusher without a final flush. It is for the factory's lifecycle: do not write through the
     * store afterwards.
     *
     * @return whether the flusher has exited, so no flush can still be running
     */
    @Override
    public boolean stopWorkers() {
        if (!StorageFiles.stop(scheduler)) {
            return false;
        }
        fenceWrites();
        return true;
    }

    @Override
    public boolean workersStopped() {
        return scheduler.isTerminated();
    }

    private void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            persistToDisk();
        }
    }

    private void persistToDisk() {
        synchronized (flushLock) {
            if (released) {
                LOG.debugv("Storage {0} was released; changes remain in memory only", filePath);
                return;
            }
            try {
                writeFile(store);
            } catch (JacksonException | IOException e) {
                LOG.errorv(e, "Failed to persist data to {0}", filePath);
                dirty.set(true);
            }
        }
    }

    private synchronized void fenceWrites() {
        synchronized (flushLock) {
            released = true;
        }
    }

    private void requireOpen() {
        if (released) {
            throw new StorageException("Storage was released: " + filePath);
        }
    }

    private void writeFile(Map<K, V> snapshot) throws IOException {
        StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), snapshot));
        LOG.debugv("Flushed {0} entries to {1}", snapshot.size(), filePath);
    }
}
