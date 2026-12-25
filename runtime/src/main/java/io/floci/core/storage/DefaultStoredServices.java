package io.floci.core.storage;

import io.floci.core.config.FlociCoreConfig;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/** The {@link StoredServices} an emulator gets unless it provides its own: one store in the global storage mode. */
@DefaultBean
@ApplicationScoped
public class DefaultStoredServices implements StoredServices {

    private final FlociCoreConfig config;

    @Inject
    public DefaultStoredServices(FlociCoreConfig config) {
        this.config = config;
    }

    @Override
    public List<StoredService> storedServices() {
        return List.of(new StoredService("storage", config.storage().mode()));
    }
}
