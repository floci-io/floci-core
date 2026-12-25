/**
 * Key-value storage behind the emulators' services: one {@link StorageBackend} interface
 * and its in-memory, persistent (JSON file, written through), hybrid (JSON file, flushed periodically) and
 * write-ahead log backends.
 *
 * <p>The files these backends write are the files the emulators already have on disk: indented JSON with
 * ISO-8601 dates, replaced through a {@code .tmp} sibling and an atomic move, and a write-ahead log of
 * length-prefixed CBOR records over a JSON snapshot. The log is in version 1 of its format, which starts with a
 * header ({@code FLWL} and the version byte); a headerless log an emulator wrote before is read once in the
 * {@link WalDialect} the emulator declares and then rewritten in version 1. Changing what they write is a
 * major version.
 *
 * <p>{@link ScopedStorageBackend} keeps one emulator's scopes (accounts, projects, tenancies)
 * apart in one backend; an emulator that also keeps Regions apart inside a scope builds that view on it. Each
 * emulator supplies a {@link ScopeKeyCodec} with the key format its users have on disk, and a
 * {@link ScopeSupplier} for the scope of the current call.
 *
 * <p>{@link StorageFactory} builds each service's backend in the storage mode the emulator's {@link StorageSettings}
 * give it, behind the view the emulator's {@link StoreScoping} for the call builds, or unscoped; locks the data
 * directory before the first store that writes to disk; and flushes, checkpoints and stops every store it built.
 * {@link StorageBackend#checkpoint()} is the durable boundary: once it returns the store's contents survive a process
 * crash, and a failure throws a {@link StorageException}, as every write failure of the file backends does. {@link WalFormat} documents the log's bytes.
 *
 * <p>{@link PersistentPathValidator} checks at startup that the persistent path is writable when any of the emulator's
 * {@link StoredServices} writes to disk.
 */
package io.floci.core.storage;
