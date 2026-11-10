package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID

class RequestsTest {
    private val canonical = "018f3a2b-7c1d-7e4f-8a9b-0123456789ab"

    private fun reason(block: () -> Unit) = assertThrows(ApiException::class.java, block).details.single().reason

    @Test
    fun `정상 UUID를 받아들인다`() {
        assertEquals(UUID.fromString(canonical), Requests.pathId(canonical))
        assertEquals(UUID.fromString(canonical), Requests.pathId(canonical.uppercase()))
        assertEquals(UUID.fromString(canonical), Requests.bodyId(canonical, "id"))
        assertEquals(canonical, Requests.idempotencyKey(canonical))
    }

    @ParameterizedTest
    @ValueSource(strings = ["1-1-1-1-1", "018f3a2b7c1d7e4f8a9b0123456789ab", "018f3a2b-7c1d-7e4f-8a9b-0123456789a", "018f3a2b-7c1d-7e4f-8a9b-0123456789abc", "g18f3a2b-7c1d-7e4f-8a9b-0123456789ab", " 018f3a2b-7c1d-7e4f-8a9b-0123456789a"])
    fun `비정규 UUID는 거부한다`(value: String) {
        assertEquals(ErrorCode.COMMON_NOT_FOUND, assertThrows(ApiException::class.java) { Requests.pathId(value) }.code)
        assertEquals("INVALID_FORMAT", reason { Requests.bodyId(value, "id") })
        assertEquals("INVALID_FORMAT", reason { Requests.idempotencyKey(value) })
    }

    @Test
    fun `멱등 키와 본문 ID가 없으면 400이다`() {
        assertEquals("REQUIRED", reason { Requests.idempotencyKey(null) })
        assertEquals("INVALID_FORMAT", reason { Requests.bodyId(null, "id") })
    }

    @Test
    fun `텍스트는 NFC로 바꾸고 trim한다`() {
        assertEquals("가나", Requests.text("  가나 ", "t", 10))
    }

    @Test
    fun `글자 수는 코드 포인트로 센다`() {
        assertEquals("😀😀", Requests.text("😀😀", "t", 2))
        assertEquals("TOO_LONG", reason { Requests.text("😀😀😀", "t", 2) })
    }

    @Test
    fun `없는 값과 빈 값은 거부한다`() {
        assertEquals("REQUIRED", reason { Requests.text(null, "t", 10) })
        assertEquals("BLANK", reason { Requests.text("   ", "t", 10) })
    }

    @Test
    fun `줄바꿈은 허용한 필드에서만 받는다`() {
        assertEquals("a\nb\r\nc", Requests.text("a\nb\r\nc", "t", 10, allowLineBreak = true))
        assertEquals("LINE_BREAK", reason { Requests.text("a\nb", "t", 10) })
    }

    @ParameterizedTest
    @ValueSource(strings = ["a\u0000b", "a\u0007b", "a\u001bb", "a\u007fb", "a\u0085b", "a\tb"])
    fun `줄바꿈 외 제어 문자는 줄바꿈 허용 필드에서도 거부한다`(value: String) {
        assertEquals("INVALID_CHARACTER", reason { Requests.text(value, "t", 10) })
        assertEquals("INVALID_CHARACTER", reason { Requests.text(value, "t", 10, allowLineBreak = true) })
    }

    @Test
    fun `짝이 없는 서로게이트는 거부한다`() {
        assertEquals("INVALID_CHARACTER", reason { Requests.text("a\uD83Db", "t", 10) })
        assertEquals("INVALID_CHARACTER", reason { Requests.text("a\uDE00b", "t", 10) })
        assertEquals("INVALID_CHARACTER", reason { Requests.text("a\uD83D", "t", 10) })
    }

    @Test
    fun `비회원은 member에서 AUTH_UNAUTHORIZED다`() {
        val id = UUID.randomUUID()
        val at = Instant.parse("2026-11-04T00:00:00Z")
        assertEquals(id, Requests.member(Actor(id, UUID.randomUUID(), ActorType.MEMBER, setOf("USER"), UUID.randomUUID(), at)))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, assertThrows(ApiException::class.java) { Requests.member(Actor(id, id, ActorType.GUEST, emptySet(), null, at)) }.code)
    }
}
