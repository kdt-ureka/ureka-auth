package com.ureka.auth

import com.ureka.common.InputRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Validation 기준 문서 v0.0.1의 필수 경계값 표. */
class InputRulesTest {
    @ParameterizedTest
    @ValueSource(strings = ["abcde12345", "Abcdefgh1!", "abcdefghi!"])
    fun `비밀번호는 10자 2종류를 통과한다`(value: String) = assertTrue(InputRules.isValidPassword(value))

    @Test
    fun `비밀번호는 64자 3종류를 통과한다`() = assertTrue(InputRules.isValidPassword("aA1!" + "a".repeat(60)))

    @Test
    fun `비밀번호 65자는 실패한다`() = assertFalse(InputRules.isValidPassword("aA1!" + "a".repeat(61)))

    @ParameterizedTest
    @ValueSource(strings = ["abcd12345", "1234567890", "abcdefghij", "!!!!!!!!!!", "abcde 12345", "abcde\t12345"])
    fun `비밀번호는 9자, 1종류, 공백 포함을 거부한다`(value: String) = assertFalse(InputRules.isValidPassword(value))

    @Test
    fun `이메일은 앞뒤 공백을 지우고 소문자로 바꾼다`() =
        assertEquals("user@example.com", InputRules.normalizeEmail("  USER@Example.com "))

    @Test
    fun `이메일 254자는 통과하고 255자는 실패한다`() {
        val suffix = "@example.com"
        assertTrue(InputRules.isValidEmail("a".repeat(254 - suffix.length) + suffix))
        assertFalse(InputRules.isValidEmail("a".repeat(255 - suffix.length) + suffix))
    }

    @ParameterizedTest
    @ValueSource(strings = ["userexample.com", "user@", "@example.com", "user@example", "us er@example.com"])
    fun `이메일 형식이 틀리면 실패한다`(value: String) = assertFalse(InputRules.isValidEmail(value))

    @ParameterizedTest
    @ValueSource(strings = ["a\u0000@example.com", "a\u007f@example.com", "a\uD83D@example.com"])
    fun `이메일에 제어 문자나 짝 없는 서로게이트가 있으면 실패한다`(value: String) = assertFalse(InputRules.isValidEmail(value))

    @ParameterizedTest
    @ValueSource(strings = ["가나", "abcdefghij", "규진Gyu01", "A1"])
    fun `닉네임은 2자에서 10자의 한글 영문 숫자를 통과한다`(value: String) = assertTrue(InputRules.isValidNickname(value))

    @ParameterizedTest
    @ValueSource(strings = ["가", "abcdefghijk", "가 나", "규진!", " 규진"])
    fun `닉네임은 1자, 11자, 공백, 특수문자를 거부한다`(value: String) = assertFalse(InputRules.isValidNickname(value))

    @Test
    fun `닉네임은 NFC로 정규화한다`() = assertEquals("가나", InputRules.normalizeNickname("가나"))

    @ParameterizedTest
    @ValueSource(strings = ["000000", "123456"])
    fun `인증 코드는 숫자 6자리를 통과한다`(value: String) = assertTrue(InputRules.isValidCode(value))

    @ParameterizedTest
    @ValueSource(strings = ["12345", "1234567", "12345a"])
    fun `인증 코드는 5자리, 7자리, 영문 포함을 거부한다`(value: String) = assertFalse(InputRules.isValidCode(value))
}
