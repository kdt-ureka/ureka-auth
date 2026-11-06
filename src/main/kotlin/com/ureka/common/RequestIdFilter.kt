package com.ureka.common

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

const val REQUEST_ID_HEADER = "X-Request-Id"

/** 지금 처리 중인 요청의 ID다. 내부 호출의 X-Request-Id에 그대로 넣는다. */
fun currentRequestId(): String? = MDC.get(REQUEST_ID_KEY)

private val SAFE_REQUEST_ID = Regex("^[A-Za-z0-9._-]{1,128}$")

/** 받은 요청 ID를 이어 쓰고, 없거나 로그와 헤더에 그대로 넣기 위험한 값이면 새로 만든다. 인증 응답이 캐시되지 않게도 한다. */
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val requestId = request.getHeader(REQUEST_ID_HEADER)?.takeIf(SAFE_REQUEST_ID::matches) ?: "req_${UUID.randomUUID()}"
        MDC.put(REQUEST_ID_KEY, requestId)
        response.setHeader(REQUEST_ID_HEADER, requestId)
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove(REQUEST_ID_KEY)
        }
    }
}
