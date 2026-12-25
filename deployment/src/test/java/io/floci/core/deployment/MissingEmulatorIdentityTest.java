package io.floci.core.deployment;

import io.quarkus.test.QuarkusExtensionTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.fail;

/** An application that lists no emulator identity fails to build, with a message naming the services file. */
class MissingEmulatorIdentityTest {

    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(AppConfig.class))
            .assertException(failure -> {
                Throwable cause = failure;
                while (cause != null && !(cause instanceof IllegalStateException)) {
                    cause = cause.getCause();
                }
                if (cause == null || !cause.getMessage().contains("EmulatorIdentity; found none")) {
                    fail("expected the missing identity to fail the build", failure);
                }
            });

    @Test
    void theBuildFails() {
        fail("the application should not have started");
    }
}
