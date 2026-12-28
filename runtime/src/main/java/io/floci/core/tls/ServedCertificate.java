package io.floci.core.tls;

/**
 * The certificate the emulator serves HTTPS under. An emulator that can tell which hosts its certificate names provides
 * it as a bean; the extension's default names none.
 */
public interface ServedCertificate {

    /**
     * Whether a client that verifies the host name accepts the certificate for {@code host}. False with TLS off, and
     * when the certificate cannot be read.
     */
    boolean serves(String host);
}
