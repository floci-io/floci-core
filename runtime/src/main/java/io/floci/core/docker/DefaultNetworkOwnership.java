package io.floci.core.docker;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;

/** The {@link NetworkOwnership} an emulator gets unless it provides its own: a network with an owner label is its own. */
@DefaultBean
@ApplicationScoped
public class DefaultNetworkOwnership implements NetworkOwnership {

    @Override
    public boolean madeByEmulator(Map<String, String> labels) {
        return labels != null && labels.containsKey(FlociLabels.OWNER);
    }
}
