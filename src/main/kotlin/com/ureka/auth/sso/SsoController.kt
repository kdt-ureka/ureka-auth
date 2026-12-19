package com.ureka.auth.sso

import com.ureka.auth.account.AuthResponse
import com.ureka.auth.account.SocialSignupRequest
import com.ureka.auth.account.view
import com.ureka.auth.config.AuthProperties
import com.ureka.auth.token.RefreshCookie
import com.ureka.common.ApiException
import com.ureka.common.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.time.Duration

const val SSO_STATE_COOKIE = "ssoState"
const val SSO_SIGNUP_COOKIE = "ssoSignup"
private const val SSO_PATH = "/api/auth/v1/sso"

/**
 * authorize와 callback은 fetch가 아니라 브라우저가 직접 이동하는 주소다.
 * 그래서 결과를 JSON이 아니라 프론트 화면으로의 리다이렉트(result, provider, error 쿼리)로 알린다.
 */
@RestController
@RequestMapping(SSO_PATH)
class SsoController(
    private val sso: SsoService,
    private val refreshCookie: RefreshCookie,
    private val properties: SsoProperties,
    private val auth: AuthProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping("/{provider}/authorize")
    fun authorize(@PathVariable("provider") key: String, http: HttpServletRequest): ResponseEntity<Void> {
        val provider = sso.provider(key)
        return orFailure(provider) {
            val authorization = sso.authorize(provider, http.remoteAddr)
            redirect(authorization.url, cookie(SSO_STATE_COOKIE, authorization.state, properties.stateTtl))
        }
    }

    @GetMapping("/{provider}/callback")
    fun callback(
        @PathVariable("provider") key: String,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
        @CookieValue(SSO_STATE_COOKIE, required = false) cookieState: String?,
    ): ResponseEntity<Void> {
        val provider = sso.provider(key)
        return orFailure(provider) {
            when (val result = sso.callback(provider, code, state, cookieState, error)) {
                is SsoResult.Login -> redirect(
                    frontend(provider, "LOGIN"),
                    clear(SSO_STATE_COOKIE),
                    refreshCookie.issue(result.tokens.refreshToken, result.tokens.refreshExpiresAt),
                )
                is SsoResult.SignupRequired -> redirect(
                    frontend(provider, "SIGNUP_REQUIRED"),
                    clear(SSO_STATE_COOKIE),
                    cookie(SSO_SIGNUP_COOKIE, result.ticket, properties.signupTicketTtl),
                )
            }
        }
    }

    /** 소셜 가입 완료. 응답은 일반 가입(API-AUTH-006)의 201과 같다. */
    @PostMapping("/signup")
    fun signup(
        @CookieValue(SSO_SIGNUP_COOKIE, required = false) ticket: String?,
        @RequestBody request: SocialSignupRequest,
        http: HttpServletRequest,
    ): ResponseEntity<ApiResponse<AuthResponse>> {
        val result = sso.completeSignup(ticket, request, http.remoteAddr)
        return ResponseEntity.status(HttpStatus.CREATED)
            .headers(cookies(refreshCookie.issue(result.tokens.refreshToken, result.tokens.refreshExpiresAt), clear(SSO_SIGNUP_COOKIE)))
            .body(ApiResponse(AuthResponse(result.account.view(), result.tokens.accessToken, result.tokens.expiresAt, "/")))
    }

    /** 브라우저가 API 주소에 멈춰 있지 않도록, 실패도 프론트 화면으로 돌려보낸다. 없는 제공자(404)만 그대로 둔다. */
    private fun orFailure(provider: SsoProvider, action: () -> ResponseEntity<Void>): ResponseEntity<Void> = try {
        action()
    } catch (e: ApiException) {
        throw e
    } catch (e: SsoException) {
        failure(provider, e.error)
    } catch (e: RuntimeException) {
        log.error("{} 소셜 로그인 처리 실패", provider.key, e)
        failure(provider, SsoError.SSO_TEMPORARILY_UNAVAILABLE)
    }

    private fun failure(provider: SsoProvider, error: SsoError) = redirect(frontend(provider, "ERROR", error), clear(SSO_STATE_COOKIE))

    private fun frontend(provider: SsoProvider, result: String, error: SsoError? = null): String {
        val url = UriComponentsBuilder.fromUriString(properties.frontendCallbackUrl).queryParam("result", result).queryParam("provider", provider.key)
        error?.let { url.queryParam("error", it.name) }
        return url.build().toUriString()
    }

    private fun redirect(location: String, vararg setCookies: HttpHeaders): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.FOUND).location(URI.create(location)).cacheControl(CacheControl.noStore())
            .headers(cookies(*setCookies)).build()

    /** 응답 빌더의 headers()는 같은 이름의 헤더를 덮어쓴다. Set-Cookie 여러 개를 하나로 모아서 넘긴다. */
    private fun cookies(vararg headers: HttpHeaders) = HttpHeaders().apply {
        headers.forEach { each -> each[HttpHeaders.SET_COOKIE]?.forEach { add(HttpHeaders.SET_COOKIE, it) } }
    }

    private fun clear(name: String) = cookie(name, "", Duration.ZERO)

    /** 제공자에서 돌아오는 이동(다른 사이트에서 오는 GET)에도 실려야 해서 SameSite는 Lax다. */
    private fun cookie(name: String, value: String, maxAge: Duration): HttpHeaders {
        val cookie = ResponseCookie.from(name, value)
            .httpOnly(true)
            .secure(auth.cookieSecure)
            .sameSite("Lax")
            .path(SSO_PATH)
            .maxAge(maxAge)
            .build()
        return HttpHeaders().apply { add(HttpHeaders.SET_COOKIE, cookie.toString()) }
    }
}
