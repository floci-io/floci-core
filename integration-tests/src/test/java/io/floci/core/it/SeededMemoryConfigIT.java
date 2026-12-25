package io.floci.core.it;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The packaged application's runtime opt-in reaches the storage adapter, including in a native image. */
@QuarkusIntegrationTest
@TestProfile(SeededMemoryConfigTest.Enabled.class)
class SeededMemoryConfigIT {

    @TestHTTPResource("/core-check")
    URI check;

    @Test
    void memorySeedingCanBeEnabledInThePackagedApplication() throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(check).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\nmemory-load-on-start=true\n"), response::body);
        }
    }
}
