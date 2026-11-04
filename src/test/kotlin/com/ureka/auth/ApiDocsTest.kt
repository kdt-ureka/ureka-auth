package com.ureka.auth

import com.ureka.auth.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource

@TestPropertySource(properties = ["API_DOCS_ENABLED=true"])
class ApiDocsTest : IntegrationTest() {
    @Test
    fun `켜면 공개 API와 Bearer 인증을 보여주고 내부 API는 숨긴다`() {
        val (status, body) = page("/v3/api-docs")
        assertEquals(200, status)
        assertTrue(body.contains("/api/auth/v1/terms"))
        assertTrue(body.contains("bearerFormat"))
        assertFalse(body.contains("/internal/"))
    }

    @Test
    fun `켜면 Swagger 화면이 열린다`() {
        assertEquals(200, page("/swagger-ui/index.html").first)
    }
}

class ApiDocsDisabledTest : IntegrationTest() {
    @Test
    fun `기본값은 문서와 Swagger를 숨긴다`() {
        assertEquals(404, page("/v3/api-docs").first)
        assertEquals(404, page("/swagger-ui/index.html").first)
    }
}
