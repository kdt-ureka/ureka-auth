package com.ureka.auth.withdrawal

import com.ureka.auth.config.AuthProperties
import com.ureka.auth.token.TokenService
import com.ureka.common.REQUEST_ID_KEY
import com.ureka.common.currentRequestId
import com.ureka.common.newRequestId
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors

private data class Claimed(val requestId: UUID, val target: WithdrawalTarget, val attempt: Int)

/**
 * 탈퇴 장부를 보고 정리를 끝까지 민다 (INT-USER-001, ERD v1.1).
 *
 * 1. 보낼 차례인 대상을 잠깐의 트랜잭션으로 집는다(claim). 집으면서 lease를 건다.
 * 2. 트랜잭션 밖에서 대상 서비스를 부른다. 부르는 동안 DB 잠금을 잡지 않는다.
 * 3. 성공하면 COMPLETED, 실패하면 RETRY_WAIT으로 두고 다음 시도 시각을 뒤로 민다. 탈퇴 자체를 되돌리지 않는다.
 * 4. 모든 대상이 끝난 요청은 계정을 지우고 장부를 닫은 뒤 장부도 지운다.
 *
 * 작업자가 호출 도중 멈추면 lease가 지난 뒤 다른 실행이 같은 대상을 다시 집는다. 받는 쪽이 같은 요청을 다시 받아도 되므로 안전하다.
 * 먼저 집었던 쪽이 뒤늦게 돌아와도 결과를 쓰지 못한다(attempt_count로 자기가 집은 것인지 확인한다).
 */
@Component
class WithdrawalWorker(
    private val jdbc: JdbcTemplate,
    private val tokens: TokenService,
    private val cleanup: SubjectCleanupClient,
    private val properties: AuthProperties,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val settings = properties.withdrawal
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "withdrawal-worker").apply { isDaemon = true } }

    @Scheduled(fixedDelayString = "\${ureka.auth.withdrawal.poll-interval:5s}")
    fun scheduled() {
        if (settings.workerEnabled) runSafely(newRequestId())
    }

    /** 접수 직후 기다리지 않고 한 번 돌린다. 요청 스레드는 붙잡지 않는다. 탈퇴 요청의 ID를 이어 써서 다음 서비스 로그와 이어지게 한다. */
    fun kick() {
        val requestId = currentRequestId() ?: newRequestId()
        if (settings.workerEnabled) executor.execute { runSafely(requestId) }
    }

    @PreDestroy
    fun stop() = executor.shutdown()

    /** 요청 밖에서 도는 작업이라 실행 한 번에 요청 ID 하나를 쓴다. 이 실행의 로그와 내부 호출이 같은 ID로 묶인다. */
    private fun runSafely(requestId: String) {
        MDC.put(REQUEST_ID_KEY, requestId)
        try {
            runOnce()
        } catch (e: RuntimeException) {
            // DB나 Redis가 잠깐 안 되는 경우다. 장부가 남아 있으니 다음 주기에 이어서 한다.
            log.warn("탈퇴 정리 작업 실패: {}", e.javaClass.simpleName)
        } finally {
            MDC.remove(REQUEST_ID_KEY)
        }
    }

    /** 지금 할 수 있는 일을 모두 한다. 처리한 대상 수를 돌려준다. */
    fun runOnce(): Int {
        var handled = 0
        while (true) {
            val batch = claim()
            if (batch.isEmpty()) break
            batch.forEach(::process)
            handled += batch.size
        }
        finalizeFinished()
        purgeCompleted()
        return handled
    }

    private fun claim(): List<Claimed> {
        val now = clock.instant()
        return transaction.execute {
            jdbc.query(
                """
                update auth.withdrawal_targets t
                   set status = 'PROCESSING', attempt_count = t.attempt_count + 1, last_attempted_at = ?, lease_until = ?
                  from (
                        select request_id, target_service from auth.withdrawal_targets
                         where (status in ('PENDING', 'RETRY_WAIT') and (next_attempt_at is null or next_attempt_at <= ?))
                            or (status = 'PROCESSING' and lease_until <= ?)
                         order by next_attempt_at nulls first
                         limit ?
                           for update skip locked
                       ) due
                 where t.request_id = due.request_id and t.target_service = due.target_service
                returning t.request_id, t.target_service, t.attempt_count
                """.trimIndent(),
                { rs, _ -> Claimed(rs.getObject(1, UUID::class.java), WithdrawalTarget.valueOf(rs.getString(2)), rs.getInt(3)) },
                Timestamp.from(now), Timestamp.from(now.plus(settings.lease)), Timestamp.from(now), Timestamp.from(now), settings.batchSize,
            )
        }!!
    }

    private fun process(claimed: Claimed) {
        // 묶음으로 집어 차례로 보내므로 뒤쪽 대상은 기다리는 동안 lease를 써 버린다. 보내기 직전에 lease를 새로 건다.
        // 그사이 다른 실행이 다시 집었다면(attempt_count가 달라졌다면) 이 대상은 이제 그쪽 것이므로 보내지 않는다.
        val stillMine = jdbc.update(
            "update auth.withdrawal_targets set lease_until = ? " +
                "where request_id = ? and target_service = ? and status = 'PROCESSING' and attempt_count = ?",
            Timestamp.from(clock.instant().plus(settings.lease)), claimed.requestId, claimed.target.name, claimed.attempt,
        ) == 1
        if (!stillMine) return
        val error = try {
            send(claimed)
        } catch (e: RuntimeException) {
            log.warn("{} 탈퇴 정리 실패: {}", claimed.target, e.javaClass.simpleName)
            "INTERNAL_ERROR"
        }
        val now = clock.instant()
        // attempt_count는 집을 때마다 1씩 늘어 "이번에 집은 표"가 된다. 호출 중 lease가 끝나 다른 실행이 다시 집었다면
        // 값이 달라져 아래 UPDATE가 아무 행도 바꾸지 않는다. 늦게 돌아온 결과가 새로 집은 쪽의 상태를 덮지 않는다.
        if (error == null) {
            jdbc.update(
                "update auth.withdrawal_targets set status = 'COMPLETED', completed_at = ?, lease_until = null, next_attempt_at = null, last_error_code = null " +
                    "where request_id = ? and target_service = ? and status = 'PROCESSING' and attempt_count = ?",
                Timestamp.from(now), claimed.requestId, claimed.target.name, claimed.attempt,
            )
        } else {
            jdbc.update(
                "update auth.withdrawal_targets set status = 'RETRY_WAIT', next_attempt_at = ?, lease_until = null, last_error_code = ? " +
                    "where request_id = ? and target_service = ? and status = 'PROCESSING' and attempt_count = ?",
                Timestamp.from(now.plus(backoff(claimed.attempt))), error, claimed.requestId, claimed.target.name, claimed.attempt,
            )
        }
    }

    /** 성공하면 null. */
    private fun send(claimed: Claimed): String? {
        val subject = jdbc.query(
            "select r.user_id, a.actor_id from auth.withdrawal_requests r join auth.actors a on a.user_id = r.user_id where r.request_id = ?",
            { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) },
            claimed.requestId,
        ).firstOrNull() ?: return "SUBJECT_MISSING"
        val (userId, actorId) = subject
        return when (claimed.target) {
            WithdrawalTarget.AUTH_REDIS -> {
                tokens.revokeAll(userId)
                null
            }
            WithdrawalTarget.CHAT -> cleanup.cleanup("chat", properties.chatServiceUrl, claimed.requestId, userId, actorId)
            WithdrawalTarget.CONTENT -> cleanup.cleanup("content", properties.contentServiceUrl, claimed.requestId, userId, actorId)
            WithdrawalTarget.OPS -> cleanup.cleanup("ops", properties.opsServiceUrl, claimed.requestId, userId, actorId)
        }
    }

    /** 10초, 20초, 40초 … 로 늘리고 retryMax에서 멈춘다. */
    private fun backoff(attempt: Int): Duration {
        val shift = (attempt - 1).coerceIn(0, 20)
        val delay = settings.retryBase.multipliedBy(1L shl shift)
        return if (delay > settings.retryMax) settings.retryMax else delay
    }

    /** 모든 대상이 끝난 요청의 계정을 지우고 장부를 닫는다. 한 요청씩 짧은 트랜잭션으로 한다. */
    private fun finalizeFinished() {
        val finished = jdbc.queryForList(
            "select r.request_id from auth.withdrawal_requests r where r.status = 'PROCESSING' " +
                "and not exists (select 1 from auth.withdrawal_targets t where t.request_id = r.request_id and t.status <> 'COMPLETED')",
            UUID::class.java,
        )
        finished.forEach { requestId ->
            transaction.executeWithoutResult {
                val userId = jdbc.queryForList(
                    "select user_id from auth.withdrawal_requests where request_id = ? and status = 'PROCESSING' for update skip locked",
                    UUID::class.java, requestId,
                ).firstOrNull() ?: return@executeWithoutResult
                val now = Timestamp.from(clock.instant())
                // 계정을 지우면 actor·동의·역할이 함께 지워진다(FK CASCADE). 이메일 인증 기록은 이메일로 묶여 있어 따로 지운다.
                // 이메일 인증 기록은 일반 가입의 것이다. 같은 이메일의 일반 계정 것을 소셜 계정 탈퇴가 지우면 안 된다.
                jdbc.update("delete from auth.email_verifications where email = (select email from auth.accounts where user_id = ? and provider = 'LOCAL')", userId)
                jdbc.update("delete from auth.accounts where user_id = ?", userId)
                jdbc.update(
                    "update auth.withdrawal_requests set user_id = null, status = 'COMPLETED', completed_at = ?, purge_after = ? where request_id = ?",
                    now, now, requestId,
                )
            }
        }
    }

    /** 끝난 장부는 더 둘 이유가 없어 바로 지운다(purge_after = completed_at). 대상 행은 FK CASCADE로 같이 지워진다. */
    private fun purgeCompleted() {
        jdbc.update("delete from auth.withdrawal_requests where status = 'COMPLETED' and purge_after <= ?", Timestamp.from(clock.instant()))
    }
}
