package io.floci.core.it;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigStorageSettingsTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"floci", "floci-az", "floci-gcp", "floci-oci"})
    void memorySeedingDefaultsToFalseForEachEmulatorPrefix(String prefix) {
        ItConfig config = config(prefix, Map.of(), Map.of());

        assertFalse(config.storage().memory().loadOnStart());
        assertFalse(new ConfigStorageSettings(config).memoryLoadOnStart());
    }

    @ParameterizedTest
    @ValueSource(strings = {"floci", "floci-az", "floci-gcp", "floci-oci"})
    void aPrefixedPropertyEnablesMemorySeeding(String prefix) {
        ItConfig config = config(prefix, Map.of(prefix + ".storage.memory.load-on-start", "true"), Map.of());

        assertTrue(config.storage().memory().loadOnStart());
        assertTrue(new ConfigStorageSettings(config).memoryLoadOnStart());
    }

    @ParameterizedTest
    @CsvSource({
            "floci,FLOCI_STORAGE_MEMORY_LOAD_ON_START",
            "floci-az,FLOCI_AZ_STORAGE_MEMORY_LOAD_ON_START",
            "floci-gcp,FLOCI_GCP_STORAGE_MEMORY_LOAD_ON_START",
            "floci-oci,FLOCI_OCI_STORAGE_MEMORY_LOAD_ON_START"
    })
    void eachEnvironmentSpellingEnablesMemorySeeding(String prefix, String variable) {
        ItConfig config = config(prefix, Map.of(), Map.of(variable, "true"));

        assertTrue(config.storage().memory().loadOnStart());
        assertTrue(new ConfigStorageSettings(config).memoryLoadOnStart());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theAdapterSeedsTheFactoryOnlyWhenEnabledAndLeavesTheFileUnchanged(boolean enabled) throws IOException {
        String prefix = "floci";
        Path seed = Files.writeString(directory.resolve("records.json"), "{\"key\":\"baked\"}");
        byte[] original = Files.readAllBytes(seed);
        Map<String, String> properties = enabled ? Map.of(prefix + ".storage.memory.load-on-start", "true") : Map.of();
        ConfigStorageSettings settings = new ConfigStorageSettings(config(prefix, properties, Map.of()));
        Optional<String> initial = enabled ? Optional.of("baked") : Optional.empty();

        StorageFactory factory = new StorageFactory(settings);
        try {
            StorageBackend<String, String> store = factory.create("records", "records.json", TYPE);
            assertEquals(initial, store.get("key"));
            store.put("key", "runtime");
            store.flush();
        } finally {
            factory.shutdownAll();
        }

        assertArrayEquals(original, Files.readAllBytes(seed));
        StorageFactory restarted = new StorageFactory(settings);
        try {
            assertEquals(initial, restarted.create("records", "records.json", TYPE).get("key"));
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void enabledMemorySeedingDoesNotReadWalSnapshotsOrLogs() throws IOException {
        Path snapshot = Files.writeString(directory.resolve("records-snapshot.json"), "{\"key\":\"wal\"}");
        Path wal = Files.writeString(directory.resolve("records.wal"), "not a memory seed");
        ConfigStorageSettings settings = new ConfigStorageSettings(config("floci",
                Map.of("floci.storage.memory.load-on-start", "true"), Map.of()));

        StorageFactory factory = new StorageFactory(settings);
        try {
            assertTrue(factory.create("records", "records.json", TYPE).isEmpty());
        } finally {
            factory.shutdownAll();
        }

        assertEquals("{\"key\":\"wal\"}", Files.readString(snapshot));
        assertEquals("not a memory seed", Files.readString(wal));
    }

    private ItConfig config(String prefix, Map<String, String> overrides, Map<String, String> environment) {
        Map<String, String> properties = new HashMap<>();
        properties.put(prefix + ".port", "4566");
        properties.put(prefix + ".base-url", "http://localhost:4566");
        properties.put(prefix + ".storage.persistent-path", directory.toString());
        properties.put(prefix + ".storage.host-persistent-path", directory.toString());
        properties.putAll(overrides);
        SmallRyeConfig config = new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withMapping(ItConfig.class, prefix)
                .withSources(new PropertiesConfigSource(properties, "test", 250), new EnvConfigSource(environment, 300))
                .build();
        return config.getConfigMapping(ItConfig.class, prefix);
    }

}
