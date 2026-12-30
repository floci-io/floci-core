package io.floci.core.it;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Run against the packaged application (the native image with -Pnative). */
@QuarkusIntegrationTest
class CoreCheckIT {

    @TestHTTPResource("/core-check")
    URI check;

    @Test
    void coreResolvesTheSameAsOnTheJvm() throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(check).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals("prefix=floci-it\nport=4500\nmemory-load-on-start=false\nnetwork=legacy-net\njackson=12345678\n"
                    + "certificate=[localhost]/0.9.0\nwal={new=2}\n", response.body());
        }
    }
}
