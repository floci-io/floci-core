package io.floci.core.tls;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

/** The {@link ServedCertificate} of an emulator that provides none: no host is known to be named. */
@DefaultBean
@ApplicationScoped
public class UnknownServedCertificate implements ServedCertificate {

    @Override
    public boolean serves(String host) {
        return false;
    }
}
