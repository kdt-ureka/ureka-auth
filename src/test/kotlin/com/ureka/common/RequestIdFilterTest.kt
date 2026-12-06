package com.ureka.common

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class RequestIdFilterTest {
    private class Result(val inChain: String?, val body: Meta, val header: String?)

    private val security = SecurityProperties(jwtPublicKey = "unused", internalToken = "test-internal-token")

    /** [token]을 주면 내부 호출(`/internal` 경로 + 내부 토큰)로 보낸다. */
    private fun run(
        incoming: String?,
        path: String = "/api/auth/v1/terms",
        token: String? = null,
        properties: SecurityProperties? = security,
    ): Result {
        val request = MockHttpServletRequest("GET", path)
        incoming?.let { request.addHeader("X-Request-Id", it) }
        token?.let { request.addHeader("X-Internal-Token", it) }
        val response = MockHttpServletResponse()
        var seen: String? = null
        var meta = Meta(null)
        val chain = FilterChain { _, _ ->
            seen = currentRequestId()
            meta = ApiResponse("ok").meta
        }
        RequestIdFilter(security = properties).doFilter(request, response, chain)
        return Result(seen, meta, response.getHeader("X-Request-Id"))
    }

    private fun internal(incoming: String?) = run(incoming, INTERNAL_PATH, "test-internal-token")

    @ParameterizedTest
    @ValueSource(strings = ["req_001", "abc-DEF.1_2", "req_8a1f0c3e-7f5a-4f0b-9b1e-2a6d0c1f3e77", "a"])
    fun `바깥 요청이 보낸 요청 ID는 쓰지 않고 새로 만든다`(value: String) {
        val result = run(value)
        assertNotEquals(value, result.header)
        assertTrue(result.header!!.startsWith("req_"), result.header)
        assertEquals(result.header, result.inChain)
        assertEquals(result.header, result.body.requestId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["req_001", "abc-DEF.1_2", "req_8a1f0c3e-7f5a-4f0b-9b1e-2a6d0c1f3e77", "a"])
    fun `검증된 내부 호출의 요청 ID는 그대로 쓴다`(value: String) {
        val result = internal(value)
        assertEquals(value, result.inChain)
        assertEquals(value, result.body.requestId)
        assertEquals(value, result.header)
    }

    @Test
    fun `내부 호출도 128자까지 받고 129자는 새로 만든다`() {
        val longest = "a".repeat(128)
        assertEquals(longest, internal(longest).header)
        assertNotEquals("a".repeat(129), internal("a".repeat(129)).header)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "a b", "a\r\nX-Evil: 1", "a\nb", "<script>", "요청", "a;b", "a/b"])
    fun `내부 호출이어도 안전하지 않은 값은 버리고 새로 만든다`(value: String) {
        val result = internal(value)
        assertNotEquals(value, result.header)
        assertTrue(result.header!!.startsWith("req_"), result.header)
        assertEquals(result.header, result.inChain)
    }

    @Test
    fun `내부 호출로 확인되지 않으면 요청 ID를 이어 쓰지 않는다`() {
        // 토큰이 틀림, 토큰이 없음, 빈 토큰
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, "wrong-token").header)
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, null).header)
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, "").header)
        // 토큰은 맞지만 공개 경로임
        assertNotEquals("req_001", run("req_001", "/api/auth/v1/terms", "test-internal-token").header)
        assertNotEquals("req_001", run("req_001", "/internalx/v1/a", "test-internal-token").header)
        // 서비스에 내부 토큰이 설정되지 않음. 빈 토큰끼리 맞아떨어지면 안 된다.
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, "", SecurityProperties("unused", internalToken = "")).header)
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, "test-internal-token", SecurityProperties("unused", internalToken = null)).header)
        assertNotEquals("req_001", run("req_001", INTERNAL_PATH, "test-internal-token", null).header)
    }

    @Test
    fun `인코딩한 내부 경로도 내부 호출로 본다`() {
        assertEquals("req_001", run("req_001", "/%69nternal/v1/subject-cleanups/1", "test-internal-token").header)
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
        MDC.put(ACTOR_ID_KEY, "someone")
        internal("req_001")
        assertNull(currentRequestId())
        assertNull(MDC.get(ACTOR_ID_KEY))
    }

    @Test
    fun `예외가 밖으로 나가는 요청은 500으로 남기고 예외는 그대로 올린다`() {
        val logger = LoggerFactory.getLogger(RequestIdFilter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            assertThrows(IllegalStateException::class.java) {
                RequestIdFilter().doFilter(MockHttpServletRequest("GET", "/api/auth/v1/terms"), MockHttpServletResponse(), FilterChain { _, _ -> error("boom") })
            }
        } finally {
            logger.detachAppender(appender)
        }
        val pairs = appender.list.single().keyValuePairs.associate { it.key to it.value }
        assertEquals(500, pairs["status"])
        assertEquals("GET", pairs["method"])
        // 컨트롤러까지 가지 않아 경로 틀이 없다. 실제 경로를 대신 넣지 않는다.
        assertFalse(pairs.containsKey("path"))
        assertNull(currentRequestId())
    }

    private companion object {
        const val INTERNAL_PATH = "/internal/v1/subject-cleanups/0190a1b2-0000-7000-8000-000000000001"
    }
}
