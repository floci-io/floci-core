package io.floci.core.deployment;

import io.floci.core.CoreVersion;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.config.FlociCoreConfigRecorder;
import io.floci.core.config.LegacyKeysConfigBuilder;
import io.floci.core.dns.NoContainerDns;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerReachableEndpoint;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.core.docker.DefaultDockerClients;
import io.floci.core.docker.DefaultNetworkOwnership;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.PortAllocator;
import io.floci.core.docker.SshDockerEndpoint;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.identity.EmulatorIdentityProducer;
import io.floci.core.json.QuarkusJacksonCustomizers;
import io.floci.core.lifecycle.HookScriptExecutor;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.storage.DefaultStoredServices;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.WalStorage;
import io.floci.core.tls.CertificateMetadata;
import io.floci.core.tls.UnknownServedCertificate;
import io.quarkus.arc.deployment.AdditionalBeanBuildItem;
import io.quarkus.arc.deployment.SyntheticBeanBuildItem;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.ExecutionTime;
import io.quarkus.deployment.annotations.Record;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.RunTimeConfigBuilderBuildItem;
import io.quarkus.deployment.builditem.StaticInitConfigBuilderBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;
import io.smallrye.config.ConfigMapping;
import jakarta.inject.Singleton;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.ClassType;
import org.jboss.jandex.DotName;

import java.lang.reflect.Modifier;
import java.util.List;

/** Build steps of the floci-core extension. */
class FlociCoreProcessor {

    /** The name Quarkus lists among the installed features at startup. */
    static final String FEATURE = "floci-core";

    @BuildStep
    FeatureBuildItem feature() {
        return new FeatureBuildItem(FEATURE);
    }

    /** Maven code generation runs before provider classes exist, so discovery belongs to application configuration. */
    @BuildStep
    void legacyKeys(EmulatorIdentityBuildItem identity,
                    BuildProducer<StaticInitConfigBuilderBuildItem> staticConfig,
                    BuildProducer<RunTimeConfigBuilderBuildItem> runtimeConfig) {
        staticConfig.produce(new StaticInitConfigBuilderBuildItem(LegacyKeysConfigBuilder.class));
        runtimeConfig.produce(new RunTimeConfigBuilderBuildItem(LegacyKeysConfigBuilder.class));
    }

    /**
     * The runtime jar is not a bean archive, so each bean it provides is registered here. Taking the identity makes
     * every build check it, not only native builds.
     */
    @BuildStep
    AdditionalBeanBuildItem beans(EmulatorIdentityBuildItem identity) {
        return AdditionalBeanBuildItem.builder()
                .addBeanClasses(CoreVersion.class, EmulatorIdentityProducer.class, ContainerDetector.class,
                        InitLifecycleState.class,
                        QuarkusJacksonCustomizers.FactoryCustomizer.class,
                        QuarkusJacksonCustomizers.MapperCustomizer.class)
                .setUnremovable()
                .build();
    }

    /**
     * Beans an emulator injects where it needs them. Unlike {@link #beans}, they are removed when nothing injects them:
     * an application that starts no containers has no Docker client for the resolvers.
     */
    @BuildStep
    AdditionalBeanBuildItem removableBeans() {
        return AdditionalBeanBuildItem.builder()
                .addBeanClasses(DockerHostResolver.class, CurrentContainerNetworkResolver.class,
                        DefaultNetworkOwnership.class, DefaultDockerClients.class, PersistentPathValidator.class,
                        DefaultStoredServices.class, PortAllocator.class, HookScriptExecutor.class,
                        InitializationHooksRunner.class, NoContainerDns.class, UnknownServedCertificate.class,
                        ContainerReachableEndpoint.class, SshDockerEndpoint.class)
                .build();
    }

    /**
     * The application lists exactly one {@link EmulatorIdentity}; it is registered so a native image finds it with
     * {@link java.util.ServiceLoader} as the JVM does. Failing here names the problem at build time instead of at the
     * first storage or configuration call.
     */
    @BuildStep
    EmulatorIdentityBuildItem emulatorIdentity(BuildProducer<ServiceProviderBuildItem> providers) {
        ServiceProviderBuildItem found = ServiceProviderBuildItem.allProvidersFromClassPath(
                EmulatorIdentity.class.getName());
        List<String> implementations = found.providers();
        if (implementations.size() != 1) {
            throw new IllegalStateException("An application built on floci-core lists exactly one "
                    + EmulatorIdentity.class.getName() + " in META-INF/services/" + EmulatorIdentity.class.getName()
                    + "; found " + (implementations.isEmpty() ? "none" : implementations));
        }
        validateIdentityProvider(implementations.getFirst(), Thread.currentThread().getContextClassLoader());
        providers.produce(found);
        return new EmulatorIdentityBuildItem(implementations.getFirst());
    }

    /** Check the provider's shape without running application initialization or its constructor during augmentation. */
    static void validateIdentityProvider(String name, ClassLoader loader) {
        ClassLoader application = loader == null ? FlociCoreProcessor.class.getClassLoader() : loader;
        try {
            Class<?> identity = Class.forName(EmulatorIdentity.class.getName(), false, application);
            Class<?> provider = Class.forName(name, false, application);
            if (!identity.isAssignableFrom(provider) || !Modifier.isPublic(provider.getModifiers())
                    || Modifier.isAbstract(provider.getModifiers())) {
                throw new IllegalStateException("Invalid " + EmulatorIdentity.class.getSimpleName() + " provider "
                        + name + ": expected a public, concrete implementation");
            }
            provider.getConstructor();
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError invalid) {
            throw new IllegalStateException("Invalid " + EmulatorIdentity.class.getSimpleName() + " provider "
                    + name + ": expected a loadable implementation with a public no-argument constructor", invalid);
        }
    }

    /**
     * Exposes the application's root config mapping, the one {@code @ConfigMapping} that extends
     * {@link FlociCoreConfig}, as a {@link FlociCoreConfig} bean: Quarkus registers a mapping under its own type only.
     * The build fails when there is none or more than one.
     */
    @BuildStep
    @Record(ExecutionTime.RUNTIME_INIT)
    SyntheticBeanBuildItem coreConfig(CombinedIndexBuildItem index, FlociCoreConfigRecorder recorder) {
        DotName mapping = DotName.createSimple(ConfigMapping.class);
        List<String> found = index.getIndex().getAllKnownSubinterfaces(DotName.createSimple(FlociCoreConfig.class))
                .stream()
                .filter(type -> type.declaredAnnotation(mapping) != null)
                .map(ClassInfo::name)
                .map(DotName::toString)
                .sorted()
                .toList();
        if (found.size() != 1) {
            throw new IllegalStateException("An application built on floci-core has exactly one @ConfigMapping that "
                    + "extends " + FlociCoreConfig.class.getName() + "; found "
                    + (found.isEmpty() ? "none" : found));
        }
        return SyntheticBeanBuildItem.configure(FlociCoreConfig.class)
                .scope(Singleton.class)
                .unremovable()
                .setRuntimeInit()
                .addInjectionPoint(ClassType.create(DotName.createSimple(found.getFirst())))
                .createWith(recorder.config(found.getFirst()))
                .done();
    }

    /**
     * Classes core reads and writes as JSON or CBOR through Jackson's reflection, kept in native images.
     * {@code WalStorage.MixedBatch} is package-private, so it is registered by name.
     */
    @BuildStep
    ReflectiveClassBuildItem jsonModels() {
        return ReflectiveClassBuildItem.builder(CertificateMetadata.class.getName(),
                        WalStorage.class.getName() + "$MixedBatch")
                .constructors().methods().fields().reason(FEATURE).build();
    }
}
