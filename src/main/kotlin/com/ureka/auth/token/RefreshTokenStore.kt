package com.ureka.auth.token

import com.ureka.common.Secrets
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class StoredRefresh(val familyId: UUID, val userId: UUID, val expiresAt: Instant, val absoluteExpiresAt: Instant)

sealed interface TakeResult {
    data class Consumed(val stored: StoredRefresh) : TakeResult
    data class Expired(val stored: StoredRefresh) : TakeResult
    data class AlreadyUsed(val familyId: UUID, val consumedAt: Instant) : TakeResult
    data object Missing : TakeResult
}

/**
 * 리프레시 토큰은 해시만 Redis에 둔다. 키는 절대 만료까지 남기고 만료 판단은 저장된 expiresAt과 Clock으로 한다.
 * 그래야 미사용 만료 뒤에도 AUTH_REFRESH_TOKEN_INVALID가 아니라 AUTH_REFRESH_TOKEN_EXPIRED를 돌려줄 수 있다.
 */
@Component
class RefreshTokenStore(private val redis: StringRedisTemplate, private val clock: Clock) {
    private val takeScript = DefaultRedisScript(TAKE_SCRIPT, List::class.java)

    fun createFamily(userId: UUID, familyId: UUID, expiresAt: Instant) {
        redis.opsForValue().set(familyKey(familyId), userId.toString(), ttl(expiresAt))
        redis.opsForSet().add(userFamiliesKey(userId), familyId.toString())
        redis.expire(userFamiliesKey(userId), ttl(expiresAt))
    }

    fun save(token: String, value: StoredRefresh) {
        val serialized = listOf(value.familyId, value.userId, value.expiresAt.toEpochMilli(), value.absoluteExpiresAt.toEpochMilli()).joinToString("|")
        redis.opsForValue().set(refreshKey(token), serialized, ttl(value.absoluteExpiresAt))
    }

    fun find(token: String): StoredRefresh? = redis.opsForValue().get(refreshKey(token))?.let(::parse)

    /** 소비와 사용 표시를 Lua 한 번으로 처리해서 동시 요청 중 정확히 한 건만 Consumed를 받는다. */
    fun take(token: String): TakeResult {
        val result = redis.execute(takeScript, listOf(refreshKey(token), usedKey(token)), clock.millis().toString())
            .map { it as String }
        return when (result[0]) {
            "CONSUMED" -> TakeResult.Consumed(parse(result[1]))
            "EXPIRED" -> TakeResult.Expired(parse(result[1]))
            "USED" -> result[1].split("|").let { TakeResult.AlreadyUsed(UUID.fromString(it[0]), Instant.ofEpochMilli(it[1].toLong())) }
            else -> TakeResult.Missing
        }
    }

    fun peek(token: String): UUID? {
        val value = redis.opsForValue().get(refreshKey(token)) ?: redis.opsForValue().get(usedKey(token)) ?: return null
        return UUID.fromString(value.substringBefore("|"))
    }

    fun revokeFamily(familyId: UUID) {
        redis.delete(familyKey(familyId))
    }

    fun revokeAll(userId: UUID) {
        redis.opsForSet().members(userFamiliesKey(userId))?.forEach { revokeFamily(UUID.fromString(it)) }
        redis.delete(userFamiliesKey(userId))
    }

    private fun parse(value: String): StoredRefresh {
        val parts = value.split("|")
        return StoredRefresh(
            UUID.fromString(parts[0]),
            UUID.fromString(parts[1]),
            Instant.ofEpochMilli(parts[2].toLong()),
            Instant.ofEpochMilli(parts[3].toLong()),
        )
    }

    /** 시각 비교는 Clock으로 하고, Redis TTL은 정리 용도라 넉넉하게 둔다. */
    private fun ttl(until: Instant): Duration = maxOf(Duration.between(clock.instant(), until), Duration.ZERO).plus(TTL_MARGIN)

    private fun familyKey(id: UUID) = "auth:family:$id"
    private fun userFamiliesKey(id: UUID) = "auth:user-families:$id"
    private fun refreshKey(token: String) = "auth:refresh:${Secrets.sha256(token)}"
    private fun usedKey(token: String) = "auth:refresh-used:${Secrets.sha256(token)}"

    private companion object {
        val TTL_MARGIN: Duration = Duration.ofMinutes(1)

        // KEYS: 리프레시 키, 사용 표시 키. ARGV: 현재 시각(ms). 값 형식은 계열|사용자|만료ms|절대만료ms.
        // 만료된 토큰은 소비하지 않는다. 사용 표시는 원래 키의 남은 TTL을 물려받는다.
        val TAKE_SCRIPT = """
            local value = redis.call('GET', KEYS[1])
            if value then
              local expiresAt = tonumber(string.match(value, '^[^|]*|[^|]*|(%d+)|'))
              if tonumber(ARGV[1]) >= expiresAt then return {'EXPIRED', value} end
              local ttl = math.max(redis.call('PTTL', KEYS[1]), 1)
              redis.call('DEL', KEYS[1])
              redis.call('SET', KEYS[2], string.match(value, '^[^|]*') .. '|' .. ARGV[1], 'PX', string.format('%.0f', ttl))
              return {'CONSUMED', value}
            end
            local used = redis.call('GET', KEYS[2])
            if used then return {'USED', used} end
            return {'MISSING'}
        """.trimIndent()
    }
}
