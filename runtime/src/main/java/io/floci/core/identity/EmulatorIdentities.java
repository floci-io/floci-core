package io.floci.core.identity;

import java.io.Serial;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.stream.Collectors;

/**
 * Finds the application's one {@link EmulatorIdentity}, before or after CDI starts.
 */
public final class EmulatorIdentities {

    static final String SERVICE_FILE = "META-INF/services/" + EmulatorIdentity.class.getName();

    private static volatile EmulatorIdentity current;

    private EmulatorIdentities() {
    }

    /**
     * The emulator's identity, loaded on first use and kept. It is looked up through the class loader that loaded
     * floci-core, which under Quarkus also sees the application, and then through the context class loader; a
     * listing whose class does not implement this {@link EmulatorIdentity} (another copy of it, in a class loader
     * of the build) is skipped.
     *
     * @throws IllegalStateException when the application lists no implementation, or more than one
     */
    public static EmulatorIdentity current() {
        EmulatorIdentity identity = current;
        if (identity == null) {
            synchronized (EmulatorIdentities.class) {
                identity = current;
                if (identity == null) {
                    identity = loadFirstVisible();
                    current = identity;
                }
            }
        }
        return identity;
    }

    private static EmulatorIdentity loadFirstVisible() {
        ClassLoader own = EmulatorIdentities.class.getClassLoader();
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        NoVisibleIdentityException failure = null;
        for (ClassLoader loader : context == null || context == own ? List.of(own) : List.of(own, context)) {
            try {
                return load(loader);
            } catch (NoVisibleIdentityException notThere) {
                if (failure == null) {
                    failure = notThere;
                }
            }
        }
        throw failure;
    }

    /**
     * The one implementation {@code loader} lists in {@value #SERVICE_FILE}.
     *
     * @throws IllegalStateException when it lists none, or more than one
     */
    public static EmulatorIdentity load(ClassLoader loader) {
        List<EmulatorIdentity> found = new ArrayList<>();
        Iterator<EmulatorIdentity> providers = ServiceLoader.load(EmulatorIdentity.class, loader).iterator();
        while (providers.hasNext()) {
            try {
                found.add(providers.next());
            } catch (ServiceConfigurationError error) {
                if (!isForeignIdentity(error, loader)) {
                    throw error;
                }
                // Quarkus can expose a provider implementing another class loader's copy of the SPI.
            }
        }
        if (found.isEmpty()) {
            throw new NoVisibleIdentityException();
        }
        if (found.size() != 1) {
            throw new IllegalStateException("Expected one " + EmulatorIdentity.class.getSimpleName() + " but found "
                    + found.size() + " (" + found.stream().map(identity -> identity.getClass().getName())
                            .collect(Collectors.joining(", "))
                    + ") in " + SERVICE_FILE);
        }
        return found.getFirst();
    }

    private static boolean isForeignIdentity(ServiceConfigurationError error, ClassLoader loader) {
        // ServiceLoader exposes the rejected provider only in its diagnostic. Fail closed for every other error,
        // and verify the class hierarchy rather than trusting the diagnostic to mean a class loader mismatch.
        String prefix = EmulatorIdentity.class.getName() + ": ";
        String suffix = " not a subtype";
        String message = error.getMessage();
        if (error.getCause() != null || message == null || !message.startsWith(prefix) || !message.endsWith(suffix)) {
            return false;
        }
        String provider = message.substring(prefix.length(), message.length() - suffix.length());
        try {
            Class<?> type = Class.forName(provider, false, loader);
            return !EmulatorIdentity.class.isAssignableFrom(type) && hasForeignIdentity(type);
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    private static boolean hasForeignIdentity(Class<?> type) {
        if (type == null) {
            return false;
        }
        if (type.getName().equals(EmulatorIdentity.class.getName())) {
            return type != EmulatorIdentity.class;
        }
        for (Class<?> implemented : type.getInterfaces()) {
            if (hasForeignIdentity(implemented)) {
                return true;
            }
        }
        return hasForeignIdentity(type.getSuperclass());
    }

    /** Only absence allows a second class loader to be tried; invalid or ambiguous listings must stop startup. */
    private static final class NoVisibleIdentityException extends IllegalStateException {
        @Serial
        private static final long serialVersionUID = 1L;

        private NoVisibleIdentityException() {
            super("No " + EmulatorIdentity.class.getSimpleName() + " found: an emulator built on floci-core "
                    + "implements it once and lists the class in " + SERVICE_FILE);
        }
    }

    /** Forgets the loaded identity: at shutdown, and in tests that switch between applications in one JVM. */
    static void reset() {
        current = null;
    }
}
