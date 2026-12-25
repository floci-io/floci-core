package io.floci.core.deployment;

import io.floci.core.identity.EmulatorIdentity;
import io.quarkus.test.QuarkusExtensionTest;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.fail;

/** An application with two root configs that extend core's fails to build, naming them. */
class DuplicateCoreConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(FlociCoreExtensionTest.AppIdentity.class, AppConfig.class, OtherAppConfig.class)
                    .addAsResource(new StringAsset(FlociCoreExtensionTest.AppIdentity.class.getName()),
                            "META-INF/services/" + EmulatorIdentity.class.getName()))
            .assertException(failure -> {
                Throwable cause = failure;
                while (cause != null && !(cause instanceof IllegalStateException)) {
                    cause = cause.getCause();
                }
                if (cause == null || !cause.getMessage().contains("OtherAppConfig")) {
                    fail("expected the root config check to fail the build", failure);
                }
            });

    @Test
    void theBuildFails() {
        fail("the application should not have started");
    }
}
