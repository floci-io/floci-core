package io.floci.core.tls;

import io.floci.core.json.CoreJackson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CertificateMetadataTest {

    private static final JsonMapper MAPPER = CoreJackson.jsonMapper();

    @Test
    void readsTheFilesFlociAwsAndFlociOciWrote() {
        CertificateMetadata metadata = MAPPER.readValue("""
                {"hostnames":["localhost","127.0.0.1"],"learnedHostnames":["api.example.test"],
                 "generatedAt":"2026-12-01T00:00:00Z","flociVersion":"2.6.0"}""", CertificateMetadata.class);

        assertEquals(List.of("localhost", "127.0.0.1"), metadata.getHostnames());
        assertEquals(List.of("api.example.test"), metadata.getLearnedHostnames());
        assertEquals("2026-12-01T00:00:00Z", metadata.getGeneratedAt());
        assertEquals("2.6.0", metadata.getFlociVersion());
    }

    /** floci-az and floci-gcp named the version {@code version}: the same certificate, so nothing is regenerated. */
    @Test
    void readsTheFilesFlociAzAndFlociGcpWrote() {
        CertificateMetadata metadata = MAPPER.readValue("""
                {"hostnames":["localhost","*.googleapis.com"],"version":"0.14.0"}""", CertificateMetadata.class);

        assertEquals(List.of("localhost", "*.googleapis.com"), metadata.getHostnames());
        assertEquals("0.14.0", metadata.getFlociVersion());
        assertEquals(List.of(), metadata.getLearnedHostnames());
    }

    @Test
    void writesOneShapeForEveryEmulator() {
        String json = MAPPER.writeValueAsString(new CertificateMetadata(List.of("localhost"), "2026-12-07T00:00:00Z",
                "0.3.0"));

        assertTrue(json.contains("\"flociVersion\":\"0.3.0\""), json);
        assertTrue(json.contains("\"generatedAt\""), json);
        assertFalse(json.contains("\"version\""), json);
        assertEquals(MAPPER.readValue(json, CertificateMetadata.class),
                new CertificateMetadata(List.of("localhost"), "2026-12-07T00:00:00Z", "0.3.0"));
    }

    @Test
    void anUnknownFieldIsIgnored() {
        CertificateMetadata metadata = MAPPER.readValue("""
                {"hostnames":["localhost"],"flociVersion":"1","futureField":true}""", CertificateMetadata.class);

        assertEquals(List.of("localhost"), metadata.getHostnames());
    }
}
