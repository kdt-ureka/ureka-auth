package com.ureka.auth.sso

import com.ureka.common.Secrets
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.util.UUID

data class PendingLogin(val provider: SsoProvider, val codeVerifier: String?)

/** 로그인 도중의 state와 가입 대기 티켓을 Redis에 둔다. 값은 해시로만 키에 쓰고, 만료는 Redis TTL에 맡긴다. */
@Component
class SsoStore(private val redis: StringRedisTemplate, private val properties: SsoProperties) {
    fun saveState(state: String, pending: PendingLogin) {
        redis.opsForValue().set(stateKey(state), "${pending.provider.name}|${pending.codeVerifier.orEmpty()}", properties.stateTtl)
    }

    /** 한 번만 꺼낼 수 있다. 같은 state로 다시 오면 null이다. */
    fun takeState(state: String): PendingLogin? {
        val parts = redis.opsForValue().getAndDelete(stateKey(state))?.split("|") ?: return null
        return PendingLogin(SsoProvider.valueOf(parts[0]), parts[1].takeIf { it.isNotEmpty() })
    }

    fun saveTicket(ticket: String, userId: UUID) {
        redis.opsForValue().set(ticketKey(ticket), userId.toString(), properties.signupTicketTtl)
    }

    fun findTicket(ticket: String): UUID? = redis.opsForValue().get(ticketKey(ticket))?.let(UUID::fromString)

    fun deleteTicket(ticket: String) {
        redis.delete(ticketKey(ticket))
    }

    private fun stateKey(state: String) = "auth:sso:state:${Secrets.sha256(state)}"
    private fun ticketKey(ticket: String) = "auth:sso:signup:${Secrets.sha256(ticket)}"
}
