package io.floci.core.it;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.storage.WalDialect;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Core code reads the application's root config through {@link FlociCoreConfig}, with the application's defaults. */
@QuarkusTest
class FlociCoreConfigTest {

    @Inject
    FlociCoreConfig core;

    @Inject
    ItConfig own;

    @Test
    void coreSeesTheApplicationsDefaultsAndItsOwnKeysStay() {
        assertEquals(4500, core.port());
        assertEquals("http://localhost:4500", core.baseUrl());
        assertEquals("memory", core.storage().mode());
        assertFalse(core.storage().memory().loadOnStart());
        assertEquals("./data", core.storage().hostPersistentPath());
        assertEquals(Duration.ofSeconds(5), core.storage().hybrid().flushInterval());
        assertEquals(30000L, core.storage().wal().compactionIntervalMs());
        assertEquals(Duration.ofSeconds(45), core.docker().apiTimeout());
        assertFalse(core.docker().allowSshHost());
        assertEquals(443, core.tls().httpsPort());
        assertEquals("/bin/sh", core.initHooks().shellExecutable());
        assertFalse(core.initHooks().dir().isPresent());
        assertEquals("hello", own.greeting());
        assertFalse(own.storage().compressSnapshots());
    }

    @Test
    void aLegacyKeyReachesTheCoreGroup() {
        assertEquals(Optional.of("legacy-net"), core.docker().network());
    }

    @Test
    void storageSettingsComeFromTheConfigAndTheIdentity() {
        ConfigStorageSettings settings = new ConfigStorageSettings(core);

        assertEquals("memory", settings.mode());
        assertFalse(settings.memoryLoadOnStart());
        assertEquals("./data", settings.persistentPath());
        assertEquals(Duration.ofSeconds(5), settings.hybridFlushInterval());
        assertEquals(30000L, settings.walCompactionIntervalMs());
        assertEquals("floci-it", settings.configPrefix());
        assertEquals(WalDialect.PUT_DELETE, settings.walDialect());
    }

    @Test
    void bothNamesAreTheSameConfiguration() {
        assertSame(core.storage().getClass(), own.storage().getClass());
    }
}
