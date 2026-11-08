package com.ureka.auth.token

import com.ureka.common.ApiException
import com.ureka.common.ApiResponse
import com.ureka.common.ErrorCode
import com.ureka.common.ErrorResponse
import com.ureka.common.Secrets
import com.ureka.common.TokenVerifier
import com.ureka.common.bearerToken
import com.ureka.auth.config.AuthProperties
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant

data class TokenResponse(val accessToken: String, val expiresAt: Instant) {
    override fun toString() = "TokenResponse(expiresAt=$expiresAt, accessToken=***)"
}

@RestController
@RequestMapping("/api/auth/v1")
class TokenController(
    private val tokens: TokenService,
    private val cookie: RefreshCookie,
    private val verifier: TokenVerifier,
    private val jwt: JwtService,
    private val properties: AuthProperties,
    private val clock: Clock,
) {
    @PostMapping("/guest-tokens")
    fun guest(@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?): ResponseEntity<ApiResponse<TokenResponse>> {
        val existing = bearerToken(authorization)
        if (existing != null) {
            val actor = verifier.verify(existing)
            if (actor.isMember) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
            return ResponseEntity.ok(ApiResponse(TokenResponse(existing, actor.expiresAt)))
        }
        val expiresAt = clock.instant().plus(properties.guestTokenTtl)
        val token = jwt.issueGuest(Secrets.uuidV7(), expiresAt)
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
