package com.ureka.auth.config

import com.ureka.common.AccessTokenFilter
import com.ureka.common.ErrorWriter
import com.ureka.common.urekaDefaults
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain

@Configuration
class SecurityConfig {
    @Bean fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    @Bean
    fun filterChain(http: HttpSecurity, filter: AccessTokenFilter, errors: ErrorWriter): SecurityFilterChain = http
        .urekaDefaults(filter, errors)
        .authorizeHttpRequests {
            it.requestMatchers(HttpMethod.POST, "/api/auth/v1/email-verifications", "/api/auth/v1/email-verifications/*/confirmation").permitAll()
            it.requestMatchers(HttpMethod.POST, "/api/auth/v1/users", "/api/auth/v1/login", "/api/auth/v1/admin/login", "/api/auth/v1/token/refresh", "/api/auth/v1/logout", "/api/auth/v1/guest-tokens").permitAll()
            it.requestMatchers(HttpMethod.POST, "/api/auth/v1/username-lookups", "/api/auth/v1/password-resets").permitAll()
            it.requestMatchers(HttpMethod.GET, "/api/auth/v1/sso/*/authorize", "/api/auth/v1/sso/*/callback").permitAll()
            it.requestMatchers(HttpMethod.POST, "/api/auth/v1/sso/signup").permitAll()
            it.requestMatchers(HttpMethod.GET, "/api/auth/v1/terms", "/api/auth/v1/terms/changes", "/api/auth/v1/account-availability", "/actuator/health/**", "/healthz", "/readyz").permitAll()
            it.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html", "/scalar").permitAll()
            it.anyRequest().authenticated()
        }
        .build()
}
