package io.floci.core.docker;

import com.github.dockerjava.api.DockerClient;

/**
 * Where core's Docker code gets its client, asked on every use. An emulator whose client can be replaced at run time
 * (closed and rebuilt after a Docker API timeout) provides its own bean, so core never keeps a closed client.
 */
public interface DockerClients {

    DockerClient client();
}
