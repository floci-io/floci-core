package io.floci.core.docker;

import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.LocalDirectorySSLConfig;
import io.floci.core.config.CoreDockerConfig;
import io.floci.core.docker.DockerConnectionResolver.ResolvedDockerConnection;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.identity.TestIdentity;
import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DockerConnectionResolverTest {

    private static final String DEFAULT_UNIX = "unix:///var/run/docker.sock";

    static Stream<String> bareHostPortInputs() {
        return Stream.of(
                "10.37.124.101:2375",
                "docker-daemon:2375",
                "192.168.1.100:2376",
                "localhost:2375"
        );
    }

    @ParameterizedTest
    @MethodSource("bareHostPortInputs")
    void bareHostPort_isNormalizedWithTcpScheme(String input) {
        String result = DockerConnectionResolver.normalizeDockerHost(input);

        assertEquals("tcp://" + input, result);
        URI uri = assertDoesNotThrow(() -> URI.create(result));
        assertEquals("tcp", uri.getScheme());
    }

    static Stream<String> schemedUriInputs() {
        return Stream.of(
                "tcp://10.37.124.101:2375",
                "tcp://localhost:2375",
                "unix:///var/run/docker.sock",
                "npipe:////./pipe/docker_engine",
                "ssh://remote-docker",
                "SSH://ubuntu@10.0.0.5:2222"
        );
    }

    @ParameterizedTest
    @MethodSource("schemedUriInputs")
    void schemedUri_isPassedThroughUnchanged(String input) {
        assertEquals(input, DockerConnectionResolver.normalizeDockerHost(input));
    }

    @Test
    void normalizeDockerHost_preservesNullAndEmpty() {
        assertNull(DockerConnectionResolver.normalizeDockerHost(null));
        assertEquals("", DockerConnectionResolver.normalizeDockerHost(""));
        assertEquals("   ", DockerConnectionResolver.normalizeDockerHost("   "));
    }

    @Test
    void resolve_ignoresWhitespaceDockerHostEnv(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "colima", "unix:///tmp/colima.sock");

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, "   ", false, tempDir, null);

        assertEquals("unix:///tmp/colima.sock", resolved.host());
    }

    @Test
    void resolve_prefersExplicitDockerHostOverEnvAndContext(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "colima", "unix:///tmp/colima.sock");

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                "10.0.0.2:2375", "tcp://10.0.0.3:2375", true, tempDir, "colima");

        assertEquals("tcp://10.0.0.2:2375", resolved.host());
        assertEquals(Optional.empty(), resolved.tlsCertPath());
        assertFalse(resolved.skipTlsVerify());
    }

    @Test
    void resolve_prefersDockerHostEnvOverActiveContextAndWindowsDefault(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "colima", "unix:///tmp/colima.sock");

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, "10.0.0.3:2375", true, tempDir, "colima");

        assertEquals("tcp://10.0.0.3:2375", resolved.host());
        assertEquals(Optional.empty(), resolved.tlsCertPath());
    }

    @Test
    void resolve_usesCurrentContextFromConfigJson(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "orbstack", "unix:///Users/me/.orbstack/run/docker.sock");

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, null);

        assertEquals("unix:///Users/me/.orbstack/run/docker.sock", resolved.host());
    }

    @Test
    void resolve_prefersDockerContextEnvOverConfigJson(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "orbstack", "unix:///tmp/orbstack.sock");
        writeContextMetadata(tempDir, "remote-ssh", "ssh://ubuntu@10.0.0.5", false);

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, "remote-ssh");

        assertEquals("ssh://ubuntu@10.0.0.5", resolved.host());
    }

    @Test
    void resolve_ignoresDefaultContextAndFallsBackByOs(@TempDir Path tempDir) throws IOException {
        writeConfigJson(tempDir, "{\"currentContext\":\"default\"}");

        ResolvedDockerConnection windows = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, true, tempDir, null);
        ResolvedDockerConnection linux = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, null);

        assertEquals("npipe:////./pipe/docker_engine", windows.host());
        assertEquals(DEFAULT_UNIX, linux.host());
    }

    @Test
    void resolve_ignoresMalformedConfigAndMetadataJson(@TempDir Path tempDir) throws IOException {
        writeConfigJson(tempDir, "{not valid json");
        assertEquals(DEFAULT_UNIX, DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, null).host());

        writeConfigJson(tempDir, "{\"currentContext\":\"broken\"}");
        Path metaDir = tempDir.resolve("contexts").resolve("meta").resolve(sha256Hex("broken"));
        Files.createDirectories(metaDir);
        Files.writeString(metaDir.resolve("meta.json"), "{broken");

        assertEquals(DEFAULT_UNIX, DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, null).host());
    }

    @Test
    void resolveDockerConfigDir_prefersConfiguredPathOverEnv(@TempDir Path tempDir) {
        Path configured = tempDir.resolve("configured");
        Path env = tempDir.resolve("env");

        assertEquals(configured, DockerConnectionResolver.resolveDockerConfigDir(
                Optional.of(configured.toString()), env.toString()));
        assertEquals(env, DockerConnectionResolver.resolveDockerConfigDir(
                Optional.empty(), env.toString()));
        assertEquals(env, DockerConnectionResolver.resolveDockerConfigDir(
                Optional.of("   "), env.toString()));
        assertEquals(Path.of(System.getProperty("user.home", ""), ".docker"),
                DockerConnectionResolver.resolveDockerConfigDir(Optional.empty(), " "));
    }

    @Test
    void resolve_loadsCompleteContextTlsMaterialAndSkipTlsVerify(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "remote-tls", "tcp://remote-docker:2376", true);
        Path tlsDir = writeContextTlsFixture(tempDir, "remote-tls", true, true, true);

        ResolvedDockerConnection resolved = DockerConnectionResolver.resolve(
                DEFAULT_UNIX, null, false, tempDir, null);

        assertEquals("tcp://remote-docker:2376", resolved.host());
        assertEquals(Optional.of(tlsDir), resolved.tlsCertPath());
        assertTrue(resolved.skipTlsVerify());
    }

    @Test
    void resolve_failsOnIncompleteContextTlsMaterial(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "remote-tls", "tcp://remote-docker:2376");
        writeContextTlsFixture(tempDir, "remote-tls", true, true, false);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DockerConnectionResolver.resolve(DEFAULT_UNIX, null, false, tempDir, null));

        assertThat(failure.getMessage()).contains("incomplete TLS material");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ssh://remote-docker", "SSH://ubuntu@10.0.0.5:2222"})
    void requireSshOptIn_refusesSshHostWhenOff_namingTheIdentitySetting(String sshHost) {
        IllegalStateException defaultFailure = assertThrows(IllegalStateException.class,
                () -> DockerConnectionResolver.requireSshOptIn(sshHost, false));

        assertThat(defaultFailure.getMessage()).contains(sshHost);
        assertThat(defaultFailure.getMessage()).contains("floci-test.docker.allow-ssh-host");
        assertThat(defaultFailure.getMessage()).contains("FLOCI_TEST_DOCKER_ALLOW_SSH_HOST");

        EmulatorIdentity awsIdentity = new StubIdentity("floci");
        IllegalStateException awsFailure = assertThrows(IllegalStateException.class,
                () -> DockerConnectionResolver.requireSshOptIn(sshHost, false, awsIdentity));

        assertThat(awsFailure.getMessage()).contains("floci.docker.allow-ssh-host");
        assertThat(awsFailure.getMessage()).contains("FLOCI_DOCKER_ALLOW_SSH_HOST");
    }

    @Test
    void requireSshOptIn_allowsSshHostWhenOn_andAllowsNonSshHostsWhenOff() {
        assertDoesNotThrow(() -> DockerConnectionResolver.requireSshOptIn("ssh://remote-docker", true));
        assertDoesNotThrow(() -> DockerConnectionResolver.requireSshOptIn("unix:///var/run/docker.sock", false));
        assertDoesNotThrow(() -> DockerConnectionResolver.requireSshOptIn("tcp://127.0.0.1:2375", false));
        assertDoesNotThrow(() -> DockerConnectionResolver.requireSshOptIn("npipe:////./pipe/docker_engine", false));
        assertDoesNotThrow(() -> DockerConnectionResolver.requireSshOptIn(null, false));
    }

    @Test
    void validateAtStartup_ignoresIncompleteTlsForNonSshContext_butStillRefusesSshContext(@TempDir Path tempDir)
            throws IOException {
        writeContextFixture(tempDir, "remote-tls", "tcp://remote-docker:2376");
        writeContextTlsFixture(tempDir, "remote-tls", true, false, false);
        CoreDockerConfig tcpConfig = mockConfig(DEFAULT_UNIX, tempDir, false);

        assertDoesNotThrow(() -> DockerConnectionResolver.validateAtStartup(tcpConfig, name -> null));

        writeContextFixture(tempDir, "remote-ssh", "ssh://remote-docker");
        writeContextTlsFixture(tempDir, "remote-ssh", true, false, false);
        CoreDockerConfig sshConfig = mockConfig(DEFAULT_UNIX, tempDir, false);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DockerConnectionResolver.validateAtStartup(sshConfig, name -> null));
        assertThat(failure.getMessage()).contains("floci-test.docker.allow-ssh-host");

        when(sshConfig.allowSshHost()).thenReturn(true);
        assertDoesNotThrow(() -> DockerConnectionResolver.validateAtStartup(sshConfig, name -> null));
    }

    @Test
    void buildClientConfig_appliesHostConfigPathAndContextTls(@TempDir Path tempDir) throws IOException {
        writeContextFixture(tempDir, "remote-tls", "tcp://remote-docker:2376", false);
        Path tlsDir = writeContextTlsFixture(tempDir, "remote-tls", true, true, true);
        CoreDockerConfig config = mockConfig(DEFAULT_UNIX, tempDir, false);

        DefaultDockerClientConfig clientConfig = DockerConnectionResolver.buildClientConfig(
                config, name -> null, new TestIdentity(), DefaultDockerClientConfig.Builder::new);

        assertEquals("tcp://remote-docker:2376", clientConfig.getDockerHost().toString());
        assertEquals(tempDir.toString(), clientConfig.getDockerConfigPath());
        assertThat(clientConfig.getSSLConfig()).isInstanceOf(LocalDirectorySSLConfig.class);
        assertEquals(tlsDir.toString(),
                ((LocalDirectorySSLConfig) clientConfig.getSSLConfig()).getDockerCertPath());
    }

    @Test
    void buildClientConfig_appliesSkipVerifySslConfigAndSurfacesInvalidPemErrors(@TempDir Path tempDir)
            throws IOException {
        writeContextFixture(tempDir, "remote-skip", "tcp://remote-docker:2376", true);
        writeContextTlsFixture(tempDir, "remote-skip", true, true, true);
        CoreDockerConfig config = mockConfig(DEFAULT_UNIX, tempDir, false);

        DefaultDockerClientConfig clientConfig = DockerConnectionResolver.buildClientConfig(
                config, name -> null, new TestIdentity(), DefaultDockerClientConfig.Builder::new);

        assertEquals("tcp://remote-docker:2376", clientConfig.getDockerHost().toString());
        assertNotNull(clientConfig.getSSLConfig());
        assertThat(clientConfig.getSSLConfig().getClass().getSimpleName()).isEqualTo("SkipVerifySslConfig");
        assertThrows(DockerClientException.class, () -> clientConfig.getSSLConfig().getSSLContext());
    }

    @Test
    void buildClientConfig_doesNotLeakContextTlsWhenExplicitHostOrEnvOverridesContext(@TempDir Path tempDir)
            throws IOException {
        writeContextFixture(tempDir, "remote-tls", "tcp://remote-docker:2376", false);
        writeContextTlsFixture(tempDir, "remote-tls", true, true, true);

        CoreDockerConfig explicitConfig = mockConfig("tcp://127.0.0.1:2375", tempDir, false);
        DefaultDockerClientConfig explicitClientConfig = DockerConnectionResolver.buildClientConfig(
                explicitConfig, name -> null, new TestIdentity(), DefaultDockerClientConfig.Builder::new);
        assertEquals("tcp://127.0.0.1:2375", explicitClientConfig.getDockerHost().toString());
        assertNull(explicitClientConfig.getSSLConfig());

        CoreDockerConfig envConfig = mockConfig(DEFAULT_UNIX, tempDir, false);
        Map<String, String> env = Map.of("DOCKER_HOST", "tcp://127.0.0.1:2375");
        DefaultDockerClientConfig envClientConfig = DockerConnectionResolver.buildClientConfig(
                envConfig, env::get, new TestIdentity(), DefaultDockerClientConfig.Builder::new);
        assertEquals("tcp://127.0.0.1:2375", envClientConfig.getDockerHost().toString());
        assertNull(envClientConfig.getSSLConfig());
    }

    @Test
    void buildClientConfig_fallsBackToFreshBuilderWhenDefaultConfigBuilderThrowsIllegalArgumentException(
            @TempDir Path tempDir) {
        CoreDockerConfig config = mockConfig(DEFAULT_UNIX, tempDir, false);
        Map<String, String> env = Map.of("DOCKER_HOST", "10.37.124.101:2375");

        DefaultDockerClientConfig clientConfig = DockerConnectionResolver.buildClientConfig(
                config,
                env::get,
                new TestIdentity(),
                () -> {
                    throw new IllegalArgumentException("Illegal character in scheme name at index 0");
                });

        assertEquals("tcp://10.37.124.101:2375", clientConfig.getDockerHost().toString());
    }

    @Test
    void buildClientConfig_normalizesBareDockerHostFromEnvironment() {
        CoreDockerConfig config = mockConfig(DEFAULT_UNIX, null, false);
        Map<String, String> env = Map.of("DOCKER_HOST", "10.37.124.101:2375");

        DefaultDockerClientConfig clientConfig = DockerConnectionResolver.buildClientConfig(config, env::get);

        assertEquals("tcp://10.37.124.101:2375", clientConfig.getDockerHost().toString());
    }

    @Test
    void buildClientConfig_refusesSshWhenOptInIsOff_andAllowsWhenOn(@TempDir Path tempDir) {
        CoreDockerConfig blocked = mockConfig("ssh://remote-docker", tempDir, false);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> DockerConnectionResolver.buildClientConfig(
                        blocked, name -> null, new TestIdentity(), DefaultDockerClientConfig.Builder::new));
        assertThat(failure.getMessage()).contains("allow-ssh-host");

        CoreDockerConfig allowed = mockConfig("ssh://remote-docker", tempDir, true);
        DefaultDockerClientConfig clientConfig = DockerConnectionResolver.buildClientConfig(
                allowed, name -> null, new TestIdentity(), DefaultDockerClientConfig.Builder::new);
        assertEquals("ssh://remote-docker", clientConfig.getDockerHost().toString());
    }

    private static CoreDockerConfig mockConfig(String dockerHost, Path dockerConfigDir, boolean allowSshHost) {
        CoreDockerConfig docker = mock(CoreDockerConfig.class);
        when(docker.dockerHost()).thenReturn(dockerHost);
        when(docker.dockerConfigPath()).thenReturn(
                dockerConfigDir == null ? Optional.empty() : Optional.of(dockerConfigDir.toString()));
        when(docker.allowSshHost()).thenReturn(allowSshHost);
        return docker;
    }

    private static void writeContextFixture(Path dockerConfigDir, String contextName, String host)
            throws IOException {
        writeContextFixture(dockerConfigDir, contextName, host, false);
    }

    private static void writeContextFixture(Path dockerConfigDir, String contextName, String host,
                                            boolean skipTlsVerify) throws IOException {
        writeConfigJson(dockerConfigDir, "{\"currentContext\":\"" + contextName + "\"}");
        writeContextMetadata(dockerConfigDir, contextName, host, skipTlsVerify);
    }

    private static void writeConfigJson(Path dockerConfigDir, String content) throws IOException {
        Files.createDirectories(dockerConfigDir);
        Files.writeString(dockerConfigDir.resolve("config.json"), content);
    }

    private static void writeContextMetadata(Path dockerConfigDir, String contextName, String host,
                                             boolean skipTlsVerify) throws IOException {
        Path metaDir = dockerConfigDir.resolve("contexts").resolve("meta").resolve(sha256Hex(contextName));
        Files.createDirectories(metaDir);
        String json = "{\"Name\":\"" + contextName + "\",\"Endpoints\":{\"docker\":{\"Host\":\"" + host
                + "\",\"SkipTLSVerify\":" + skipTlsVerify + "}}}";
        Files.writeString(metaDir.resolve("meta.json"), json);
    }

    private static Path writeContextTlsFixture(Path dockerConfigDir, String contextName,
                                              boolean ca, boolean cert, boolean key) throws IOException {
        Path tlsDir = dockerConfigDir.resolve("contexts").resolve("tls")
                .resolve(sha256Hex(contextName)).resolve("docker");
        Files.createDirectories(tlsDir);
        if (ca) {
            Files.writeString(tlsDir.resolve("ca.pem"), "ca");
        }
        if (cert) {
            Files.writeString(tlsDir.resolve("cert.pem"), "cert");
        }
        if (key) {
            Files.writeString(tlsDir.resolve("key.pem"), "key");
        }
        return tlsDir;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record StubIdentity(String configPrefix) implements EmulatorIdentity {
        @Override
        public Path defaultInitHookRoot() {
            return Path.of("/etc/" + configPrefix + "/init");
        }

        @Override
        public WalDialect walDialect() {
            return WalDialect.PUT_DELETE;
        }
    }
}
