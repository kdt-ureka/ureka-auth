package com.ureka.auth.account

import com.ureka.common.Actor
import com.ureka.common.ApiResponse
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.auth.token.IssuedTokens
import com.ureka.auth.token.RefreshCookie
import com.ureka.auth.token.TokenService
import com.ureka.auth.withdrawal.WithdrawalService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/** 소셜 계정은 username이 null이고, 제공자가 이메일을 주지 않았으면 email도 null이다. */
data class UserView(val userId: String, val username: String?, val nickname: String, val email: String?)
data class LoginRequest(val loginId: String? = null, val password: String? = null) {
    override fun toString() = "LoginRequest(loginId=$loginId, password=***)"
}
data class AuthResponse(val user: UserView, val accessToken: String, val expiresAt: Instant, val nextPath: String) {
    override fun toString() = "AuthResponse(user=$user, expiresAt=$expiresAt, nextPath=$nextPath, accessToken=***)"
}
data class UserResponse(val user: UserView)
data class TermsResponse(val items: List<Term>)
data class TermChangesResponse(val items: List<TermChange>)
data class WithdrawalRequest(val email: String? = null, val password: String? = null) {
    override fun toString() = "WithdrawalRequest(email=***, password=***)"
}
data class ProfileRequest(val nickname: String? = null)
data class AvailabilityResponse(val field: String, val available: Boolean)
data class WithdrawalView(val status: String)
data class WithdrawalResponse(val withdrawal: WithdrawalView)

internal fun Account.view() = UserView(id.toString(), username, nickname!!, email)

@RestController
@RequestMapping("/api/auth/v1")
class AccountController(
    private val signups: SignupService,
    private val accounts: AccountService,
    private val tokens: TokenService,
    private val withdrawals: WithdrawalService,
    private val terms: TermService,
    private val cookie: RefreshCookie,
) {
    @GetMapping("/terms")
    fun terms() = ApiResponse(TermsResponse(terms.current()))

    @GetMapping("/terms/changes")
    fun termChanges(@RequestParam(required = false) after: String?) = ApiResponse(TermChangesResponse(terms.changes(after?.let(::instant))))

    @GetMapping("/account-availability")
    fun availability(@RequestParam(required = false) field: String?, @RequestParam(required = false) value: String?) =
        ApiResponse(AvailabilityResponse(field.orEmpty(), signups.isAvailable(field, value)))

    @PostMapping("/users")
    fun signup(@RequestBody request: SignupRequest) = signups.signup(request).let { authenticated(HttpStatus.CREATED, it.account, it.tokens) }

    @PostMapping("/login")
    fun login(@RequestBody request: LoginRequest) =
        accounts.authenticate(request.loginId, request.password).let { authenticated(HttpStatus.OK, it, tokens.login(it.id)) }

    @GetMapping("/users/me")
    fun me(@AuthenticationPrincipal actor: Actor) = ApiResponse(UserResponse(accounts.get(member(actor)).view()))

    @PatchMapping("/users/me")
    fun updateProfile(@AuthenticationPrincipal actor: Actor, @RequestBody request: ProfileRequest) =
        ApiResponse(UserResponse(accounts.updateNickname(member(actor), request.nickname).view()))

    @DeleteMapping("/users/me")
    /**
     * 이메일과 비밀번호로 본인인지 다시 확인한 뒤 접수만 하고 202로 답한다(API-AUTH-009).
     * 다른 서비스 정리와 계정 삭제는 뒤에서 재시도하며 끝낸다.
     */
    fun withdraw(
        @AuthenticationPrincipal actor: Actor,
        @RequestBody(required = false) request: WithdrawalRequest?,
    ): ResponseEntity<ApiResponse<WithdrawalResponse>> {
        val userId = member(actor)
        accounts.confirmIdentity(userId, request?.email, request?.password)
        withdrawals.accept(userId)
        return ResponseEntity.accepted().headers(cookie.clear()).body(ApiResponse(WithdrawalResponse(WithdrawalView("PROCESSING"))))
    }

    private fun instant(value: String): Instant =
        runCatching { Instant.parse(value) }.getOrNull() ?: throw ApiException.invalid("after", "INVALID_FORMAT")

    private fun member(actor: Actor) = actor.takeIf { it.isMember }?.id ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)

    private fun authenticated(status: HttpStatus, account: Account, issued: IssuedTokens): ResponseEntity<ApiResponse<AuthResponse>> =
        ResponseEntity.status(status)
            .headers(cookie.issue(issued.refreshToken, issued.refreshExpiresAt))
            .body(ApiResponse(AuthResponse(account.view(), issued.accessToken, issued.expiresAt, "/")))
}
