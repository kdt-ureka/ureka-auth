package com.ureka.common

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import org.springframework.data.redis.core.StringRedisTemplate
import java.text.ParseException
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class ActorType { MEMBER, GUEST }

/** 인증된 이용 주체. 회원은 userId, 비회원은 guest 토큰의 actor ID가 id다. */
data class Actor(val id: UUID, val type: ActorType, val familyId: UUID?, val expiresAt: Instant) {
    val isMember: Boolean get() = type == ActorType.MEMBER
}

object TokenClaims {
    const val ISSUER = "ureka-auth"
    const val FAMILY = "fid"
    const val TYPE = "typ"
    const val ACCESS = "access"
    const val GUEST = "guest"
}

/** BouncyCastle 없이 PEM 키를 읽는다. 공개키는 X.509, 개인키는 PKCS#8 형식이다. */
object Pem {
    private val rsa = KeyFactory.getInstance("RSA")

    fun publicKey(pem: String): RSAPublicKey = rsa.generatePublic(X509EncodedKeySpec(decode(pem))) as RSAPublicKey

    fun privateKey(pem: String): java.security.PrivateKey = rsa.generatePrivate(PKCS8EncodedKeySpec(decode(pem)))

    private fun decode(pem: String): ByteArray =
        Base64.getDecoder().decode(pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString("").trim())
}

class TokenVerifier(publicKeyPem: String, private val clock: Clock) {
    private val verifier = RSASSAVerifier(Pem.publicKey(publicKeyPem))

    /** 서명과 종류만 확인한다. 로그아웃은 만료된 토큰도 받아야 해서 만료 검사를 분리했다. */
    fun parse(token: String): Actor {
        val claims = try {
            val jwt = SignedJWT.parse(token)
            if (jwt.header.algorithm != JWSAlgorithm.RS256 || !jwt.verify(verifier)) throw invalid()
            jwt.jwtClaimsSet
        } catch (_: ParseException) {
            throw invalid()
        } catch (_: JOSEException) {
            throw invalid()
        }
        if (claims.issuer != TokenClaims.ISSUER) throw invalid()
        return try {
            val id = UUID.fromString(claims.subject)
            val expiresAt = claims.expirationTime.toInstant()
            when (claims.getStringClaim(TokenClaims.TYPE)) {
                TokenClaims.ACCESS -> Actor(id, ActorType.MEMBER, UUID.fromString(claims.getStringClaim(TokenClaims.FAMILY)), expiresAt)
                TokenClaims.GUEST -> Actor(id, ActorType.GUEST, null, expiresAt)
                else -> throw invalid()
            }
        } catch (_: RuntimeException) {
            throw invalid()
        } catch (_: ParseException) {
            throw invalid()
        }
    }

    fun verify(token: String): Actor {
        val actor = parse(token)
        if (clock.instant() >= actor.expiresAt) throw ApiException(ErrorCode.AUTH_TOKEN_EXPIRED)
        return actor
    }

    private fun invalid() = ApiException(ErrorCode.AUTH_UNAUTHORIZED)
}

/** 인증 서비스가 Redis에 둔 토큰 계열이 살아 있는지 확인한다. */
class TokenRevocationChecker(private val redis: StringRedisTemplate) {
    fun isActive(familyId: UUID): Boolean = redis.hasKey("auth:family:$familyId") == true
}
