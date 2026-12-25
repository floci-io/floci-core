package io.floci.core.config;

import io.smallrye.config.WithDefault;

import java.util.Optional;

/** {@code tls.*}: HTTPS on the emulator's port. */
public interface CoreTlsConfig {

    /** {@code tls.enabled}. */
    @WithDefault("false")
    boolean enabled();

    /** {@code tls.cert-path}: a PEM certificate to serve instead of a generated one. */
    Optional<String> certPath();

    /** {@code tls.key-path}: the PEM key of {@link #certPath()}. */
    Optional<String> keyPath();

    /** {@code tls.self-signed}: whether a certificate is generated when none is given. */
    @WithDefault("true")
    boolean selfSigned();

    /** {@code tls.https-port}: the HTTPS port. Accepts floci-aws's {@code tls.aws-https-port}. */
    @WithDefault("443")
    int httpsPort();
}
