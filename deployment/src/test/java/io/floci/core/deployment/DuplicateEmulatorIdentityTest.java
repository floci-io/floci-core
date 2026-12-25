package io.floci.core.deployment;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import io.quarkus.test.QuarkusExtensionTest;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.fail;

/** An application that lists two emulator identities fails to build, naming both. */
class DuplicateEmulatorIdentityTest {

    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(FlociCoreExtensionTest.AppIdentity.class, OtherIdentity.class, AppConfig.class)
                    .addAsResource(new StringAsset(FlociCoreExtensionTest.AppIdentity.class.getName() + "\n"
                                    + OtherIdentity.class.getName() + "\n"),
                            "META-INF/services/" + EmulatorIdentity.class.getName()))
            .assertException(failure -> {
                Throwable cause = failure;
                while (cause != null && !(cause instanceof IllegalStateException)) {
                    cause = cause.getCause();
                }
                if (cause == null || !cause.getMessage().contains(FlociCoreExtensionTest.AppIdentity.class.getName())) {
                    fail("expected the duplicate identities to fail the build", failure);
                }
            });

    /** A second emulator's identity on the same class path. */
    public static final class OtherIdentity implements EmulatorIdentity {
        @Override
        public String configPrefix() {
            return "floci-other";
        }

        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/etc/floci-other/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }
    }

    @Test
    void theBuildFails() {
        fail("the application should not have started");
    }
}
