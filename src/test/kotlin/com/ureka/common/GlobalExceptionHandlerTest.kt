package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import com.fasterxml.jackson.databind.json.JsonMapper

@RestController
private class FailingController {
    @GetMapping("/query") fun query(@RequestParam count: Int) = count
    @GetMapping("/path/{id}") fun path(@PathVariable id: Int) = id
    @GetMapping("/api") fun api(): String = throw ApiException(ErrorCode.CHAT_REQUEST_IN_PROGRESS)
    @GetMapping("/db") fun db(): String = throw DataAccessResourceFailureException("db down")
    @GetMapping("/redis") fun redis(): String = throw RedisConnectionFailureException("redis down")
    @GetMapping("/tx") fun tx(): String = throw CannotCreateTransactionException("no connection")
}

class GlobalExceptionHandlerTest {
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(FailingController())
        .setControllerAdvice(GlobalExceptionHandler()).build()
    private val mapper = JsonMapper.builder().build()

    private fun fetch(path: String, accept: String): MockHttpServletResponse =
        mvc.perform(get(path).header("Accept", accept)).andReturn().response

    private fun assertError(response: MockHttpServletResponse, status: Int, code: String) {
        assertEquals(status, response.status)
        assertTrue(response.contentType.orEmpty().startsWith("application/json"), response.contentType)
        assertEquals(code, mapper.readTree(response.contentAsString).path("error").path("code").asText())
    }

    @ParameterizedTest
    @CsvSource(
        "/query, 400, COMMON_INVALID_INPUT",
        "/query?count=x, 400, COMMON_INVALID_INPUT",
        "/path/x, 404, COMMON_NOT_FOUND",
        "/api, 409, CHAT_REQUEST_IN_PROGRESS",
        "/db, 503, COMMON_SERVICE_UNAVAILABLE",
        "/redis, 503, COMMON_SERVICE_UNAVAILABLE",
        "/tx, 503, COMMON_SERVICE_UNAVAILABLE",
    )
    fun `스트림을 요청한 클라이언트에게도 JSON 오류를 돌려준다`(path: String, status: Int, code: String) {
        assertError(fetch(path, "application/json"), status, code)
        assertError(fetch(path, "text/event-stream"), status, code)
    }

    @Test
    fun `필수 쿼리가 없거나 형식이 틀리면 필드를 알려준다`() {
        val missing = mapper.readTree(fetch("/query", "application/json").contentAsString).path("error").path("details").get(0)
        assertEquals("count", missing.path("field").asText())
        assertEquals("REQUIRED", missing.path("reason").asText())
        val wrong = mapper.readTree(fetch("/query?count=x", "application/json").contentAsString).path("error").path("details").get(0)
        assertEquals("count", wrong.path("field").asText())
        assertEquals("INVALID_FORMAT", wrong.path("reason").asText())
    }
}
