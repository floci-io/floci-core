/**
 * Docker conventions every Floci emulator shares: the labels it writes on the objects it creates
 * ({@link io.floci.core.docker.FlociLabels}) and the mapping from the labels it wrote before the {@code io.floci.*}
 * namespace ({@link io.floci.core.docker.LabelAliases}); whether the emulator itself runs in a container
 * ({@link io.floci.core.docker.ContainerDetector}); resolving the daemon host, active Docker context, TLS material,
 * and {@code ssh://} opt-in ({@link io.floci.core.docker.DockerConnectionResolver}); reaching {@code ssh://} daemons
 * over {@code docker system dial-stdio} ({@link io.floci.core.docker.SshDockerEndpoint},
 * {@link io.floci.core.docker.SshStdioSocket}, {@link io.floci.core.docker.DockerHttpClients}); the address containers
 * reach it at ({@link io.floci.core.docker.DockerHostResolver}) and the network of its own container
 * ({@link io.floci.core.docker.CurrentContainerNetworkResolver}, passing over networks it made, as
 * {@link io.floci.core.docker.NetworkOwnership} tells); the base URL a launched container calls it on
 * ({@link io.floci.core.docker.ContainerReachableEndpoint}); the host ports it hands out
 * ({@link io.floci.core.docker.PortAllocator}); and the hook a service that starts containers implements so they
 * stop with the emulator ({@link io.floci.core.docker.ContainerTeardown}, run through
 * {@link io.floci.core.docker.ContainerTeardowns}).
 */
package io.floci.core.docker;
