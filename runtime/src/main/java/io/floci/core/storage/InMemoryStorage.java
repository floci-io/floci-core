package io.floci.core.storage;

import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Thread-safe in-memory storage backed by ConcurrentHashMap.
 * Runtime changes stay in memory and are lost on shutdown.
 *
 * <p>A store given a seed file loads that file once, when it is loaded, and never writes it: it starts from state a
 * persistent/hybrid JSON store left there (a pre-provisioned image, say) and then keeps every change in memory only.
 * WAL snapshots and logs are not read as seed files.
 */
public class InMemoryStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(InMemoryStorage.class);

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path seedFile;
    private final TypeReference<Map<K, V>> seedType;
    private boolean seedLoaded;

    public InMemoryStorage() {
        this(null, null);
    }

    /** A store that loads {@code seedFile}, when it exists, as its starting state. */
    public InMemoryStorage(Path seedFile, TypeReference<Map<K, V>> seedType) {
        this.seedFile = seedFile;
        this.seedType = seedType;
    }

    boolean hasSeedFile() {
        return seedFile != null;
    }

    @Override
    public synchronized void put(K key, V value) {
        store.put(key, value);
    }

    @Override
    public synchronized void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.keySet().removeAll(Set.copyOf(batch.deletes()));
        candidate.putAll(Map.copyOf(batch.puts()));
        store = candidate;
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        store.remove(key);
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        List<V> result = new ArrayList<>();
        store.forEach((k, v) -> {
            if (keyFilter.test(k)) {
                result.add(v);
            }
        });
        return result;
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
        // No-op for in-memory storage
    }

    /**
     * Initializes the store from its optional seed file. A missing seed completes initialization with no entries.
     * An unreadable or invalid seed fails the load without changing the store, so initialization can be retried.
     */
    @Override
    public synchronized void load() {
        if (seedFile == null || seedLoaded) {
            return;
        }

        Map<K, V> data;
        try {
            data = readSeed();
        } catch (IOException | JacksonException e) {
            throw new StorageException("Failed to load seed file " + seedFile, e);
        }
        if (data == null) {
            throw new StorageException("Expected a JSON object in seed file " + seedFile);
        }
        if (!data.isEmpty()) {
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            for (Map.Entry<K, V> entry : data.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    throw new StorageException("Null entry for key " + entry.getKey() + " in seed file " + seedFile);
                }
                candidate.put(entry.getKey(), entry.getValue());
            }
            store = candidate;
            LOG.infov("Loaded {0} entries from {1} into memory", data.size(), seedFile);
        }
        seedLoaded = true;
    }

    private Map<K, V> readSeed() throws IOException {
        InputStream input;
        try {
            input = Files.newInputStream(seedFile);
        } catch (NoSuchFileException e) {
            return Map.of();
        }
        try (input) {
            return StorageJson.mapper().readerFor(seedType)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(input);
        }
    }

    @Override
    public synchronized void clear() {
        store.clear();
    }
}
