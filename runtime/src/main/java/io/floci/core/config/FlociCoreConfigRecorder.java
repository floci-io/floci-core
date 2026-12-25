package io.floci.core.config;

import io.quarkus.arc.SyntheticCreationalContext;
import io.quarkus.runtime.annotations.Recorder;

import java.util.function.Function;

/** Hands core's {@link FlociCoreConfig} bean the application's root config mapping, found at build time. */
@Recorder
public class FlociCoreConfigRecorder {

    /** The bean is the injected mapping {@code mappingClass} names, seen as the {@link FlociCoreConfig} it extends. */
    public Function<SyntheticCreationalContext<FlociCoreConfig>, FlociCoreConfig> config(String mappingClass) {
        return context -> {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            try {
                return (FlociCoreConfig) context.getInjectedReference(Class.forName(mappingClass, false, loader));
            } catch (ClassNotFoundException notThere) {
                throw new IllegalStateException("The config mapping " + mappingClass + " found at build time is not "
                        + "on the class path", notThere);
            }
        };
    }
}
