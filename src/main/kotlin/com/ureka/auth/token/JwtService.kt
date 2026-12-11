package com.ureka.auth.token

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.ureka.auth.config.AuthProperties
import com.ureka.common.Pem
import com.ureka.common.SecurityProperties
import com.ureka.common.TokenClaims
import org.springframework.stereotype.Component
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID

/** 키가 어긋나면 로그인만 되고 이후 요청이 전부 401이 된다. 시작할 때 막는다. */
fun requireMatchingKeys(privatePem: String, publicPem: String) {
    val probe = "ureka-jwt-key-check".toByteArray()
    val signature = Signature.getInstance("SHA256withRSA").run {
        initSign(Pem.privateKey(privatePem))
        update(probe)
        sign()
    }
    val matches = Signature.getInstance("SHA256withRSA").run {
        initVerify(Pem.publicKey(publicPem))
        update(probe)
        verify(signature)
    }
    require(matches) { "JWT_PRIVATE_KEY와 JWT_PUBLIC_KEY가 같은 쌍이 아니다" }
}

/** 토큰 발급은 인증 서비스만 한다. 검증은 ureka-common의 TokenVerifier를 쓴다. */
@Component
class JwtService(
    private val properties: AuthProperties,
    security: SecurityProperties,
    private val clock: Clock,
) {
    private val signer = RSASSASigner(Pem.privateKey(properties.jwtPrivateKey))

    init {
        requireMatchingKeys(properties.jwtPrivateKey, security.jwtPublicKey)
    }

    fun issue(userId: UUID, actorId: UUID, roles: List<String>, familyId: UUID, adminUsername: String? = null): Pair<String, Instant> {
        val expiresAt = clock.instant().plus(properties.accessTokenTtl)
        val token = sign(userId, actorId, expiresAt) {
            it.claim(TokenClaims.TYPE, TokenClaims.ACCESS).claim(TokenClaims.FAMILY, familyId.toString()).claim(TokenClaims.ROLES, roles)
                .apply { if (adminUsername != null) claim(TokenClaims.USERNAME, adminUsername) }
        }
        return token to expiresAt
    }

    /** 비회원은 sub와 actor_id가 같은 값이다. */
    fun issueGuest(actorId: UUID, expiresAt: Instant): String =
        sign(actorId, actorId, expiresAt) { it.claim(TokenClaims.TYPE, TokenClaims.GUEST) }

    private fun sign(subject: UUID, actorId: UUID, expiresAt: Instant, claims: (JWTClaimsSet.Builder) -> JWTClaimsSet.Builder): String {
        val builder = JWTClaimsSet.Builder()
            .issuer(TokenClaims.ISSUER)
            .subject(subject.toString())
            .claim(TokenClaims.ACTOR, actorId.toString())
            .issueTime(Date.from(clock.instant()))
            .expirationTime(Date.from(expiresAt))
        val jwt = SignedJWT(JWSHeader(JWSAlgorithm.RS256), claims(builder).build())
        jwt.sign(signer)
        return jwt.serialize()
    }
}
