package com.ureka.auth.withdrawal

import com.ureka.auth.account.AccountStatus
import com.ureka.auth.config.AuthProperties
import com.ureka.auth.token.TokenService
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.Secrets
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

/** 정리 대상. 이름은 auth.withdrawal_targets.target_service 값과 같다. */
enum class WithdrawalTarget { AUTH_REDIS, CHAT, CONTENT, OPS }

/**
 * 회원 탈퇴 접수 (API-AUTH-009).
 * 계정을 바로 지우지 않고 WITHDRAWING으로 잠근 뒤 장부를 남긴다. 다른 서비스 정리와 계정 삭제는 [WithdrawalWorker]가 한다.
 */
@Service
class WithdrawalService(
    private val jdbc: JdbcTemplate,
    private val tokens: TokenService,
    private val worker: WithdrawalWorker,
    private val properties: AuthProperties,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    /** ops 주소가 비어 있으면 대상에서 뺀다. ops에 받는 API가 없는 동안 탈퇴가 끝나지 않는 것을 막는다. */
    private val targets: List<WithdrawalTarget> = buildList {
        add(WithdrawalTarget.AUTH_REDIS)
        add(WithdrawalTarget.CHAT)
        add(WithdrawalTarget.CONTENT)
        if (properties.opsServiceUrl.isNotBlank()) add(WithdrawalTarget.OPS)
    }

    fun accept(userId: UUID) {
        val requestId = transaction.execute { lockAccountAndRecord(userId) }!!
        // 토큰을 끊은 것을 확인하기 전에는 접수 성공으로 답하지 않는다(ERD v1.1). 실패하면 503이고, 장부가 남아 작업자가 다시 끊는다.
        tokens.revokeAll(userId)
        jdbc.update(
            "update auth.withdrawal_targets set status = 'COMPLETED', completed_at = ?, lease_until = null, next_attempt_at = null " +
                "where request_id = ? and target_service = 'AUTH_REDIS' and status <> 'COMPLETED'",
            Timestamp.from(clock.instant()), requestId,
        )
        worker.kick()
    }

    /** 계정 잠금과 장부 생성을 한 트랜잭션에 둔다. 이미 탈퇴 중이면 진행 중인 요청을 그대로 쓴다. */
    private fun lockAccountAndRecord(userId: UUID): UUID {
        val status = jdbc.queryForList("select status from auth.accounts where user_id = ? for update", String::class.java, userId).firstOrNull()
            ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        if (status == AccountStatus.WITHDRAWING) {
            return jdbc.queryForObject(
                "select request_id from auth.withdrawal_requests where user_id = ? and status = 'PROCESSING'", UUID::class.java, userId,
            )!!
        }
        val now = Timestamp.from(clock.instant())
        val requestId = Secrets.uuidV7()
        jdbc.update(
            "update auth.accounts set status = ?, auth_version = auth_version + 1, updated_at = ? where user_id = ?",
            AccountStatus.WITHDRAWING, now, userId,
        )
        jdbc.update("insert into auth.withdrawal_requests (request_id, user_id, status, requested_at) values (?, ?, 'PROCESSING', ?)", requestId, userId, now)
        targets.forEach {
            jdbc.update("insert into auth.withdrawal_targets (request_id, target_service) values (?, ?)", requestId, it.name)
        }
        return requestId
    }
}
