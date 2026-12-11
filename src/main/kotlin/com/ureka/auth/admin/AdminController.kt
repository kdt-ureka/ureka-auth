package com.ureka.auth.admin

import com.ureka.auth.token.RefreshCookie
import com.ureka.auth.token.TokenService
import com.ureka.common.Actor
import com.ureka.common.ApiResponse
import com.ureka.common.Requests
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class AdminLoginRequest(val username: String? = null, val password: String? = null) {
    override fun toString() = "AdminLoginRequest(username=$username, password=***)"
}

data class AdminPasswordRequest(val newPassword: String? = null) {
    override fun toString() = "AdminPasswordRequest(newPassword=***)"
}

data class AdminCreateRequest(val username: String? = null, val name: String? = null, val temporaryPassword: String? = null) {
    override fun toString() = "AdminCreateRequest(username=$username, name=$name, temporaryPassword=***)"
}

data class AdminStatusRequest(val status: String? = null)

data class AdminView(val accountId: String, val username: String, val name: String, val role: String)

data class AdminLoginResponse(val admin: AdminView, val accessToken: String, val expiresAt: Instant, val passwordChangeRequired: Boolean) {
    override fun toString() = "AdminLoginResponse(admin=$admin, expiresAt=$expiresAt, passwordChangeRequired=$passwordChangeRequired, accessToken=***)"
}

data class AdminMeResponse(val admin: AdminView, val passwordChangeRequired: Boolean)

data class AdminAccountView(
    val accountId: String,
    val username: String,
    val name: String,
    val role: String,
    val status: String,
    val createdAt: Instant,
    val lastLoginAt: Instant?,
)

data class AdminAccountsResponse(val items: List<AdminAccountView>)
data class AdminAccountResponse(val account: AdminAccountView)

data class AdminCreatedResponse(val account: AdminAccountView, val temporaryPassword: String) {
    override fun toString() = "AdminCreatedResponse(account=$account, temporaryPassword=***)"
}

data class MemberCounts(val total: Long)
data class MembersResponse(val items: List<MemberRow>, val nextCursor: String?, val counts: MemberCounts)

private fun AdminAccount.view() = AdminView(id.toString(), username, name, role)
private fun AdminAccount.row() = AdminAccountView(id.toString(), username, name, role, status, createdAt, lastLoginAt)

/** 관리자 화면용 API (API-AUTH-016~023). 재발급과 로그아웃은 회원과 같은 API를 쓴다. */
@RestController
@RequestMapping("/api/auth/v1/admin")
class AdminController(
    private val admins: AdminAccountService,
    private val tokens: TokenService,
    private val cookie: RefreshCookie,
) {
    /** 회원과 같은 리프레시 쿠키를 쓴다. 그래서 같은 브라우저의 회원 로그인은 이 응답으로 덮인다. */
    @PostMapping("/login")
    fun login(@RequestBody request: AdminLoginRequest): ResponseEntity<ApiResponse<AdminLoginResponse>> {
        val admin = admins.login(request.username, request.password)
        val issued = tokens.login(admin.id)
        return ResponseEntity.ok()
            .headers(cookie.issue(issued.refreshToken, issued.refreshExpiresAt))
            .body(ApiResponse(AdminLoginResponse(admin.view(), issued.accessToken, issued.expiresAt, admin.passwordChangeRequired)))
    }

    @GetMapping("/me")
    fun me(@AuthenticationPrincipal actor: Actor) =
        admins.current(actor).let { ApiResponse(AdminMeResponse(it.view(), it.passwordChangeRequired)) }

    @PostMapping("/password")
    fun changePassword(@AuthenticationPrincipal actor: Actor, @RequestBody request: AdminPasswordRequest): ResponseEntity<Void> {
        admins.changePassword(admins.current(actor), request.newPassword)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/accounts")
    fun accounts(@AuthenticationPrincipal actor: Actor): ApiResponse<AdminAccountsResponse> {
        admins.requireSuper(actor)
        return ApiResponse(AdminAccountsResponse(admins.list().map { it.row() }))
    }

    @PostMapping("/accounts")
    fun create(@AuthenticationPrincipal actor: Actor, @RequestBody request: AdminCreateRequest): ResponseEntity<ApiResponse<AdminCreatedResponse>> {
        admins.requireSuper(actor)
        val (account, temporaryPassword) = admins.create(request.username, request.name, request.temporaryPassword)
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse(AdminCreatedResponse(account.row(), temporaryPassword)))
    }

    @PatchMapping("/accounts/{accountId}")
    fun setStatus(
        @AuthenticationPrincipal actor: Actor,
        @PathVariable accountId: String,
        @RequestBody request: AdminStatusRequest,
    ): ApiResponse<AdminAccountResponse> {
        val caller = admins.requireSuper(actor)
        return ApiResponse(AdminAccountResponse(admins.setStatus(caller, Requests.pathId(accountId), request.status).row()))
    }

    @DeleteMapping("/accounts/{accountId}")
    fun delete(@AuthenticationPrincipal actor: Actor, @PathVariable accountId: String): ResponseEntity<Void> {
        admins.delete(admins.requireSuper(actor), Requests.pathId(accountId))
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/users")
    fun members(
        @AuthenticationPrincipal actor: Actor,
        @RequestParam(required = false) query: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ): ApiResponse<MembersResponse> {
        admins.current(actor)
        val (page, total) = admins.members(query, status, limit, cursor)
        return ApiResponse(MembersResponse(page.items, page.nextCursor, MemberCounts(total)))
    }
}
