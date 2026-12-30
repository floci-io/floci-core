package io.floci.core.it;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.config.FlociCoreConfig;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.json.CoreJackson;
import io.floci.core.tls.CertificateMetadata;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

/**
 * What core resolved at startup, as plain text, so the native integration test can check that the identity lookup,
 * the legacy-key interceptor, the root config mapping and the JSON models core registers all work in a native image.
 */
@Path("/core-check")
public class CoreCheckResource {

    @Inject
    EmulatorIdentity identity;

    @Inject
    FlociCoreConfig config;

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    public String check() throws IOException {
        return "prefix=" + identity.configPrefix()
                + "\nport=" + config.port()
                + "\nmemory-load-on-start=" + new ConfigStorageSettings(config).memoryLoadOnStart()
                + "\nnetwork=" + config.docker().network().orElse("")
                + "\njackson=" + CoreJackson.maxStringLength()
                + "\ncertificate=" + certificateRoundTrip()
                + "\nwal=" + WalCheck.mixedBatchRoundTrip()
                + "\n";
    }

    /** A metadata file an older emulator wrote ({@code version}), read and written back as emulators do before CDI. */
    private static String certificateRoundTrip() {
        JsonMapper mapper = CoreJackson.jsonMapperBuilder().build();
        CertificateMetadata metadata = mapper.readValue("{\"hostnames\":[\"localhost\"],\"version\":\"0.9.0\"}",
                CertificateMetadata.class);
        CertificateMetadata again = mapper.readValue(mapper.writeValueAsString(metadata), CertificateMetadata.class);
        return again.getHostnames() + "/" + again.getFlociVersion();
    }
}
