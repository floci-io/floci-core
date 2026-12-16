package io.floci.core.storage;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Generic storage abstraction for the Floci emulators.
 *
 * <p>What each operation of this package's backends does when the file behind it cannot be written. A failure that
 * is reported throws a {@link StorageException}, an {@code UncheckedIOException}; the in-memory backend never fails.
 *
 * <table>
 *   <caption>Failed writes, per backend</caption>
 *   <tr><th>Operation</th><th>Persistent</th><th>Write-ahead log</th><th>Hybrid</th></tr>
 *   <tr><td>{@code put}, {@code putAll}</td><td>throws, undone</td><td>throws, not applied</td>
 *       <td>applied in memory, written by a later flush</td></tr>
 *   <tr><td>{@code delete}</td><td>kept, logged</td><td>kept, logged</td><td>applied in memory</td></tr>
 *   <tr><td>{@link #deleteDurably}</td><td>kept, throws</td><td>kept, throws</td><td>kept, throws</td></tr>
 *   <tr><td>{@code clear}</td><td>kept, logged</td><td>kept, logged</td><td>kept, logged</td></tr>
 *   <tr><td>{@link #apply}</td><td>throws, not applied</td><td>throws, not applied</td><td>applied in memory</td></tr>
 *   <tr><td>{@link #flush()}</td><td>logged</td><td>logged</td><td>logged, retried</td></tr>
 *   <tr><td>{@link #checkpoint()}</td><td>throws</td><td>throws</td><td>throws</td></tr>
 * </table>
 *
 * <p>In persistent and write-ahead log mode, a write that adds or replaces state fails loudly, so no value is
 * reported stored that a restart would lose. Hybrid mode writes to memory first: a value it reports stored reaches
 * disk with the next flush, and a restart before that loses it. A removal is kept even when it cannot be saved, and
 * the next write or compaction that succeeds saves it: putting a removed entry back would undo what the caller asked
 * to take away, such as a revoked credential. Until then a restart brings the entry back, and in write-ahead log mode
 * no later write succeeds once a failed write has left the log needing recovery. A caller that needs a removal on
 * disk before it answers calls {@link #deleteDurably}, which throws when it cannot.
 *
 * @param <K> the key type
 * @param <V> the value type
 */
public interface StorageBackend<K, V> {

    void put(K key, V value);

    /**
     * Stores several entries as one logical write, not as one atomic change: a reader, or a crash, may see some of
     * them and not others. Backends that can write a group more cheaply override it (one file write for persistent
     * storage, one buffer of records for the WAL). For a change that must be seen whole, use {@link #apply}.
     */
    default void putAll(Map<K, V> entries) {
        entries.forEach(this::put);
    }

    /**
     * Stores the entries as one batch: {@code apply(StorageBatch.puts(entries))}. Callers must not mutate values
     * already stored here. Kept beside {@link #apply} for the emulators that grew up with this name.
     */
    default void putAllAtomically(Map<K, V> entries) {
        apply(StorageBatch.puts(entries));
    }

    Optional<V> get(K key);

    void delete(K key);

    /**
     * Removes the entry like {@link #delete}, then makes sure the removal is on disk before returning, so a caller
     * such as a credential revocation can answer success only for a removal a restart keeps. The entry stays removed
     * in memory either way. Backends save only when the removal did not reach disk by itself.
     *
     * @throws StorageException when the removal cannot be saved; the entry is still removed in memory, and the next
     *                          write or compaction that succeeds saves it
     */
    default void deleteDurably(K key) {
        delete(key);
        checkpoint();
    }

    /**
     * Removes the keys as one batch: {@code apply(StorageBatch.deletes(keys))}. Kept beside {@link #apply} for the
     * emulators that grew up with this name.
     */
    default void deleteAllAtomically(Set<K> keys) {
        apply(StorageBatch.deletes(keys));
    }

    /**
     * Applies the batch as one change: readers of this backend see all of it or none of it, and where
     * the backend's on-disk format has a batch record, a reload sees all of it or none of it too.
     * Deletes run before puts. An empty batch changes no entries. The default throws
     * {@link UnsupportedOperationException} without changing any entries; every backend in this
     * package overrides it.
     */
    default void apply(StorageBatch<K, V> batch) {
        throw new UnsupportedOperationException(batch.puts().isEmpty() && !batch.deletes().isEmpty()
                ? "Atomic deletions are not supported by this backend"
                : "Atomic batches are not supported by this backend");
    }

    /**
     * Return a new mutable list of values whose keys pass the filter. Callers may sort,
     * filter, or otherwise mutate the returned list without affecting the underlying store.
     */
    List<V> scan(Predicate<K> keyFilter);

    /** Return all keys in this store. */
    Set<K> keys();

    /** Whether the store holds no entries. */
    default boolean isEmpty() {
        return keys().isEmpty();
    }

    /**
     * A durable boundary: once it returns, the current contents survive a process crash; a failure
     * throws. {@link #flush()} stays best-effort for lifecycle and background use. Default: flush().
     */
    default void checkpoint() {
        flush();
    }

    /** Persist data to disk if applicable. */
    void flush();

    /** Load data from disk on startup. */
    void load();

    /** Clear all data. */
    void clear();
}
