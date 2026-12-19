package com.ureka.auth.account

import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorDetail
import com.ureka.common.InputRules
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

@Service
class AccountService(
    private val accounts: AccountRepository,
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
        // 탈퇴를 접수한 계정은 삭제가 끝나기 전에도 로그인할 수 없다(MYPAGE-007). 없는 계정과 같은 응답을 준다.
        return account?.takeIf { matched && it.isActive } ?: throw ApiException(ErrorCode.AUTH_INVALID_CREDENTIALS)
    }

    /**
     * 되돌릴 수 없는 일을 하기 전에 로그인한 본인이 맞는지 다시 확인한다. 틀린 칸을 모두 알려 준다.
     * 세션은 멀쩡하므로 401이 아니라 입력 오류(400)다. 탈퇴 중인 계정도 막지 않아서, 접수 도중 503을 받은 회원이 다시 요청할 수 있다.
     */
    fun confirmIdentity(userId: UUID, rawEmail: String?, password: String?) {
        val email = InputRules.normalizeEmail(rawEmail.orEmpty())
        val missing = buildList {
            if (email.isEmpty()) add(ErrorDetail("email", "REQUIRED"))
            if (password.isNullOrEmpty()) add(ErrorDetail("password", "REQUIRED"))
        }
        if (missing.isNotEmpty()) throw ApiException(ErrorCode.COMMON_INVALID_INPUT, missing)
        val account = accounts.findById(userId).orElseThrow { ApiException(ErrorCode.AUTH_UNAUTHORIZED) }
        val mismatched = buildList {
            if (email != account.email) add(ErrorDetail("email", "MISMATCH"))
            if (!encoder.matches(password, account.passwordHash)) add(ErrorDetail("password", "MISMATCH"))
        }
        if (mismatched.isNotEmpty()) throw ApiException(ErrorCode.COMMON_INVALID_INPUT, mismatched)
    }

    /** @가 있으면 이메일, 없으면 아이디다. 아이디 규칙에 @가 없어서 겹치지 않는다. */
    private fun find(loginId: String): Account? =
        if ('@' in loginId) accounts.findByEmail(InputRules.normalizeEmail(loginId)) else accounts.findByUsername(loginId)

    /** NUL과 짝 없는 서로게이트는 드라이버 오류가 되어 503으로 나간다. 저장될 수 없는 값이니 없는 계정으로 본다. */
    private fun isStorable(value: String) = '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)

    /** 탈퇴 중인 계정은 없는 계정처럼 다룬다. */
    fun get(userId: UUID): Account =
        accounts.findById(userId).filter { it.isActive }.orElseThrow { ApiException(ErrorCode.AUTH_UNAUTHORIZED) }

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
}
