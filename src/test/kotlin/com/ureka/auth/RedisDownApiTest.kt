package com.ureka.auth

import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.signupBody
import com.ureka.auth.token.JwtService
import com.ureka.common.Secrets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.sql.Timestamp
import java.util.UUID

/** 닫힌 포트를 쓰는 별도 컨텍스트라 다른 테스트의 Redis에 영향을 주지 않는다. */
@TestPropertySource(properties = ["spring.data.redis.port=1"])
class RedisDownApiTest : IntegrationTest() {
    @Autowired private lateinit var jwt: JwtService

    override fun resetRedis() = Unit

    /** 인증 메일 발송은 Redis에 횟수를 세므로 여기서는 쓸 수 없다. 이미 인증을 마친 기록을 DB에 직접 넣는다. */
    override fun proofFor(email: String): String {
        val proof = "redis-down-proof-${UUID.randomUUID()}"
        val now = Timestamp.from(clock.instant())
        jdbc.update(
            "insert into auth.email_verifications (verification_id, email, code_digest, created_at, expires_at, proof_token_hash, status, verified_at) " +
                "values (gen_random_uuid(), ?, 'unused', ?, ?, ?, 'VERIFIED', ?)",
            email, now, Timestamp.from(clock.instant().plusSeconds(300)), Secrets.sha256(proof), now,
        )
        return proof
    }

    private fun assertUnavailable(r: ApiResult) {
        assertEquals(503, r.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", r.errorCode())
        assertEquals(r.header("X-Request-Id"), r.body.path("meta").path("requestId").asText())
    }

    private fun count(sql: String) = jdbc.queryForObject(sql, Int::class.java)

    @Test
    fun `Redis가 죽으면 인증 메일은 503이고 보내지 않는다`() {
        // 횟수를 셀 수 없으면 제한 없이 보내는 대신 멈춘다. 가입도 어차피 Redis가 필요하다.
        assertUnavailable(call("POST", "/email-verifications", """{"email":"a@example.com"}"""))
        assertEquals(0, mail.sent.size)
        assertEquals(0, count("select count(*) from auth.email_verifications"))
    }

    @Test
    fun `가입 중 Redis가 죽으면 503이고 계정과 증명 소비를 되돌린다`() {
        assertUnavailable(call("POST", "/users", signupBody(proofFor("a@example.com"))))
        assertEquals(0, count("select count(*) from auth.accounts"))
        assertEquals(0, count("select count(*) from auth.user_consents"))
        assertEquals(0, count("select count(*) from auth.email_verifications where consumed_at is not null"))
    }

    @Test
    fun `회원 토큰의 폐기 여부를 모르면 401이 아니라 503이다`() {
        val (token, _) = jwt.issue(UUID.randomUUID(), UUID.randomUUID(), listOf("USER"), UUID.randomUUID())
        assertUnavailable(call("GET", "/users/me", bearer = token))
    }

    @Test
    fun `Redis가 죽으면 탈퇴는 인증 단계에서 503이고 다른 서비스 데이터를 지우지 않는다`() {
        val (token, _) = jwt.issue(UUID.randomUUID(), UUID.randomUUID(), listOf("USER"), UUID.randomUUID())
        assertUnavailable(call("DELETE", "/users/me", bearer = token))
        Upstreams.chat.verify(0, anyRequestedFor(urlPathMatching(".*")))
        Upstreams.content.verify(0, anyRequestedFor(urlPathMatching(".*")))
    }

    @Test
    fun `로그인, 갱신, 로그아웃은 503이다`() {
        jdbc.update(
            "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at, status) values (gen_random_uuid(), 'auser', 'a@example.com', ?, '규진', now(), 'ACTIVE')",
            encoder.encode(PASSWORD),
        )
        jdbc.update("insert into auth.actors (actor_id, kind, user_id) select gen_random_uuid(), 'MEMBER', user_id from auth.accounts")
        assertUnavailable(call("POST", "/login", """{"loginId":"a@example.com","password":"$PASSWORD"}"""))
        assertUnavailable(call("POST", "/token/refresh", cookie = "refreshToken=abc"))
        assertUnavailable(call("POST", "/logout", cookie = "refreshToken=abc"))
    }

    @Test
    fun `비밀번호 재설정 중 Redis가 죽으면 503이고 비밀번호와 증명 소비를 되돌린다`() {
        val hash = encoder.encode(PASSWORD)
        jdbc.update(
            "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at, status) values (gen_random_uuid(), 'auser', 'a@example.com', ?, '규진', now(), 'ACTIVE')",
            hash,
        )
        val proof = proofFor("a@example.com")
        assertUnavailable(call("POST", "/password-resets", """{"email":"a@example.com","emailVerificationToken":"$proof","newPassword":"newpass9876"}"""))
        assertEquals(hash, jdbc.queryForObject("select password_hash from auth.accounts", String::class.java))
        assertEquals(1, count("select auth_version from auth.accounts"))
        assertEquals(0, count("select count(*) from auth.email_verifications where consumed_at is not null"))
    }

    @Test
    fun `Redis가 필요 없는 공개 API와 비회원은 계속 동작한다`() {
        assertEquals(200, call("GET", "/terms").status)
        val guest = call("POST", "/guest-tokens")
        assertEquals(201, guest.status)
        assertEquals(200, call("GET", "/terms", bearer = guest.body.path("data").path("accessToken").asText()).status)
    }
}
