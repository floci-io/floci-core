package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

/**
 * The {@link DockerClients} an emulator gets unless it provides its own: the emulator's {@link DockerClient} bean,
 * looked up on first use, so an emulator that never starts containers needs no Docker client.
 */
@DefaultBean
@ApplicationScoped
public class DefaultDockerClients implements DockerClients {

    private final Instance<DockerClient> dockerClient;

    @Inject
    public DefaultDockerClients(Instance<DockerClient> dockerClient) {
        this.dockerClient = dockerClient;
    }

    @Override
    public DockerClient client() {
        return dockerClient.get();
    }
}
