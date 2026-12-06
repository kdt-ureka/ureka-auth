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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
    fun `허용한 칸이 아닌 추가 칸은 버린다`() {
        val line = formatter.format(event("x").apply {
            keyValuePairs = listOf(KeyValuePair("password", "leak-kv"), KeyValuePair("email", "leak@example.com"), KeyValuePair("status", 200))
        })
        val json = parse(line)
        assertFalse(json.has("password"))
        assertFalse(json.has("email"))
        assertEquals(200, json["status"].asInt())
        assertFalse(line.contains("leak"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "가입 실패 leak-user@example.com 중복",
            "Authorization: Bearer leak-abc.def-123",
            "upstream said Bearer leak-abc.def-123 was bad",
            "Cookie: sid=leak-1; refreshToken=leak-2",
            "받은 값 eyJleakheader.eyJleakpayload.leaksignature 검증 실패",
            "password=leak-pw1 로 시도",
            "{\"refreshToken\":\"leak-rt\",\"x\":1}",
            "비밀번호: leak-pw",
            "verificationCode=leak-123456",
            "인증 코드=leak-654321",
            "GET /x?access_token=leak-q&page=1",
            "apiKey = leak-key",
        ],
    )
    fun `문장에 섞인 이메일과 토큰과 비밀번호는 가린다`(message: String) {
        val line = formatter.format(event(message))
        assertFalse(line.contains("leak"), line)
        assertTrue(parse(line)["message"].asText().contains("[가림]"), line)
    }

    @Test
    fun `파라미터로 넘긴 값과 추가 칸과 MDC 값도 가린다`() {
        val event = event("실패: {}", mdc = mapOf("requestId" to "leak-a@example.com"), args = arrayOf("leak-b@example.com")).apply {
            keyValuePairs = listOf(KeyValuePair("path", "/x?token=leak-c"))
        }
        val line = formatter.format(event)
        assertFalse(line.contains("leak"), line)
        assertEquals("실패: [가림]", parse(line)["message"].asText())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "요청 처리",
            "토큰 계열 확인 실패",
            "인증 메일 발송 실패: MailSendException",
            "인증 메일 하루 발송량이 상한의 80%를 넘었습니다: 80/100통, 날짜=2026-11-30",
            "chat 탈퇴 정리 요청 실패: HTTP_503",
        ],
    )
    fun `지금 남기는 문장은 그대로 남는다`(message: String) {
        assertEquals(message, parse(formatter.format(event(message)))["message"].asText())
    }

    @ParameterizedTest
    @ValueSource(strings = ["가", "😀", "a", "\u0001", "\"", "\\", "\n", "a😀", "가\"😀\u0001\n"])
    fun `한 줄은 글자 수가 아니라 UTF-8 바이트로 16KiB를 넘지 않는다`(unit: String) {
        var deep: Throwable = IllegalStateException("0")
        repeat(40) { deep = RuntimeException("wrap", deep) }
        val long = unit.repeat(50_000)
        val event = event(long, Level.ERROR, deep, mdc = mapOf("requestId" to long, "actorId" to long)).apply {
            keyValuePairs = listOf(KeyValuePair("method", long), KeyValuePair("path", long), KeyValuePair("status", long), KeyValuePair("durationMs", long))
        }
        val line = formatter.format(event)
        val bytes = line.toByteArray(Charsets.UTF_8).size
        assertTrue(bytes <= 16 * 1024, "줄 길이 $bytes")
        assertEquals(1, line.trimEnd('\n').lines().size)
        val json = parse(line)
        val message = json["message"].asText()
        // 이모지 한가운데서 자르면 반쪽 글자가 남는다.
        assertFalse(message.any { it == '\uFFFD' || it == '?' }, "깨진 글자")
        assertTrue(message.endsWith("…"))
        assertTrue(long.startsWith(message.dropLast(1)))
        assertTrue(json["error"].asText().startsWith("java.lang.RuntimeException"))
    }

    @Test
    fun `자를 곳이 이모지 한가운데여도 글자가 깨지지 않는다`() {
        // 앞에 한 글자씩 더해 자르는 자리를 옮겨 본다.
        (0..4).forEach { shift ->
            val message = parse(formatter.format(event("a".repeat(shift) + "😀".repeat(5_000))))["message"].asText()
            val body = message.dropLast(1)
            assertTrue(message.toByteArray(Charsets.UTF_8).size <= 4_000, "shift=$shift")
            assertTrue(message.toByteArray(Charsets.UTF_8).size > 4_000 - 8, "shift=$shift 너무 많이 잘림")
            assertFalse(body.last().isHighSurrogate(), "shift=$shift")
            assertEquals(0, (body.length - shift) % 2, "shift=$shift")
        }
    }

    @Test
    fun `한글은 한 글자가 3바이트라서 글자 수로 세면 넘친다`() {
        val message = parse(formatter.format(event("가".repeat(50_000))))["message"].asText()
        assertEquals(4_000, message.toByteArray(Charsets.UTF_8).size + 1)
        assertEquals(1_332 + 1, message.length)
    }

    @Test
    fun `줄바꿈과 따옴표가 든 문장도 한 줄로 남는다`() {
        val line = formatter.format(event("a\nb \"c\" {}", args = arrayOf("d\r\ne")))
        assertEquals(1, line.trimEnd('\n').lines().size)
        assertEquals("a\nb \"c\" d\r\ne", parse(line)["message"].asText())
    }
}
