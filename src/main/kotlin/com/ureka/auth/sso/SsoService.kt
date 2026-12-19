package com.ureka.auth.sso

import com.ureka.auth.account.Account
import com.ureka.auth.account.AccountRepository
import com.ureka.auth.account.AccountStatus
import com.ureka.auth.account.SignupResult
import com.ureka.auth.account.SignupService
import com.ureka.auth.account.SocialSignupRequest
import com.ureka.auth.ratelimit.IpRateLimiter
import com.ureka.auth.token.IssuedTokens
import com.ureka.auth.token.TokenService
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.InputRules
import com.ureka.common.Secrets
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.web.util.UriComponentsBuilder
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64

/** 브라우저를 프론트로 돌려보낼 때 error 쿼리에 싣는 값. 뜻과 프론트 처리는 docs/sso-integration-guide.md에 있다. */
enum class SsoError {
    SSO_ACCESS_DENIED,
    SSO_INVALID_STATE,
    SSO_PROVIDER_ERROR,
    SSO_PROVIDER_UNAVAILABLE,
    SSO_ACCOUNT_UNAVAILABLE,
    SSO_TEMPORARILY_UNAVAILABLE,
    SSO_RATE_LIMITED,
}

class SsoException(val error: SsoError) : RuntimeException(error.name)

data class SsoAuthorization(val url: String, val state: String) {
    override fun toString() = "SsoAuthorization(state=***)"
}

sealed interface SsoResult {
    /** 이미 가입을 끝낸 회원이다. */
    data class Login(val tokens: IssuedTokens) : SsoResult

    /** 처음 왔거나 가입을 끝내지 않았다. 티켓으로 닉네임과 약관 동의를 받아 가입을 끝낸다. */
    data class SignupRequired(val ticket: String) : SsoResult {
        override fun toString() = "SignupRequired(ticket=***)"
    }
}

@Service
class SsoService(
    private val properties: SsoProperties,
    private val client: SsoClient,
    private val store: SsoStore,
    private val accounts: AccountRepository,
    private val signups: SignupService,
    private val tokens: TokenService,
    private val clock: Clock,
    private val limiter: IpRateLimiter,
    private val meters: MeterRegistry,
) {
    fun provider(key: String): SsoProvider = SsoProvider.of(key) ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)

    /** 제공자 로그인 화면의 주소를 만든다. state는 Redis와 브라우저 쿠키 양쪽에 두고 돌아올 때 맞춰 본다. */
    fun authorize(provider: SsoProvider, clientIp: String): SsoAuthorization {
        val config = config(provider)
        // 콜백은 여기서 만든 state가 있어야 제공자를 부르므로, 시작 횟수를 막으면 콜백의 제공자 호출과 계정 생성도 함께 묶인다.
        if (!withinLimit("authorize", clientIp)) throw SsoException(SsoError.SSO_RATE_LIMITED)
        val state = Secrets.randomToken()
        val codeVerifier = if (provider.pkce) Secrets.randomToken() else null
        store.saveState(state, PendingLogin(provider, codeVerifier))

        val url = UriComponentsBuilder.fromUriString(config.authorizeUri)
            .queryParam("response_type", "code")
            .queryParam("client_id", config.clientId)
            .queryParam("redirect_uri", redirectUri(provider))
            .queryParam("state", state)
        if (config.scope.isNotBlank()) url.queryParam("scope", config.scope)
        if (codeVerifier != null) url.queryParam("code_challenge", challenge(codeVerifier)).queryParam("code_challenge_method", "S256")
        return SsoAuthorization(url.encode().build().toUriString(), state)
    }

    /**
     * 제공자가 브라우저를 돌려보낸 뒤 불린다. cookieState는 로그인을 시작한 브라우저만 갖고 있어서,
     * 남이 만든 링크로 들어온 요청(다른 사람 계정으로 로그인시키는 공격)을 걸러낸다.
     */
    fun callback(provider: SsoProvider, code: String?, state: String?, cookieState: String?, error: String?): SsoResult {
        if (state.isNullOrBlank() || cookieState == null || !Secrets.constantEquals(state, cookieState)) throw SsoException(SsoError.SSO_INVALID_STATE)
        val pending = store.takeState(state)?.takeIf { it.provider == provider } ?: throw SsoException(SsoError.SSO_INVALID_STATE)
        if (error == "access_denied") throw SsoException(SsoError.SSO_ACCESS_DENIED)
        if (error != null || code.isNullOrBlank()) throw SsoException(SsoError.SSO_PROVIDER_ERROR)

        val config = config(provider)
        val accessToken = client.accessToken(provider, config, code, redirectUri(provider), state, pending.codeVerifier)
        val account = resolve(provider, client.user(provider, config, accessToken))
        return when (account.status) {
            AccountStatus.ACTIVE -> SsoResult.Login(tokens.login(account.id))
            AccountStatus.PENDING_SIGNUP -> SsoResult.SignupRequired(Secrets.randomToken().also { store.saveTicket(it, account.id) })
            else -> throw SsoException(SsoError.SSO_ACCOUNT_UNAVAILABLE)
        }
    }

    fun completeSignup(ticket: String?, request: SocialSignupRequest, clientIp: String): SignupResult {
        if (ticket.isNullOrBlank()) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        if (!withinLimit("signup", clientIp)) throw ApiException(ErrorCode.RATE_LIMITED)
        val userId = store.findTicket(ticket) ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        // 스위치를 끄면 이미 받아 둔 티켓으로도 가입을 끝내지 못한다. 없는 계정이면 아래에서 401이 된다.
        accounts.findById(userId).ifPresent { if (!isUsable(it.provider)) throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE) }
        val result = signups.completeSocial(userId, request) ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        store.deleteTicket(ticket)
        return result
    }

    private fun withinLimit(step: String, clientIp: String): Boolean =
        limiter.tryCount("auth:sso:ip:$step", clientIp, properties.limit.ipPerMinute, properties.limit.ipPerDay)
            .also { if (!it) meters.counter("auth.sso.limit.rejected", "step", step).increment() }

    private fun isUsable(provider: String) = properties.providers[provider.lowercase()]?.usable == true

    private fun config(provider: SsoProvider): SsoProperties.Client =
        properties.providers[provider.key]?.takeIf { it.usable } ?: throw SsoException(SsoError.SSO_PROVIDER_UNAVAILABLE)

    private fun redirectUri(provider: SsoProvider) = "${properties.redirectBaseUrl.trimEnd('/')}/api/auth/v1/sso/${provider.key}/callback"

    private fun challenge(codeVerifier: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII)))

    /** 같은 (제공자, 사용자 ID)는 계정이 하나다. 처음이면 가입 대기 계정을 만들고, 다시 오면 그 계정을 이어 쓴다. */
    private fun resolve(provider: SsoProvider, user: SsoUser): Account {
        accounts.findByProviderAndProviderSubject(provider.name, user.subject)?.let { return it }
        val now = clock.instant()
        val created = Account(
            id = Secrets.uuidV7(),
            provider = provider.name,
            providerSubject = user.subject,
            username = null,
            // 같은 이메일의 다른 계정과 합치지 않는다. 형식이 틀리면 버린다.
            email = user.email?.let(InputRules::normalizeEmail)?.takeIf(InputRules::isValidEmail),
            passwordHash = null,
            nickname = null,
            // 우리가 직접 확인한 이메일이 아니므로 채우지 않는다.
            emailVerifiedAt = null,
            status = AccountStatus.PENDING_SIGNUP,
            createdAt = now,
            updatedAt = now,
        )
        return try {
            accounts.saveAndFlush(created)
        } catch (e: DataIntegrityViolationException) {
            // 같은 사용자의 콜백이 동시에 두 번 오면 한쪽은 유일 제약에 걸린다. 먼저 만들어진 계정을 쓴다.
            accounts.findByProviderAndProviderSubject(provider.name, user.subject) ?: throw e
        }
    }
}
