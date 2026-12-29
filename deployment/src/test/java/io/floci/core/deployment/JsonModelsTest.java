package io.floci.core.deployment;

import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A model missing from the registration, or registered under a stale name, only fails in a native image. */
class JsonModelsTest {

    @Test
    void everyRegisteredModelExistsAndTheMixedWalBatchIsOne() {
        Collection<String> models = new FlociCoreProcessor().jsonModels().getClassNames();
        assertTrue(models.contains("io.floci.core.storage.WalStorage$MixedBatch"), models::toString);
        for (String model : models) {
            assertDoesNotThrow(() -> Class.forName(model));
        }
    }
}
