package com.ureka.auth.token

import com.ureka.auth.config.AuthProperties
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

const val REFRESH_COOKIE = "refreshToken"

@Component
class RefreshCookie(private val properties: AuthProperties, private val clock: Clock) {
    fun issue(token: String, expiresAt: Instant): HttpHeaders =
        header(token, Duration.between(clock.instant(), expiresAt))

    fun clear(): HttpHeaders = header("", Duration.ZERO)

    private fun header(value: String, maxAge: Duration): HttpHeaders {
        val cookie = ResponseCookie.from(REFRESH_COOKIE, value)
            .httpOnly(true)
            .secure(properties.cookieSecure)
            .sameSite("Lax")
            .path("/api/auth/v1")
            .maxAge(maxAge)
            .build()
        return HttpHeaders().apply { add(HttpHeaders.SET_COOKIE, cookie.toString()) }
    }
}
