package com.ureka.auth

import com.ureka.auth.token.requireMatchingKeys
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64

class JwtKeyPairTest {
    private fun pair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun pem(label: String, encoded: ByteArray) =
        "-----BEGIN $label-----\n${Base64.getMimeEncoder().encodeToString(encoded)}\n-----END $label-----\n"

    private fun privatePem(pair: KeyPair) = pem("PRIVATE KEY", pair.private.encoded)
    private fun publicPem(pair: KeyPair) = pem("PUBLIC KEY", pair.public.encoded)

    @Test
    fun `같은 쌍의 키는 통과한다`() {
        val keys = pair()
        assertDoesNotThrow { requireMatchingKeys(privatePem(keys), publicPem(keys)) }
    }

    @Test
    fun `다른 쌍의 키는 시작을 막는다`() {
        assertThrows(IllegalArgumentException::class.java) { requireMatchingKeys(privatePem(pair()), publicPem(pair())) }
    }
}
