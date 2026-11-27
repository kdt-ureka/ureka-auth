package com.ureka.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggingEvent
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.event.KeyValuePair
import org.springframework.mock.env.MockEnvironment
import java.time.Instant

class JsonLogFormatterTest {
    private val formatter = JsonLogFormatter(MockEnvironment().withProperty("spring.application.name", "ureka-auth"))
    private val logger = LoggerContext().getLogger("com.ureka.Sample")

    private fun event(
        message: String,
        level: Level = Level.INFO,
        error: Throwable? = null,
        mdc: Map<String, String> = emptyMap(),
        args: Array<Any> = emptyArray(),
    ) = LoggingEvent("fqcn", logger, level, message, error, args).apply {
        timeStamp = Instant.parse("2026-11-27T05:12:03.412Z").toEpochMilli()
        setMDCPropertyMap(mdc)
    }

    private fun parse(line: String): JsonNode = JsonMapper.builder().build().readTree(line)

    @Test
    fun `한 건은 JSON 한 줄이고 기준 문서의 칸을 가진다`() {
        val event = event("요청 처리", mdc = mapOf("requestId" to "req_001", "actorId" to "c7b1e290-0000-7000-8000-000000000002")).apply {
            keyValuePairs = listOf(
                KeyValuePair("method", "POST"), KeyValuePair("path", "/api/auth/v1/login"),
                KeyValuePair("status", 401), KeyValuePair("durationMs", 38L),
            )
        }
        val line = formatter.format(event)
        assertTrue(line.endsWith("\n"))
        assertEquals(1, line.trimEnd('\n').lines().size)
        val json = parse(line)
        assertEquals("2026-11-27T05:12:03.412Z", json["timestamp"].asText())
        assertEquals("INFO", json["level"].asText())
        assertEquals("ureka-auth", json["service"].asText())
        assertEquals("req_001", json["requestId"].asText())
        assertEquals("c7b1e290-0000-7000-8000-000000000002", json["actorId"].asText())
        assertEquals("요청 처리", json["message"].asText())
        assertEquals("com.ureka.Sample", json["logger"].asText())
        assertEquals("POST", json["method"].asText())
        assertEquals("/api/auth/v1/login", json["path"].asText())
        assertTrue(json["status"].isInt)
        assertEquals(401, json["status"].asInt())
        assertTrue(json["durationMs"].isNumber)
    }

    @Test
    fun `요청 밖 로그에는 requestId 칸이 없다`() {
        val json = parse(formatter.format(event("시작")))
        assertFalse(json.has("requestId"))
        assertFalse(json.has("error"))
    }

    @Test
    fun `정해 둔 MDC 칸만 꺼낸다`() {
        val json = parse(formatter.format(event("x", mdc = mapOf("requestId" to "req_1", "password" to "leak-mdc"))))
        assertEquals("req_1", json["requestId"].asText())
        assertFalse(json.has("password"))
    }

    @Test
    fun `추가 칸이 기본 칸을 덮어쓰지 못한다`() {
        val json = parse(formatter.format(event("진짜").apply { keyValuePairs = listOf(KeyValuePair("message", "가짜"), KeyValuePair("level", "X")) }))
        assertEquals("진짜", json["message"].asText())
        assertEquals("INFO", json["level"].asText())
    }

    @Test
    fun `예외는 종류와 위치만 남기고 문구는 남기지 않는다`() {
        val cause = IllegalStateException("Key (email)=(leak-cause@example.com) already exists")
        val line = formatter.format(event("저장소 장애", Level.ERROR, RuntimeException("leak-outer@example.com", cause)))
        assertEquals(1, line.trimEnd('\n').lines().size)
        assertFalse(line.contains("leak-"))
        val error = parse(line)["error"].asText()
        assertTrue(error.startsWith("java.lang.RuntimeException\n\tat "))
        assertTrue(error.contains("\nCaused by: java.lang.IllegalStateException\n\tat "))
        assertTrue(error.contains("JsonLogFormatterTest"))
    }

    @Test
    fun `긴 예외와 긴 문장은 한 줄이 16KB를 넘지 않게 자른다`() {
        var deep: Throwable = IllegalStateException("0")
        repeat(40) { deep = RuntimeException("wrap", deep) }
        val line = formatter.format(event("가".repeat(50_000), Level.ERROR, deep))
        assertTrue(parse(line)["error"].asText().length <= 8_000)
        assertTrue(line.toByteArray().size < 16 * 1024, "줄 길이 ${line.toByteArray().size}")
    }

    @Test
    fun `줄바꿈과 따옴표가 든 문장도 한 줄로 남는다`() {
        val line = formatter.format(event("a\nb \"c\" {}", args = arrayOf("d\r\ne")))
        assertEquals(1, line.trimEnd('\n').lines().size)
        assertEquals("a\nb \"c\" d\r\ne", parse(line)["message"].asText())
    }
}
