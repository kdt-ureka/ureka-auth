package com.ureka.common

import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import com.fasterxml.jackson.databind.json.JsonMapper

class InternalTokenFilterTest {
    private val mapper = JsonMapper.builder().build()

    private fun run(configured: String?, path: String, header: String?): Pair<MockHttpServletResponse, Boolean> {
        val request = MockHttpServletRequest("GET", path)
        header?.let { request.addHeader(INTERNAL_TOKEN_HEADER, it) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        InternalTokenFilter(configured, ErrorWriter(mapper)).doFilter(request, response, chain)
        return response to (chain.request != null)
    }

    private fun assertRejected(result: Pair<MockHttpServletResponse, Boolean>) {
        val (response, passed) = result
        assertFalse(passed)
        assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status)
        assertEquals("AUTH_UNAUTHORIZED", mapper.readTree(response.contentAsString).path("error").path("code").asText())
    }

    @Test
    fun `내부 경로는 토큰이 맞으면 통과한다`() {
        assertTrue(run("secret", "/internal/v1/contents", "secret").second)
    }

    @ParameterizedTest
    @ValueSource(strings = ["wrong", "secret2", "secre", ""])
    fun `토큰이 틀리면 401이다`(header: String) = assertRejected(run("secret", "/internal/v1/contents", header))

    @Test
    fun `헤더가 없으면 401이다`() = assertRejected(run("secret", "/internal/v1/contents", null))

    @Test
    fun `설정이 비어 있으면 어떤 값을 보내도 거부한다`() {
        assertRejected(run(null, "/internal/v1/contents", "anything"))
        assertRejected(run("", "/internal/v1/contents", ""))
        assertRejected(run("   ", "/internal/v1/contents", "   "))
    }

    @Test
    fun `내부 경로 바로 아래도 보호한다`() = assertRejected(run("secret", "/internal", null))

    @ParameterizedTest
    @ValueSource(strings = ["/%69nternal/v1/contents", "/inter%6Eal/v1/actors/1", "/%69nternal"])
    fun `퍼센트 인코딩한 내부 경로도 토큰을 요구한다`(path: String) = assertRejected(run("secret", path, null))

    @Test
    fun `일반 경로는 토큰 없이 통과한다`() {
        assertTrue(run("secret", "/api/v1/contents", null).second)
        assertTrue(run(null, "/internals/v1", null).second)
    }

    @Test
    fun `설정 값은 toString에 나오지 않는다`() {
        assertFalse(SecurityProperties("pem", internalToken = "top-secret").toString().contains("top-secret"))
    }
}
