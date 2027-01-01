package io.floci.core.docker;

import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.SSLConfig;
import com.github.dockerjava.core.util.CertificateUtils;
import io.floci.core.config.CoreDockerConfig;
import io.floci.core.identity.EmulatorIdentities;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.json.CoreJackson;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves the Docker daemon endpoint and any context TLS material from {@link CoreDockerConfig} and the standard
 * Docker environment variables ({@code DOCKER_HOST}, {@code DOCKER_CONFIG}, {@code DOCKER_CONTEXT}), validates SSH
 * opt-in, and builds a {@link DefaultDockerClientConfig}.
 */
public final class DockerConnectionResolver {

    private static final Logger LOG = Logger.getLogger(DockerConnectionResolver.class);

    private static final String DEFAULT_UNIX_DOCKER_HOST = "unix:///var/run/docker.sock";
    private static final String WINDOWS_DEFAULT_DOCKER_HOST = "npipe:////./pipe/docker_engine";
    private static final String DEFAULT_CONTEXT_NAME = "default";
    private static final String CONTEXT_TLS_ENDPOINT_DIR = "docker";
    private static final ObjectMapper DOCKER_CONTEXT_JSON_MAPPER = CoreJackson.jsonMapper();

    private DockerConnectionResolver() {
    }

    /**
     * The resolved Docker endpoint and, when the active context carries TLS material of its own, the directory
     * holding {@code ca.pem}, {@code cert.pem}, and {@code key.pem}. {@code skipTlsVerify} mirrors the context's
     * {@code SkipTLSVerify} setting: when true, the client certificate is still presented, while the daemon's server
     * certificate is not validated against the context's CA.
     */
    public record ResolvedDockerConnection(String host, Optional<Path> tlsCertPath, boolean skipTlsVerify) {
    }

    /** Resolves the Docker endpoint and context TLS material using {@link System#getenv}. */
    public static ResolvedDockerConnection resolve(CoreDockerConfig docker) {
        return resolve(docker, System::getenv);
    }

    /** Resolves the Docker endpoint and context TLS material using the supplied environment lookup. */
    public static ResolvedDockerConnection resolve(CoreDockerConfig docker, Function<String, String> environment) {
        return resolve(docker, environment, true);
    }

    static ResolvedDockerConnection resolve(CoreDockerConfig docker, Function<String, String> environment,
                                            boolean resolveTls) {
        Path dockerConfigDir = resolveDockerConfigDir(docker.dockerConfigPath(), environment.apply("DOCKER_CONFIG"));
        return resolve(docker.dockerHost(), environment.apply("DOCKER_HOST"), isWindows(),
                dockerConfigDir, environment.apply("DOCKER_CONTEXT"), resolveTls);
    }

    /**
     * Resolves the Docker endpoint and context TLS material from explicit inputs:
     * 1. Non-default {@code docker.docker-host}
     * 2. {@code DOCKER_HOST} environment variable
     * 3. Active Docker context ({@code DOCKER_CONTEXT} or {@code config.json}'s {@code currentContext})
     * 4. Windows default named pipe when {@code isWindows} is true
     * 5. {@code unix:///var/run/docker.sock}
     */
    public static ResolvedDockerConnection resolve(String configuredHost, String dockerHostEnv, boolean isWindows,
                                                   Path dockerConfigDir, String dockerContextEnv) {
        return resolve(configuredHost, dockerHostEnv, isWindows, dockerConfigDir, dockerContextEnv, true);
    }

    private static ResolvedDockerConnection resolve(String configuredHost, String dockerHostEnv, boolean isWindows,
                                                    Path dockerConfigDir, String dockerContextEnv, boolean resolveTls) {
        boolean atDefault = DEFAULT_UNIX_DOCKER_HOST.equals(configuredHost);
        if (atDefault && dockerHostEnv != null && !dockerHostEnv.isBlank()) {
            return new ResolvedDockerConnection(normalizeDockerHost(dockerHostEnv.trim()), Optional.empty(), false);
        }
        if (atDefault) {
            DockerContextEndpoint contextEndpoint =
                    resolveActiveDockerContextEndpoint(dockerConfigDir, dockerContextEnv, resolveTls);
            if (contextEndpoint != null) {
                String normalizedContextHost = normalizeDockerHost(contextEndpoint.host());
                if (resolveTls) {
                    LOG.infov("No DOCKER_HOST override set; using endpoint ''{0}'' from the active "
                            + "Docker context instead of the platform default.", normalizedContextHost);
                }
                return new ResolvedDockerConnection(normalizedContextHost, contextEndpoint.tlsCertPath(),
                        contextEndpoint.skipTlsVerify());
            }
        }
        if (atDefault && isWindows) {
            if (resolveTls) {
                LOG.infov("Docker host is at its unix-socket default on Windows, which has no "
                        + "/var/run/docker.sock equivalent; using named pipe ''{0}'' instead.",
                        WINDOWS_DEFAULT_DOCKER_HOST);
            }
            return new ResolvedDockerConnection(WINDOWS_DEFAULT_DOCKER_HOST, Optional.empty(), false);
        }
        return new ResolvedDockerConnection(normalizeDockerHost(configuredHost), Optional.empty(), false);
    }

    /**
     * Normalizes a Docker host value by prepending {@code tcp://} when no recognized URI scheme
     * ({@code tcp://}, {@code unix://}, {@code npipe://}, {@code ssh://}) is present.
     */
    public static String normalizeDockerHost(String dockerHost) {
        if (dockerHost == null || dockerHost.isBlank()) {
            return dockerHost;
        }
        String lower = dockerHost.toLowerCase(Locale.ROOT);
        if (lower.startsWith("tcp://") || lower.startsWith("unix://") || lower.startsWith("npipe://")
                || isSshHost(lower)) {
            return dockerHost;
        }
        String normalized = "tcp://" + dockerHost;
        LOG.infov("Docker host value ''{0}'' has no URI scheme; normalizing to ''{1}''", dockerHost, normalized);
        return normalized;
    }

    /**
     * Resolves the Docker config directory: {@code docker.docker-config-path} when configured, otherwise
     * {@code DOCKER_CONFIG}, otherwise {@code ~/.docker}.
     */
    public static Path resolveDockerConfigDir(Optional<String> configuredPath, String dockerConfigEnv) {
        if (configuredPath != null && configuredPath.isPresent() && !configuredPath.get().isBlank()) {
            return Paths.get(configuredPath.get());
        }
        if (dockerConfigEnv != null && !dockerConfigEnv.isBlank()) {
            return Paths.get(dockerConfigEnv);
        }
        return defaultDockerConfigDir();
    }

    /** Validates the resolved Docker host at startup without reading context TLS material. */
    public static void validateAtStartup(CoreDockerConfig docker) {
        validateAtStartup(docker, System::getenv);
    }

    /** Validates the resolved Docker host at startup using the supplied environment lookup. */
    public static void validateAtStartup(CoreDockerConfig docker, Function<String, String> environment) {
        validateAtStartup(docker, environment, EmulatorIdentities.current());
    }

    /** Validates the resolved Docker host at startup for the given {@link EmulatorIdentity}. */
    public static void validateAtStartup(CoreDockerConfig docker, Function<String, String> environment,
                                         EmulatorIdentity identity) {
        String dockerHost = resolve(docker, environment, false).host();
        requireSshOptIn(dockerHost, docker.allowSshHost(), identity);
    }

    /** Refuses an {@code ssh://} Docker host unless {@code <prefix>.docker.allow-ssh-host} is {@code true}. */
    public static void requireSshOptIn(String dockerHost, boolean allowSshHost) {
        requireSshOptIn(dockerHost, allowSshHost, EmulatorIdentities.current());
    }

    /** Refuses an {@code ssh://} Docker host unless {@code <prefix>.docker.allow-ssh-host} is {@code true}. */
    public static void requireSshOptIn(String dockerHost, boolean allowSshHost, EmulatorIdentity identity) {
        if (isSshHost(dockerHost) && !allowSshHost) {
            throw new IllegalStateException("Refusing to use SSH Docker host '" + dockerHost
                    + "': each Docker connection runs an ssh process. Set " + identity.configPrefix()
                    + ".docker.allow-ssh-host (" + identity.envPrefix()
                    + "DOCKER_ALLOW_SSH_HOST) to true to allow it.");
        }
    }

    /** Resolves connection settings, checks SSH opt-in, and builds a {@link DefaultDockerClientConfig}. */
    public static DefaultDockerClientConfig buildClientConfig(CoreDockerConfig docker) {
        return buildClientConfig(docker, System::getenv);
    }

    /** Resolves connection settings using {@code environment} and builds a {@link DefaultDockerClientConfig}. */
    public static DefaultDockerClientConfig buildClientConfig(CoreDockerConfig docker,
                                                            Function<String, String> environment) {
        return buildClientConfig(docker, environment, EmulatorIdentities.current());
    }

    /**
     * Resolves connection settings using {@code environment} and {@code identity}, checks SSH opt-in, and builds a
     * {@link DefaultDockerClientConfig}.
     */
    public static DefaultDockerClientConfig buildClientConfig(CoreDockerConfig docker,
                                                            Function<String, String> environment,
                                                            EmulatorIdentity identity) {
        return buildClientConfig(docker, environment, identity, DefaultDockerClientConfig::createDefaultConfigBuilder);
    }

    static DefaultDockerClientConfig buildClientConfig(CoreDockerConfig docker,
                                                     Function<String, String> environment,
                                                     EmulatorIdentity identity,
                                                     Supplier<DefaultDockerClientConfig.Builder> defaultBuilderSupplier) {
        ResolvedDockerConnection connection = resolve(docker, environment, true);
        String dockerHost = connection.host();
        requireSshOptIn(dockerHost, docker.allowSshHost(), identity);

        DefaultDockerClientConfig.Builder builder = createDockerConfigBuilder(defaultBuilderSupplier);
        builder.withDockerHost(dockerHost);
        // Context host and TLS material are already resolved above; prevent docker-java from loading another context.
        builder.withDockerContext(DEFAULT_CONTEXT_NAME);
        if (docker.dockerConfigPath() != null) {
            docker.dockerConfigPath().filter(path -> !path.isBlank()).ifPresent(path ->
                    LOG.infov("Using Docker config path: {0}", path));
        }
        Path dockerConfigDir = resolveDockerConfigDir(docker.dockerConfigPath(), environment.apply("DOCKER_CONFIG"));
        builder.withDockerConfig(dockerConfigDir.toString());
        connection.tlsCertPath().ifPresent(path -> {
            if (connection.skipTlsVerify()) {
                LOG.infov("Using TLS material from the active Docker context at: {0}, with server "
                        + "certificate verification skipped per the context''s SkipTLSVerify setting.", path);
                builder.withCustomSslConfig(new SkipVerifySslConfig(path.toString()));
            } else {
                LOG.infov("Using TLS material from the active Docker context at: {0}", path);
                builder.withDockerTlsVerify(true);
                builder.withDockerCertPath(path.toString());
            }
        });
        return builder.build();
    }

    static boolean isSshHost(String dockerHost) {
        return dockerHost != null && dockerHost.toLowerCase(Locale.ROOT).startsWith("ssh://");
    }

    private static DefaultDockerClientConfig.Builder createDockerConfigBuilder(
            Supplier<DefaultDockerClientConfig.Builder> defaultBuilderSupplier) {
        try {
            return defaultBuilderSupplier.get();
        } catch (IllegalArgumentException e) {
            // createDefaultConfigBuilder() calls URI.create() on DOCKER_HOST before withDockerHost() can override it.
            LOG.warnv("Could not initialize Docker config from environment "
                    + "(DOCKER_HOST env var may be missing a URI scheme): {0}. "
                    + "Using configured host.", e.getMessage());
            return new DefaultDockerClientConfig.Builder();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static Path defaultDockerConfigDir() {
        return Paths.get(System.getProperty("user.home", ""), ".docker");
    }

    private record DockerContextEndpoint(String host, Optional<Path> tlsCertPath, boolean skipTlsVerify) {
    }

    private static DockerContextEndpoint resolveActiveDockerContextEndpoint(
            Path dockerConfigDir, String dockerContextEnv, boolean resolveTls) {
        if (dockerConfigDir == null) {
            return null;
        }
        String currentContext = resolveActiveDockerContextName(dockerConfigDir, dockerContextEnv);
        if (currentContext == null || currentContext.isBlank() || DEFAULT_CONTEXT_NAME.equals(currentContext)) {
            return null;
        }
        String contextHash = sha256Hex(currentContext);
        JsonNode metaRoot = readContextMeta(dockerConfigDir, currentContext, contextHash);
        if (metaRoot == null) {
            return null;
        }
        String host = asText(metaRoot.path("Endpoints").path("docker").get("Host"));
        if (host == null || host.isBlank()) {
            return null;
        }
        if (!resolveTls) {
            return new DockerContextEndpoint(host, Optional.empty(), false);
        }
        boolean skipTlsVerify = asBoolean(metaRoot.path("Endpoints").path("docker").path("SkipTLSVerify"), false);
        return new DockerContextEndpoint(host,
                resolveActiveDockerContextTlsMaterial(dockerConfigDir, currentContext, contextHash), skipTlsVerify);
    }

    private static String resolveActiveDockerContextName(Path dockerConfigDir, String dockerContextEnv) {
        if (dockerContextEnv != null && !dockerContextEnv.isBlank()) {
            return dockerContextEnv;
        }
        return readCurrentContextName(dockerConfigDir.resolve("config.json"));
    }

    private static String readCurrentContextName(Path configJsonPath) {
        if (!Files.isRegularFile(configJsonPath)) {
            return null;
        }
        try {
            JsonNode root = DOCKER_CONTEXT_JSON_MAPPER.readTree(configJsonPath.toFile());
            if (root == null || root.isMissingNode()) {
                return null;
            }
            return asText(root.get("currentContext"));
        } catch (JacksonException e) {
            LOG.warnv("Could not read Docker config file ''{0}'' to resolve the active context: {1}",
                    configJsonPath, e.getMessage());
            return null;
        }
    }

    private static JsonNode readContextMeta(Path dockerConfigDir, String contextName, String contextHash) {
        Path metaFile = dockerConfigDir.resolve("contexts").resolve("meta").resolve(contextHash).resolve("meta.json");
        if (!Files.isRegularFile(metaFile)) {
            return null;
        }
        try {
            JsonNode root = DOCKER_CONTEXT_JSON_MAPPER.readTree(metaFile.toFile());
            return root == null || root.isMissingNode() ? null : root;
        } catch (JacksonException e) {
            LOG.warnv("Could not read Docker context metadata file ''{0}'' for context ''{1}'': {2}",
                    metaFile, contextName, e.getMessage());
            return null;
        }
    }

    private static Optional<Path> resolveActiveDockerContextTlsMaterial(Path dockerConfigDir, String contextName,
                                                                        String contextHash) {
        Path tlsDir = dockerConfigDir.resolve("contexts").resolve("tls")
                .resolve(contextHash).resolve(CONTEXT_TLS_ENDPOINT_DIR);
        if (!Files.isDirectory(tlsDir)) {
            return Optional.empty();
        }
        boolean hasCa = Files.isRegularFile(tlsDir.resolve("ca.pem"));
        boolean hasCert = Files.isRegularFile(tlsDir.resolve("cert.pem"));
        boolean hasKey = Files.isRegularFile(tlsDir.resolve("key.pem"));
        if (hasCa && hasCert && hasKey) {
            LOG.infov("Docker context ''{0}'' has TLS material at ''{1}''; using it for the "
                    + "Docker client connection.", contextName, tlsDir);
            return Optional.of(tlsDir);
        }
        if (hasCa || hasCert || hasKey) {
            throw new IllegalStateException(String.format(
                    "Docker context '%s' has an incomplete TLS material directory at '%s' "
                            + "(expected ca.pem, cert.pem and key.pem); refusing to silently fall back "
                            + "to an unauthenticated or unverified connection.", contextName, tlsDir));
        }
        return Optional.empty();
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest is unavailable", e);
        }
    }

    private static String asText(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.asString("");
    }

    private static boolean asBoolean(JsonNode node, boolean defaultValue) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return defaultValue;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isString()) {
            String text = node.stringValue().trim();
            if ("true".equals(text)) {
                return true;
            }
            return "false".equals(text) ? false : defaultValue;
        }
        if (node.isInt() || node.isLong()) {
            return node.longValue() != 0;
        }
        return defaultValue;
    }

    /**
     * Presents the context's client certificate for mutual TLS while trusting the daemon's server certificate
     * unconditionally when {@code SkipTLSVerify: true}.
     */
    private static final class SkipVerifySslConfig implements SSLConfig, Serializable {

        @Serial
        private static final long serialVersionUID = 1L;
        private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        private final String dockerCertPath;

        SkipVerifySslConfig(String dockerCertPath) {
            this.dockerCertPath = dockerCertPath;
        }

        @Override
        public SSLContext getSSLContext() {
            try {
                String keyPem = Files.readString(Path.of(dockerCertPath, "key.pem"));
                String certPem = Files.readString(Path.of(dockerCertPath, "cert.pem"));
                KeyManagerFactory keyManagerFactory =
                        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                keyManagerFactory.init(CertificateUtils.createKeyStore(keyPem, certPem), "docker".toCharArray());
                SSLContext sslContext = SSLContext.getInstance("TLSv1.2");
                sslContext.init(keyManagerFactory.getKeyManagers(), new TrustManager[] {TRUST_ALL}, null);
                return sslContext;
            } catch (IOException | RuntimeException | GeneralSecurityException e) {
                throw new DockerClientException(e.getMessage(), e);
            }
        }
    }
}
