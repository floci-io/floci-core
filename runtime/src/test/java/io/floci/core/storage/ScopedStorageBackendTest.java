package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link ScopedStorageBackend} itself promises, whatever the emulator's codec. */
class ScopedStorageBackendTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    /** A store that records the scopes it is told were written. */
    private static final class IndexedStore extends ScopedStorageBackend<String> {

        final List<String> written = new ArrayList<>();

        IndexedStore(StorageBackend<String, String> delegate, ScopeSupplier scope) {
            super(delegate, AwsAccountKeys.INSTANCE, scope, "000000000000");
        }

        @Override
        protected void scopeWritten(String scope) {
            written.add(scope);
        }
    }

    @Test
    void aBatchIsOneBatchOfTheBackendWithBothHalvesPrefixedInTheCallersOrder() {
        RecordingStorage<String> raw = new RecordingStorage<>();
        raw.seed("111111111111/b", "old");
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, AwsAccountKeys.INSTANCE,
                ScopeSupplier.fixed("111111111111"), "000000000000");

        store.apply(StorageBatch.of(Map.of("a", "1"), List.of("b", "c")));

        assertEquals(List.of("apply [111111111111/a] [111111111111/b, 111111111111/c]"), raw.calls());
        assertEquals(Set.of("111111111111/a"), raw.storedKeys());
    }

    @Test
    void putAllIsOnePutAllOfTheBackendWithEveryKeyPrefixed() {
        RecordingStorage<String> raw = new RecordingStorage<>();
        IndexedStore store = new IndexedStore(raw, ScopeSupplier.fixed("111111111111"));
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("a", "1");
        entries.put("b", "2");

        store.putAll(entries);
        store.putAllIn("222222222222", Map.of("c", "3"));
        store.in("333333333333").putAll(Map.of("d", "4"));
        store.putAll(Map.of());

        assertEquals(List.of("putAll [111111111111/a, 111111111111/b]", "putAll [222222222222/c]",
                "putAll [333333333333/d]"), raw.calls());
        assertEquals(List.of("111111111111", "222222222222", "333333333333"), store.written);
    }

    @Test
    void bestEffortDeletesReachTheUnderlyingStoreInTheRightScope() throws IOException {
        PersistentStorage<String, String> raw = new PersistentStorage<>(directory.resolve("scoped.json"), STRINGS);
        ScopedStorageBackend<String> store = new IndexedStore(raw, ScopeSupplier.fixed("111111111111"));
        store.put("token", "one");
        store.putIn("222222222222", "token", "two");
        store.putIn("333333333333", "token", "three");
        store.putIn("444444444444", "token", "keep");
        Files.createDirectories(directory.resolve("scoped.json.tmp").resolve("child"));

        store.deleteBestEffort("token");
        store.deleteBestEffortIn("222222222222", "token");
        store.in("333333333333").deleteBestEffort("token");

        assertEquals(Set.of("444444444444/token"), raw.keys());
    }

    @Test
    void anEmptyBatchReachesNoBackend() {
        RecordingStorage<String> raw = new RecordingStorage<>();
        IndexedStore store = new IndexedStore(raw, ScopeSupplier.fixed("111111111111"));

        store.apply(StorageBatch.puts(Map.of()));
        store.applyIn("222222222222", StorageBatch.deletes(List.of()));

        assertEquals(List.of(), raw.calls());
        assertEquals(List.of(), store.written);
    }

    /** A batch through the decorator is one record of a write-ahead log, so a reload sees all of it. */
    @Test
    void aBatchSurvivesAReloadOfTheLog() {
        Path snapshot = directory.resolve("records-snapshot.json");
        Path log = directory.resolve("records.wal");
        WalStorage<String, String> wal = new WalStorage<>(snapshot, log, STRINGS, 3_600_000, WalDialect.AWS_CBOR);
        wal.load();
        try {
            ScopedStorageBackend<String> store = new ScopedStorageBackend<>(wal, AwsAccountKeys.INSTANCE,
                    ScopeSupplier.fixed("111111111111"), "000000000000");
            store.put("gone", "old");
            store.apply(StorageBatch.of(Map.of("kept", "new"), List.of("gone")));
        } finally {
            wal.shutdown();
        }
        WalStorage<String, String> reopened = new WalStorage<>(snapshot, log, STRINGS, 3_600_000, WalDialect.AWS_CBOR);
        reopened.load();
        try {
            assertEquals(Set.of("111111111111/kept"), reopened.keys());
        } finally {
            reopened.shutdown();
        }
    }

    @Test
    void writesThatAddAnEntryReportTheirScopeAndDeletesDoNot() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "value");
        AtomicReference<String> request = new AtomicReference<>("111111111111");
        IndexedStore store = new IndexedStore(raw, request::get);

        store.put("a", "1");
        store.putIn("222222222222", "b", "2");
        store.apply(StorageBatch.puts(Map.of("c", "3")));
        store.applyIn("333333333333", StorageBatch.puts(Map.of("d", "4")));
        request.set("444444444444");
        store.get("legacy");
        store.delete("a");
        store.deleteIn("222222222222", "b");
        store.applyIn("333333333333", StorageBatch.deletes(List.of("d")));

        assertEquals(List.of("111111111111", "222222222222", "111111111111", "333333333333", "444444444444"),
                store.written);
    }

    @Test
    void aScopeViewClearsOnlyItsScopeAndTheStoreClearsEverything() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, AwsAccountKeys.INSTANCE,
                ScopeSupplier.fixed("111111111111"), "000000000000");
        store.put("a", "1");
        store.putIn("222222222222", "b", "2");
        raw.put("legacy", "3");

        store.in("222222222222").clear();
        assertEquals(Set.of("111111111111/a", "legacy"), raw.keys());

        store.clear();
        assertTrue(raw.keys().isEmpty());
    }

    @Test
    void isEmptyAndKeysSeeOnlyTheCurrentScope() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AtomicReference<String> request = new AtomicReference<>("111111111111");
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, AwsAccountKeys.INSTANCE,
                ScopeSupplier.orElse(request::get, "000000000000"), "000000000000");
        raw.put("legacy", "unscoped");
        assertTrue(store.isEmpty());

        store.put("a", "1");
        assertFalse(store.isEmpty());
        assertEquals(Set.of("a"), store.keys());
        request.set("222222222222");
        assertTrue(store.isEmpty());
        assertEquals(Set.of(), store.keys());
        assertEquals("222222222222", store.currentScope());
    }

    @Test
    void checkpointFlushAndLoadReachTheBackend() {
        RecordingStorage<String> raw = new RecordingStorage<>();
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, GcpProjectKeys.INSTANCE,
                ScopeSupplier.fixed("p"), "p");

        store.checkpoint();
        store.flush();
        store.load();
        store.in("q").checkpoint();

        assertEquals(List.of("flush", "flush", "load", "flush"), raw.calls());
    }

    @Test
    void aSupplierFallsBackOnlyOnNull() {
        AtomicReference<String> request = new AtomicReference<>();
        ScopeSupplier supplier = ScopeSupplier.orElse(request::get, "default");
        assertEquals("default", supplier.currentScope());
        request.set("");
        assertEquals("", supplier.currentScope());
        assertEquals("fixed", ScopeSupplier.fixed("fixed").currentScope());
        assertThrows(NullPointerException.class, () -> ScopeSupplier.fixed(null));
        assertThrows(NullPointerException.class, () -> ScopeSupplier.orElse(null, "default"));
    }

    @Test
    void aCodecWithoutMigrationNeverReadsAnUnscopedKey() {
        RecordingStorage<String> raw = new RecordingStorage<>();
        raw.seed("key", "unscoped");
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, GcpProjectKeys.INSTANCE,
                ScopeSupplier.fixed("p"), "p");

        assertEquals(Optional.empty(), store.get("key"));

        assertEquals(List.of("get p/key"), raw.calls());
    }

    /**
     * A store without a default scope: reads across every scope cannot report an unscoped entry as any scope's, so
     * entriesInEveryScope skips it; everything else is as with one.
     */
    @Test
    void withoutADefaultScopeEntriesInEveryScopeSkipsUnscopedEntries() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "l");
        raw.put("ocid1.tenancy.oc1..a/scoped", "s");
        ScopedStorageBackend<String> none = new ScopedStorageBackend<>(raw, OciTenancyKeys.INSTANCE,
                ScopeSupplier.fixed("ocid1.tenancy.oc1..b"));

        assertFalse(none.hasDefaultScope());
        IllegalStateException failure = assertThrows(IllegalStateException.class, none::defaultScope);
        assertTrue(failure.getMessage().contains("no default scope"), failure.getMessage());
        assertEquals(List.of(new ScopedEntry<>("ocid1.tenancy.oc1..a", "scoped", "s")),
                none.entriesInEveryScope(key -> true));
        // The codec reports unscoped entries in reads across every scope; values need no owner.
        assertEquals(Set.of("l", "s"), Set.copyOf(none.scanEveryScope(key -> true)));
        assertEquals(Set.of("ocid1.tenancy.oc1..a"), none.scopes());
        // A get miss still moves the unscoped entry into the current scope.
        assertEquals(Optional.of("l"), none.get("legacy"));
        assertEquals(Set.of("ocid1.tenancy.oc1..b/legacy", "ocid1.tenancy.oc1..a/scoped"), raw.keys());
    }

    /** With a default scope, today's behaviour: the unscoped entry is the default scope's. */
    @Test
    void withADefaultScopeEntriesInEveryScopeReportsUnscopedEntriesAsItsOwn() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "l");
        raw.put("ocid1.tenancy.oc1..a/scoped", "s");
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, OciTenancyKeys.INSTANCE,
                ScopeSupplier.fixed("ocid1.tenancy.oc1..b"), "ocid1.tenancy.oc1..d");

        assertTrue(store.hasDefaultScope());
        assertEquals("ocid1.tenancy.oc1..d", store.defaultScope());
        assertEquals(Set.of(new ScopedEntry<>("ocid1.tenancy.oc1..a", "scoped", "s"),
                new ScopedEntry<>("ocid1.tenancy.oc1..d", "legacy", "l")), Set.copyOf(store.entriesInEveryScope(k -> true)));
    }

    /** A null default scope is no default scope: the same store as the constructor without one builds. */
    @Test
    void aNullDefaultScopeIsNoDefaultScope() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "l");
        raw.put("ocid1.tenancy.oc1..a/scoped", "s");
        ScopedStorageBackend<String> nullDefault = new ScopedStorageBackend<>(raw, OciTenancyKeys.INSTANCE,
                ScopeSupplier.fixed("ocid1.tenancy.oc1..b"), (String) null);
        ScopedStorageBackend<String> none = new ScopedStorageBackend<>(raw, OciTenancyKeys.INSTANCE,
                ScopeSupplier.fixed("ocid1.tenancy.oc1..b"));

        assertFalse(nullDefault.hasDefaultScope());
        assertEquals("This store has no default scope",
                assertThrows(IllegalStateException.class, nullDefault::defaultScope).getMessage());
        assertEquals(Set.copyOf(none.entriesInEveryScope(k -> true)),
                Set.copyOf(nullDefault.entriesInEveryScope(k -> true)));
        assertEquals(Set.of(new ScopedEntry<>("ocid1.tenancy.oc1..a", "scoped", "s")),
                Set.copyOf(nullDefault.entriesInEveryScope(k -> true)));
    }

    /**
     * A supplier with no fallback gives what the request gives, null outside one, and the codec writes that as it
     * is: floci-gcp's store with an unset default project kept such keys under {@code null/}.
     */
    @Test
    void aSupplierWithoutAFallbackGivesNullOutsideAScope() {
        AtomicReference<String> request = new AtomicReference<>();
        ScopeSupplier supplier = ScopeSupplier.orElse(request::get, null);
        assertNull(supplier.currentScope());
        request.set("demo-project");
        assertEquals("demo-project", supplier.currentScope());

        request.set(null);
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        ScopedStorageBackend<String> store = new ScopedStorageBackend<>(raw, GcpProjectKeys.INSTANCE, supplier, null);
        store.put("topic", "v");
        assertEquals(Set.of("null/topic"), raw.keys());
        assertEquals(Optional.of("v"), store.get("topic"));
        assertFalse(store.hasDefaultScope());
    }
}
