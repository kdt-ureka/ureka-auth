package com.ureka.auth.token

import com.ureka.auth.config.AuthProperties
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.time.Duration

/**
 * 진짜 Cloudflare siteverify를 공식 시험용 비밀키로 부른다. 인터넷이 필요해서 평소에는 건너뛴다.
 * 돌리는 법: TURNSTILE_LIVE_TEST=true ./gradlew test --tests '*TurnstileLiveTest'
 * 키와 더미 토큰: https://developers.cloudflare.com/turnstile/troubleshooting/testing/
 */
@EnabledIfEnvironmentVariable(named = "TURNSTILE_LIVE_TEST", matches = "true")
class TurnstileLiveTest {
    private fun verifier(secret: String) = TurnstileVerifier(
        AuthProperties(
            jwtPrivateKey = "unused", codeSecret = "unused",
            accessTokenTtl = Duration.ofMinutes(15), guestTokenTtl = Duration.ofDays(7),
            refreshIdleTtl = Duration.ofDays(7), refreshAbsoluteTtl = Duration.ofDays(30),
            cookieSecure = false, mailFrom = "unused", chatServiceUrl = "unused", contentServiceUrl = "unused",
            internalCallTimeout = Duration.ofSeconds(3),
            // 시험용 키로 통과하면 hostname은 늘 example.com이다.
            turnstile = AuthProperties.Turnstile(enabled = true, secretKey = secret, allowedHostnames = listOf("example.com"), timeout = Duration.ofSeconds(5)),
        ),
    )

    private fun rejectedWith(secret: String): ErrorCode =
        assertThrows<ApiException> { verifier(secret).requirePassed(DUMMY_TOKEN) }.code

    @Test
    fun `항상 통과 키면 통과한다`() {
        assertDoesNotThrow { verifier(ALWAYS_PASSES).requirePassed(DUMMY_TOKEN) }
    }

    @Test
    fun `항상 실패 키면 거절한다`() {
        assertEquals(ErrorCode.AUTH_BOT_CHECK_FAILED, rejectedWith(ALWAYS_FAILS))
    }

    @Test
    fun `이미 쓴 토큰 키면 거절한다`() {
        assertEquals(ErrorCode.AUTH_BOT_CHECK_FAILED, rejectedWith(ALREADY_SPENT))
    }

    @Test
    fun `통과 키라도 hostname이 우리 목록에 없으면 거절한다`() {
        val strict = TurnstileVerifier(
            AuthProperties(
                jwtPrivateKey = "unused", codeSecret = "unused",
                accessTokenTtl = Duration.ofMinutes(15), guestTokenTtl = Duration.ofDays(7),
                refreshIdleTtl = Duration.ofDays(7), refreshAbsoluteTtl = Duration.ofDays(30),
                cookieSecure = false, mailFrom = "unused", chatServiceUrl = "unused", contentServiceUrl = "unused",
                internalCallTimeout = Duration.ofSeconds(3),
                turnstile = AuthProperties.Turnstile(enabled = true, secretKey = ALWAYS_PASSES, allowedHostnames = listOf("ureka.magonjal.com"), timeout = Duration.ofSeconds(5)),
            ),
        )
        assertEquals(ErrorCode.AUTH_BOT_CHECK_FAILED, assertThrows<ApiException> { strict.requirePassed(DUMMY_TOKEN) }.code)
    }

    private companion object {
        // Cloudflare가 공개한 시험용 값이다. 비밀이 아니다.
        const val ALWAYS_PASSES = "1x0000000000000000000000000000000AA"
        const val ALWAYS_FAILS = "2x0000000000000000000000000000000AA"
        const val ALREADY_SPENT = "3x0000000000000000000000000000000AA"
        const val DUMMY_TOKEN = "XXXX.DUMMY.TOKEN.XXXX"
    }
}
