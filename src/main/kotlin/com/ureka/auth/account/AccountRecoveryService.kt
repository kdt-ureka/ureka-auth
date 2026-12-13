package com.ureka.auth.account

import com.ureka.auth.email.EmailVerification
import com.ureka.auth.email.EmailVerificationRepository
import com.ureka.auth.email.VerificationStatus
import com.ureka.auth.token.TokenService
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorDetail
import com.ureka.common.InputRules
import com.ureka.common.Secrets
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

data class UsernameLookupRequest(val email: String? = null, val emailVerificationToken: String? = null) {
    override fun toString() = "UsernameLookupRequest(email=$email, emailVerificationToken=***)"
}

data class PasswordResetRequest(
    val email: String? = null,
    val emailVerificationToken: String? = null,
    val newPassword: String? = null,
) {
    override fun toString() = "PasswordResetRequest(email=$email, emailVerificationToken=***, newPassword=***)"
}

/**
 * 아이디 찾기와 비밀번호 재설정(AUTH-005).
 *
 * 둘 다 가입 때와 같은 이메일 인증(코드 발송 → 확인)을 먼저 거친다. 코드 발송은 가입 여부와 상관없이
 * 똑같이 답하므로, 메일함을 볼 수 없는 사람은 가입 여부를 알 수 없다. 계정이 없다는 404는 그 이메일의
 * 주인임을 증명한 사람에게만 나간다.
 */
@Service
class AccountRecoveryService(
    private val accounts: AccountRepository,
    private val verifications: EmailVerificationRepository,
    private val tokens: TokenService,
    private val encoder: PasswordEncoder,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    /** 증명을 소비하지 않는다. 아이디를 확인한 뒤 같은 증명으로 비밀번호를 재설정할 수 있다. */
    fun findUsername(request: UsernameLookupRequest): String {
        val email = email(request.email)
        val proof = proof(request.emailVerificationToken)
        requireUsable(verifications.findByProofTokenHash(Secrets.sha256(proof)), email)
        return activeAccount(email).username!!
    }

    fun resetPassword(request: PasswordResetRequest) {
        val email = email(request.email)
        val proof = proof(request.emailVerificationToken)
        val password = request.newPassword ?: throw ApiException.invalid("newPassword", "REQUIRED")
        if (!InputRules.isValidPassword(password)) throw ApiException.invalid("newPassword", "INVALID_FORMAT")

        // BCrypt는 비싸므로 잠금 없이 증명과 계정부터 거른다. 확정 검사는 트랜잭션 안에서 잠금과 함께 다시 한다.
        requireUsable(verifications.findByProofTokenHash(Secrets.sha256(proof)), email)
        activeAccount(email)
        val passwordHash = encoder.encode(password)!!
        transaction.executeWithoutResult {
            val verification = requireUsable(verifications.findByProofForUpdate(Secrets.sha256(proof)), email)
            val account = activeAccount(email)
            val now = clock.instant()
            account.passwordHash = passwordHash
            account.authVersion += 1
            account.updatedAt = now
            accounts.saveAndFlush(account)
            verification.consumedAt = now
            verification.consumedUserId = account.id
            verifications.saveAndFlush(verification)
            // 마지막 단계로 둬서 Redis 장애면 비밀번호 변경과 증명 소비가 함께 되돌아간다.
            tokens.revokeAll(account.id)
        }
    }

    private fun email(raw: String?): String {
        val email = InputRules.normalizeEmail(raw ?: throw ApiException.invalid("email", "REQUIRED"))
        if (!InputRules.isValidEmail(email)) throw ApiException.invalid("email", "INVALID_FORMAT")
        return email
    }

    private fun proof(raw: String?): String =
        raw?.takeIf { it.isNotBlank() } ?: throw ApiException.invalid("emailVerificationToken", "REQUIRED")

    /** 일반 계정만 찾는다. 소셜 계정은 아이디와 비밀번호가 없다. 탈퇴 중인 계정은 없는 계정처럼 다룬다. */
    private fun activeAccount(email: String): Account =
        accounts.findByProviderAndEmail(AccountProvider.LOCAL, email)?.takeIf { it.isActive } ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)

    private fun requireUsable(verification: EmailVerification?, email: String): EmailVerification {
        val usable = verification != null &&
            verification.email == email &&
            verification.status == VerificationStatus.VERIFIED &&
            verification.consumedAt == null &&
            clock.instant() < verification.expiresAt
        if (!usable) throw ApiException(ErrorCode.AUTH_EMAIL_NOT_VERIFIED, listOf(ErrorDetail("emailVerificationToken", "INVALID")))
        return verification!!
    }
}
