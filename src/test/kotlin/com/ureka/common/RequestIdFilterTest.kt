package com.ureka.common

import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class RequestIdFilterTest {
    private class Result(val inChain: String?, val body: Meta, val header: String?)

    private fun run(incoming: String?): Result {
        val request = MockHttpServletRequest("GET", "/api/auth/v1/terms")
        incoming?.let { request.addHeader("X-Request-Id", it) }
        val response = MockHttpServletResponse()
        var seen: String? = null
        var meta = Meta(null)
        val chain = FilterChain { _, _ ->
            seen = currentRequestId()
            meta = ApiResponse("ok").meta
        }
        RequestIdFilter().doFilter(request, response, chain)
        return Result(seen, meta, response.getHeader("X-Request-Id"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["req_001", "abc-DEF.1_2", "req_8a1f0c3e-7f5a-4f0b-9b1e-2a6d0c1f3e77", "a"])
    fun `안전한 요청 ID는 그대로 쓴다`(value: String) {
        val result = run(value)
        assertEquals(value, result.inChain)
        assertEquals(value, result.body.requestId)
        assertEquals(value, result.header)
    }

    @Test
    fun `128자까지 받고 129자는 새로 만든다`() {
        val longest = "a".repeat(128)
        assertEquals(longest, run(longest).header)
        assertNotEquals("a".repeat(129), run("a".repeat(129)).header)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "a b", "a\r\nX-Evil: 1", "a\nb", "<script>", "요청", "a;b", "a/b"])
    fun `안전하지 않은 값은 버리고 새로 만든다`(value: String) {
        val result = run(value)
        assertNotEquals(value, result.header)
        assertTrue(result.header!!.startsWith("req_"), result.header)
        assertEquals(result.header, result.inChain)
    }

    @Test
    fun `헤더가 없으면 만들어서 응답 헤더, meta, 공개 값이 모두 같다`() {
        val result = run(null)
        assertTrue(result.header!!.startsWith("req_"), result.header)
        assertEquals(result.header, result.inChain)
        assertEquals(result.header, result.body.requestId)
    }

    @Test
    fun `요청이 끝나면 값을 지운다`() {
        run("req_001")
        assertNull(currentRequestId())
    }
}
