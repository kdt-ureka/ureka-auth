package com.ureka.auth.account

import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.InputRules
import com.ureka.auth.email.EmailVerificationRepository
import com.ureka.auth.token.TokenService
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

@Service
class AccountService(
    private val accounts: AccountRepository,
    private val verifications: EmailVerificationRepository,
    private val tokens: TokenService,
    private val actorData: ActorDataClient,
    private val encoder: PasswordEncoder,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    // 없는 계정도 같은 시간이 걸리도록 비교에 쓰는 고정 해시.
    private val dummyHash: String = encoder.encode("timing-equalizer")!!

    fun authenticate(rawLoginId: String?, password: String?): Account {
        val loginId = rawLoginId?.trim().orEmpty()
        if (loginId.isEmpty()) throw ApiException.invalid("loginId", "REQUIRED")
        if (password.isNullOrEmpty()) throw ApiException.invalid("password", "REQUIRED")
        val account = if (isStorable(loginId)) find(loginId) else null
        val matched = encoder.matches(password, account?.passwordHash ?: dummyHash)
        return account?.takeIf { matched } ?: throw ApiException(ErrorCode.AUTH_INVALID_CREDENTIALS)
    }

    /** @가 있으면 이메일, 없으면 아이디다. 아이디 규칙에 @가 없어서 겹치지 않는다. */
    private fun find(loginId: String): Account? =
        if ('@' in loginId) accounts.findByEmail(InputRules.normalizeEmail(loginId)) else accounts.findByUsername(loginId)

    /** NUL과 짝 없는 서로게이트는 드라이버 오류가 되어 503으로 나간다. 저장될 수 없는 값이니 없는 계정으로 본다. */
    private fun isStorable(value: String) = '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)

    fun get(userId: UUID): Account = accounts.findById(userId).orElseThrow { ApiException(ErrorCode.AUTH_UNAUTHORIZED) }

    fun updateNickname(userId: UUID, raw: String?): Account {
        val nickname = InputRules.normalizeNickname(raw ?: throw ApiException.invalid("nickname", "REQUIRED"))
        if (!InputRules.isValidNickname(nickname)) throw ApiException.invalid("nickname", "INVALID_FORMAT")
        val duplicate = ApiException(ErrorCode.USER_NICKNAME_DUPLICATED)
        return try {
            transaction.execute {
                if (accounts.nicknameTakenByOther(nickname, userId)) throw duplicate
                val account = get(userId)
                account.nickname = nickname
                account.updatedAt = clock.instant()
                accounts.saveAndFlush(account)
            }!!
        } catch (_: DataIntegrityViolationException) {
            throw duplicate
        }
    }

    /** 다른 서비스를 먼저 지운다. 실패하면 계정과 토큰이 남아 있어서 같은 요청으로 다시 시도할 수 있다. */
    fun withdraw(userId: UUID) {
        get(userId)
        actorData.delete(userId)
        transaction.executeWithoutResult {
            val account = get(userId)
            verifications.deleteByEmail(account.email)
            accounts.delete(account)
            accounts.flush()
            // DB 삭제가 확정되기 직전에 폐기해서, 실패해도 토큰이 살아남는 쪽으로 끝나지 않게 한다.
            tokens.revokeAll(userId)
        }
        // 첫 삭제와 폐기 사이에 저장된 쓰기를 지운다. 폐기 뒤에는 다른 서비스가 새 쓰기를 거부한다.
        actorData.deleteBestEffort(userId)
    }
}
