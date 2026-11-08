package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.Base64

class PagingTest {
    private fun cursor(scope: String = "search:a", offset: Int = 0, limit: String = "2"): String {
        val paging = Paging.of(limit, null, scope)
        val first = paging.page((1..3).toList())
        var next = first.nextCursor!!
        repeat(offset) { next = Paging.of(limit, next, scope).page((1..3).toList()).nextCursor!! }
        return next
    }

    private fun code(block: () -> Unit) = assertThrows(ApiException::class.java, block).code

    @Test
    fun `기본 크기는 20이고 첫 페이지는 오프셋 0이다`() {
        val paging = Paging.of(null, null, "s")
        assertEquals(20, paging.limit)
        assertEquals(0L, paging.offset)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "101", "-1", "abc", "", "1.5"])
    fun `크기가 범위를 벗어나면 400이다`(limit: String) {
        assertEquals(ErrorCode.COMMON_INVALID_INPUT, code { Paging.of(limit, null, "s") })
    }

    @Test
    fun `다음 행이 있을 때만 커서를 돌려주고 limit개만 담는다`() {
        val paging = Paging.of("2", null, "s")
        val more = paging.page(listOf(1, 2, 3))
        assertEquals(listOf(1, 2), more.items)
        assertEquals(2L, Paging.of("2", more.nextCursor, "s").offset)
        assertNull(paging.page(listOf(1, 2)).nextCursor)
    }

    @Test
    fun `커서는 페이지마다 이어진다`() {
        val second = Paging.of("2", cursor(), "search:a")
        val third = Paging.of("2", second.page(listOf(1, 2, 3)).nextCursor, "search:a")
        assertEquals(4L, third.offset)
    }

    @Test
    fun `다른 범위의 커서는 COMMON_INVALID_CURSOR다`() {
        assertEquals(ErrorCode.COMMON_INVALID_CURSOR, code { Paging.of("2", cursor("search:a"), "search:b") })
    }

    @ParameterizedTest
    @ValueSource(strings = ["nope", "", "o:2", "!!!"])
    fun `커서 형식이 틀리면 COMMON_INVALID_CURSOR다`(value: String) {
        assertEquals(ErrorCode.COMMON_INVALID_CURSOR, code { Paging.of("2", value, "s") })
    }

    @Test
    fun `손으로 만든 커서는 거부한다`() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val genuine = String(Base64.getUrlDecoder().decode(cursor("s")))
        val check = genuine.substringAfterLast(":")
        for (made in listOf("o:0", "o:2", "o:999", "o:2:", "o:2:0000000000000000", "o:4:$check", "o:-2:$check")) {
            assertEquals(ErrorCode.COMMON_INVALID_CURSOR, code { Paging.of("2", encoder.encodeToString(made.toByteArray()), "s") }, made)
        }
    }

    @Test
    fun `같은 오프셋이어도 범위가 다르면 커서가 다르다`() {
        assertNotEquals(cursor("a"), cursor("b"))
    }
}
