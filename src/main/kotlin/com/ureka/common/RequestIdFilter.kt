package com.ureka.common

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import java.util.UUID

const val REQUEST_ID_HEADER = "X-Request-Id"

/** 지금 처리 중인 요청의 ID다. 내부 호출의 X-Request-Id에 그대로 넣는다. */
fun currentRequestId(): String? = MDC.get(REQUEST_ID_KEY)

fun newRequestId(): String = "req_${UUID.randomUUID()}"

private val SAFE_REQUEST_ID = Regex("^[A-Za-z0-9._-]{1,128}$")

// 몇 초마다 불려서 다른 로그를 묻는다. 요청 줄을 남기지 않는다.
private val QUIET_PATHS = setOf("/healthz", "/readyz")
private const val QUIET_PREFIX = "/actuator/"

/**
 * 요청 ID는 서버가 만든다. 바깥에서 보낸 값은 쓰지 않는다. 누구나 남의 ID와 같은 값을 보낼 수 있기 때문이다.
 * 우리 서비스끼리의 호출(`/internal` 경로이고 내부 토큰이 맞음)만 받은 ID를 이어 쓴다. 그때도 로그와 헤더에 넣기 안전한 모양만 받는다.
 * 인증 응답이 캐시되지 않게도 한다. 요청이 끝나면 로그 한 줄을 남긴다(ureka-docs `guides/로그-기준.md`).
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter(
    private val mappings: ObjectProvider<RequestMappingHandlerMapping>? = null,
    private val security: SecurityProperties? = null,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(javaClass)

    // InternalTokenFilter와 같은 방식으로 경로를 맞춘다. 원문 URI 비교는 인코딩한 경로에 속는다.
    private val internalPaths = PathPatternRequestMatcher.withDefaults().matcher("/internal/**")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val requestId = inherited(request) ?: newRequestId()
        val startedAt = System.nanoTime()
        MDC.put(REQUEST_ID_KEY, requestId)
        response.setHeader(REQUEST_ID_HEADER, requestId)
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        var failed = false
        try {
            chain.doFilter(request, response)
        } catch (e: Throwable) {
            failed = true
            throw e
        } finally {
            // 예외가 여기까지 올라오면 서버가 이 뒤에 500으로 바꾼다. 아직 바뀌기 전이라 200으로 남지 않게 한다.
            logRequest(request, if (failed && response.status < 400) 500 else response.status, startedAt)
            MDC.remove(ACTOR_ID_KEY)
            MDC.remove(REQUEST_ID_KEY)
        }
    }

    /** 검증된 내부 호출이 보낸 요청 ID다. 아니면 null이다. */
    private fun inherited(request: HttpServletRequest): String? {
        val expected = security?.internalToken?.takeIf { it.isNotBlank() } ?: return null
        val actual = request.getHeader(INTERNAL_TOKEN_HEADER) ?: return null
        if (!internalPaths.matches(request) || !Secrets.constantEquals(actual, expected)) return null
        return request.getHeader(REQUEST_ID_HEADER)?.takeIf(SAFE_REQUEST_ID::matches)
    }

    private fun logRequest(request: HttpServletRequest, status: Int, startedAt: Long) {
        val uri = request.requestURI
        if (uri in QUIET_PATHS || uri.startsWith(QUIET_PREFIX)) return
        val line = log.atInfo().addKeyValue("method", request.method)
        // 실제 경로에는 ID나 누가 친 글자가 들어 있다. 경로 틀만 남기고, 맞는 틀이 없으면 칸을 뺀다.
        pathPattern(request)?.let { line.addKeyValue("path", it) }
        line.addKeyValue("status", status)
            .addKeyValue("durationMs", (System.nanoTime() - startedAt) / 1_000_000)
            .log("요청 처리")
    }

    private fun pathPattern(request: HttpServletRequest): String? {
        matched(request)?.let { return it }
        // 보안 필터가 먼저 거절한 요청(401 등)은 컨트롤러까지 가지 않아 틀이 없다. 여기서 직접 찾는다.
        for (mapping in mappings?.orderedStream()?.toList().orEmpty()) {
            try {
                mapping.getHandler(request)
            } catch (e: Exception) {
                // 메서드가 맞지 않는 등 맞는 처리기가 없는 경우다.
            }
            matched(request)?.let { return it }
        }
        return null
    }

    private fun matched(request: HttpServletRequest): String? =
        (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) as? String)?.takeIf { it != "/**" }
}
