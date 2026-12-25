package io.floci.core.deployment;

import io.quarkus.builder.item.SimpleBuildItem;

/** The class name of the application's one {@code EmulatorIdentity}, found at build time. */
public final class EmulatorIdentityBuildItem extends SimpleBuildItem {

    private final String implementation;

    EmulatorIdentityBuildItem(String implementation) {
        this.implementation = implementation;
    }

    /** The implementation's fully qualified class name. */
    public String implementation() {
        return implementation;
    }
}
