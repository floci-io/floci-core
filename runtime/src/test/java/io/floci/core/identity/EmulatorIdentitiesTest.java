package io.floci.core.identity;

import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.ServiceConfigurationError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmulatorIdentitiesTest {

    @TempDir
    Path directory;

    /** Listed, but its constructor fails. */
    public static final class BrokenIdentity implements EmulatorIdentity {
        public BrokenIdentity() {
            throw new IllegalStateException("cannot start");
        }

        @Override
        public String configPrefix() {
            return "floci-broken";
        }

        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/etc/floci-broken/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }
    }

    public static final class UnrelatedProvider {
    }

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
    void theOneListedImplementationIsLoaded() throws IOException {
        EmulatorIdentity identity = EmulatorIdentities.load(loaderListing(TestIdentity.class.getName()));

        assertInstanceOf(TestIdentity.class, identity);
        assertEquals("floci-test", identity.configPrefix());
    }

    @Test
    void noImplementationIsAnErrorThatSaysWhatToAdd() throws IOException {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> EmulatorIdentities.load(loaderListing()));

        assertTrue(failure.getMessage().contains(EmulatorIdentities.SERVICE_FILE), failure.getMessage());
    }

    @Test
    void twoImplementationsAreAnErrorThatNamesBoth() throws IOException {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> EmulatorIdentities.load(loaderListing(TestIdentity.class.getName(), OtherIdentity.class.getName())));

        assertTrue(failure.getMessage().contains(TestIdentity.class.getName()), failure.getMessage());
        assertTrue(failure.getMessage().contains(OtherIdentity.class.getName()), failure.getMessage());
    }

    @Test
    void anImplementationThatCannotBeCreatedIsReportedAsSuch() throws IOException {
        ServiceConfigurationError failure = assertThrows(ServiceConfigurationError.class,
                () -> EmulatorIdentities.load(loaderListing(BrokenIdentity.class.getName())));

        assertTrue(failure.getMessage().contains(BrokenIdentity.class.getName()), failure.getMessage());
    }

    @Test
    void theEnvironmentPrefixFollowsTheConfigPrefix() {
        assertEquals("FLOCI_OTHER_", new OtherIdentity().envPrefix());
        assertEquals(List.of(), new OtherIdentity().compatInitHookRoots());
    }

    @Test
    void currentFindsTheIdentityTheTestClasspathLists() {
        EmulatorIdentities.reset();
        try {
            assertInstanceOf(TestIdentity.class, EmulatorIdentities.current());
            assertEquals(EmulatorIdentities.current(), EmulatorIdentities.current());
        } finally {
            EmulatorIdentities.reset();
        }
    }

    @Test
    void aMissingProviderIsNotSilentlyIgnoredBesideAValidOne() throws IOException {
        ServiceConfigurationError failure = assertThrows(ServiceConfigurationError.class,
                () -> EmulatorIdentities.load(loaderListing("does.not.Exist", TestIdentity.class.getName())));

        assertTrue(failure.getMessage().contains("does.not.Exist"), failure.getMessage());
    }

    @Test
    void anUnrelatedProviderIsNotSilentlyIgnored() throws IOException {
        ServiceConfigurationError failure = assertThrows(ServiceConfigurationError.class,
                () -> EmulatorIdentities.load(loaderListing(UnrelatedProvider.class.getName(), TestIdentity.class.getName())));

        assertTrue(failure.getMessage().contains(UnrelatedProvider.class.getName()), failure.getMessage());
    }

    @Test
    void ambiguityInTheFirstLoaderDoesNotFallBackToAnotherIdentity() throws Exception {
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> isolatedCurrent(List.of(TestIdentity.class.getName(), OtherIdentity.class.getName()),
                        List.of(TestIdentity.class.getName())));

        IllegalStateException cause = assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertTrue(cause.getMessage().contains("found 2"), cause.getMessage());
    }

    @Test
    void ambiguityInTheContextLoaderIsNotReportedAsEarlierAbsence() throws Exception {
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> isolatedCurrent(List.of(), List.of(TestIdentity.class.getName(), OtherIdentity.class.getName())));

        IllegalStateException cause = assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertTrue(cause.getMessage().contains("found 2"), cause.getMessage());
    }

    @Test
    void anAbsentFirstLoaderFallsBackToTheContextIdentity() throws Exception {
        assertEquals(OtherIdentity.class.getName(),
                isolatedCurrent(List.of(), List.of(OtherIdentity.class.getName())).getClass().getName());
    }

    @Test
    void aProviderImplementingAnotherLoadersCopyOfTheInterfaceIsSkipped() throws Exception {
        Path services = serviceDirectory("foreign", List.of(TestIdentity.class.getName()));
        try (URLClassLoader foreign = isolatedLoader(services)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> EmulatorIdentities.load(foreign));

            assertTrue(failure.getMessage().startsWith("No EmulatorIdentity found"), failure.getMessage());
        }
    }

    private Object isolatedCurrent(List<String> ownProviders, List<String> contextProviders) throws Exception {
        Path ownServices = serviceDirectory("own", ownProviders);
        Path contextServices = serviceDirectory("context", contextProviders);
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader own = isolatedLoader(ownServices);
             URLClassLoader context = servicesLoader(contextServices, own, new URL[] {contextServices.toUri().toURL()})) {
            Thread.currentThread().setContextClassLoader(context);
            return own.loadClass(EmulatorIdentities.class.getName()).getMethod("current").invoke(null);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    private Path serviceDirectory(String name, List<String> providers) throws IOException {
        Path root = directory.resolve(name);
        Path service = root.resolve(EmulatorIdentities.SERVICE_FILE);
        Files.createDirectories(service.getParent());
        Files.writeString(service, String.join("\n", providers) + "\n");
        return root;
    }

    private URLClassLoader isolatedLoader(Path services) throws IOException {
        return servicesLoader(services, ClassLoader.getPlatformClassLoader(), new URL[] {
                EmulatorIdentities.class.getProtectionDomain().getCodeSource().getLocation(),
                TestIdentity.class.getProtectionDomain().getCodeSource().getLocation()});
    }

    private URLClassLoader servicesLoader(Path root, ClassLoader parent, URL[] classes) throws IOException {
        URL service = root.resolve(EmulatorIdentities.SERVICE_FILE).toUri().toURL();
        return new URLClassLoader(classes, parent) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                return EmulatorIdentities.SERVICE_FILE.equals(name)
                        ? Collections.enumeration(List.of(service)) : super.getResources(name);
            }
        };
    }

    /** A class loader that sees only a services file listing {@code implementations} (classes come from the parent). */
    private ClassLoader loaderListing(String... implementations) throws IOException {
        Path services = directory.resolve(EmulatorIdentities.SERVICE_FILE);
        Files.createDirectories(services.getParent());
        Files.writeString(services, String.join("\n", implementations) + "\n");
        return new URLClassLoader(new URL[] {directory.toUri().toURL()}, new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                return EmulatorIdentitiesTest.class.getClassLoader().loadClass(name);
            }
        });
    }
}
