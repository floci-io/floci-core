package io.floci.core.docker;

import io.floci.core.config.FlociCoreConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A Docker daemon named by an {@code ssh://[user@]host[:port]} endpoint, as a Docker context created with
 * {@code docker context create --docker host=ssh://...} names it.
 *
 * <p>docker-java has no SSH transport. As the Docker CLI does, each connection runs the system {@code ssh} client
 * with {@code docker system dial-stdio} on the remote host ({@link #dialStdioCommand(URI)}, {@link SshStdioSocket}),
 * so the user's own {@code ~/.ssh/config}, keys and agent apply, and the remote host's own Docker settings choose the
 * daemon socket. A container port the emulator publishes is then bound on the remote host, so
 * {@link #publishedPortHost()} names that host in place of {@code localhost}.
 */
@ApplicationScoped
public class SshDockerEndpoint {

    private static final Logger LOG = Logger.getLogger(SshDockerEndpoint.class);

    static final Duration RESOLVE_TIMEOUT = Duration.ofSeconds(10);
    private static final String LOCAL_HOST = "localhost";
    private static final int MAX_PORT = 65_535;

    private final Supplier<String> configuredHost;
    private final BooleanSupplier allowSshHost;
    private final Function<List<String>, String> commandOutput;

    private volatile String publishedPortHost;

    @Inject
    public SshDockerEndpoint(FlociCoreConfig config) {
        this(() -> DockerConnectionResolver.resolve(config.docker(), System::getenv, false).host(),
                () -> config.docker().allowSshHost(),
                command -> runForOutput(command, RESOLVE_TIMEOUT));
    }

    SshDockerEndpoint(Supplier<String> configuredHost, Function<List<String>, String> commandOutput) {
        this(configuredHost, () -> true, commandOutput);
    }

    SshDockerEndpoint(Supplier<String> configuredHost, BooleanSupplier allowSshHost,
                      Function<List<String>, String> commandOutput) {
        this.configuredHost = configuredHost;
        this.allowSshHost = allowSshHost;
        this.commandOutput = commandOutput;
    }

    /** An endpoint for a daemon that is never reached over SSH. */
    public static SshDockerEndpoint none() {
        return new SshDockerEndpoint(() -> null, () -> true, command -> null);
    }

    /** Whether {@code dockerHost} uses the {@code ssh://} URI scheme (case-insensitive). */
    public static boolean isSshHost(String dockerHost) {
        return DockerConnectionResolver.isSshHost(dockerHost);
    }

    /** Whether the daemon is reached over SSH, so the ports it publishes are bound on another host. */
    public boolean isRemote() {
        return isSshHost(configuredHost.get());
    }

    /**
     * The host a natively running emulator reaches a container's published port on: {@code localhost}, or the remote
     * host's address when the daemon is reached over SSH. Resolved once; two first callers may both resolve it.
     */
    public String publishedPortHost() {
        String resolved = publishedPortHost;
        if (resolved == null) {
            String dockerHost = configuredHost.get();
            if (isSshHost(dockerHost)) {
                DockerConnectionResolver.requireSshOptIn(dockerHost, allowSshHost.getAsBoolean());
                resolved = resolveHostName(URI.create(dockerHost));
            } else {
                resolved = LOCAL_HOST;
            }
            publishedPortHost = resolved;
        }
        return resolved;
    }

    private String resolveHostName(URI sshHost) {
        List<String> command = new ArrayList<>(List.of("ssh", "-G"));
        command.addAll(destination(sshHost));
        String output = commandOutput.apply(command);
        String hostName = output == null ? null : hostNameFromConfig(output);
        if (hostName == null) {
            LOG.warnv("Could not resolve the address of SSH host {0} with ssh -G; using it as written",
                    hostOf(sshHost));
            return hostOf(sshHost);
        }
        return hostName;
    }

    /**
     * The standard output of {@code command}, or null when it fails or outlasts {@code timeout}. The output is read
     * beside the bounded wait, so a process that never closes its output cannot hold the caller past the timeout.
     */
    static String runForOutput(List<String> command, Duration timeout) {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            LOG.warnv("Could not run {0}: {1}", command, e.getMessage());
            return null;
        }
        return runForOutput(process, command, timeout);
    }

    static String runForOutput(Process process, List<String> command, Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        CompletableFuture<String> output = new CompletableFuture<>();
        Thread.ofVirtual().name("docker-ssh-resolve").start(() -> {
            try (InputStream stdout = process.getInputStream()) {
                output.complete(new String(stdout.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                output.completeExceptionally(e);
            }
        });
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warnv("{0} did not finish within {1}s", command, timeout.toSeconds());
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            return output.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException e) {
            LOG.warnv("Could not read the output of {0}: {1}", command, e.getMessage());
            return null;
        } finally {
            process.destroyForcibly();
        }
    }

    /** The {@code hostname} of {@code ssh -G} output, where an alias in {@code ~/.ssh/config} names its real address. */
    static String hostNameFromConfig(String sshConfigOutput) {
        for (String line : sshConfigOutput.split("\\R")) {
            if (line.startsWith("hostname ")) {
                String value = line.substring("hostname ".length()).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** The command whose standard input and output carry one connection to the daemon of {@code sshHost}. */
    public static List<String> dialStdioCommand(URI sshHost) {
        List<String> command = new ArrayList<>(List.of("ssh",
                "-o", "BatchMode=yes",
                "-o", "ConnectTimeout=" + SshStdioSocket.DEFAULT_CONNECT_TIMEOUT_MILLIS / 1000,
                "-o", "LogLevel=VERBOSE",
                "-o", "ServerAliveInterval=30"));
        command.addAll(destination(sshHost));
        command.addAll(List.of("docker", "system", "dial-stdio"));
        return command;
    }

    /**
     * The {@code ssh} arguments naming the host of {@code ssh://[user@]host[:port]}, ending with {@code --} before
     * the destination host so an alias or hostname cannot be parsed as an {@code ssh} option. The authority is split
     * by hand rather than through {@link URI#getHost()}, which is null for an {@code ~/.ssh/config} alias that is not
     * a valid DNS name, such as one with an underscore.
     */
    static List<String> destination(URI sshHost) {
        String authority = sshHost.getAuthority();
        if (authority == null || authority.isBlank()) {
            throw new IllegalArgumentException("Docker host " + sshHost + " names no SSH host");
        }
        List<String> destination = new ArrayList<>();
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            String user = authority.substring(0, at);
            if (user.isBlank() || user.startsWith("-") || hasWhitespaceOrControl(user)) {
                throw new IllegalArgumentException("Docker host " + sshHost + " has an invalid SSH user");
            }
            destination.addAll(List.of("-l", user));
            authority = authority.substring(at + 1);
        }
        int colon = authority.lastIndexOf(':');
        if (colon >= 0 && !authority.endsWith("]")) {
            String portText = authority.substring(colon + 1);
            if (!isValidPort(portText)) {
                throw new IllegalArgumentException("Docker host " + sshHost + " has an invalid SSH port");
            }
            destination.addAll(List.of("-p", portText));
            authority = authority.substring(0, colon);
        }
        if (authority.isBlank() || authority.startsWith("-") || hasWhitespaceOrControl(authority)) {
            throw new IllegalArgumentException("Docker host " + sshHost + " has an invalid SSH host");
        }
        destination.add("--");
        destination.add(authority);
        return destination;
    }

    private static boolean hasWhitespaceOrControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidPort(String portText) {
        if (portText.isEmpty()) {
            return false;
        }
        for (int i = 0; i < portText.length(); i++) {
            char ch = portText.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        try {
            int port = Integer.parseInt(portText);
            return port > 0 && port <= MAX_PORT;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String hostOf(URI sshHost) {
        List<String> destination = destination(sshHost);
        return destination.get(destination.size() - 1);
    }
}
