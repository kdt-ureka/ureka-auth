package com.ureka.auth

import com.ureka.auth.email.MailRateLimiter
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.time.Duration

/**
 * 인증 메일 발송 제한 (auth#32 IP별, auth#33 하루 전체).
 * 한도를 작게 잡은 별도 컨텍스트다: 같은 IP 1분 3번, 하루 5번, 서비스 전체 하루 7통.
 * 주소 규칙(같은 주소 60초 1번)에 걸리지 않도록 요청마다 다른 주소를 쓴다.
 */
@TestPropertySource(
    properties = [
        "ureka.auth.mail-limit.ip-per-minute=3",
        "ureka.auth.mail-limit.ip-per-day=5",
        "ureka.auth.mail-limit.daily-total=7",
    ],
)
class MailLimitApiTest : IntegrationTest() {
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var limiter: MailRateLimiter

    private var seq = 0

    /** 부를 때마다 새 주소로 인증 메일을 요청한다. ip는 프록시가 알려 준 요청자 주소다. */
    private fun issue(ip: String, email: String = "user${++seq}@example.com"): ApiResult =
        call("POST", "/email-verifications", """{"email":"$email"}""", forwardedFor = ip)

    private fun rejected(reason: String): Double =
        meters.find("auth.mail.limit.rejected").tag("reason", reason).counter()?.count() ?: 0.0

    // ---- auth#32: 같은 IP 횟수 제한 ----

    @Test
    fun `같은 IP는 1분에 3번까지 보내고 4번째는 429다`() {
        repeat(3) { assertEquals(202, issue("203.0.113.7").status) }
        val blocked = issue("203.0.113.7")
        assertEquals(429, blocked.status)
        assertEquals("RATE_LIMITED", blocked.errorCode())
        assertEquals(3, mail.sent.size)
    }

    @Test
    fun `한 IP가 막혀도 다른 IP는 통과한다`() {
        repeat(4) { issue("203.0.113.7") }
        assertEquals(202, issue("198.51.100.9").status)
        assertEquals(4, mail.sent.size)
    }

    @Test
    fun `1분이 지나면 같은 IP가 다시 보낼 수 있다`() {
        repeat(4) { issue("203.0.113.7") }
        elapse(Duration.ofMinutes(1))
        assertEquals(202, issue("203.0.113.7").status)
    }

    @Test
    fun `같은 IP는 하루 5번까지 보내고 다음 날 다시 보낼 수 있다`() {
        repeat(3) { assertEquals(202, issue("203.0.113.7").status) }
        elapse(Duration.ofMinutes(1))
        repeat(2) { assertEquals(202, issue("203.0.113.7").status) }
        // 이 분에는 3번째 요청이라 1분 한도 안이다. 막는 것은 하루 한도다.
        assertEquals(429, issue("203.0.113.7").status)
        elapse(Duration.ofDays(1))
        assertEquals(202, issue("203.0.113.7").status)
    }

    @Test
    fun `X-Forwarded-For 앞쪽을 꾸며도 프록시가 붙인 마지막 주소로 센다`() {
        repeat(3) { n -> assertEquals(202, issue("9.9.9.$n, 203.0.113.7").status) }
        assertEquals(429, issue("9.9.9.99, 203.0.113.7").status)
    }

    @Test
    fun `형식이 틀린 주소는 횟수에 넣지 않는다`() {
        repeat(5) { assertEquals(400, issue("203.0.113.7", email = "nope").status) }
        repeat(3) { assertEquals(202, issue("203.0.113.7").status) }
    }

    @Test
    fun `같은 IP에서 동시에 6번 요청해도 3통만 나간다`() {
        val results = concurrently((1..6).map { n -> { issue("203.0.113.7", email = "race$n@example.com").status } })
        assertEquals(3, results.count { it == 202 })
        assertEquals(3, results.count { it == 429 })
        assertEquals(3, mail.sent.size)
    }

    @Test
    fun `IP 한도에 걸리면 지표에 남긴다`() {
        val before = rejected("ip")
        repeat(4) { issue("203.0.113.7") }
        assertEquals(before + 1, rejected("ip"))
    }

    // ---- auth#33: 하루 전체 발송량 상한 ----

    @Test
    fun `하루 전체 7통까지 보내고 8번째는 새 IP여도 503이며 메일도 기록도 남기지 않는다`() {
        repeat(7) { n -> assertEquals(202, issue("198.51.100.$n").status) }
        val blocked = issue("198.51.100.200")
        assertEquals(503, blocked.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", blocked.errorCode())
        assertEquals(7, mail.sent.size)
        assertEquals(7, jdbc.queryForObject("select count(*) from auth.email_verifications", Int::class.java))
    }

    @Test
    fun `하루 상한은 다음 날 풀린다`() {
        repeat(8) { n -> issue("198.51.100.$n") }
        elapse(Duration.ofDays(1))
        assertEquals(202, issue("198.51.100.200").status)
    }

    @Test
    fun `나가지 않은 메일은 하루 전체 수에 넣지 않는다`() {
        // 발송 실패(503)
        mail.failNext = true
        assertEquals(503, issue("198.51.100.1").status)
        // 같은 주소 60초 제한(429)
        assertEquals(202, issue("198.51.100.2", email = "same@example.com").status)
        assertEquals(429, issue("198.51.100.3", email = "same@example.com").status)
        // 여기까지 실제로 나간 것은 1통이다. 6통을 더 보낼 수 있어야 한다.
        repeat(6) { n -> assertEquals(202, issue("198.51.100.${10 + n}").status) }
        assertEquals(503, issue("198.51.100.200").status)
    }

    @Test
    fun `하루 상한에 걸리면 지표에 남긴다`() {
        val before = rejected("daily")
        repeat(9) { n -> issue("198.51.100.$n") }
        assertEquals(before + 2, rejected("daily"))
    }

    // ---- Redis 키 정리 ----

    @Test
    fun `세는 키에는 모두 만료 시간이 있어 Redis에 쌓이지 않는다`() {
        issue("203.0.113.7")
        val keys = redis.keys("auth:mail:*")
        // IP 1분, IP 하루, 전체 하루
        assertEquals(3, keys.size)
        keys.forEach { key -> assertTrue(redis.getExpire(key) > 0, "만료 시간 없음: $key") }
    }

    @Test
    fun `자정을 넘겨 자리를 돌려줘도 다음 날 숫자를 건드리지 않는다`() {
        val slot = limiter.reserveDailySlot()
        clock.advance(Duration.ofDays(1))
        limiter.releaseDailySlot(slot)
        // 전날 키는 0으로 돌아가고, 새 날짜 키는 생기지 않는다.
        assertEquals(listOf("0"), redis.keys("auth:mail:total:d:*").map { redis.opsForValue().get(it) })
    }

    @Test
    fun `없는 자리를 돌려줘도 음수 키가 생기지 않는다`() {
        val slot = limiter.reserveDailySlot()
        limiter.releaseDailySlot(slot)
        limiter.releaseDailySlot(slot)
        assertEquals(listOf("0"), redis.keys("auth:mail:total:d:*").map { redis.opsForValue().get(it) })
    }
}
