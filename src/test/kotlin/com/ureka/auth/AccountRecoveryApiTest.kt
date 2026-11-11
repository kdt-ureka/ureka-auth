package com.ureka.auth

import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.time.Duration

/** 아이디 찾기(API-AUTH-014)와 비밀번호 재설정(API-AUTH-015). 요구사항 AUTH-005. */
class AccountRecoveryApiTest : IntegrationTest() {
    private val email = "a@example.com"
    private val newPassword = "newpass9876"

    private fun join(address: String = email, nickname: String = "규진"): ApiResult {
        val joined = call("POST", "/users", signupBody(proofFor(address), email = address, nickname = nickname))
        assertEquals(201, joined.status)
        return joined
    }

    /** 가입 때 받은 코드와 60초 재발송 간격이 겹치지 않게 시간을 넘긴 뒤 새 증명을 받는다. */
    private fun freshProof(address: String = email): String {
        clock.advance(Duration.ofMinutes(2))
        return proofFor(address)
    }

    private fun lookup(proof: String, address: String = email) =
        call("POST", "/username-lookups", """{"email":"$address","emailVerificationToken":"$proof"}""")

    private fun reset(proof: String, password: String = newPassword, address: String = email) =
        call("POST", "/password-resets", """{"email":"$address","emailVerificationToken":"$proof","newPassword":"$password"}""")

    private fun login(password: String) = call("POST", "/login", """{"loginId":"$email","password":"$password"}""")

    private fun passwordHash() = jdbc.queryForObject("select password_hash from auth.accounts", String::class.java)

    private fun assertNotVerified(r: ApiResult) {
        assertEquals(400, r.status)
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", r.errorCode())
    }

    @Test
    fun `가입하지 않은 이메일에도 인증 코드를 똑같이 보내 가입 여부를 드러내지 않는다`() {
        val r = call("POST", "/email-verifications", """{"email":"nobody@example.com"}""")
        assertEquals(202, r.status)
        assertEquals("nobody@example.com", mail.sent.single().first)
    }

    @Test
    fun `이메일 인증을 마치면 아이디를 알려 준다`() {
        join()
        val r = lookup(freshProof())
        assertEquals(200, r.status)
        assertEquals("auser", r.body.path("data").path("username").asText())
        assertEquals(setOf("username"), r.body.path("data").fieldNames().asSequence().toSet())
    }

    @Test
    fun `아이디 찾기는 증명을 소비하지 않아 같은 증명으로 비밀번호를 재설정할 수 있다`() {
        join()
        val proof = freshProof()
        assertEquals(200, lookup(proof).status)
        assertEquals(204, reset(proof).status)
    }

    @Test
    fun `인증한 이메일로 가입한 계정이 없으면 404다`() {
        val proof = proofFor("nobody@example.com")
        val found = lookup(proof, "nobody@example.com")
        assertEquals(404, found.status)
        assertEquals("COMMON_NOT_FOUND", found.errorCode())
        assertEquals(404, reset(proof, address = "nobody@example.com").status)
    }

    @Test
    fun `다른 이메일로 받은 증명으로는 아이디를 찾거나 비밀번호를 바꿀 수 없다`() {
        join()
        val other = proofFor("b@example.com")
        assertNotVerified(lookup(other))
        assertNotVerified(reset(other))
        assertEquals(200, login(PASSWORD).status)
    }

    @Test
    fun `증명이 없거나 지어낸 값이면 거절한다`() {
        join()
        assertNotVerified(lookup("made-up-token"))
        assertNotVerified(reset("made-up-token"))
    }

    @Test
    fun `증명 유효 시간이 지나면 거절한다`() {
        join()
        val proof = freshProof()
        clock.advance(Duration.ofMinutes(6))
        assertNotVerified(lookup(proof))
        assertNotVerified(reset(proof))
    }

    @Test
    fun `입력값이 빠지거나 형식이 틀리면 400이다`() {
        fun assertInvalid(r: ApiResult, field: String) {
            assertEquals(400, r.status)
            assertEquals("COMMON_INVALID_INPUT", r.errorCode())
            assertEquals(field, r.body.path("error").path("details").path(0).path("field").asText())
        }
        assertInvalid(call("POST", "/username-lookups", """{"emailVerificationToken":"x"}"""), "email")
        assertInvalid(call("POST", "/username-lookups", """{"email":"not-an-email","emailVerificationToken":"x"}"""), "email")
        assertInvalid(call("POST", "/username-lookups", """{"email":"$email"}"""), "emailVerificationToken")
        assertInvalid(call("POST", "/password-resets", """{"emailVerificationToken":"x","newPassword":"$newPassword"}"""), "email")
        assertInvalid(call("POST", "/password-resets", """{"email":"$email","newPassword":"$newPassword"}"""), "emailVerificationToken")
        assertInvalid(call("POST", "/password-resets", """{"email":"$email","emailVerificationToken":"x"}"""), "newPassword")
        assertInvalid(reset("x", password = "short1"), "newPassword")
    }

    @Test
    fun `비밀번호를 재설정하면 새 비밀번호로만 로그인된다`() {
        join()
        val r = reset(freshProof())
        assertEquals(204, r.status)
        assertEquals(401, login(PASSWORD).status)
        assertEquals(200, login(newPassword).status)
    }

    @Test
    fun `비밀번호를 재설정하면 기존 로그인이 모두 끊긴다`() {
        val joined = join()
        val cookie = refreshCookie(joined)
        val access = joined.body.path("data").path("accessToken").asText()
        assertEquals(204, reset(freshProof()).status)
        assertEquals(401, call("POST", "/token/refresh", cookie = cookie).status)
        assertEquals(401, call("GET", "/users/me", bearer = access).status)
        assertEquals(2L, jdbc.queryForObject("select auth_version from auth.accounts", Long::class.java))
    }

    @Test
    fun `비밀번호 재설정에 쓴 증명은 다시 쓸 수 없다`() {
        join()
        val proof = freshProof()
        assertEquals(204, reset(proof).status)
        assertNotVerified(reset(proof, password = "another9876"))
        assertNotVerified(lookup(proof))
        assertEquals(200, login(newPassword).status)
    }

    @Test
    fun `새 비밀번호 형식이 틀리면 증명을 소비하지 않고 비밀번호도 그대로다`() {
        join()
        val before = passwordHash()
        val proof = freshProof()
        assertEquals(400, reset(proof, password = "1234567890").status)
        assertEquals(before, passwordHash())
        assertEquals(204, reset(proof).status)
        assertNotEquals(before, passwordHash())
    }

    @Test
    fun `탈퇴 중인 계정은 없는 계정으로 다룬다`() {
        join()
        jdbc.update("update auth.accounts set status = 'WITHDRAWING'")
        val before = passwordHash()
        val proof = freshProof()
        assertEquals(404, lookup(proof).status)
        assertEquals(404, reset(proof).status)
        assertEquals(before, passwordHash())
    }

    @Test
    fun `같은 증명으로 동시에 재설정해도 한 번만 성공한다`() {
        join()
        val proof = freshProof()
        val results = concurrently(listOf({ reset(proof, "firstpw9876").status }, { reset(proof, "secondpw9876").status }))
        assertEquals(listOf(204, 400), results.sorted())
    }
}
