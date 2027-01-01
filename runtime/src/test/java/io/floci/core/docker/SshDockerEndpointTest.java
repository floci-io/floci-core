package io.floci.core.docker;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.FlociCoreConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SshDockerEndpointTest {

    @Test
    void dialStdioCommandRunsTheDockerRelayOnTheRemoteHost() {
        assertThat(SshDockerEndpoint.dialStdioCommand(URI.create("ssh://remote-docker"))).containsExactly(
                "ssh",
                "-o", "BatchMode=yes",
                "-o", "ConnectTimeout=30",
                "-o", "LogLevel=VERBOSE",
                "-o", "ServerAliveInterval=30",
                "--", "remote-docker", "docker", "system", "dial-stdio");
    }

    @Test
    void destinationPassesUserAndPortAsSshOptions() {
        assertThat(SshDockerEndpoint.destination(URI.create("ssh://ubuntu@10.0.0.5:2222")))
                .containsExactly("-l", "ubuntu", "-p", "2222", "--", "10.0.0.5");
    }

    @Test
    void destinationKeepsAnAliasThatIsNotAValidHostName() {
        assertThat(SshDockerEndpoint.destination(URI.create("ssh://docker_box")))
                .containsExactly("--", "docker_box");
    }

    @Test
    void destinationHandlesBracketedIpv6WithPort() {
        assertThat(SshDockerEndpoint.destination(URI.create("ssh://root@[::1]:2222")))
                .containsExactly("-l", "root", "-p", "2222", "--", "[::1]");
    }

    @Test
    void destinationRejectsAnEndpointWithNoHost() {
        assertThrows(IllegalArgumentException.class, () -> SshDockerEndpoint.destination(URI.create("ssh:///path")));
    }

    @Test
    void destinationRejectsOptionInjectionAndMalformedAuthorities() {
        for (String invalid : new String[] {
                "ssh://-oProxyCommand=id",
                "ssh://-F/tmp/cfg",
                "ssh://-user@host",
                "ssh://user@",
                "ssh://@host",
                "ssh://host:",
                "ssh://host:abc",
                "ssh://host:0",
                "ssh://host:70000",
                "ssh://host%20name"
        }) {
            assertThrows(IllegalArgumentException.class, () -> SshDockerEndpoint.destination(URI.create(invalid)),
                    invalid);
        }
    }

    @Test
    void hostNameFromConfigReadsTheResolvedAddressOfAnAlias() {
        assertThat(SshDockerEndpoint.hostNameFromConfig("user ubuntu\nhostname 100.110.111.77\nport 22\n"))
                .isEqualTo("100.110.111.77");
    }

    @Test
    void hostNameFromConfigIsNullWithoutAHostNameLine() {
        assertThat(SshDockerEndpoint.hostNameFromConfig("user ubuntu\r\nport 22\r\n")).isNull();
    }

    @Test
    void publishedPortHostIsTheAddressSshResolvesTheAliasTo() {
        AtomicInteger lookups = new AtomicInteger();
        SshDockerEndpoint endpoint = new SshDockerEndpoint(() -> "ssh://ubuntu@remote-docker", command -> {
            lookups.incrementAndGet();
            assertThat(command).containsExactly("ssh", "-G", "-l", "ubuntu", "--", "remote-docker");
            return "user ubuntu\nhostname 100.110.111.77\n";
        });

        assertThat(endpoint.isRemote()).isTrue();
        assertThat(endpoint.publishedPortHost()).isEqualTo("100.110.111.77");
        assertThat(endpoint.publishedPortHost()).isEqualTo("100.110.111.77");
        assertThat(lookups.get()).isEqualTo(1);
    }

    @Test
    void publishedPortHostRefusesToRunSshWhenOptInIsOff() {
        SshDockerEndpoint endpoint = new SshDockerEndpoint(
                () -> "ssh://remote-docker",
                () -> false,
                command -> {
                    throw new AssertionError("ssh must not run when allow-ssh-host is false");
                });

        IllegalStateException failure = assertThrows(IllegalStateException.class, endpoint::publishedPortHost);
        assertThat(failure.getMessage()).contains("allow-ssh-host");
    }

    @Test
    void publishedPortHostFallsBackToTheHostAsWrittenWhenSshCannotResolveIt() {
        SshDockerEndpoint endpoint = new SshDockerEndpoint(() -> "ssh://remote-docker:2222", command -> null);

        assertThat(endpoint.publishedPortHost()).isEqualTo("remote-docker");
    }

    @Test
    void publishedPortHostIsLocalhostForADaemonNotReachedOverSsh() {
        SshDockerEndpoint endpoint = new SshDockerEndpoint(() -> "unix:///var/run/docker.sock", command -> {
            throw new AssertionError("ssh must not run for a local daemon");
        });

        assertThat(endpoint.isRemote()).isFalse();
        assertThat(endpoint.publishedPortHost()).isEqualTo("localhost");
        assertThat(SshDockerEndpoint.none().isRemote()).isFalse();
        assertThat(SshDockerEndpoint.none().publishedPortHost()).isEqualTo("localhost");
    }

    @Test
    void cdiConstructorReadsConfiguredDockerHost() {
        FlociCoreConfig config = mock(FlociCoreConfig.class);
        CoreDockerConfig docker = mock(CoreDockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.dockerHost()).thenReturn("tcp://127.0.0.1:2375");
        when(docker.dockerConfigPath()).thenReturn(Optional.empty());

        SshDockerEndpoint endpoint = new SshDockerEndpoint(config);

        assertThat(endpoint.isRemote()).isFalse();
        assertThat(endpoint.publishedPortHost()).isEqualTo("localhost");
    }

    @Test
    void runForOutputGivesUpOnACommandThatOutlastsTheTimeout() throws IOException {
        StalledProcess stalled = new StalledProcess();

        String output = SshDockerEndpoint.runForOutput(stalled, List.of("ssh", "-G", "remote"), Duration.ofSeconds(10));

        assertThat(output).isNull();
        assertThat(stalled.destroyed).isTrue();
    }

    @Test
    void isSshHostMatchesTheSchemeInAnyCase() {
        assertThat(SshDockerEndpoint.isSshHost("SSH://remote")).isTrue();
        assertThat(SshDockerEndpoint.isSshHost("tcp://ssh:2375")).isFalse();
        assertThat(SshDockerEndpoint.isSshHost(null)).isFalse();
    }

    /** Holds its output open and never exits within the wait, as a stalled {@code ssh -G} would. */
    private static final class StalledProcess extends Process {

        private final PipedOutputStream stdoutWriter = new PipedOutputStream();
        private final PipedInputStream stdout;
        private volatile boolean destroyed;

        StalledProcess() throws IOException {
            this.stdout = new PipedInputStream(stdoutWriter);
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            return false;
        }

        @Override
        public int exitValue() {
            throw new IllegalThreadStateException("process has not exited");
        }

        @Override
        public void destroy() {
            destroyForcibly();
        }

        @Override
        public Process destroyForcibly() {
            destroyed = true;
            try {
                stdoutWriter.close();
            } catch (IOException ignored) {
                // Closing the pipe releases the reader thread; a second close is harmless.
            }
            return this;
        }
    }
}
