package com.ureka.auth.config

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.ureka.common.ErrorWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    properties = ["management.server.port=0", "METRICS_SCRAPE_TOKEN=test-metrics-token"],
)
@ActiveProfiles("test", "observability")
@AutoConfigureObservability(tracing = false)
class JvmMetricsTest {
    @LocalServerPort private var port: Int = 0
    @LocalManagementPort private var managementPort: Int = 0
    private val client = HttpClient.newHttpClient()
    private val mapper = jacksonObjectMapper()

    private fun request(targetPort: Int, path: String, token: String? = null, bearer: String? = null, method: String = "GET"): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$targetPort$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        token?.let { builder.header("X-Internal-Token", it) }
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertNoMetrics(body: String) {
        assertFalse(body.contains("jvm_memory_used_bytes"))
        assertFalse(body.lineSequence().any { it.startsWith("# HELP") || it.startsWith("# TYPE") })
    }

    @Test
    fun `management scrape requires its own token and rejects business credentials`() {
        assertTrue(port != managementPort)
        for (token in listOf(null, "wrong", "test-internal-token")) {
            val response = request(managementPort, "/actuator/prometheus", token, "invalid")
            assertEquals(401, response.statusCode())
            assertNoMetrics(response.body())
        }
        val response = request(managementPort, "/actuator/prometheus", "test-metrics-token", "invalid")
        assertEquals(200, response.statusCode())
        for (area in listOf("heap", "nonheap")) {
            assertTrue(response.body().lineSequence().any { it.startsWith("jvm_memory_used_bytes{") && it.contains("area=" + '"' + area + '"') })
        }
        assertTrue(response.body().contains("application=" + '"' + "ureka-auth" + '"'))
    }

    @Test
    fun `collector credentials cannot authorize business internal APIs`() {
        // 실제 HTTP 보안 체인을 통과시킨다. 잘못된 자격이 DB·정리 동작에 도달하면 안 된다.
        val response = request(port, "/internal/v1/subject-cleanups/00000000-0000-7000-8000-000000000001", "test-metrics-token")
        assertEquals(401, response.statusCode())
        assertEquals("AUTH_UNAUTHORIZED", mapper.readTree(response.body()).path("error").path("code").asText())
        assertNoMetrics(response.body())
    }

    @Test
    fun `business port rejects scraping with an exact status and no metric body`() {
        val response = request(port, "/actuator/prometheus", "test-metrics-token")
        assertEquals(401, response.statusCode())
        assertNoMetrics(response.body())
        assertEquals(401, request(managementPort, "/actuator/prometheus", "test-metrics-token", method = "POST").statusCode())
        assertEquals(200, request(port, "/healthz").statusCode())
        assertEquals(200, request(port, "/readyz").statusCode())
        assertEquals(401, request(port, "/api/auth/v1/users/me").statusCode())
    }

    @Test
    fun `management health is public but exposes no component details`() {
        val response = request(managementPort, "/actuator/health")
        assertEquals(200, response.statusCode())
        val body = mapper.readTree(response.body())
        assertEquals("UP", body.path("status").asText())
        assertTrue(body.fieldNames().asSequence().all { it in setOf("status", "groups") })
        assertFalse(body.has("components"))
        assertFalse(body.has("details"))
        assertNoMetrics(response.body())
    }

    @Test
    fun `blank collector tokens never enable scraping`() {
        for (token in listOf("", " ", "\t")) {
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()
            JvmMetricsTokenFilter(token, ErrorWriter(mapper)).doFilter(
                MockHttpServletRequest("GET", "/actuator/prometheus").apply { addHeader("X-Internal-Token", "anything") },
                response,
                chain,
            )
            assertEquals(401, response.status)
            assertEquals(null, chain.request)
        }
    }
}

