package io.floci.core.deployment;

import io.floci.core.CoreVersion;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.docker.SshDockerEndpoint;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import io.quarkus.arc.Arc;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Path;
import java.util.List;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An application that adds floci-core gets the feature installed and the core beans injectable. */
class FlociCoreExtensionTest {

    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(AppIdentity.class, AppConfig.class)
                    .addAsResource(new StringAsset(AppIdentity.class.getName()),
                            "META-INF/services/" + EmulatorIdentity.class.getName()))
            .setLogRecordPredicate(record -> record.getMessage() != null
                    && record.getMessage().contains("Installed features"))
            .assertLogRecords(FlociCoreExtensionTest::listsTheFeature);

    @Inject
    CoreVersion coreVersion;

    @Inject
    EmulatorIdentity identity;

    /** What an emulator declares once. */
    public static final class AppIdentity implements EmulatorIdentity {
        @Override
        public String configPrefix() {
            return "floci-app";
        }

        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/etc/floci-app/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }
    }

    @Test
    void coreVersionIsInjectable() {
        assertFalse(coreVersion.version().isBlank());
        assertFalse(coreVersion.version().contains("${"), coreVersion.version());
    }

    @Inject
    FlociCoreConfig config;

    @Test
    void theApplicationsIdentityIsInjectable() {
        assertEquals("floci-app", identity.configPrefix());
    }

    @Test
    void theApplicationsRootConfigIsCoresConfig() {
        assertEquals(4500, config.port());
        assertEquals("memory", config.storage().mode());
    }

    @Test
    void unusedRemovableBeansAreNotKept() {
        assertFalse(Arc.container().instance(SshDockerEndpoint.class).isAvailable());
    }

    private static void listsTheFeature(List<LogRecord> records) {
        assertTrue(records.stream().anyMatch(record -> String.valueOf(record.getParameters() == null
                        ? record.getMessage()
                        : List.of(record.getParameters())).contains(FlociCoreProcessor.FEATURE)),
                "startup did not list " + FlociCoreProcessor.FEATURE + " among the installed features");
    }
}
