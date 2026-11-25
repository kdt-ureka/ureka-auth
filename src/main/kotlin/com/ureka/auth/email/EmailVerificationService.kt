package com.ureka.auth.email

import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorDetail
import com.ureka.common.InputRules
import com.ureka.common.Requests
import com.ureka.common.Secrets
import com.ureka.auth.config.AuthProperties
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class IssuedVerification(val verificationId: UUID, val expiresAt: Instant)
data class SignupProof(val emailVerificationToken: String, val expiresAt: Instant) {
    override fun toString() = "SignupProof(expiresAt=$expiresAt, emailVerificationToken=***)"
}

@Service
class EmailVerificationService(
    private val verifications: EmailVerificationRepository,
    private val sender: EmailSender,
    private val limiter: MailRateLimiter,
    private val properties: AuthProperties,
    private val transaction: TransactionTemplate,
    private val entityManager: EntityManager,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** clientIp: 요청한 쪽 IP. 주소를 바꿔 가며 보내는 것을 막는 데 쓴다 (auth#32). */
    fun issue(rawEmail: String?, clientIp: String): IssuedVerification {
        val email = InputRules.normalizeEmail(rawEmail ?: throw ApiException.invalid("email", "REQUIRED"))
        if (!InputRules.isValidEmail(email)) throw ApiException.invalid("email", "INVALID_FORMAT")

        // 막기 순서: IP 횟수(429) → 하루 전체 상한(503) → 같은 주소 60초(429). 앞의 둘은 Redis, 마지막은 DB가 센다.
        limiter.countRequest(clientIp)
        val slot = limiter.reserveDailySlot()
        try {
            return send(email)
        } catch (e: Exception) {
            // 메일이 나가지 않았으므로 하루 전체 수에서 뺀다.
            limiter.releaseDailySlot(slot)
            throw e
        }
    }

    private fun send(email: String): IssuedVerification {
        val code = Secrets.randomCode()
        val verification = transaction.execute {
            lockEmail(email)
            val now = clock.instant()
            // 발송에 실패한 요청은 메일이 나가지 않았으므로 재발송 제한에 넣지 않는다.
            val latest = verifications.findFirstByEmailAndStatusNotOrderByCreatedAtDesc(email, VerificationStatus.FAILED)
            if (latest != null && now < latest.createdAt.plus(RESEND_INTERVAL)) throw ApiException(ErrorCode.RATE_LIMITED)
            verifications.findByEmailAndStatusIn(email, OPEN_STATUSES)
                .filter { it.consumedAt == null }
                .forEach { it.status = VerificationStatus.INVALIDATED }
            val id = Secrets.uuidV7()
            verifications.save(EmailVerification(id, email, digest(id, code), now, now.plus(CODE_TTL)))
        }!!

        // 메일 전송은 외부 I/O라서 DB 잠금 밖에서 한다.
        try {
            sender.sendVerificationCode(email, code)
        } catch (e: Exception) {
            log.warn("인증 메일 발송 실패: {}", e.javaClass.simpleName)
            transaction.executeWithoutResult {
                verifications.findForUpdate(verification.id)?.status = VerificationStatus.FAILED
            }
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
        return IssuedVerification(verification.id, verification.expiresAt)
    }

    fun confirm(verificationId: String, code: String?): SignupProof {
        if (code == null) throw ApiException.invalid("code", "REQUIRED")
        if (!InputRules.isValidCode(code)) throw ApiException.invalid("code", "INVALID_FORMAT")
        val id = Requests.pathId(verificationId)

        // 실패 횟수는 오류를 돌려줄 때도 커밋해야 하므로 트랜잭션 안에서 예외를 던지지 않는다.
        val result = transaction.execute { attempt(id, code) }!!
        return result.proof ?: throw ApiException(result.error, listOf(ErrorDetail("code", result.reason)))
    }

    private fun attempt(id: UUID, code: String): Attempt {
        val verification = verifications.findForUpdate(id) ?: return Attempt.fail(ErrorCode.COMMON_NOT_FOUND, "NOT_FOUND")
        if (verification.status != VerificationStatus.PENDING) return Attempt.fail(reason = "INVALID_STATE")
        if (clock.instant() >= verification.expiresAt) return Attempt.fail(reason = "EXPIRED")
        if (!Secrets.constantEquals(verification.codeDigest, digest(id, code))) {
            verification.failedAttempts = (verification.failedAttempts + 1).toShort()
            if (verification.failedAttempts >= MAX_ATTEMPTS) verification.status = VerificationStatus.INVALIDATED
            return Attempt.fail(reason = "CODE_MISMATCH")
        }
        val proof = Secrets.randomToken()
        verification.status = VerificationStatus.VERIFIED
        verification.verifiedAt = clock.instant()
        verification.proofTokenHash = Secrets.sha256(proof)
        return Attempt(SignupProof(proof, verification.expiresAt))
    }

    private fun lockEmail(email: String) {
        entityManager.createNativeQuery("select pg_advisory_xact_lock(hashtext(:email))")
            .setParameter("email", email)
            .resultList
    }

    private fun digest(id: UUID, code: String) = Secrets.hmac(properties.codeSecret, "$id:$code")

    private data class Attempt(
        val proof: SignupProof?,
        val error: ErrorCode = ErrorCode.AUTH_EMAIL_NOT_VERIFIED,
        val reason: String = "",
    ) {
        companion object {
            fun fail(error: ErrorCode = ErrorCode.AUTH_EMAIL_NOT_VERIFIED, reason: String) = Attempt(null, error, reason)
        }
    }

    private companion object {
        val CODE_TTL: Duration = Duration.ofMinutes(5)
        val RESEND_INTERVAL: Duration = Duration.ofSeconds(60)
        val OPEN_STATUSES = listOf(VerificationStatus.PENDING, VerificationStatus.VERIFIED)
        const val MAX_ATTEMPTS = 5
    }
}
