package io.floci.core.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class PersistentStorageTest {

    @TempDir
    Path tempDir;

    private PersistentStorage<String, String> storage;

    @BeforeEach
    void setUp() {
        Path filePath = tempDir.resolve("test-store.json");
        storage = new PersistentStorage<>(filePath, new TypeReference<Map<String, String>>() {});
    }

    @Test
    void putAllPersistsEveryEntry() {
        Path filePath = tempDir.resolve("batch-persist-test.json");
        PersistentStorage<String, String> writer = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, String>>() {});
        writer.putAll(Map.of("key1", "value1", "key2", "value2", "key3", "value3"));

        PersistentStorage<String, String> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, String>>() {});
        reader.load();

        assertEquals("value1", reader.get("key1").orElseThrow());
        assertEquals("value2", reader.get("key2").orElseThrow());
        assertEquals("value3", reader.get("key3").orElseThrow());
    }

    @Test
    void putAndGet() {
        storage.put("key1", "value1");
        assertEquals("value1", storage.get("key1").orElseThrow());
    }

    @Test
    void persistsAcrossInstances() {
        Path filePath = tempDir.resolve("persist-test.json");
        PersistentStorage<String, String> store1 = new PersistentStorage<>(filePath, new TypeReference<Map<String, String>>() {});
        store1.put("key1", "value1");
        store1.put("key2", "value2");

        PersistentStorage<String, String> store2 = new PersistentStorage<>(filePath, new TypeReference<Map<String, String>>() {});
        store2.load();
        assertEquals("value1", store2.get("key1").orElseThrow());
        assertEquals("value2", store2.get("key2").orElseThrow());
    }

    @Test
    void delete() {
        storage.put("key1", "value1");
        storage.delete("key1");
        assertTrue(storage.get("key1").isEmpty());
    }

    @Test
    void scan() {
        storage.put("/app/db/host", "localhost");
        storage.put("/app/db/port", "5432");
        storage.put("/app/cache/host", "redis");

        List<String> results = storage.scan(key -> key.startsWith("/app/db/"));
        assertEquals(2, results.size());
    }

    @Test
    void scanReturnsMutableList() {
        storage.put("a", "1");
        storage.put("b", "2");
        List<String> result = storage.scan(key -> true);
        assertDoesNotThrow(() -> result.sort(String::compareTo));
        assertDoesNotThrow(() -> result.add("3"));
    }

    @Test
    void clear() {
        storage.put("key1", "value1");
        storage.clear();
        assertTrue(storage.get("key1").isEmpty());
    }

    /** A null value is refused before any entry changes, so a group never lands half applied. */
    @Test
    void aPutAllWithANullValueChangesNothing() throws IOException {
        storage.put("key1", "original");
        Path file = tempDir.resolve("test-store.json");
        byte[] before = Files.readAllBytes(file);
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("key1", "replaced");
        entries.put("key2", null);

        assertThrows(NullPointerException.class, () -> storage.putAll(entries));

        assertEquals(Set.of("key1"), storage.keys());
        assertEquals("original", storage.get("key1").orElseThrow());
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    /**
     * The file cannot be replaced (its {@code .tmp} sibling is a directory): every write throws and leaves what readers
     * see and what the file holds as they were, so nothing unsaved is visible or lost on restart.
     */
    @Test
    void aFailedWriteChangesNeitherTheEntriesNorTheFile() throws IOException {
        storage.put("key1", "original");
        Path blocker = tempDir.resolve("test-store.json.tmp");
        Files.createDirectories(blocker.resolve("child"));
        try {
            assertThrows(StorageException.class, () -> storage.put("key1", "replacement"));
            assertEquals("original", storage.get("key1").orElseThrow());

            assertThrows(StorageException.class, () -> storage.put("key2", "new"));
            assertThrows(StorageException.class, () -> storage.putAll(Map.of("key2", "a", "key3", "b")));
            assertEquals(Set.of("key1"), storage.keys());

            assertEquals(List.of("original"), storage.scan(key -> true));
        } finally {
            Files.delete(blocker.resolve("child"));
            Files.delete(blocker);
        }

        PersistentStorage<String, String> restarted = new PersistentStorage<>(tempDir.resolve("test-store.json"),
                new TypeReference<Map<String, String>>() {});
        restarted.load();
        assertEquals("original", restarted.get("key1").orElseThrow());
        assertEquals(Set.of("key1"), restarted.keys());

        // Once the file can be written again, writes go through.
        storage.put("key2", "new");
        assertEquals(Set.of("key1", "key2"), storage.keys());
    }

    /** A removal is kept although the file cannot be written; the next write that succeeds saves it. */
    @Test
    void aRemovalThatCannotBeSavedIsKeptAndSavedByTheNextWrite() throws IOException {
        storage.put("revoked", "credential");
        storage.put("other", "value");
        Path file = tempDir.resolve("test-store.json");
        byte[] before = Files.readAllBytes(file);
        Path blocker = tempDir.resolve("test-store.json.tmp");
        Files.createDirectories(blocker.resolve("child"));
        try {
            assertDoesNotThrow(() -> storage.delete("revoked"));
            assertTrue(storage.get("revoked").isEmpty());
            assertArrayEquals(before, Files.readAllBytes(file));
        } finally {
            Files.delete(blocker.resolve("child"));
            Files.delete(blocker);
        }

        storage.put("next", "write");
        PersistentStorage<String, String> restarted = new PersistentStorage<>(file,
                new TypeReference<Map<String, String>>() {});
        restarted.load();
        assertEquals(Set.of("other", "next"), restarted.keys());
    }

    /** Clearing is kept too, although the file cannot be written. */
    @Test
    void aClearThatCannotBeSavedIsKept() throws IOException {
        storage.put("key1", "value");
        Path blocker = tempDir.resolve("test-store.json.tmp");
        Files.createDirectories(blocker.resolve("child"));
        try {
            assertDoesNotThrow(storage::clear);
            assertTrue(storage.isEmpty());
        } finally {
            Files.delete(blocker.resolve("child"));
            Files.delete(blocker);
        }
    }

    /**
     * After every write the file lists its entries in the order of the map the writes were made to, as 0.1.0 wrote
     * them: emulators pin those bytes with golden files. From one entry up past the map's first table size.
     */
    @Test
    void writesKeepTheEntryOrderOfTheMapTheyWereMadeTo() throws IOException {
        ConcurrentHashMap<String, String> expected = new ConcurrentHashMap<>();
        // The keys of floci-gcp's storage golden files first: a copied map orders these three differently.
        for (String key : List.of("demo-project/tokens/alpha", "demo-project/tokens/beta",
                "other-project/datasets/sales/tables/orders")) {
            storage.put(key, key);
            expected.put(key, key);
            assertEquals(new ArrayList<>(expected.keySet()), writtenKeys(), "after putting " + key);
        }
        for (int i = 0; i < 40; i++) {
            String key = "project-" + (i % 3) + "/tokens/key-" + i;
            storage.put(key, "v" + i);
            expected.put(key, "v" + i);
            assertEquals(new ArrayList<>(expected.keySet()), writtenKeys(), "after " + (i + 1) + " puts");
        }
        storage.delete("project-1/tokens/key-4");
        expected.remove("project-1/tokens/key-4");
        assertEquals(new ArrayList<>(expected.keySet()), writtenKeys(), "after a delete");
        storage.putAll(Map.of("project-2/tokens/extra", "x"));
        expected.putAll(Map.of("project-2/tokens/extra", "x"));
        assertEquals(new ArrayList<>(expected.keySet()), writtenKeys(), "after putAll");
    }

    private List<String> writtenKeys() {
        List<String> written = new ArrayList<>();
        new ObjectMapper().readTree(tempDir.resolve("test-store.json").toFile()).propertyNames()
                .forEach(written::add);
        return written;
    }

    /** A failed flush is reported in the log only: flush is best effort, and every write already reached the file. */
    @Test
    void aFailedFlushDoesNotThrow() throws IOException {
        storage.put("key1", "value");
        Path blocker = tempDir.resolve("test-store.json.tmp");
        Files.createDirectories(blocker.resolve("child"));
        try {
            assertDoesNotThrow(storage::flush);
            assertEquals("value", storage.get("key1").orElseThrow());
        } finally {
            Files.delete(blocker.resolve("child"));
            Files.delete(blocker);
        }
    }

    @Test
    void loadFromEmptyFileDoesNotThrow() {
        assertDoesNotThrow(() -> storage.load());
    }
}
