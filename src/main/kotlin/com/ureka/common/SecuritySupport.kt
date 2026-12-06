package com.ureka.common

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.web.filter.OncePerRequestFilter
import com.fasterxml.jackson.databind.ObjectMapper

class ErrorWriter(private val mapper: ObjectMapper) : AuthenticationEntryPoint {
    fun write(response: HttpServletResponse, code: ErrorCode) {
        response.status = code.status.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(mapper.writeValueAsString(ErrorResponse.of(code)))
    }

    override fun commence(request: HttpServletRequest, response: HttpServletResponse, e: AuthenticationException) =
        write(response, ErrorCode.AUTH_UNAUTHORIZED)
}

/** 보낸 Bearer는 공개 API에서도 검증한다. skipPaths는 컨트롤러가 자격을 직접 다루는 경로다. */
class AccessTokenFilter(
    private val verifier: TokenVerifier,
    private val revocation: TokenRevocationChecker,
    private val errors: ErrorWriter,
    private val skipPaths: Set<String>,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun shouldNotFilter(request: HttpServletRequest): Boolean = request.servletPath in skipPaths

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        try {
            bearerToken(request.getHeader(HttpHeaders.AUTHORIZATION))?.let(::authenticate)
        } catch (e: ApiException) {
            errors.write(response, e.code)
            return
        } catch (e: DataAccessException) {
            // 폐기 여부를 모를 때 통과시키거나 401로 내보내지 않는다.
            log.error("토큰 계열 확인 실패", e)
            errors.write(response, ErrorCode.COMMON_SERVICE_UNAVAILABLE)
            return
        }
        chain.doFilter(request, response)
    }

    private fun authenticate(token: String) {
        val actor = verifier.verify(token)
        if (actor.familyId != null && !revocation.isActive(actor.familyId)) throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
        // 이 요청의 로그 줄에 누구의 요청인지 남긴다. 요청이 끝나면 RequestIdFilter가 지운다.
        MDC.put(ACTOR_ID_KEY, actor.actorId.toString())
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken.authenticated(actor, null, emptyList())
    }
}

private val BEARER = Regex("^bearer +(\\S+)$", RegexOption.IGNORE_CASE)

/** 헤더가 없으면 null이다. 있는데 Bearer 토큰이 아니면 공개 API에서도 무시하지 않고 거부한다. */
fun bearerToken(authorization: String?): String? {
    if (authorization == null) return null
    return BEARER.find(authorization)?.groupValues?.get(1) ?: throw ApiException(ErrorCode.AUTH_UNAUTHORIZED)
}

/** 모든 서비스가 같은 무상태 보안 기본값을 쓰게 한다. 경로 권한만 서비스별로 정한다. */
fun HttpSecurity.urekaDefaults(filter: AccessTokenFilter, errors: ErrorWriter): HttpSecurity = this
    .csrf { it.disable() }
    .formLogin { it.disable() }
    .httpBasic { it.disable() }
    .logout { it.disable() }
    .headers { it.cacheControl { c -> c.disable() } }
    .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
    .exceptionHandling { it.authenticationEntryPoint(errors) }
    .addFilterBefore(filter, UsernamePasswordAuthenticationFilter::class.java)

const val INTERNAL_TOKEN_HEADER = "X-Internal-Token"

/** 서비스 간 호출을 공유 토큰으로 확인한다. 토큰이 설정되지 않았으면 /internal 경로 전체를 거부한다. */
class InternalTokenFilter(private val token: String?, private val errors: ErrorWriter) : OncePerRequestFilter() {
    // 원문 URI를 비교하면 /%69nternal 같은 인코딩 경로가 빠져나간다. 스프링 라우팅과 같은 방식으로 맞춘다.
    private val internalPaths = PathPatternRequestMatcher.withDefaults().matcher("/internal/**")

    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !internalPaths.matches(request)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val expected = token?.takeIf { it.isNotBlank() }
        val actual = request.getHeader(INTERNAL_TOKEN_HEADER)
        if (expected == null || actual == null || !Secrets.constantEquals(actual, expected)) {
            errors.write(response, ErrorCode.AUTH_UNAUTHORIZED)
            return
        }
        chain.doFilter(request, response)
    }
}

/** /internal 경로를 노출하는 서비스가 보안 설정에서 호출해 내부 토큰 검사를 켠다. */
fun HttpSecurity.urekaInternalApi(filter: InternalTokenFilter): HttpSecurity =
    addFilterBefore(filter, AccessTokenFilter::class.java)
