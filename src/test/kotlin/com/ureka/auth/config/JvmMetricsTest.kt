package com.ureka.auth.config

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.ureka.common.ErrorWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0"],
)
@ActiveProfiles("test", "observability")
@AutoConfigureObservability(tracing = false)
class JvmMetricsTest {
    @LocalServerPort private var port: Int = 0
    @LocalManagementPort private var managementPort: Int = 0
    private val client = HttpClient.newHttpClient()

    private fun request(targetPort: Int, path: String, token: String? = null, bearer: String? = null, method: String = "GET"): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$targetPort$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        token?.let { builder.header("X-Internal-Token", it) }
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `management scrape requires the internal token instead of a user bearer`() {
        assertTrue(port != managementPort)
        for (token in listOf(null, "wrong")) {
            val response = request(managementPort, "/actuator/prometheus", token, "invalid")
            assertEquals(401, response.statusCode())
            assertTrue(!response.body().contains("jvm_memory_used_bytes"))
        }
        val response = request(managementPort, "/actuator/prometheus", "test-internal-token", "invalid")
        assertEquals(200, response.statusCode(), "관리 포트 응답: " + response.body().take(200))
        for (area in listOf("heap", "nonheap")) {
            assertTrue(response.body().lineSequence().any { it.startsWith("jvm_memory_used_bytes{") && it.contains("area=" + '"' + area + '"') })
        }
        assertTrue(response.body().contains("application=" + '"' + "ureka-auth" + '"'))
    }

    @Test
    fun `scrape cannot be read on the business port and existing probes and auth remain protected`() {
        assertTrue(request(port, "/actuator/prometheus", "test-internal-token").statusCode() != 200)
        assertTrue(request(managementPort, "/actuator/prometheus", "test-internal-token", method = "POST").statusCode() in 400..499)
        assertEquals(200, request(port, "/healthz").statusCode())
        assertEquals(200, request(port, "/readyz").statusCode())
        assertEquals(401, request(port, "/api/auth/v1/users/me").statusCode())
    }

    @Test
    fun `an unset collector token never enables anonymous scraping`() {
        val response = MockHttpServletResponse()
        JvmMetricsTokenFilter("", ErrorWriter(jacksonObjectMapper())).doFilter(
            MockHttpServletRequest("GET", "/actuator/prometheus").apply { addHeader("X-Internal-Token", "anything") },
            response,
            MockFilterChain(),
        )
        assertEquals(401, response.status)
    }
}
