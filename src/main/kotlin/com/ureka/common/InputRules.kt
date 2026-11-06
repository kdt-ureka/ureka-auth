package com.ureka.common

import java.text.Normalizer

/** Validation 기준 문서 v0.0.1의 입력 규칙. */
object InputRules {
    private val EMAIL = Regex("^[^\\s@\\p{Cc}\\p{Cs}]+@[^\\s@\\p{Cc}\\p{Cs}]+\\.[^\\s@\\p{Cc}\\p{Cs}]+$")
    private val NICKNAME = Regex("^[A-Za-z0-9가-힣]{2,10}$")
    private val CODE = Regex("^[0-9]{6}$")
    private val USERNAME = Regex("^[a-z0-9]{4,20}$")
    private val PASSWORD = Regex(
        "^(?:(?=.*[A-Za-z])(?=.*[0-9])|(?=.*[A-Za-z])(?=.*[!-/:-@\\[-`{-~])|(?=.*[0-9])(?=.*[!-/:-@\\[-`{-~]))[\\x21-\\x7E]{10,64}$",
    )
    private const val EMAIL_MAX = 254

    fun normalizeEmail(value: String): String = value.trim().lowercase()

    fun isValidEmail(value: String): Boolean = value.length <= EMAIL_MAX && EMAIL.matches(value)

    fun isValidPassword(value: String): Boolean = PASSWORD.matches(value)

    fun normalizeNickname(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)

    fun isValidNickname(value: String): Boolean = NICKNAME.matches(value)

    fun isValidCode(value: String): Boolean = CODE.matches(value)

    fun isValidUsername(value: String): Boolean = USERNAME.matches(value)
}
