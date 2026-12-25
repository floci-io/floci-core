package io.floci.core.it;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;

import java.nio.file.Path;

/** The identity of the test application: what each emulator declares once. */
public final class ItIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci-it";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci-it/init");
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.PUT_DELETE;
    }
}
