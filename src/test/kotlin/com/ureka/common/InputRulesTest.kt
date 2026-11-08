package com.ureka.common

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class InputRulesTest {
    @ParameterizedTest
    @ValueSource(strings = ["abcd", "user01", "0000", "abcdefghij0123456789"])
    fun `아이디는 소문자와 숫자 4자에서 20자를 통과한다`(value: String) = assertTrue(InputRules.isValidUsername(value))

    @ParameterizedTest
    @ValueSource(strings = ["abc", "abcdefghij01234567890", "Abcd", "ab cd", "ab_cd", "ab-cd", "규진규진", "abcd\n", "", "ab@cd"])
    fun `아이디는 짧거나 길거나 다른 문자가 있으면 거부한다`(value: String) = assertFalse(InputRules.isValidUsername(value))
}
