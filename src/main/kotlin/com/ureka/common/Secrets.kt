package com.ureka.common

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Secrets {
    private val random = SecureRandom()

    /** 256비트 난수 토큰. */
    fun randomToken(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** 시간순 정렬이 가능한 UUID v7. 외부에 노출하는 ID에 쓴다. */
    fun uuidV7(millis: Long = System.currentTimeMillis()): UUID {
        val bytes = ByteArray(16).also(random::nextBytes)
        val high = (millis shl 16) or 0x7000L or (bytes[0].toLong() and 0x0FFF)
        var low = 0L
        for (i in 8 until 16) low = (low shl 8) or (bytes[i].toLong() and 0xFF)
        low = (low and 0x3FFFFFFFFFFFFFFFL) or Long.MIN_VALUE
        return UUID(high, low)
    }

    fun randomCode(): String = "%06d".format(random.nextInt(1_000_000))

    @OptIn(ExperimentalStdlibApi::class)
    fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()

    @OptIn(ExperimentalStdlibApi::class)
    fun hmac(secret: String, value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(value.toByteArray()).toHexString()
    }

    fun constantEquals(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
