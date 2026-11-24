package com.ureka.auth.token

import com.ureka.common.ApiException
import com.ureka.common.ApiResponse
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorResponse
import com.ureka.common.TokenVerifier
import com.ureka.common.bearerToken
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/** 본문 없이 불러도 된다. 봇 확인이 켜져 있으면 새 비회원을 만들 때만 turnstileToken이 필요하다. */
data class GuestTokenRequest(val turnstileToken: String? = null) {
    override fun toString() = "GuestTokenRequest(turnstileToken=***)"
}

data class TokenResponse(val accessToken: String, val expiresAt: Instant) {
    override fun toString() = "TokenResponse(expiresAt=$expiresAt, accessToken=***)"
}

@RestController
@RequestMapping("/api/auth/v1")
class TokenController(
    private val tokens: TokenService,
    private val cookie: RefreshCookie,
    private val verifier: TokenVerifier,
    private val turnstile: TurnstileVerifier,
) {
    @PostMapping("/guest-tokens")
    fun guest(
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
        @RequestBody(required = false) request: GuestTokenRequest?,
    ): ResponseEntity<ApiResponse<TokenResponse>> {
        val existing = bearerToken(authorization)
        if (existing != null) {
            val actor = verifier.verify(existing)
            if (actor.isMember) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
            return ResponseEntity.ok(ApiResponse(TokenResponse(existing, actor.expiresAt)))
        }
        // 이미 가진 비회원 토큰을 돌려줄 때는 묻지 않는다. 새 actor를 만들 때만 확인한다.
        turnstile.requirePassed(request?.turnstileToken)
        val (token, expiresAt) = tokens.issueGuest()
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse(TokenResponse(token, expiresAt)))
    }

    @PostMapping("/token/refresh")
    fun refresh(@CookieValue(REFRESH_COOKIE, required = false) refreshToken: String?): ResponseEntity<ApiResponse<TokenResponse>> {
        val issued = tokens.refresh(refreshToken?.takeIf { it.isNotBlank() } ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED))
        return ResponseEntity.ok()
            .headers(cookie.issue(issued.refreshToken, issued.refreshExpiresAt))
            .body(ApiResponse(TokenResponse(issued.accessToken, issued.expiresAt)))
    }

    @PostMapping("/logout")
    fun logout(
        @CookieValue(REFRESH_COOKIE, required = false) refreshToken: String?,
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
    ): ResponseEntity<*> {
        val access = bearerToken(authorization)
        val cookieToken = refreshToken?.takeIf { it.isNotBlank() }
        if (access == null && cookieToken == null) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        if (tokens.logout(access, cookieToken)) return ResponseEntity.noContent().headers(cookie.clear()).build<Void>()
        // 모르는 쿠키는 다시 쓸 수 없으니 브라우저에서도 지운다.
        return ResponseEntity.status(ErrorCode.AUTH_UNAUTHORIZED.status).headers(cookie.clear())
            .contentType(MediaType.APPLICATION_JSON).body(ErrorResponse.of(ErrorCode.AUTH_UNAUTHORIZED))
    }
}
