package io.floci.core.it;

import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** A batch of puts and deletes in the write-ahead log, which core encodes as one {@code WalStorage.MixedBatch}. */
final class WalCheck {

    private static final TypeReference<Map<String, Integer>> TYPE = new TypeReference<>() {};

    private WalCheck() {
    }

    /** What a restart would read back from the log after such a batch. */
    static Map<String, Integer> mixedBatchRoundTrip() throws IOException {
        Path directory = Files.createTempDirectory("floci-core-wal");
        Path snapshot = directory.resolve("data.json");
        Path log = directory.resolve("data.wal");
        WalStorage<String, Integer> store = new WalStorage<>(snapshot, log, TYPE, Long.MAX_VALUE,
                WalDialect.PUT_DELETE);
        try {
            store.load();
            store.put("old", 1);
            store.apply(StorageBatch.of(Map.of("new", 2), Set.of("old")));
            return WalStorage.readContents(snapshot, log, TYPE, WalDialect.PUT_DELETE);
        } finally {
            store.shutdown();
            Files.deleteIfExists(log);
            Files.deleteIfExists(snapshot);
            Files.delete(directory);
        }
    }
}
