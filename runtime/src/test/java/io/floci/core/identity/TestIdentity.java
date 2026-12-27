package io.floci.core.identity;

import io.floci.core.storage.WalDialect;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** The identity core's own tests run as, listed in the test classpath's services file. */
public final class TestIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci-test";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci-test/init");
    }

    @Override
    public List<Path> compatInitHookRoots() {
        return List.of(Path.of("/etc/compat/init"));
    }

    @Override
    public Map<String, String> initHookEnvironment(Map<String, String> environment) {
        return Map.of("FLOCI_TEST_HOOK", "from-identity", "PATH", "/overridden");
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.AWS_CBOR;
    }
}
