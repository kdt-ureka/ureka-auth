package com.ureka.auth

import com.ureka.auth.sso.PendingSignupCleaner
import com.ureka.auth.sso.SsoProperties
import com.ureka.auth.sso.SsoStore
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.agreements
import com.ureka.common.Secrets
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID

/** 소셜 로그인의 같은 IP 요청 제한. 한도를 작게 잡은 별도 컨텍스트다: 1분 3번, 하루 5번. */
@TestPropertySource(properties = ["ureka.auth.sso.limit.ip-per-minute=3", "ureka.auth.sso.limit.ip-per-day=5"])
class SsoLimitTest : IntegrationTest() {
    @Autowired private lateinit var meters: MeterRegistry

    private val blocked = "http://front.test/sso/callback?result=ERROR&provider=google&error=SSO_RATE_LIMITED"

    private fun start(ip: String = "203.0.113.7") = call("GET", "/sso/google/authorize", forwardedFor = ip).header("Location")!!
    private fun signup(ip: String = "203.0.113.7"): ApiResult =
        call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()}}""", cookie = "ssoSignup=wrong", forwardedFor = ip)

    @Test
    fun `같은 IP는 1분에 3번까지 시작하고 4번째는 state 없이 실패로 돌려보낸다`() {
        val before = meters.find("auth.sso.limit.rejected").tag("step", "authorize").counter()?.count() ?: 0.0
        repeat(3) { assertTrue(start().contains("/google/authorize?")) }
        assertEquals(blocked, start())
        assertEquals(3, redis.keys("auth:sso:state:*").size)
        assertEquals(before + 1, meters.find("auth.sso.limit.rejected").tag("step", "authorize").counter()!!.count())
        assertTrue(start("198.51.100.9").contains("/google/authorize?"), "다른 IP는 통과한다")
        clock.advance(Duration.ofMinutes(1))
        assertTrue(start().contains("/google/authorize?"), "1분이 지나면 다시 된다")
    }

    @Test
    fun `같은 IP는 하루 5번까지 시작한다`() {
        repeat(3) { start() }
        clock.advance(Duration.ofMinutes(1))
        repeat(2) { assertTrue(start().contains("/google/authorize?")) }
        assertEquals(blocked, start())
        clock.advance(Duration.ofDays(1))
        assertTrue(start().contains("/google/authorize?"))
    }

    @Test
    fun `가입 완료는 따로 세고 넘으면 429다`() {
        repeat(3) { start() }
        repeat(3) { assertEquals(401, signup().status) }
        val r = signup()
        assertEquals(429, r.status)
        assertEquals("RATE_LIMITED", r.errorCode())
    }
}

class PendingSignupCleanerTest : IntegrationTest() {
    @Autowired private lateinit var cleaner: PendingSignupCleaner
    @Autowired private lateinit var store: SsoStore

    private fun insert(name: String, status: String, age: Duration): UUID = Secrets.uuidV7().also {
        val at = Timestamp.from(clock.instant().minus(age))
        jdbc.update(
            "insert into auth.accounts (user_id, provider, provider_subject, email, nickname, status, created_at, updated_at) values (?, 'GOOGLE', ?, 'user@example.com', ?, ?, ?, ?)",
            it, name, name.takeIf { status != "PENDING_SIGNUP" }, status, at, at,
        )
    }

    private fun left() = jdbc.queryForList("select provider_subject from auth.accounts", String::class.java).toSet()

    @Test
    fun `7일이 지난 가입 대기 계정만 지운다`() {
        insert("old", "PENDING_SIGNUP", Duration.ofDays(7))
        insert("recent", "PENDING_SIGNUP", Duration.ofDays(7).minusMinutes(1))
        insert("member", "ACTIVE", Duration.ofDays(30))
        insert("leaving", "WITHDRAWING", Duration.ofDays(30))
        jdbc.update(
            "insert into auth.accounts (user_id, username, password_hash, kind, name, status, created_at) values (gen_random_uuid(), 'rootadmin', 'x', 'ADMIN', '관리자', 'ACTIVE', ?)",
            Timestamp.from(clock.instant().minus(Duration.ofDays(30))),
        )

        assertEquals(1, cleaner.runOnce())
        assertEquals(setOf("recent", "member", "leaving", "rootadmin"), left())
        assertEquals(0, cleaner.runOnce())
    }

    @Test
    fun `지워진 계정의 티켓으로는 가입을 끝낼 수 없다`() {
        store.saveTicket("ticket-1", insert("old", "PENDING_SIGNUP", Duration.ofDays(8)))
        cleaner.runOnce()
        val r = call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()}}""", cookie = "ssoSignup=ticket-1")
        assertEquals(401, r.status)
    }

    @Test
    fun `보관 기간이 가입 티켓보다 짧거나 한도가 0이면 시작하지 않는다`() {
        fun properties(retention: Duration, limit: SsoProperties.Limit = SsoProperties.Limit()) =
            SsoProperties("http://a", "http://b", Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofSeconds(5), retention, limit)
        properties(Duration.ofDays(7))
        assertThrows(IllegalArgumentException::class.java) { properties(Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { properties(Duration.ofDays(7), SsoProperties.Limit(ipPerMinute = 0)) }
    }
}
