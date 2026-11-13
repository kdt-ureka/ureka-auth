package com.ureka.auth.config

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability(tracing = false)
class JvmMetricsDisabledTest {
    @LocalServerPort private var port: Int = 0

    @Test
    fun `default profile does not expose prometheus on the business port`() {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/prometheus"))
                .header("X-Internal-Token", "test-internal-token").GET().build(),
            HttpResponse.BodyHandlers.discarding(),
        )
        assertTrue(response.statusCode() != 200)
    }
}
