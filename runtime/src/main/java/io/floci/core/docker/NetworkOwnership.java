package io.floci.core.docker;

import java.util.Map;

/**
 * Whether a Docker network was made by the emulator, from its labels. A network the emulator made (a virtual network's,
 * a cluster's) is not where the containers it starts belong, so {@link CurrentContainerNetworkResolver} passes over it
 * while the emulator is on any other. The extension's default reads {@link FlociLabels#OWNER}; an emulator whose older
 * releases labelled networks differently provides its own bean.
 */
public interface NetworkOwnership {

    /** Whether the network with these labels is the emulator's own. */
    boolean madeByEmulator(Map<String, String> labels);
}
