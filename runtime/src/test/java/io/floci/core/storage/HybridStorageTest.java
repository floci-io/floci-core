package io.floci.core.storage;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HybridStorageTest {

    @TempDir
    Path tempDir;

    private HybridStorage<String, String> storage;

    @BeforeEach
    void setUp() {
        Path filePath = tempDir.resolve("hybrid-test.json");
        storage = new HybridStorage<>(filePath, new TypeReference<>() {
        }, 60000);
    }

    @AfterEach
    void tearDown() {
        storage.shutdown();
    }

    @Test
    void putAndGetFromMemory() {
        storage.put("key1", "value1");
        assertEquals("value1", storage.get("key1").orElseThrow());
    }

    @Test
    void explicitFlushPersistsData() {
        Path filePath = tempDir.resolve("flush-test.json");
        HybridStorage<String, String> store1 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store1.put("key1", "value1");
        store1.flush();
        store1.shutdown();

        HybridStorage<String, String> store2 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store2.load();
        assertEquals("value1", store2.get("key1").orElseThrow());
        store2.shutdown();
    }

    @Test
    void clearIsWrittenAtOnceSoAReloadDoesNotBringTheDataBack() {
        Path filePath = tempDir.resolve("clear-test.json");
        HybridStorage<String, String> store1 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 600000);
        store1.put("key1", "value1");
        store1.flush();

        store1.clear();
        // No flush or shutdown: an emulator stopped straight after a reset must not come back with the old data.
        HybridStorage<String, String> store2 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 600000);
        store2.load();

        assertTrue(store2.keys().isEmpty());
        store1.stopWorkers();
        store2.shutdown();
    }

    @Test
    void loadQuarantinesUnreadableFile() throws Exception {
        Path filePath = tempDir.resolve("corrupt-hybrid-store.json");
        String unreadableContents = "{ not valid json";
        Path quarantinePath = filePath.resolveSibling("corrupt-hybrid-store.json.corrupt");
        Files.writeString(filePath, unreadableContents);
        Files.writeString(quarantinePath, "previous unreadable contents");
        HybridStorage<String, String> loadedStorage = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);

        try {
            loadedStorage.load();

            assertFalse(Files.exists(filePath));
            assertTrue(Files.exists(quarantinePath));
            assertEquals(unreadableContents, Files.readString(quarantinePath));
        } finally {
            loadedStorage.shutdown();
        }
    }

    /**
     * A table whose index derives its sort key from the key schema, through getters that return an
     * immutable list: written and read back across a restart, the derived getters must stay out of the file.
     */
    @Test
    void tableWithDerivedIndexKeysSurvivesRestart() {
        Path filePath = tempDir.resolve("tables.json");
        TypeReference<Map<String, Table>> type = new TypeReference<>() {};
        Table table = new Table("ConfigTable",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")));
        table.setLocalSecondaryIndexes(List.of(new LocalIndex(
                "lsi", List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("lsiSk", "RANGE")))));

        HybridStorage<String, Table> store1 = new HybridStorage<>(filePath, type, 60000);
        store1.put("000000000000/us-east-1::ConfigTable", table);
        store1.shutdown();

        HybridStorage<String, Table> store2 = new HybridStorage<>(filePath, type, 60000);
        store2.load();
        Table restored = store2.get("000000000000/us-east-1::ConfigTable").orElseThrow();
        assertEquals("lsiSk", restored.getLocalSecondaryIndexes().getFirst().getSortKeyName());
        store2.shutdown();
    }

    @Test
    void deleteRemovesFromMemory() {
        storage.put("key1", "value1");
        storage.delete("key1");
        assertTrue(storage.get("key1").isEmpty());
    }

    @Test
    void scanWorks() {
        storage.put("a.1", "v1");
        storage.put("a.2", "v2");
        storage.put("b.1", "v3");

        List<String> results = storage.scan(key -> key.startsWith("a."));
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
    void clearRemovesAll() {
        storage.put("key1", "value1");
        storage.put("key2", "value2");
        storage.clear();
        assertTrue(storage.get("key1").isEmpty());
        assertTrue(storage.get("key2").isEmpty());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class KeySchemaElement {
        private String attributeName;
        private String keyType;

        public KeySchemaElement() {}

        public KeySchemaElement(String attributeName, String keyType) {
            this.attributeName = attributeName;
            this.keyType = keyType;
        }

        public String getAttributeName() { return attributeName; }
        public void setAttributeName(String attributeName) { this.attributeName = attributeName; }

        public String getKeyType() { return keyType; }
        public void setKeyType(String keyType) { this.keyType = keyType; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LocalIndex {
        private String indexName;
        private List<KeySchemaElement> keySchema;

        public LocalIndex() {}

        public LocalIndex(String indexName, List<KeySchemaElement> keySchema) {
            this.indexName = indexName;
            this.keySchema = keySchema;
        }

        public String getIndexName() { return indexName; }
        public void setIndexName(String indexName) { this.indexName = indexName; }

        public List<KeySchemaElement> getKeySchema() { return keySchema; }
        public void setKeySchema(List<KeySchemaElement> keySchema) { this.keySchema = keySchema; }

        @JsonIgnore
        public String getSortKeyName() {
            return getSortKeyNames().stream().findFirst().orElse(null);
        }

        /** Derived and immutable: without {@code @JsonIgnore}, reading it back would try to add to this list. */
        @JsonIgnore
        public List<String> getSortKeyNames() {
            return keySchema.stream().filter(k -> "RANGE".equals(k.getKeyType()))
                    .map(KeySchemaElement::getAttributeName).toList();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Table {
        private String tableName;
        private List<KeySchemaElement> keySchema;
        private List<LocalIndex> localSecondaryIndexes;

        public Table() {}

        public Table(String tableName, List<KeySchemaElement> keySchema) {
            this.tableName = tableName;
            this.keySchema = keySchema;
        }

        public String getTableName() { return tableName; }
        public void setTableName(String tableName) { this.tableName = tableName; }

        public List<KeySchemaElement> getKeySchema() { return keySchema; }
        public void setKeySchema(List<KeySchemaElement> keySchema) { this.keySchema = keySchema; }

        public List<LocalIndex> getLocalSecondaryIndexes() { return localSecondaryIndexes; }
        public void setLocalSecondaryIndexes(List<LocalIndex> localSecondaryIndexes) {
            this.localSecondaryIndexes = localSecondaryIndexes;
        }
    }
}
