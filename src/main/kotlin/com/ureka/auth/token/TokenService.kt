package com.ureka.auth.token

import com.ureka.common.ApiException
import com.ureka.common.TokenRevocationChecker
import com.ureka.common.TokenVerifier
import com.ureka.common.ErrorCode
import com.ureka.common.Secrets
import com.ureka.auth.config.AuthProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** refreshToken은 쿠키로만 나간다. 응답 본문에는 accessToken과 expiresAt만 담는다. */
data class IssuedTokens(val accessToken: String, val expiresAt: Instant, val refreshToken: String, val refreshExpiresAt: Instant) {
    override fun toString() = "IssuedTokens(expiresAt=$expiresAt, refreshExpiresAt=$refreshExpiresAt, accessToken=***, refreshToken=***)"
}

/** 액세스 토큰에 싣는 계정 정보. 역할이 바뀌면 다음 발급부터 반영된다. adminUsername은 관리자 계정만 있다. */
private data class Member(val actorId: UUID, val roles: List<String>, val adminUsername: String?)

@Service
class TokenService(
    private val jwt: JwtService,
    private val store: RefreshTokenStore,
    private val revocation: TokenRevocationChecker,
    private val verifier: TokenVerifier,
    private val jdbc: JdbcTemplate,
    private val properties: AuthProperties,
    private val clock: Clock,
) {
    fun login(userId: UUID): IssuedTokens {
        val member = member(userId) ?: error("계정 actor가 없다")
        val familyId = Secrets.uuidV7()
        val absolute = clock.instant().plus(properties.refreshAbsoluteTtl)
        // 절대 만료 직전에 받은 액세스 토큰도 끝까지 쓸 수 있게 계열 키를 그만큼 더 남긴다.
        store.createFamily(userId, familyId, absolute.plus(properties.accessTokenTtl))
        return issue(userId, member, familyId, absolute)
    }

    /** actor 행을 남기지 못하면 토큰도 주지 않는다. 받는 쪽이 모르는 actor로 데이터를 쌓지 않게 한다. */
    fun issueGuest(): Pair<String, Instant> {
        val actorId = Secrets.uuidV7()
        val now = clock.instant()
        val expiresAt = now.plus(properties.guestTokenTtl)
        val token = jwt.issueGuest(actorId, expiresAt)
        jdbc.update(
            "insert into auth.actors (actor_id, kind, guest_token_hash, created_at, expires_at) values (?, 'GUEST', ?, ?, ?)",
            actorId, Secrets.sha256(token), Timestamp.from(now), Timestamp.from(expiresAt),
        )
        return token to expiresAt
    }

    fun refresh(token: String): IssuedTokens {
        // 소비 전에 확인해야 DB 장애가 토큰을 태워 로그아웃으로 이어지지 않는다.
        val member = store.find(token)?.let(::requireMember)
        return when (val taken = store.take(token)) {
            is TakeResult.Consumed -> {
                requireActive(taken.stored.familyId)
                issue(taken.stored.userId, member ?: requireMember(taken.stored), taken.stored.familyId, taken.stored.absoluteExpiresAt)
            }
            is TakeResult.Expired -> {
                requireActive(taken.stored.familyId)
                throw ApiException(ErrorCode.AUTH_REFRESH_TOKEN_EXPIRED)
            }
            is TakeResult.AlreadyUsed -> throw rejectUsed(taken)
            TakeResult.Missing -> throw ApiException(ErrorCode.AUTH_REFRESH_TOKEN_INVALID)
        }
    }

    /**
     * 두 자격을 모두 확인한 뒤에만 폐기한다. 어느 쪽이든 틀리면 아무것도 폐기하지 않는다.
     * 쿠키만 보냈는데 모르는 값이면 false다.
     */
    fun logout(accessToken: String?, refreshToken: String?): Boolean {
        val accessFamily = accessToken?.let { verifier.parse(it).familyId ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED) }
        val refreshFamily = refreshToken?.let(store::peek)
        if (accessFamily != null && refreshFamily != null && accessFamily != refreshFamily) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        store.revokeFamily(accessFamily ?: refreshFamily ?: return false)
        return true
    }

    fun revokeAll(userId: UUID) = store.revokeAll(userId)

    /** 탈퇴 중이거나 지워진 계정이면 그 계열을 끊고 거절한다. 계정을 지우면 actor도 함께 지워진다(FK CASCADE). */
    private fun requireMember(stored: StoredRefresh): Member {
        member(stored.userId)?.let { return it }
        store.revokeFamily(stored.familyId)
        throw ApiException(ErrorCode.AUTH_REFRESH_TOKEN_INVALID)
    }

    private fun member(userId: UUID): Member? {
        // 탈퇴를 접수한 계정(WITHDRAWING)과 꺼진 관리자 계정(DISABLED)에는 토큰을 새로 주지 않는다.
        val (actorId, adminUsername) = jdbc.query(
            "select a.actor_id, case when c.kind = 'ADMIN' then c.username end as admin_username " +
                "from auth.actors a join auth.accounts c on c.user_id = a.user_id where a.user_id = ? and c.status = 'ACTIVE'",
            { rs, _ -> rs.getObject("actor_id", UUID::class.java) to rs.getString("admin_username") }, userId,
        ).firstOrNull() ?: return null
        val roles = jdbc.queryForList("select role from auth.user_roles where user_id = ? order by role", String::class.java, userId)
        return Member(actorId, roles, adminUsername)
    }

    private fun requireActive(familyId: UUID) {
        if (!revocation.isActive(familyId)) throw ApiException(ErrorCode.AUTH_REFRESH_TOKEN_INVALID)
    }

    /** 유예 시간 안의 재사용은 동시 요청이나 재시도로 보고, 이미 새 쿠키가 있으므로 다시 시도하게 한다. */
    private fun rejectUsed(used: TakeResult.AlreadyUsed): ApiException {
        requireActive(used.familyId)
        if (Duration.between(used.consumedAt, clock.instant()) <= REUSE_GRACE) return ApiException(ErrorCode.AUTH_REFRESH_IN_PROGRESS)
        store.revokeFamily(used.familyId)
        return ApiException(ErrorCode.AUTH_REFRESH_TOKEN_INVALID)
    }

    private fun issue(userId: UUID, member: Member, familyId: UUID, absolute: Instant): IssuedTokens {
        val refreshExpiresAt = minOf(clock.instant().plus(properties.refreshIdleTtl), absolute)
        val refreshToken = Secrets.randomToken()
        store.save(refreshToken, StoredRefresh(familyId, userId, refreshExpiresAt, absolute))
        val (accessToken, accessExpiresAt) = jwt.issue(userId, member.actorId, member.roles, familyId, member.adminUsername)
        return IssuedTokens(accessToken, accessExpiresAt, refreshToken, refreshExpiresAt)
    }

    private companion object {
        val REUSE_GRACE: Duration = Duration.ofSeconds(10)
    }
}
