package com.ureka.auth.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.core.env.Environment
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability(tracing = false)
class JvmMetricsDisabledTest {
    @LocalServerPort private var port: Int = 0
    @LocalManagementPort private var managementPort: Int = 0
    @Autowired private lateinit var environment: Environment

    companion object {
        // observability 프로필만 읽는 환경 값이다. management.server.port 자체를 설정하면 시험이 포트를 열어 버린다.
        private val unusedManagementPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

        @JvmStatic
        @DynamicPropertySource
        fun managementCandidate(registry: DynamicPropertyRegistry) {
            registry.add("MANAGEMENT_SERVER_PORT") { unusedManagementPort }
        }
    }

    @Test
    fun `disabled profile opens no separate management listener`() {
        assertNull(environment.getProperty("management.server.port"))
        assertEquals(port, managementPort)
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$unusedManagementPort/actuator/health"))
            .timeout(Duration.ofSeconds(3)).GET().build()
        assertThrows(ConnectException::class.java) { client.send(request, HttpResponse.BodyHandlers.ofString()) }
    }

    @Test
    fun `default profile does not expose metrics on the business port`() {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/prometheus"))
                .header("X-Internal-Token", "test-metrics-token").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(401, response.statusCode())
        assertFalse(response.body().contains("jvm_memory_used_bytes"))
        assertFalse(response.body().lineSequence().any { it.startsWith("# HELP") || it.startsWith("# TYPE") })
    }
}

