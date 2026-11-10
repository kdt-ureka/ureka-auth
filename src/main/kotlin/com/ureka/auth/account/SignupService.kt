package com.ureka.auth.account

import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorDetail
import com.ureka.common.InputRules
import com.ureka.common.Requests
import com.ureka.common.Secrets
import com.ureka.auth.email.EmailVerification
import com.ureka.auth.email.EmailVerificationRepository
import com.ureka.auth.email.VerificationStatus
import com.ureka.auth.token.IssuedTokens
import com.ureka.auth.token.TokenService
import org.hibernate.exception.ConstraintViolationException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

data class Agreement(val termId: String? = null, val agreed: Boolean? = null)

private data class Consent(val termVersionId: UUID, val agreed: Boolean)

data class SignupRequest(
    val username: String? = null,
    val nickname: String? = null,
    val password: String? = null,
    val email: String? = null,
    val emailVerificationToken: String? = null,
    val agreements: List<Agreement>? = null,
) {
    override fun toString() = "SignupRequest(username=$username, email=$email, nickname=$nickname, password=***, emailVerificationToken=***)"
}

data class SignupResult(val account: Account, val tokens: IssuedTokens)

@Service
class SignupService(
    private val accounts: AccountRepository,
    private val verifications: EmailVerificationRepository,
    private val terms: TermService,
    private val tokens: TokenService,
    private val jdbc: JdbcTemplate,
    private val encoder: PasswordEncoder,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    fun signup(request: SignupRequest): SignupResult {
        val username = request.username ?: throw ApiException.invalid("username", "REQUIRED")
        if (!InputRules.isValidUsername(username)) throw ApiException.invalid("username", "INVALID_FORMAT")
        val email = InputRules.normalizeEmail(request.email ?: throw ApiException.invalid("email", "REQUIRED"))
        if (!InputRules.isValidEmail(email)) throw ApiException.invalid("email", "INVALID_FORMAT")
        val password = request.password ?: throw ApiException.invalid("password", "REQUIRED")
        if (!InputRules.isValidPassword(password)) throw ApiException.invalid("password", "INVALID_FORMAT")
        val nickname = InputRules.normalizeNickname(request.nickname ?: throw ApiException.invalid("nickname", "REQUIRED"))
        if (!InputRules.isValidNickname(nickname)) throw ApiException.invalid("nickname", "INVALID_FORMAT")
        val proof = request.emailVerificationToken?.takeIf { it.isNotBlank() }
            ?: throw ApiException.invalid("emailVerificationToken", "REQUIRED")
        val agreements = request.agreements ?: throw ApiException.invalid("agreements", "REQUIRED")
        if (agreements.any { it.termId == null || it.agreed == null }) throw ApiException.invalid("agreements", "REQUIRED")
        val consents = agreements.map { Consent(Requests.bodyId(it.termId, "agreements"), it.agreed!!) }
        if (consents.map { it.termVersionId }.toSet().size != consents.size) throw ApiException.invalid("agreements", "DUPLICATE_TERM")

        // BCrypt는 비싸므로 잠금 없이 증명부터 거른다. 확정 검사는 트랜잭션 안에서 잠금과 함께 다시 한다.
        requireUsable(verifications.findByProofTokenHash(Secrets.sha256(proof)), email)
        val passwordHash = encoder.encode(password)!!
        return try {
            transaction.execute { create(username, email, passwordHash, nickname, proof, consents) }!!
        } catch (e: DataIntegrityViolationException) {
            throw ApiException(ErrorCode.AUTH_DUPLICATED_VALUE, listOf(ErrorDetail(conflictField(e), "DUPLICATE")))
        }
    }

    fun isAvailable(field: String?, value: String?): Boolean = when (field) {
        "USERNAME" -> isUsernameAvailable(value ?: throw ApiException.invalid("value", "REQUIRED"))
        "NICKNAME" -> isNicknameAvailable(value ?: throw ApiException.invalid("value", "REQUIRED"))
        else -> throw ApiException.invalid("field", "INVALID_VALUE")
    }

    private fun isUsernameAvailable(username: String): Boolean {
        if (!InputRules.isValidUsername(username)) throw ApiException.invalid("value", "INVALID_FORMAT")
        return !accounts.existsByUsername(username)
    }

    private fun isNicknameAvailable(value: String): Boolean {
        val nickname = InputRules.normalizeNickname(value)
        if (!InputRules.isValidNickname(nickname)) throw ApiException.invalid("value", "INVALID_FORMAT")
        return !accounts.existsByNicknameIgnoreCase(nickname)
    }

    private fun create(username: String, email: String, passwordHash: String, nickname: String, proof: String, consents: List<Consent>): SignupResult {
        val verification = consumableProof(email, proof)
        requireCurrentTerms(consents)
        if (accounts.existsByEmail(email)) throw duplicate("email")
        if (accounts.existsByUsername(username)) throw duplicate("username")
        if (accounts.existsByNicknameIgnoreCase(nickname)) throw duplicate("nickname")

        val now = clock.instant()
        val account = accounts.saveAndFlush(
            Account(Secrets.uuidV7(), username, email, passwordHash, nickname, verification.verifiedAt!!, now, now),
        )
        jdbc.update("insert into auth.user_roles (user_id, role) values (?, 'USER')", account.id)
        // 회원의 actor_id는 user_id와 다른 값이다(ERD v1.1). 토큰 발급이 이 행을 읽는다.
        jdbc.update("insert into auth.actors (actor_id, kind, user_id, created_at) values (?, 'MEMBER', ?, ?)", Secrets.uuidV7(), account.id, Timestamp.from(now))
        consents.forEach {
            jdbc.update(
                "insert into auth.user_consents (consent_id, user_id, term_version_id, agreed) values (?, ?, ?, ?)",
                Secrets.uuidV7(), account.id, it.termVersionId, it.agreed,
            )
        }
        verification.consumedAt = now
        verification.consumedUserId = account.id
        verifications.saveAndFlush(verification)
        // 마지막 단계로 둬서 Redis 장애면 계정과 증명 소비가 함께 되돌아간다.
        return SignupResult(account, tokens.login(account.id))
    }

    private fun consumableProof(email: String, proof: String): EmailVerification =
        requireUsable(verifications.findByProofForUpdate(Secrets.sha256(proof)), email)

    private fun requireUsable(verification: EmailVerification?, email: String): EmailVerification {
        val usable = verification != null &&
            verification.email == email &&
            verification.status == VerificationStatus.VERIFIED &&
            verification.consumedAt == null &&
            clock.instant() < verification.expiresAt
        if (!usable) throw ApiException(ErrorCode.AUTH_EMAIL_NOT_VERIFIED, listOf(ErrorDetail("emailVerificationToken", "INVALID")))
        return verification!!
    }

    private fun requireCurrentTerms(consents: List<Consent>) {
        val current = terms.current()
        // 약관 데이터가 빠졌을 때 동의 없이 계정이 만들어지면 안 된다.
        if (current.none { it.required }) throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        val currentIds = current.map { it.termId }.toSet()
        if (consents.any { it.termVersionId !in currentIds }) throw ApiException(ErrorCode.AUTH_TERM_VERSION_CHANGED)
        val agreed = consents.filter { it.agreed }.map { it.termVersionId }.toSet()
        if (current.any { it.required && it.termId !in agreed }) throw ApiException.invalid("agreements", "REQUIRED_TERM")
    }

    private fun duplicate(field: String) = ApiException(ErrorCode.AUTH_DUPLICATED_VALUE, listOf(ErrorDetail(field, "DUPLICATE")))

    private fun conflictField(e: DataIntegrityViolationException): String {
        val violation = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<ConstraintViolationException>().firstOrNull()
        return CONFLICT_FIELDS[violation?.constraintName] ?: throw e
    }

    private companion object {
        val CONFLICT_FIELDS = mapOf(
            "accounts_email_key" to "email",
            "accounts_username_key" to "username",
            "accounts_nickname_key" to "nickname",
            "auth_accounts_nickname_lower_idx" to "nickname",
        )
    }
}
