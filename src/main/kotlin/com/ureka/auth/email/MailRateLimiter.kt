package com.ureka.auth.email

import com.ureka.auth.config.AuthProperties
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/**
 * 인증 메일 발송 제한 (auth#32, auth#33).
 *
 * 지금까지는 같은 주소 60초 1번만 막아서, 주소를 바꿔 가며 누르면 메일이 계속 나갔다.
 * 여기서 두 가지를 더 센다.
 * - 같은 IP의 요청 횟수 (1분, 하루). 넘으면 429.
 * - 서비스 전체가 하루에 보낸 메일 수. 넘으면 503.
 *
 * 횟수는 Redis에 둔다. 파드가 여러 개라 메모리에 세면 한도가 파드 수만큼 늘어난다.
 * Redis가 죽으면 예외가 그대로 올라가 503이 된다. 셀 수 없을 때 제한 없이 보내지 않는다.
 *
 * 시간 칸(분, 날짜)은 Clock으로 정해 키에 넣고, Redis TTL은 지난 키를 치우는 용도다.
 * 칸이 바뀌는 순간에는 앞뒤 칸을 합쳐 한도의 두 배까지 나갈 수 있다. 여기서는 그 정도 정확도면 충분하다.
 */
@Component
class MailRateLimiter(
    private val redis: StringRedisTemplate,
    private val properties: AuthProperties,
    private val clock: Clock,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val ipScript = DefaultRedisScript(IP_SCRIPT, Long::class.java)
    private val reserveScript = DefaultRedisScript(RESERVE_SCRIPT, Long::class.java)
    private val releaseScript = DefaultRedisScript(RELEASE_SCRIPT, Long::class.java)

    /** 같은 IP의 요청을 한 번 센다. 1분이나 하루 한도를 넘으면 세지 않고 429를 던진다. */
    fun countRequest(ip: String) {
        val now = clock.instant()
        val limit = properties.mailLimit
        val allowed = redis.execute(
            ipScript,
            listOf("auth:mail:ip:$ip:m:${now.epochSecond / 60}", "auth:mail:ip:$ip:d:${today()}"),
            limit.ipPerMinute.toString(), limit.ipPerDay.toString(),
            MINUTE_KEY_TTL.seconds.toString(), DAY_KEY_TTL.seconds.toString(),
        )
        if (allowed != 1L) {
            meters.counter(REJECTED, "reason", "ip").increment()
            throw ApiException(ErrorCode.RATE_LIMITED)
        }
    }

    /**
     * 오늘 보낼 메일 한 통의 자리를 잡는다. 하루 상한에 닿았으면 503을 던진다.
     * 돌려받은 값은 메일이 나가지 않았을 때 [releaseDailySlot]에 넘긴다.
     */
    fun reserveDailySlot(): DailySlot {
        val limit = properties.mailLimit.dailyTotal
        val key = dailyKey()
        val count = redis.execute(reserveScript, listOf(key), limit.toString(), DAY_KEY_TTL.seconds.toString())
        if (count == -1L) {
            meters.counter(REJECTED, "reason", "daily").increment()
            // 운영 알림에 쓰는 줄이다. 막힌 요청마다 남기면 로그가 넘치므로 하루에 한 번만 남긴다.
            if (redis.opsForValue().setIfAbsent("auth:mail:total:alerted:${today()}", "1", DAY_KEY_TTL) == true) {
                log.warn("인증 메일 하루 발송 상한에 닿아 발송을 멈춥니다: 상한={}통, 날짜={}", limit, today())
            }
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
        // 상한에 닿으면 그날은 아무도 가입하지 못한다. 닿기 전에 알아챌 수 있게 80%에 닿을 때 알린다. 자리를 돌려준 뒤 다시 닿으면 또 알린다.
        if (count == warnAt(limit)) log.warn("인증 메일 하루 발송량이 상한의 80%를 넘었습니다: {}/{}통, 날짜={}", count, limit, today())
        return DailySlot(key)
    }

    /** 자리를 잡았지만 메일이 나가지 않았을 때 돌려준다. 실패해도 요청의 원래 오류를 가리지 않는다. */
    fun releaseDailySlot(slot: DailySlot) {
        try {
            // 자리를 잡은 날의 키에서만 뺀다. 자정을 넘겨도 다음 날 숫자를 건드리지 않는다.
            redis.execute(releaseScript, listOf(slot.key))
        } catch (e: Exception) {
            log.warn("인증 메일 하루 발송 수를 되돌리지 못했습니다: {}", e.javaClass.simpleName)
        }
    }

    /** 하루 전체 수에 잡아 둔 자리 하나. 어느 날짜 키에 잡았는지 기억한다. */
    class DailySlot internal constructor(internal val key: String)

    private fun warnAt(limit: Int): Long = (limit * 8L + 9) / 10

    private fun dailyKey() = "auth:mail:total:d:${today()}"

    /** 하루는 한국 날짜로 끊는다. */
    private fun today(): LocalDate = LocalDate.ofInstant(clock.instant(), KST)

    private companion object {
        const val REJECTED = "auth.mail.limit.rejected"
        val KST: ZoneId = ZoneId.of("Asia/Seoul")
        val MINUTE_KEY_TTL: Duration = Duration.ofMinutes(2)
        val DAY_KEY_TTL: Duration = Duration.ofHours(25)

        /** 확인과 증가를 한 번에 해서, 동시에 들어온 요청이 한도를 함께 넘지 못한다. 넘으면 아무것도 올리지 않는다. */
        const val IP_SCRIPT = """
            local minute = tonumber(redis.call('GET', KEYS[1]) or '0')
            local day = tonumber(redis.call('GET', KEYS[2]) or '0')
            if minute >= tonumber(ARGV[1]) or day >= tonumber(ARGV[2]) then return 0 end
            if redis.call('INCR', KEYS[1]) == 1 then redis.call('EXPIRE', KEYS[1], ARGV[3]) end
            if redis.call('INCR', KEYS[2]) == 1 then redis.call('EXPIRE', KEYS[2], ARGV[4]) end
            return 1
        """

        const val RESERVE_SCRIPT = """
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count >= tonumber(ARGV[1]) then return -1 end
            count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end
            return count
        """

        /** 키가 있고 0보다 클 때만 뺀다. 없는 키를 빼면 만료 시간 없는 -1 키가 생긴다. */
        const val RELEASE_SCRIPT = """
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count > 0 then return redis.call('DECR', KEYS[1]) end
            return 0
        """
    }
}
