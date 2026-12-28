package io.floci.core.dns;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Optional;

/** The {@link ContainerDns} of an emulator that provides none: containers keep Docker's own resolver. */
@DefaultBean
@ApplicationScoped
public class NoContainerDns implements ContainerDns {

    @Override
    public Optional<String> getServerIp() {
        return Optional.empty();
    }
}
