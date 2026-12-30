package io.floci.core.lifecycle;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pins the phases and their values: hooks in the emulators are placed at offsets from them. */
class LifecycleOrderTest {

    @Test
    void startupPhasesKeepTheirValues() throws IllegalAccessException {
        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("BOOT", 1_000);
        expected.put("STORAGE_LOAD", 2_000);
        expected.put("STATE_RECOVERY", 3_000);
        expected.put("BACKENDS", 4_000);
        expected.put("STREAM_CONSUMERS", 5_000);
        expected.put("RUNTIME_RESTORE", 6_000);
        expected.put("SERVERS", 7_000);
        expected.put("READY", 8_000);

        assertEquals(expected, phases(StartupOrder.class));
    }

    @Test
    void shutdownPhasesKeepTheirValues() throws IllegalAccessException {
        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("STREAM_CONSUMERS", 1_000);
        expected.put("STORAGE_FLUSH", 2_000);
        expected.put("CONTAINER_TEARDOWN_PREPARE", 3_000);
        expected.put("SERVERS", 4_000);
        expected.put("SIDECAR_PROXIES", 5_000);
        expected.put("SIDECAR_CONTAINERS", 6_000);
        expected.put("SHARED_CONTAINERS", 7_000);
        expected.put("CONTAINER_TEARDOWN", 8_000);
        expected.put("BACKENDS", 9_000);
        expected.put("STORAGE_SHUTDOWN", 10_000);

        assertEquals(expected, phases(ShutdownOrder.class));
    }

    private static Map<String, Integer> phases(Class<?> order) throws IllegalAccessException {
        Map<String, Integer> phases = new LinkedHashMap<>();
        for (Field field : order.getFields()) {
            phases.put(field.getName(), field.getInt(null));
        }
        return phases;
    }
}
