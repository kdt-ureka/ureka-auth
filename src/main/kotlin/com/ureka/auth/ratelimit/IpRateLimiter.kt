package com.ureka.auth.ratelimit

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/**
 * 같은 IP의 요청을 1분과 하루(한국 날짜) 두 칸으로 센다. 횟수는 Redis에 둬서 파드가 여러 개여도 같은 숫자를 본다.
 *
 * 시간 칸은 Clock으로 정해 키에 넣고, Redis TTL은 지난 키를 치우는 용도다.
 * 칸이 바뀌는 순간에는 앞뒤 칸을 합쳐 한도의 두 배까지 나갈 수 있다. 여기서는 그 정도 정확도면 충분하다.
 */
@Component
class IpRateLimiter(private val redis: StringRedisTemplate, private val clock: Clock) {
    private val script = DefaultRedisScript(SCRIPT, Long::class.java)

    /** 한도 안이면 한 번 세고 true. 1분이나 하루 한도를 넘으면 세지 않고 false. Redis가 죽으면 예외가 그대로 올라간다. */
    fun tryCount(prefix: String, ip: String, perMinute: Int, perDay: Int): Boolean {
        val now = clock.instant()
        return redis.execute(
            script,
            listOf("$prefix:$ip:m:${now.epochSecond / 60}", "$prefix:$ip:d:${LocalDate.ofInstant(now, KST)}"),
            perMinute.toString(), perDay.toString(), MINUTE_KEY_TTL.seconds.toString(), DAY_KEY_TTL.seconds.toString(),
        ) == 1L
    }

    private companion object {
        val KST: ZoneId = ZoneId.of("Asia/Seoul")
        val MINUTE_KEY_TTL: Duration = Duration.ofMinutes(2)
        val DAY_KEY_TTL: Duration = Duration.ofHours(25)

        /** 확인과 증가를 한 번에 해서, 동시에 들어온 요청이 한도를 함께 넘지 못한다. 넘으면 아무것도 올리지 않는다. */
        const val SCRIPT = """
            local minute = tonumber(redis.call('GET', KEYS[1]) or '0')
            local day = tonumber(redis.call('GET', KEYS[2]) or '0')
            if minute >= tonumber(ARGV[1]) or day >= tonumber(ARGV[2]) then return 0 end
            if redis.call('INCR', KEYS[1]) == 1 then redis.call('EXPIRE', KEYS[1], ARGV[3]) end
            if redis.call('INCR', KEYS[2]) == 1 then redis.call('EXPIRE', KEYS[2], ARGV[4]) end
            return 1
        """
    }
}
