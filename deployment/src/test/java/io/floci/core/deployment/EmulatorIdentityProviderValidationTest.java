package io.floci.core.deployment;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmulatorIdentityProviderValidationTest {

    @Test
    void aValidProviderIsCheckedWithoutRunningItsConstructor() {
        assertDoesNotThrow(() -> validate(ConstructorMustNotRun.class.getName()));
    }

    @Test
    void aMissingProviderFailsTheBuildCheck() {
        invalid("does.not.Exist");
    }

    @Test
    void anUnrelatedClassFailsTheBuildCheck() {
        invalid(String.class.getName());
    }

    @Test
    void aPrivateConstructorFailsTheBuildCheck() {
        invalid(PrivateConstructor.class.getName());
    }

    @Test
    void anAbstractProviderFailsTheBuildCheck() {
        invalid(AbstractIdentity.class.getName());
    }

    private static void invalid(String provider) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> validate(provider));
        assertTrue(failure.getMessage().contains(provider), failure.getMessage());
    }

    private static void validate(String provider) {
        FlociCoreProcessor.validateIdentityProvider(provider,
                EmulatorIdentityProviderValidationTest.class.getClassLoader());
    }

    /** Valid shape, but augmentation must not execute application constructors. */
    public static class ConstructorMustNotRun implements EmulatorIdentity {
        public ConstructorMustNotRun() {
            throw new IllegalStateException("constructor must only run at application startup");
        }

        @Override
        public String configPrefix() {
            return "floci-validation";
        }

        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/tmp/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }
    }

    public static final class PrivateConstructor extends ConstructorMustNotRun {
        private PrivateConstructor() {
        }
    }

    public abstract static class AbstractIdentity extends ConstructorMustNotRun {
    }
}
