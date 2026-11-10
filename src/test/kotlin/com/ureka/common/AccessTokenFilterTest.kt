package com.ureka.common

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.MDC
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import com.fasterxml.jackson.databind.json.JsonMapper
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.UUID
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT

class AccessTokenFilterTest {
    private val now = Instant.parse("2026-11-04T00:00:00Z")
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val verifier = TokenVerifier(
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(keys.public.encoded) + "\n-----END PUBLIC KEY-----\n",
        Clock.fixed(now, ZoneOffset.UTC),
    )
    private val redis = mock(StringRedisTemplate::class.java)
    private val mapper = JsonMapper.builder().build()
    private val filter = AccessTokenFilter(verifier, TokenRevocationChecker(redis), ErrorWriter(mapper), emptySet())
    private val family = UUID.randomUUID()

    private fun token(): String {
        val claims = JWTClaimsSet.Builder().issuer(TokenClaims.ISSUER).subject(UUID.randomUUID().toString())
            .claim(TokenClaims.TYPE, TokenClaims.ACCESS).claim(TokenClaims.FAMILY, family.toString())
            .claim(TokenClaims.ACTOR, UUID.randomUUID().toString()).claim(TokenClaims.ROLES, listOf("USER")).issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(60))).build()
        return SignedJWT(JWSHeader(JWSAlgorithm.RS256), claims).apply { sign(RSASSASigner(keys.private)) }.serialize()
    }

    private fun run(authorization: String?): Pair<MockHttpServletResponse, Boolean> {
        val request = MockHttpServletRequest("GET", "/api/v1/open")
        authorization?.let { request.addHeader("Authorization", it) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return response to (chain.request != null)
    }

    @BeforeEach fun requestId() = MDC.put(REQUEST_ID_KEY, "req_test")

    @AfterEach
    fun clear() {
        MDC.clear()
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `헤더가 없으면 인증 없이 통과한다`() {
        val (_, passed) = run(null)
        assertTrue(passed)
    }

    @Test
    fun `소문자 bearer도 인증한다`() {
        `when`(redis.hasKey("auth:family:$family")).thenReturn(true)
        val (_, passed) = run("bearer ${token()}")
        assertTrue(passed)
        assertTrue(SecurityContextHolder.getContext().authentication!!.isAuthenticated)
    }

    @Test
    fun `Bearer가 아닌 Authorization은 공개 경로에서도 401 AUTH_UNAUTHORIZED다`() {
        val (response, passed) = run("Basic dXNlcjpwYXNz")
        assertFalse(passed)
        assertEquals(401, response.status)
        assertEquals("AUTH_UNAUTHORIZED", mapper.readTree(response.contentAsString).path("error").path("code").asText())
    }

    @Test
    fun `폐기된 계열은 401 AUTH_UNAUTHORIZED다`() {
        `when`(redis.hasKey("auth:family:$family")).thenReturn(false)
        val (response, _) = run("Bearer ${token()}")
        assertEquals("AUTH_UNAUTHORIZED", mapper.readTree(response.contentAsString).path("error").path("code").asText())
    }

    @Test
    fun `Redis 장애면 401이 아니라 요청 ID가 담긴 503 JSON이다`() {
        `when`(redis.hasKey("auth:family:$family")).thenThrow(RedisConnectionFailureException("down"))
        val (response, passed) = run("Bearer ${token()}")
        assertFalse(passed)
        assertEquals(503, response.status)
        assertTrue(response.contentType!!.startsWith("application/json"))
        val body = mapper.readTree(response.contentAsString)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", body.path("error").path("code").asText())
        assertEquals("req_test", body.path("meta").path("requestId").asText())
    }
}
