package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockServletContext
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import com.fasterxml.jackson.databind.json.JsonMapper
import jakarta.servlet.Filter
import java.time.Clock

@RestController
private class InternalController {
    @GetMapping("/internal/ping") fun ping() = "pong"
}

@Configuration
@EnableWebMvc
@EnableWebSecurity
private class InternalApiConfig {
    private val errors = ErrorWriter(JsonMapper.builder().build())

    @Bean fun controller() = InternalController()

    @Bean
    fun chain(http: HttpSecurity): SecurityFilterChain {
        val publicKey = "-----BEGIN PUBLIC KEY-----\n" + java.util.Base64.getMimeEncoder().encodeToString(
            java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public.encoded,
        ) + "\n-----END PUBLIC KEY-----\n"
        val access = AccessTokenFilter(
            TokenVerifier(publicKey, Clock.systemUTC()), TokenRevocationChecker(mock(StringRedisTemplate::class.java)), errors, emptySet(),
        )
        return http.urekaDefaults(access, errors)
            .urekaInternalApi(InternalTokenFilter("secret", errors))
            .authorizeHttpRequests { it.requestMatchers("/internal/**").permitAll(); it.anyRequest().authenticated() }
            .build()
    }
}

class InternalApiWiringTest {
    private val context = AnnotationConfigWebApplicationContext().apply {
        servletContext = MockServletContext()
        register(InternalApiConfig::class.java)
        refresh()
    }
    private val mvc = MockMvcBuilders.webAppContextSetup(context)
        .addFilters<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(context.getBean("springSecurityFilterChain", Filter::class.java))
        .build()

    @Test
    fun `urekaInternalApi를 쓰면 permitAll 경로도 토큰 없이는 401이다`() {
        assertEquals(401, mvc.perform(get("/internal/ping")).andReturn().response.status)
        assertEquals(401, mvc.perform(get("/internal/ping").header(INTERNAL_TOKEN_HEADER, "wrong")).andReturn().response.status)
        assertEquals(200, mvc.perform(get("/internal/ping").header(INTERNAL_TOKEN_HEADER, "secret")).andReturn().response.status)
    }
}
