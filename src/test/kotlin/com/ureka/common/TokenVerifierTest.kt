package com.ureka.common

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.UUID

class TokenVerifierTest {
    private val now = Instant.parse("2026-11-04T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val keys = rsa()
    private val verifier = TokenVerifier(pem(keys), clock)
    private val userId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private val familyId = UUID.randomUUID()

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun pem(pair: KeyPair) =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.public.encoded) + "\n-----END PUBLIC KEY-----\n"

    private fun claims(
        issuer: String = TokenClaims.ISSUER,
        type: Any? = TokenClaims.ACCESS,
        family: UUID? = familyId,
        expires: Instant = now.plus(Duration.ofMinutes(15)),
        actor: Any? = actorId.toString(),
        roles: Any? = listOf("USER"),
        issuedAt: Instant? = now,
    ) = JWTClaimsSet.Builder().issuer(issuer).subject(userId.toString()).claim(TokenClaims.TYPE, type)
        .claim(TokenClaims.FAMILY, family?.toString()).claim(TokenClaims.ACTOR, actor).claim(TokenClaims.ROLES, roles)
        .issueTime(issuedAt?.let(Date::from)).expirationTime(Date.from(expires)).build()

    private fun guestClaims(actor: Any? = userId.toString(), family: UUID? = null) =
        claims(type = TokenClaims.GUEST, family = family, actor = actor, roles = null)

    private fun sign(claims: JWTClaimsSet, pair: KeyPair = keys): String =
        SignedJWT(JWSHeader(JWSAlgorithm.RS256), claims).apply { sign(RSASSASigner(pair.private)) }.serialize()

    private fun code(token: String) = assertThrows(ApiException::class.java) { verifier.verify(token) }.code

    @Test
    fun `정상 회원 토큰은 사용자와 계열을 돌려준다`() {
        val actor = verifier.verify(sign(claims()))
        assertEquals(userId, actor.id)
        assertEquals(familyId, actor.familyId)
        assertTrue(actor.isMember)
    }

    @Test
    fun `회원 토큰은 actor_id와 roles를 돌려준다`() {
        val actor = verifier.verify(sign(claims(roles = listOf("USER", "ADMIN"))))
        assertEquals(actorId, actor.actorId)
        assertEquals(setOf("USER", "ADMIN"), actor.roles)
    }

    @Test
    fun `비회원 토큰은 actor_id를 돌려주고 roles는 비어 있다`() {
        val actor = verifier.verify(sign(guestClaims()))
        assertEquals(userId, actor.actorId)
        assertTrue(actor.roles.isEmpty())
    }

    @Test
    fun `비회원 토큰의 actor_id가 sub와 다르면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(guestClaims(actor = UUID.randomUUID().toString()))))
    }

    @Test
    fun `비회원 토큰에 계열이 있으면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(guestClaims(family = familyId))))
    }

    @Test
    fun `비회원 토큰의 계열이 null이어도 AUTH_UNAUTHORIZED다`() {
        // 빌더는 null 클레임을 직렬화하지 않으므로 페이로드를 직접 만든다.
        val payload = guestClaims().toJSONObject() + (TokenClaims.FAMILY to null)
        val token = JWSObject(JWSHeader(JWSAlgorithm.RS256), Payload(JSONObjectUtils.toJSONString(payload)))
            .apply { sign(RSASSASigner(keys.private)) }.serialize()
        assertTrue(""""fid":null""" in String(Base64.getUrlDecoder().decode(token.split(".")[1])))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(token))
    }

    @Test
    fun `actor_id가 없거나 UUID가 아니면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(actor = null))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(actor = "not-a-uuid"))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(actor = 1))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(guestClaims(actor = null))))
    }

    @Test
    fun `회원 토큰에 roles가 없거나 문자열 배열이 아니면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(roles = null))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(roles = "ADMIN"))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(roles = listOf(1)))))
    }

    @Test
    fun `발급 시각이 없으면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(issuedAt = null))))
    }

    @Test
    fun `비회원 토큰은 계열 없이 GUEST다`() {
        val actor = verifier.verify(sign(guestClaims()))
        assertEquals(ActorType.GUEST, actor.type)
        assertFalse(actor.isMember)
        assertNull(actor.familyId)
    }

    @Test
    fun `서명을 바꾸면 AUTH_UNAUTHORIZED다`() {
        val parts = sign(claims()).split(".")
        val flipped = Base64.getUrlDecoder().decode(parts[2]).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code("${parts[0]}.${parts[1]}.${Base64.getUrlEncoder().withoutPadding().encodeToString(flipped)}"))
    }

    @Test
    fun `내용을 바꾸면 AUTH_UNAUTHORIZED다`() {
        val parts = sign(claims()).split(".")
        val forged = Base64URL.encode(claims(family = UUID.randomUUID()).toString()).toString()
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code("${parts[0]}.$forged.${parts[2]}"))
    }

    @Test
    fun `alg none 토큰은 AUTH_UNAUTHORIZED다`() {
        val header = Base64URL.encode("""{"alg":"none"}""")
        val body = Base64URL.encode(claims().toString())
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code("$header.$body."))
        val parts = sign(claims()).split(".")
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code("$header.$body.${parts[2]}"))
    }

    @Test
    fun `공개키 바이트로 서명한 HS256 토큰은 AUTH_UNAUTHORIZED다`() {
        val token = SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims()).apply { sign(MACSigner(pem(keys).toByteArray())) }.serialize()
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(token))
    }

    @Test
    fun `다른 RSA 키로 서명하면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(), rsa())))
    }

    @Test
    fun `발급자가 다르면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(issuer = "someone-else"))))
    }

    @Test
    fun `종류가 다르거나 없으면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(type = "refresh"))))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(type = null))))
    }

    @Test
    fun `종류가 문자열이 아니면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(type = 1))))
    }

    @Test
    fun `회원 토큰에 계열이 없으면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(sign(claims(family = null))))
    }

    @Test
    fun `만료 시각이 되면 AUTH_TOKEN_EXPIRED이고 parse는 만료를 보지 않는다`() {
        val token = sign(claims(expires = now))
        assertEquals(ErrorCode.AUTH_TOKEN_EXPIRED, code(token))
        assertEquals(userId, verifier.parse(token).id)
    }

    @Test
    fun `토큰 형식이 아니면 AUTH_UNAUTHORIZED다`() {
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code("garbage"))
        assertEquals(ErrorCode.AUTH_UNAUTHORIZED, code(""))
    }
}
