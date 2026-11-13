package com.ureka.auth.config

import com.ureka.common.ErrorCode
import com.ureka.common.ErrorWriter
import com.ureka.common.INTERNAL_TOKEN_HEADER
import com.ureka.common.Secrets
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.web.filter.OncePerRequestFilter

/** 업무 API의 JWT 체인과 분리한다. observability 프로필에서만 등록한다. */
@Configuration
@Profile("observability")
class JvmMetricsSecurityConfiguration {
    @Bean
    @Order(0)
    fun metricsSecurityChain(
        http: HttpSecurity,
        errors: ErrorWriter,
        @Value("\${ureka.security.internal-token:}") token: String,
    ): SecurityFilterChain = http
        .securityMatcher(EndpointRequest.to("prometheus"))
        .csrf { it.disable() }
        .formLogin { it.disable() }
        .httpBasic { it.disable() }
        .logout { it.disable() }
        .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
        .exceptionHandling { it.authenticationEntryPoint(errors) }
        .addFilterBefore(JvmMetricsTokenFilter(token, errors), UsernamePasswordAuthenticationFilter::class.java)
        .authorizeHttpRequests {
            it.requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
            it.anyRequest().denyAll()
        }
        .build()
}

/** 빈으로 등록하지 않아 업무 API의 서블릿 필터로 중복 실행되지 않는다. */
internal class JvmMetricsTokenFilter(private val token: String, private val errors: ErrorWriter) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val actual = request.getHeader(INTERNAL_TOKEN_HEADER)
        if (token.isBlank() || actual == null || !Secrets.constantEquals(actual, token)) {
            errors.write(response, ErrorCode.AUTH_UNAUTHORIZED)
            return
        }
        chain.doFilter(request, response)
    }
}
