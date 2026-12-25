package io.floci.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@link StorageSettings#memoryLoadOnStart()}: a memory store that starts from a file-backed mode's file. */
class MemoryLoadOnStartTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    @Test
    void aMemoryStoreLoadsThePersistentFormatFixtureAndNeverWritesIt() throws IOException {
        Path seed = tempDir.resolve("scoped-records.json");
        byte[] baked;
        try (InputStream fixture = getClass().getResourceAsStream("/storage/persistent/scoped-records.json")) {
            assertNotNull(fixture);
            baked = fixture.readAllBytes();
        }
        Files.write(seed, baked);

        StorageFactory factory = new StorageFactory(loadOnStart(TestStorageSettings.of("memory", tempDir)));
        try {
            StorageBackend<String, String> store = factory.create("svc", "scoped-records.json", TYPE);
            // Preserve type checks used by callers that skip defensive copies for memory stores.
            assertInstanceOf(InMemoryStorage.class, store);
            assertEquals("default account", store.get("000000000000/account-record").orElseThrow());
            assertEquals("default Region", store.get("000000000000/us-east-1/regional").orElseThrow());
            assertEquals("written before accounts", store.get("legacy-record").orElseThrow());
            store.put("message", "runtime");
            store.delete("legacy-record");
            store.flush();
        } finally {
            factory.shutdownAll();
        }

        assertArrayEquals(baked, Files.readAllBytes(seed));
    }

    @Test
    void resetClearsRuntimeStateButPreservesTheSeedForRestart() throws IOException {
        Path seed = tempDir.resolve("svc.json");
        byte[] baked = "{\"queue\":\"baked\"}".getBytes(StandardCharsets.UTF_8);
        Files.write(seed, baked);
        Path unopened = Files.writeString(tempDir.resolve("unopened.json"), "{\"queue\":\"stale\"}");
        StorageSettings settings = loadOnStart(TestStorageSettings.of("memory", tempDir));

        StorageFactory factory = new StorageFactory(settings);
        try {
            StorageBackend<String, String> store = factory.create("svc", "svc.json", TYPE);
            assertEquals("baked", store.get("queue").orElseThrow());
            store.put("queue", "runtime");

            factory.clearAll(Set.of());

            assertTrue(store.isEmpty());
            assertFalse(Files.exists(unopened));
            assertArrayEquals(baked, Files.readAllBytes(seed));
        } finally {
            factory.shutdownAll();
        }

        StorageFactory restarted = new StorageFactory(settings);
        try {
            assertEquals("baked", restarted.create("svc", "svc.json", TYPE).get("queue").orElseThrow());
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void withoutLoadOnStartAMemoryStoreStartsEmpty() throws IOException {
        Files.writeString(tempDir.resolve("svc.json"), "{\"queue\":\"baked\"}");

        StorageFactory factory = new StorageFactory(TestStorageSettings.of("memory", tempDir));
        try {
            assertTrue(factory.create("svc", "svc.json", TYPE).isEmpty());
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void aMissingFileStartsEmptyAndIsNotLoadedLater() throws IOException {
        Path seed = tempDir.resolve("svc.json");
        StorageFactory factory = new StorageFactory(loadOnStart(TestStorageSettings.of("memory", tempDir)));
        try {
            StorageBackend<String, String> store = factory.create("svc", "svc.json", TYPE);
            assertTrue(store.isEmpty());

            Files.writeString(seed, "{\"queue\":\"baked\"}");
            store.load();

            assertTrue(store.isEmpty());
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void anInaccessibleSeedDirectoryFailsTheLoad() throws IOException {
        assumeTrue(tempDir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path directory = Files.createDirectory(tempDir.resolve("seed"));
        Path seed = Files.writeString(directory.resolve("svc.json"), "{\"queue\":\"baked\"}");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(directory);

        InMemoryStorage<String, String> store = new InMemoryStorage<>(seed, TYPE);
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r--------"));
            assumeFalse(Files.isReadable(seed), "The test process can bypass directory permissions");

            StorageException failure = assertThrows(StorageException.class, store::load);
            assertInstanceOf(AccessDeniedException.class, failure.getCause());
            assertTrue(failure.getMessage().contains(seed.toString()));
        } finally {
            Files.setPosixFilePermissions(directory, original);
        }

        store.load();
        assertEquals("baked", store.get("queue").orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{\"queue\":\"baked\"} {}", "{\"queue\":\"baked\"} junk"})
    void malformedSeedFailsTheLoadAndIsLeftInPlace(String json) throws IOException {
        Path seed = Files.writeString(tempDir.resolve("svc.json"), json);
        StorageFactory factory = new StorageFactory(loadOnStart(TestStorageSettings.of("memory", tempDir)));
        try {
            StorageException failure = assertThrows(StorageException.class, () -> factory.create("svc", "svc.json", TYPE));
            assertTrue(failure.getMessage().contains(seed.toString()));
        } finally {
            factory.shutdownAll();
        }
        assertEquals(json, Files.readString(seed));
    }

    @Test
    void aSecondLoadPreservesRuntimeUpdatesAndDeletes() throws IOException {
        Files.writeString(tempDir.resolve("svc.json"), "{\"updated\":\"baked\",\"deleted\":\"baked\"}");
        StorageFactory factory = new StorageFactory(loadOnStart(TestStorageSettings.of("memory", tempDir)));
        try {
            StorageBackend<String, String> store = factory.create("svc", "svc.json", TYPE);
            store.put("updated", "runtime");
            store.delete("deleted");

            store.load();

            assertEquals("runtime", store.get("updated").orElseThrow());
            assertTrue(store.get("deleted").isEmpty());
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{\"valid\":\"baked\",\"invalid\":null}"})
    void aNullSeedFailsWithoutApplyingAnyEntriesAndCanBeRetried(String json) throws IOException {
        Path seed = Files.writeString(tempDir.resolve("svc.json"), json);
        InMemoryStorage<String, String> store = new InMemoryStorage<>(seed, TYPE);
        store.put("existing", "runtime");

        StorageException failure = assertThrows(StorageException.class, store::load);
        assertTrue(failure.getMessage().contains(seed.toString()));
        assertEquals(Set.of("existing"), store.keys());

        Files.writeString(seed, "{\"queue\":\"baked\"}");
        store.load();

        assertEquals("baked", store.get("queue").orElseThrow());
        assertEquals("runtime", store.get("existing").orElseThrow());
    }

    private static StorageSettings loadOnStart(StorageSettings settings) {
        return new StorageSettings() {
            @Override
            public String persistentPath() {
                return settings.persistentPath();
            }

            @Override
            public String mode() {
                return settings.mode();
            }

            @Override
            public long walCompactionIntervalMs() {
                return settings.walCompactionIntervalMs();
            }

            @Override
            public WalDialect walDialect() {
                return settings.walDialect();
            }

            @Override
            public String configPrefix() {
                return settings.configPrefix();
            }

            @Override
            public boolean memoryLoadOnStart() {
                return true;
            }
        };
    }
}
