package io.floci.core.storage;

import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.floci.core.storage.WalFormat.HEADER_LENGTH;
import static io.floci.core.storage.WalFormat.MAGIC_LENGTH;
import static io.floci.core.storage.WalFormat.OP_BATCH;
import static io.floci.core.storage.WalFormat.OP_DELETE;
import static io.floci.core.storage.WalFormat.OP_DELETE_BATCH;
import static io.floci.core.storage.WalFormat.OP_MIXED_BATCH;
import static io.floci.core.storage.WalFormat.OP_PUT;
import static io.floci.core.storage.WalFormat.VERSION_1;

/**
 * Write-Ahead Log storage: in-memory reads with append-only binary WAL for durability.
 * Periodic compaction writes a full snapshot and truncates the WAL, and is skipped while
 * nothing has changed since the last snapshot.
 * On startup: load snapshot, then replay WAL entries after snapshot.
 *
 * <p>Version 1 log format: a 5-byte header, the magic bytes {@code FLWL} ({@code 0x46 0x4C 0x57 0x4C}) and the
 * version byte {@code 0x01}, then records:
 * <pre>
 *   PUT:          [0x01] [4-byte key length] [key bytes] [4-byte value length] [value bytes]
 *   DELETE:       [0x02] [4-byte key length] [key bytes]
 *   BATCH:        [0x03] [4-byte map length] [CBOR map of puts]
 *   DELETE_BATCH: [0x04] [4-byte array length] [CBOR array of deleted keys]
 *   MIXED_BATCH:  [0x05] [4-byte length] [CBOR map {"deletes": [keys...], "puts": {key: value...}}]
 * </pre>
 * A mixed batch's map holds exactly those two entries, in that order; its deletes are applied before its puts.
 * Keys and values are Jackson CBOR. Snapshot files use indented JSON for debuggability. A new or emptied log gets
 * its header when the store opens it for writing. {@link WalFormat} holds the header and op bytes as public
 * constants.
 *
 * <p>A log without the header was written by an emulator before it used this class, and is read with the
 * {@link WalDialect} its owner declares. {@link #load()} replays such a log, then at once writes the snapshot
 * and replaces the log with an empty version 1 log, before it accepts any write; a version 1 record is never
 * appended to a headerless log. Once a log has been rewritten, an emulator release from before it used this
 * class can no longer read the records written after that; the snapshot keeps the format it always had.
 *
 * <p>An incomplete last record (a length that runs past the end of the file, as a crash mid-append leaves it) is
 * cut off, and records appended later are replayed on the next load. So is a tail of only zero bytes starting where
 * a record would, which a crash leaves on some file systems. Any other record the log's format has no
 * reading for (an op byte its format or dialect does not have, a complete payload that does not decode, a negative
 * length, a header of another version) fails {@link #load()} with a {@link WalFormatException} and leaves the log
 * as it is, so nothing in it is lost.
 */
public class WalStorage<K, V> implements StorageBackend<K, V>, StorageWorkers {

    private static final Logger LOG = Logger.getLogger(WalStorage.class);

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path snapshotPath;
    private final Path walPath;
    private final ObjectMapper snapshotMapper;
    private final ObjectMapper walMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ReentrantReadWriteLock compactionLock = new ReentrantReadWriteLock();
    private final ScheduledExecutorService scheduler;
    private final ChannelSync channelSync;
    private final WalDialect legacyDialect;
    private volatile DataOutputStream walWriter;
    private volatile IOException walFailure;
    // One complete archive per failed-log episode, even when publication needs repeated retries.
    private Path recoveryArchive;
    // Mutations and compaction hold the write lock; idle stores need no new snapshot.
    private volatile boolean dirty;
    // Removed from memory, but their DELETE record could not be appended; guarded by the write lock.
    private final Set<K> unloggedRemovals = new LinkedHashSet<>();
    // Set by stopWorkers() under the write lock: the files may belong to another emulator now, so nothing writes them.
    private volatile boolean released;
    // Whether a removal after the release was logged at error, so later ones go to debug; guarded by the write lock.
    private boolean releasedRemovalLogged;

    @FunctionalInterface
    interface ChannelSync {
        void force(FileChannel channel) throws IOException;
    }

    /**
     * A store whose log, when it has no version 1 header, is in {@code legacyDialect}: the dialect of the logs its
     * emulator wrote before it used floci-core. There is no default; a log read in another emulator's dialect could
     * accept records its owner never wrote.
     */
    public WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
                      long compactionIntervalMs, WalDialect legacyDialect) {
        this(snapshotPath, walPath, typeReference, compactionIntervalMs, legacyDialect, channel -> channel.force(true));
    }

    WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
               long compactionIntervalMs, WalDialect legacyDialect, ChannelSync channelSync) {
        this.legacyDialect = Objects.requireNonNull(legacyDialect, "legacyDialect");
        this.channelSync = channelSync;
        this.snapshotPath = snapshotPath;
        this.walPath = walPath;
        this.typeReference = typeReference;

        this.snapshotMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.walMapper = StorageJson.cborMapper();

        this.scheduler = StorageFiles.scheduleEvery("wal-storage-compaction", compactionIntervalMs, this::compact);
    }

    List<Path> files() {
        return List.of(snapshotPath, walPath);
    }

    @Override
    public void put(K key, V value) {
        byte[] record = encodePuts(Map.of(key, value));
        compactionLock.writeLock().lock();
        try {
            appendUnloggedRemovals();
            commitBufferedRecord(record);
            store.put(key, value);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Encodes every entry before publishing or appending any of them, then appends them as one buffer of PUT
     * records. Not atomic: a crash can leave part of the group in the log; {@link #apply} writes one batch record.
     */
    @Override
    public void putAll(Map<K, V> entries) {
        Map<K, V> replacements = Map.copyOf(entries);
        if (replacements.isEmpty()) {
            return;
        }
        byte[] records = encodePuts(replacements);
        compactionLock.writeLock().lock();
        try {
            appendUnloggedRemovals();
            commitBufferedRecord(records);
            store.putAll(replacements);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * A batch of puts only is one length-delimited CBOR map ({@code 0x03}), a batch of deletes only one
     * length-delimited CBOR key array ({@code 0x04}), and a batch of both one mixed batch record
     * ({@code 0x05}); replay applies each only after the entire frame decodes.
     */
    @Override
    public void apply(StorageBatch<K, V> batch) {
        // Encoded in Map.copyOf / Set.copyOf order, as these records have always been.
        Map<K, V> replacements = Map.copyOf(batch.puts());
        Set<K> deletions = Set.copyOf(batch.deletes());
        if (!replacements.isEmpty() && !deletions.isEmpty()) {
            // A new record, so it keeps the caller's order and its bytes are the same from run to run.
            byte[] payload;
            try {
                payload = walMapper.writeValueAsBytes(new MixedBatch<>(List.copyOf(batch.deletes()), batch.puts()));
            } catch (JacksonException exception) {
                throw new StorageException("Failed to encode mixed WAL batch", JacksonExceptions.asIOException(exception));
            }
            commitBatch(OP_MIXED_BATCH, payload, replacements, deletions);
        } else if (!replacements.isEmpty()) {
            byte[] payload;
            try {
                payload = walMapper.writeValueAsBytes(replacements);
            } catch (JacksonException exception) {
                throw new StorageException("Failed to encode atomic WAL batch", JacksonExceptions.asIOException(exception));
            }
            commitBatch(OP_BATCH, payload, replacements, Set.of());
        } else if (!deletions.isEmpty()) {
            byte[] payload;
            try {
                payload = walMapper.writeValueAsBytes(deletions);
            } catch (JacksonException exception) {
                throw new StorageException("Failed to encode atomic WAL deletions", JacksonExceptions.asIOException(exception));
            }
            commitBatch(OP_DELETE_BATCH, payload, Map.of(), deletions);
        }
    }

    private void commitBatch(byte operation, byte[] payload, Map<K, V> replacements, Set<K> deletions) {
        compactionLock.writeLock().lock();
        try {
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            candidate.keySet().removeAll(deletions);
            candidate.putAll(replacements);
            ByteBuffer record = ByteBuffer.allocate(1 + Integer.BYTES + payload.length);
            record.put(operation).putInt(payload.length).put(payload).flip();
            appendUnloggedRemovals();
            commitRecord(record);
            store = candidate;
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    /**
     * Best effort, as in the other backends: the entry is removed even when its DELETE record cannot be appended,
     * and the failure is logged. The removal is then appended ahead of the next record that is, or saved by the
     * next compaction, so a replay does not bring the entry back once either has happened. While the log is failed,
     * the next checkpoint or compaction first preserves the uncertain log and atomically replaces it with the
     * published memory state, including pending removals. Until that succeeds the removal is kept in memory only. Putting a removed entry back
     * would undo what the caller asked to take away, such as a revoked credential.
     */
    @Override
    public void delete(K key) {
        byte[] record = encodeDelete(Objects.requireNonNull(key));
        compactionLock.writeLock().lock();
        try {
            try {
                appendUnloggedRemovals();
                commitBufferedRecord(record);
            } catch (StorageException exception) {
                unloggedRemovals.add(key);
                if (released && releasedRemovalLogged) {
                    LOG.debugv("Removed an entry from memory only: {0} was released", walPath);
                } else if (released) {
                    releasedRemovalLogged = true;
                    LOG.errorv(exception, "Removed an entry from memory only: {0} was released when its workers "
                            + "stopped, so the removal is not saved; later ones are logged at debug", walPath);
                } else {
                    LOG.errorv(exception, "Removed an entry from memory but could not log the removal to {0}; the "
                            + "next write or compaction that succeeds saves it, and until then a restart brings the "
                            + "entry back", walPath);
                }
            }
            store.remove(key);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Removes the entry like {@link #delete}. When its DELETE record is appended, that record is the removal on disk
     * and nothing more is written; when it cannot be, a compaction saves the removal now, or this throws.
     */
    @Override
    public void deleteDurably(K key) {
        compactionLock.writeLock().lock();
        try {
            delete(key);
            if (unloggedRemovals.contains(key)) {
                checkpoint();
            }
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /** Appends the DELETE records an earlier failed append could not, ahead of the caller's record. */
    private void appendUnloggedRemovals() {
        if (unloggedRemovals.isEmpty()) {
            return;
        }
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        for (K key : unloggedRemovals) {
            records.writeBytes(encodeDelete(key));
        }
        commitBufferedRecord(records.toByteArray());
        unloggedRemovals.clear();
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
        compact();
    }

    /**
     * Compacts now: writes the store to the snapshot through a {@code .tmp} sibling and an atomic move, then
     * replaces the log with an empty one, so once this returns the snapshot holds every write made before it and
     * survives a process crash (there is no fsync of the snapshot, so not a power loss). A store with nothing new
     * since its last snapshot is already there and writes nothing.
     *
     * @throws StorageException when the snapshot or the log cannot be written, when an earlier write left the
     *                          log uncertain without a pending removal to recover, or after {@link #stopWorkers()}
     */
    @Override
    public void checkpoint() {
        compactionLock.writeLock().lock();
        try {
            if (released) {
                throw releasedFailure();
            }
            if (walFailure != null && !unloggedRemovals.isEmpty()) {
                recoverRemovals();
            }
            if (walFailure != null) {
                throw new StorageException("WAL " + walPath + " needs recovery after an uncertain write, so its "
                        + "contents cannot be checkpointed", walFailure);
            }
            if (dirty) {
                compactNow();
            }
        } catch (JacksonException | IOException e) {
            throw new StorageException("Failed to compact WAL storage at " + walPath, e);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Loads the snapshot and replays the log over it. A headerless log is read in this store's
     * {@link WalDialect}, then folded into the snapshot and replaced by an empty version 1 log. The whole load holds
     * the write lock, so a {@link #stopWorkers()} that races it waits until the load has cut the log's tail,
     * rewritten a headerless log and opened the writer, and none of that happens after it.
     *
     * @throws WalFormatException when the log holds a record its format has no reading for; the log is left as it is
     * @throws UncheckedIOException when the log cannot be read, or (a {@link StorageException}) a headerless log
     *                              cannot be rewritten or {@link #stopWorkers()} has run; the log is left as it is
     */
    @Override
    public void load() {
        compactionLock.writeLock().lock();
        try {
            if (released) {
                throw releasedFailure();
            }
            load(true);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void load(boolean writable) {
        if (Files.exists(snapshotPath)) {
            try {
                Map<K, V> data = snapshotMapper.readValue(snapshotPath.toFile(), typeReference);
                store.clear();
                store.putAll(data);
                LOG.infov("Loaded {0} entries from snapshot {1}", store.size(), snapshotPath);
            } catch (JacksonException e) {
                StorageQuarantine.quarantine(snapshotPath, JacksonExceptions.asIOException(e), LOG);
            }
        }

        boolean legacy = false;
        if (Files.exists(walPath)) {
            Replay replay = replayWal(writable);
            legacy = replay.legacy();
            LOG.infov("Replayed {0} WAL entries from {1}", replay.records(), walPath);
            if (replay.records() > 0) {
                // The snapshot is behind the log; the next compaction folds the log in.
                dirty = true;
            }
        }
        if (!writable) {
            return;
        }
        if (legacy) {
            rewriteLegacyLog();
        }
        openWalWriter();
    }

    /**
     * Folds a headerless log, already replayed, into the snapshot, then replaces it with an empty version 1 log.
     * The snapshot is written first: a crash between the two leaves the old log beside a snapshot that already
     * holds it, and replaying it again over that snapshot gives the same store.
     */
    private void rewriteLegacyLog() {
        try {
            StorageFiles.writeAtomically(snapshotPath, tempFile -> snapshotMapper.writeValue(tempFile.toFile(), store));
            StorageFiles.writeAtomically(walPath, tempFile -> Files.write(tempFile, WalFormat.header()));
        } catch (JacksonException | IOException exception) {
            throw new StorageException("Failed to rewrite the " + legacyDialect + " WAL " + walPath
                    + " in the current format; it was left as it is", JacksonExceptions.asIOException(exception));
        }
        dirty = false;
        LOG.infov("Rewrote the {0} WAL {1} as a version 1 log, its {2} entries in snapshot {3}",
                legacyDialect, walPath, store.size(), snapshotPath);
    }

    @Override
    public void clear() {
        compactionLock.writeLock().lock();
        try {
            store.clear();
            unloggedRemovals.clear();
            if (released) {
                LOG.errorv("Cleared {0} in memory only: it was released when its workers stopped, so its files are "
                        + "left as they are", walPath);
                return;
            }
            closeWalWriter();
            try {
                Files.deleteIfExists(walPath);
                Files.deleteIfExists(snapshotPath);
                dirty = false;
                walFailure = null;
                recoveryArchive = null;
            } catch (IOException e) {
                LOG.errorv(e, "Failed to delete WAL/snapshot files");
                // A snapshot that survived must be overwritten by the next compaction.
                dirty = true;
            }
            openWalWriter();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    public void shutdown() {
        // Not stopWorkers(): that would also fence off the final compaction.
        StorageFiles.stop(scheduler);
        compactionLock.writeLock().lock();
        try {
            compact();
            closeWalWriter();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Stops the background compaction without a final compaction, then closes the log for good. It is for the
     * factory's lifecycle: once it returns {@code true}, the store writes nothing more to its files, which another
     * emulator may own after {@link StorageFactory#releaseDataDirectory()}. {@code put}, {@code putAll},
     * {@code apply}, {@code deleteDurably}, {@link #checkpoint()} and {@link #load()} throw a
     * {@link StorageException}; {@link #delete} and {@link #clear()} change memory only and log it; {@link #flush()}
     * and {@link #shutdown()} write nothing. When the compaction thread does not exit the log stays open, and the
     * factory keeps the directory locked.
     *
     * @return whether the compaction thread has exited, so no compaction can still be running
     */
    @Override
    public boolean stopWorkers() {
        if (!StorageFiles.stop(scheduler)) {
            return false;
        }
        compactionLock.writeLock().lock();
        try {
            released = true;
            closeWalWriter();
        } finally {
            compactionLock.writeLock().unlock();
        }
        return true;
    }

    @Override
    public boolean workersStopped() {
        return scheduler.isTerminated();
    }

    /**
     * Reads the store a snapshot and its log hold, replaying the log over the snapshot, and
     * leaves both files as they are: nothing is compacted, rewritten, cut or deleted. A headerless log is read
     * in {@code legacyDialect}, which the caller must name, as for the constructor.
     */
    public static <K, V> Map<K, V> readContents(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
                                                WalDialect legacyDialect) {
        WalStorage<K, V> reader = new WalStorage<>(snapshotPath, walPath, typeReference, Long.MAX_VALUE, legacyDialect);
        try {
            reader.load(false);
            return new HashMap<>(reader.store);
        } finally {
            StorageFiles.stop(reader.scheduler);
        }
    }

    private void compact() {
        compactionLock.writeLock().lock();
        try {
            if (!dirty || released) {
                return;
            }
            if (walFailure != null) {
                if (unloggedRemovals.isEmpty()) {
                    return;
                }
                recoverRemovals();
            }
            compactNow();
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to compact WAL storage");
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Makes the published in-memory state authoritative after a failed append and a later removal. Failed puts
     * were never published. Replace only the log first: a full mixed batch removes stale snapshot keys and puts
     * every surviving value, so replay is correct even if the process stops before snapshot compaction. The old
     * uncertain log is retained for diagnosis; it is never replayed over the replacement state.
     */
    private void recoverRemovals() throws IOException {
        Map<K, V> snapshot;
        try (InputStream input = Files.newInputStream(snapshotPath)) {
            snapshot = snapshotMapper.readValue(input, typeReference);
        } catch (NoSuchFileException missing) {
            snapshot = Map.of();
        }
        if (snapshot == null) {
            throw new IOException("Cannot recover from a null snapshot at " + snapshotPath);
        }
        Set<K> removed = new LinkedHashSet<>(snapshot.keySet());
        removed.removeAll(store.keySet());
        byte[] payload = walMapper.writeValueAsBytes(new MixedBatch<>(List.copyOf(removed), new HashMap<>(store)));
        if (!Files.isRegularFile(walPath)) {
            throw new IOException("Cannot preserve the uncertain WAL at " + walPath);
        }
        closeWalWriter();
        if (recoveryArchive == null) {
            Path retained = walPath.resolveSibling(walPath.getFileName() + ".recovery-" + UUID.randomUUID());
            try {
                Files.copy(walPath, retained);
                recoveryArchive = retained;
            } catch (IOException failure) {
                try {
                    Files.deleteIfExists(retained);
                } catch (IOException cleanupFailure) {
                    addSuppressedFailure(failure, cleanupFailure);
                }
                throw failure;
            }
        }
        Path retained = recoveryArchive;
        replaceRecoveryLog(payload);
        walFailure = null;
        recoveryArchive = null;
        unloggedRemovals.clear();
        dirty = true;
        openWalWriter();
        LOG.warnv("Recovered published memory state after a WAL failure; uncertain log retained at {0}", retained);
    }

    /** Atomically publishes the complete recovery record before any snapshot is changed. */
    void replaceRecoveryLog(byte[] payload) throws IOException {
        StorageFiles.writeAtomically(walPath, tempFile -> {
            try (DataOutputStream writer = new DataOutputStream(Files.newOutputStream(tempFile))) {
                writer.write(WalFormat.header());
                writer.writeByte(OP_MIXED_BATCH);
                writer.writeInt(payload.length);
                writer.write(payload);
            }
            try (FileChannel channel = FileChannel.open(tempFile, StandardOpenOption.WRITE)) {
                channelSync.force(channel);
            }
        });
    }

    /** Writes the snapshot and empties the log; the caller holds the write lock. */
    private void compactNow() throws IOException {
        StorageFiles.writeAtomically(snapshotPath, tempFile -> snapshotMapper.writeValue(tempFile.toFile(), store));
        dirty = false;

        closeWalWriter();
        try {
            deleteLog();
            // Only now does the snapshot alone carry every removal: a log that survived still holds their PUTs.
            unloggedRemovals.clear();
        } finally {
            // A removal still pending is appended by the next write, or saved by retrying this compaction.
            dirty = !unloggedRemovals.isEmpty();
            // Reopen even when the delete failed, so later records are still appended.
            openWalWriter();
        }

        LOG.debugv("Compacted {0} entries to snapshot, WAL truncated", store.size());
    }

    /** Deletes the log once its records are in the snapshot. Package-private so a test can make it fail. */
    void deleteLog() throws IOException {
        Files.deleteIfExists(walPath);
    }

    private void commitBufferedRecord(byte[] record) {
        ensureWriterOpen();
        long offset;
        try {
            BasicFileAttributes attributes = Files.readAttributes(walPath, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                throw new IOException("WAL path is not a regular file: " + walPath);
            }
            offset = attributes.size();
        } catch (IOException exception) {
            throw new StorageException("Failed to inspect WAL at " + walPath, exception);
        }
        DataOutputStream writer = walWriter;
        try {
            writer.write(record);
            writer.flush();
        } catch (IOException exception) {
            rollbackBufferedRecord(writer, offset, exception);
            throw new StorageException("Failed to append WAL record to " + walPath, exception);
        }
    }

    private void rollbackBufferedRecord(DataOutputStream writer, long offset, IOException exception) {
        walWriter = null;
        try {
            // Closing may flush pending bytes, so it must happen before truncating the failed append.
            writer.close();
        } catch (IOException closeFailure) {
            addSuppressedFailure(exception, closeFailure);
            walFailure = closeFailure;
        }
        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            channel.truncate(offset);
        } catch (IOException rollbackFailure) {
            addSuppressedFailure(exception, rollbackFailure);
            walFailure = rollbackFailure;
        }
        if (walFailure == null) {
            try {
                walWriter = newWalWriter();
            } catch (IOException reopenFailure) {
                addSuppressedFailure(exception, reopenFailure);
                walFailure = reopenFailure;
            }
        }
    }

    private static void addSuppressedFailure(IOException exception, IOException additionalFailure) {
        if (exception != additionalFailure) {
            exception.addSuppressed(additionalFailure);
        }
    }

    private void ensureWriterOpen() {
        if (released) {
            throw releasedFailure();
        }
        if (walFailure != null) {
            throw new StorageException("WAL recovery is required after an uncertain write", walFailure);
        }
        if (walWriter == null) {
            throw new StorageException("WAL writer is not open");
        }
    }

    private StorageException releasedFailure() {
        return new StorageException("WAL writer is not open", new IOException("WAL " + walPath + " was released when "
                + "its workers stopped, so nothing more is written to it or its snapshot"));
    }

    private void commitRecord(ByteBuffer record) {
        ensureWriterOpen();
        try {
            walWriter.flush();
        } catch (IOException exception) {
            walFailure = exception;
            closeWalWriter();
            throw new StorageException("Failed to flush WAL writer at " + walPath, exception);
        }
        try {
            FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE);
            try {
                long offset = channel.size();
                channel.position(offset);
                try {
                    while (record.hasRemaining()) {
                        channel.write(record);
                    }
                    channelSync.force(channel);
                } catch (IOException exception) {
                    try {
                        channel.truncate(offset);
                        channelSync.force(channel);
                    } catch (IOException rollbackFailure) {
                        addSuppressedFailure(exception, rollbackFailure);
                        walFailure = rollbackFailure;
                        closeWalWriter();
                    }
                    throw exception;
                }
            } finally {
                try {
                    channel.close();
                } catch (IOException exception) {
                    LOG.warnv(exception, "Failed to close WAL commit channel for {0}", walPath);
                }
            }
        } catch (IOException exception) {
            throw new StorageException("Failed to commit WAL record to " + walPath, exception);
        }
    }

    private byte[] encodePuts(Map<K, V> entries) {
        try {
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            DataOutputStream records = new DataOutputStream(batch);
            for (Map.Entry<K, V> entry : entries.entrySet()) {
                byte[] key = walMapper.writeValueAsBytes(entry.getKey());
                byte[] value = walMapper.writeValueAsBytes(entry.getValue());
                records.writeByte(OP_PUT);
                records.writeInt(key.length);
                records.write(key);
                records.writeInt(value.length);
                records.write(value);
            }
            records.flush();
            return batch.toByteArray();
        } catch (JacksonException | IOException exception) {
            throw new StorageException("Failed to encode PUT WAL entries", JacksonExceptions.asIOException(exception));
        }
    }

    private byte[] encodeDelete(K key) {
        try {
            byte[] encodedKey = walMapper.writeValueAsBytes(key);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream record = new DataOutputStream(bytes);
            record.writeByte(OP_DELETE);
            record.writeInt(encodedKey.length);
            record.write(encodedKey);
            record.flush();
            return bytes.toByteArray();
        } catch (JacksonException | IOException exception) {
            throw new StorageException("Failed to encode DELETE WAL entry", JacksonExceptions.asIOException(exception));
        }
    }

    /** How many records a replay applied, and whether the log had no version 1 header. */
    private record Replay(int records, boolean legacy) {
    }

    /** The two halves of a mixed batch record ({@code 0x05}), in the order they are written and applied. */
    record MixedBatch<K, V>(List<K> deletes, Map<K, V> puts) {
    }

    /** The bytes left in a log after a frame length that runs past them: an incomplete last record. */
    private static final class TornRecord extends Exception {
        private static final long serialVersionUID = 1L;

        TornRecord() {
            super(null, null, false, false);
        }
    }

    /**
     * Replays the log on top of the snapshot.
     * <p>
     * Replay stops at an incomplete last record: a header or length cut short by the end of the file, a length
     * that points past it, as a crash mid-append leaves it, or a tail of only zero bytes. When {@code cutTail} is set the bytes from that record
     * onwards are cut off, so records appended afterwards sit behind a valid record and are replayed on the next
     * load instead of being lost behind it. Any other record that cannot be read throws a
     * {@link WalFormatException}, and a read error that is not a framing problem an {@link UncheckedIOException};
     * both leave the file alone.
     */
    private Replay replayWal(boolean cutTail) {
        long fileSize;
        try {
            fileSize = Files.size(walPath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the size of WAL " + walPath, e);
        }
        int replayed = 0;
        long consumed = 0;
        boolean legacy = false;
        boolean torn = false;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(walPath)))) {
            if (fileSize > 0) {
                in.mark(HEADER_LENGTH);
                byte first = in.readByte();
                if (first == WalFormat.headerByte(0)) {
                    consumed = readHeader(in, fileSize);
                    torn = consumed < 0;
                } else {
                    in.reset();
                    legacy = true;
                }
            }
            while (!torn && consumed < fileSize) {
                byte op = in.readByte();
                if (op == 0 && zeroTail(in, consumed, fileSize)) {
                    torn = true;
                    break;
                }
                if (legacy ? !legacyDialect.reads(op) : op < OP_PUT || op > OP_MIXED_BATCH) {
                    throw new WalFormatException(walPath, consumed, "op byte " + op + " is not a record of "
                            + (legacy ? "a headerless log in the " + legacyDialect + " dialect" : "a version 1 log"),
                            null);
                }
                long left = fileSize - consumed - 1;
                byte[] first = readFrame(in, left, consumed, op);
                byte[] second = op == OP_PUT ? readFrame(in, left - 4 - first.length, consumed, op) : null;
                try {
                    replayRecord(op, legacy, first, second);
                } catch (JacksonException | IOException e) {
                    throw new WalFormatException(walPath, consumed,
                            "the record with op byte " + op + " does not decode: " + e.getMessage(), e);
                }
                consumed += 1 + 4 + first.length + (second == null ? 0 : 4 + second.length);
                replayed++;
            }
        } catch (TornRecord e) {
            torn = true;
        } catch (EOFException e) {
            // Only a length cut short by the end of the file reads past it.
            torn = true;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to replay WAL from " + walPath + " (read " + replayed
                    + " entries before the error); it was left as it is", e);
        }
        if (torn) {
            long from = Math.max(consumed, 0);
            LOG.warnv("WAL {0} ends with an incomplete record or zero bytes at offset {1}", walPath, from);
            if (cutTail) {
                cutWalTail(from, fileSize);
            }
        }
        return new Replay(replayed, legacy);
    }

    /**
     * Whether the log, from the {@code 0x00} op byte just read at {@code offset} to its end, holds only zero bytes:
     * what a crash leaves on some file systems, treated as an incomplete last record. A zero op byte followed by
     * anything else is corruption and throws.
     */
    private boolean zeroTail(DataInputStream in, long offset, long fileSize) throws IOException {
        byte[] rest = in.readAllBytes();
        for (byte b : rest) {
            if (b != 0) {
                throw new WalFormatException(walPath, offset, "op byte 0 is not a record, and the "
                        + (fileSize - offset) + " bytes from it to the end of the file are not all zero", null);
            }
        }
        LOG.warnv("WAL {0} ends with {1} zero bytes at offset {2}, as a crash can leave it; they are not records",
                walPath, fileSize - offset, offset);
        return true;
    }

    /**
     * Reads the rest of a version 1 header whose first byte has been read, and returns the bytes it takes, or
     * {@code -1} when the file ends inside it.
     */
    private long readHeader(DataInputStream in, long fileSize) throws IOException {
        byte[] rest = in.readNBytes(HEADER_LENGTH - 1);
        for (int i = 0; i < rest.length && i < MAGIC_LENGTH - 1; i++) {
            if (rest[i] != WalFormat.headerByte(i + 1)) {
                throw new WalFormatException(walPath, 0, "it starts with byte " + WalFormat.headerByte(0)
                        + ", which is neither a record nor the start of a version 1 header", null);
            }
        }
        if (rest.length < HEADER_LENGTH - 1) {
            return -1;
        }
        if (rest[MAGIC_LENGTH - 1] != VERSION_1) {
            throw new WalFormatException(walPath, 0, "its header is of format version " + rest[MAGIC_LENGTH - 1]
                    + ", and this release reads version " + VERSION_1, null);
        }
        return HEADER_LENGTH;
    }

    @SuppressWarnings("unchecked")
    private void replayRecord(byte op, boolean legacy, byte[] first, byte[] second) throws IOException {
        JavaType mapType = walMapper.constructType(typeReference.getType());
        if (op == OP_PUT) {
            K key = (K) walMapper.readValue(first, Object.class);
            V value = walMapper.readValue(second, mapType.getContentType());
            store.put(key, value);
        } else if (op == OP_DELETE) {
            K key = (K) walMapper.readValue(first, Object.class);
            store.remove(key);
        } else if (op == OP_BATCH && legacy && legacyDialect == WalDialect.AZURE_BINARY) {
            replayAzureBatch(first, mapType);
        } else if (op == OP_BATCH) {
            Map<K, V> batch = walMapper.readValue(first, mapType);
            if (batch == null || batch.entrySet().stream()
                    .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
                throw new IOException("a batch with a null map, key or value");
            }
            store.putAll(batch);
        } else if (op == OP_DELETE_BATCH) {
            List<K> keys = walMapper.readValue(first, walMapper.getTypeFactory().constructCollectionType(
                    List.class, mapType.getKeyType()));
            if (keys == null || keys.stream().anyMatch(key -> key == null)) {
                throw new IOException("a deletion batch with a null array or key");
            }
            keys.forEach(store::remove);
        } else {
            MixedBatch<K, V> batch = walMapper.readValue(first, walMapper.getTypeFactory().constructParametricType(
                    MixedBatch.class, mapType.getKeyType(), mapType.getContentType()));
            if (batch == null || batch.deletes() == null || batch.puts() == null
                    || batch.deletes().stream().anyMatch(key -> key == null)
                    || batch.puts().entrySet().stream()
                            .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
                throw new IOException("a mixed batch with a missing half or a null key or value");
            }
            batch.deletes().forEach(store::remove);
            store.putAll(batch.puts());
        }
    }

    /**
     * floci-az's batch frame: a 4-byte delete count and that many length-prefixed CBOR keys, then a 4-byte put
     * count and that many length-prefixed CBOR keys and values. Applied deletes first, once all of it decodes.
     */
    @SuppressWarnings("unchecked")
    private void replayAzureBatch(byte[] payload, JavaType mapType) throws IOException {
        List<K> deletes = new ArrayList<>();
        Map<K, V> puts = new LinkedHashMap<>();
        try (DataInputStream batch = new DataInputStream(new ByteArrayInputStream(payload))) {
            int deleteCount = readCount(batch);
            for (int i = 0; i < deleteCount; i++) {
                deletes.add((K) walMapper.readValue(readAzureFrame(batch), Object.class));
            }
            int putCount = readCount(batch);
            for (int i = 0; i < putCount; i++) {
                K key = (K) walMapper.readValue(readAzureFrame(batch), Object.class);
                puts.put(key, walMapper.readValue(readAzureFrame(batch), mapType.getContentType()));
            }
            if (batch.available() != 0) {
                throw new IOException(batch.available() + " bytes after the batch's last entry");
            }
        } catch (EOFException e) {
            throw new IOException("the batch ends inside an entry", e);
        }
        if (deletes.contains(null) || puts.containsKey(null) || puts.containsValue(null)) {
            throw new IOException("a batch with a null key or value");
        }
        deletes.forEach(store::remove);
        store.putAll(puts);
    }

    private static int readCount(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > in.available()) {
            throw new IOException("an entry count of " + count + " in a batch of " + in.available() + " more bytes");
        }
        return count;
    }

    private static byte[] readAzureFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) {
            throw new IOException("an entry length of " + length + " in a batch of " + in.available() + " more bytes");
        }
        return in.readNBytes(length);
    }

    /**
     * Reads one length-prefixed frame. A length the file ends inside of, or one larger than the bytes left in the
     * file, marks an incomplete last record; a negative length is not something an incomplete write leaves, and
     * fails the read.
     */
    private byte[] readFrame(DataInputStream in, long bytesLeft, long recordOffset, byte op)
            throws IOException, TornRecord {
        if (bytesLeft < 4) {
            throw new TornRecord();
        }
        int length = in.readInt();
        if (length < 0) {
            throw new WalFormatException(walPath, recordOffset,
                    "the record with op byte " + op + " has a negative length " + length, null);
        }
        if (length > bytesLeft - 4) {
            throw new TornRecord();
        }
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw new TornRecord();
        }
        return bytes;
    }

    private void cutWalTail(long lastGoodOffset, long fileSize) {
        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            channel.truncate(lastGoodOffset);
            LOG.warnv("Cut {0} unreadable bytes from the end of WAL {1} at offset {2}; "
                    + "the entries in them are lost, entries appended from now on are replayed on the next load",
                    fileSize - lastGoodOffset, walPath, lastGoodOffset);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to cut the unreadable tail of WAL {0}; entries appended after it "
                    + "will not be replayed until the next compaction", walPath);
        }
    }

    /**
     * Opens the log after {@link #load()}, {@link #clear()} and a compaction, which all hold the write lock. It refuses
     * once {@link #stopWorkers()} has closed the log, so none of them reopens it.
     */
    private void openWalWriter() {
        if (released) {
            throw releasedFailure();
        }
        if (walFailure != null) {
            return;
        }
        try {
            walWriter = newWalWriter();
        } catch (IOException e) {
            LOG.errorv(e, "Failed to open WAL writer at {0}", walPath);
        }
    }

    /** Opens the log for appends; a missing or empty log gets the version 1 header first. */
    private DataOutputStream newWalWriter() throws IOException {
        Files.createDirectories(walPath.getParent());
        DataOutputStream writer = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(walPath,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)));
        try {
            if (Files.size(walPath) == 0) {
                writer.write(WalFormat.header());
                writer.flush();
            }
        } catch (IOException e) {
            try {
                writer.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        return writer;
    }

    private void closeWalWriter() {
        if (walWriter != null) {
            try {
                walWriter.close();
            } catch (IOException e) {
                LOG.errorv(e, "Failed to close WAL writer");
            }
            walWriter = null;
        }
    }
}
