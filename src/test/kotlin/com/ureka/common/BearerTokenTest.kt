package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class BearerTokenTest {
    @Test
    fun `헤더가 없으면 토큰도 없다`() = assertNull(bearerToken(null))

    @ParameterizedTest
    @ValueSource(strings = ["Bearer abc", "bearer abc", "BEARER abc", "bEaReR  abc"])
    fun `스킴은 대소문자를 가리지 않는다`(header: String) = assertEquals("abc", bearerToken(header))

    @ParameterizedTest
    @ValueSource(strings = ["Basic abc", "abc", "Bearer", "Bearer ", "", "   ", "Bearer a b", "Bearerabc"])
    fun `Bearer 토큰이 아닌 값은 AUTH_UNAUTHORIZED다`(header: String) {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, assertThrows(ApiException::class.java) { bearerToken(header) }.code)
    }
}
