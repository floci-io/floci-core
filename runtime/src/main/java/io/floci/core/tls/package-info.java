/**
 * The emulators' TLS pieces that are shared so far: the metadata file kept beside a generated certificate
 * ({@link io.floci.core.tls.CertificateMetadata}), which says which host names it covers so the certificate is only
 * generated again when they change; and which hosts the served certificate names
 * ({@link io.floci.core.tls.ServedCertificate}), provided by the emulator.
 */
package io.floci.core.tls;
