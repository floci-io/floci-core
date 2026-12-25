package io.floci.core.storage;

import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.identity.TestIdentity;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class PersistentPathValidatorTest {

    @TempDir
    Path tempDir;

    @Test
    void memoryOnlyTouchesNoFilesystem() {
        Path root = tempDir.resolve("data");

        validator(root, new StoredServices.StoredService("sqs", "memory")).validateAtBoot();

        assertFalse(Files.exists(root));
    }

    @Test
    void aStoreOnDiskCreatesThePathAndLeavesNoProbe() throws IOException {
        Path root = tempDir.resolve("data");

        validator(root, new StoredServices.StoredService("sqs", "hybrid")).validateAtBoot();

        assertTrue(Files.isDirectory(root));
        try (Stream<Path> entries = Files.list(root)) {
            assertEquals(0, entries.count(), "the write probe must not be left behind");
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anUnwritablePathFailsNamingItTheStoresAndTheVariable() throws IOException {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root ignores write permissions");
        Path readOnly = tempDir.resolve("ro");
        Files.createDirectories(readOnly);
        assertTrue(readOnly.toFile().setWritable(false));
        try {
            Path root = readOnly.resolve("data");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> validator(root, new StoredServices.StoredService("s3", "hybrid")).validateAtBoot());

            assertTrue(failure.getMessage().contains(root.toAbsolutePath().toString()), failure.getMessage());
            assertTrue(failure.getMessage().contains("FLOCI_TEST_STORAGE_PERSISTENT_PATH"), failure.getMessage());
            assertTrue(failure.getMessage().contains("s3=hybrid"), failure.getMessage());
        } finally {
            assertTrue(readOnly.toFile().setWritable(true));
        }
    }

    @Test
    void aPathThatIsAFileFails() throws IOException {
        Path root = tempDir.resolve("data");
        Files.writeString(root, "not a directory");

        assertThrows(IllegalStateException.class,
                () -> validator(root, new StoredServices.StoredService("s3", "persistent")).validateAtBoot());
    }

    @Test
    void aDeclaredStorePathThatIsAFileFailsNamingThatPath() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("data"));
        Path store = root.resolve("objects");
        Files.writeString(store, "not a directory");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> validator(root, new StoredServices.StoredService("objects", "wal", List.of("objects")))
                        .validateAtBoot());

        assertTrue(failure.getMessage().contains(store.toString()), failure.getMessage());
        assertTrue(failure.getMessage().contains("objects=wal"), failure.getMessage());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anAbsentStorePathUnderAnUnwritableParentFails() throws IOException {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root ignores write permissions");
        Path root = Files.createDirectories(tempDir.resolve("data"));
        Path parent = Files.createDirectories(root.resolve("objects"));
        Path store = parent.resolve("new");
        assertTrue(parent.toFile().setWritable(false));
        try {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> validator(root, new StoredServices.StoredService("objects", "wal", List.of("objects/new")))
                            .validateAtBoot());
            assertTrue(failure.getMessage().contains(store.toString()), failure.getMessage());
        } finally {
            assertTrue(parent.toFile().setWritable(true));
        }
    }

    @Test
    void aFailedDataWriteFailsTheProbeAndRemovesTheTemporaryFile() throws IOException {
        Path probe = Files.createTempFile(tempDir, ".floci-write-probe", null);
        try (MockedStatic<Files> files = mockStatic(Files.class)) {
            files.when(() -> Files.createDirectories(tempDir)).thenReturn(tempDir);
            files.when(() -> Files.createTempFile(tempDir, ".floci-write-probe", null)).thenReturn(probe);
            files.when(() -> Files.write(eq(probe), any(byte[].class)))
                    .thenThrow(new IOException("No space left on device"));
            files.when(() -> Files.deleteIfExists(probe)).thenCallRealMethod();

            IOException failure = assertThrows(IOException.class, () -> PersistentPathValidator.probeWritable(tempDir));

            assertTrue(failure.getMessage().contains("No space left"));
        }
        assertFalse(Files.exists(probe), "a failed write must still remove its temporary probe");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anExistingDirectoryAStoreNamesIsCheckedToo() throws IOException {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root ignores write permissions");
        Path root = tempDir.resolve("data");
        Path objects = Files.createDirectories(root.resolve("s3"));
        assertTrue(objects.toFile().setWritable(false));
        try {
            assertDoesNotThrow(() -> validator(root, new StoredServices.StoredService("s3", "memory", List.of("s3")),
                    new StoredServices.StoredService("sqs", "wal")).validateAtBoot());
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> validator(root, new StoredServices.StoredService("s3", "wal", List.of("s3"))).validateAtBoot());
            assertTrue(failure.getMessage().contains(objects.toString()), failure.getMessage());
        } finally {
            assertTrue(objects.toFile().setWritable(true));
        }
        assertDoesNotThrow(() -> validator(tempDir.resolve("other"),
                new StoredServices.StoredService("s3", "wal", List.of("s3"))).validateAtBoot());
    }

    private static PersistentPathValidator validator(Path root, StoredServices.StoredService... services) {
        FlociCoreConfig config = mock(FlociCoreConfig.class);
        CoreStorageConfig storage = mock(CoreStorageConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.persistentPath()).thenReturn(root.toString());
        return new PersistentPathValidator(config, new TestIdentity(), () -> List.of(services));
    }
}
