package com.ureka.auth

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.http.Fault
import com.ureka.auth.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource

/**
 * 봇 확인(봇 가드)을 켠 상태의 비회원 발급과 인증 메일 발송 (auth#44). Cloudflare 자리는 WireMock이 대신한다.
 * 판단(decide)은 비회원 발급으로 모두 시험하고, 인증 메일 발송은 가드가 메일보다 먼저 서는지만 본다.
 * 실제 Cloudflare 시험용 키로 돌리는 시험은 TurnstileLiveTest에 있다.
 */
@ExtendWith(OutputCaptureExtension::class)
@TestPropertySource(
    properties = [
        "ureka.auth.turnstile.enabled=true",
        "ureka.auth.turnstile.secret-key=test-turnstile-secret",
        "ureka.auth.turnstile.allowed-hostnames=ureka.magonjal.com",
        "ureka.auth.turnstile.timeout=1s",
    ],
)
class GuestTurnstileApiTest : IntegrationTest() {
    companion object {
        val cloudflare: WireMockServer = WireMockServer(options().dynamicPort()).apply { start() }
        const val PATH = "/turnstile/v0/siteverify"
        const val TOKEN = "XXXX.DUMMY.TOKEN.XXXX"

        @JvmStatic
        @DynamicPropertySource
        fun turnstileUrl(registry: DynamicPropertyRegistry) {
            registry.add("ureka.auth.turnstile.verify-url") { cloudflare.baseUrl() + PATH }
        }
    }

    @BeforeEach
    fun resetCloudflare() = cloudflare.resetAll()

    private fun cloudflareAnswers(json: String) =
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(json)))

    private fun issue(token: String? = TOKEN) =
        call("POST", "/guest-tokens", token?.let { """{"turnstileToken":"$it"}""" })

    private fun guests() = jdbc.queryForObject("select count(*) from auth.actors where kind = 'GUEST'", Int::class.java)

    private fun cloudflareCalls() = cloudflare.findAll(postRequestedFor(urlPathEqualTo(PATH))).size

    private fun assertRejected(status: Int, code: String, r: com.ureka.auth.support.ApiResult) {
        assertEquals(status, r.status)
        assertEquals(code, r.errorCode())
        assertEquals(0, guests())
    }

    // ── 통과 ─────────────────────────────────────────

    @Test
    fun `통과하고 우리 도메인이면 비회원을 만든다`() {
        cloudflareAnswers("""{"success":true,"hostname":"ureka.magonjal.com","error-codes":[]}""")
        assertEquals(201, issue().status)
        assertEquals(1, guests())
        // 공식 형식대로 secret과 response를 폼으로 보낸다.
        cloudflare.verify(
            postRequestedFor(urlPathEqualTo(PATH))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
                .withRequestBody(containing("secret=test-turnstile-secret"))
                .withRequestBody(containing("response=XXXX.DUMMY.TOKEN.XXXX")),
        )
    }

    @Test
    fun `이미 가진 비회원 토큰을 돌려줄 때는 Cloudflare에 묻지 않는다`() {
        cloudflareAnswers("""{"success":true,"hostname":"ureka.magonjal.com","error-codes":[]}""")
        val token = issue().body.path("data").path("accessToken").asText()
        cloudflare.resetAll()
        val again = call("POST", "/guest-tokens", bearer = token)
        assertEquals(200, again.status)
        assertEquals(token, again.body.path("data").path("accessToken").asText())
        assertEquals(0, cloudflareCalls())
    }

    // ── 거절 400: 사용자 쪽 문제 ─────────────────────────

    @Test
    fun `토큰 없이 부르면 Cloudflare에 묻지 않고 거절한다`() {
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue(token = null))
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue(token = ""))
        assertEquals(0, cloudflareCalls())
    }

    @Test
    fun `2048자를 넘는 토큰은 Cloudflare에 묻지 않고 거절한다`() {
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue("x".repeat(2049)))
        assertEquals(0, cloudflareCalls())
    }

    @Test
    fun `Cloudflare가 실패라고 하면 거절한다`() {
        cloudflareAnswers("""{"success":false,"error-codes":["invalid-input-response"]}""")
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue())
    }

    @Test
    fun `만료되었거나 이미 쓴 토큰이면 거절한다`() {
        cloudflareAnswers("""{"success":false,"error-codes":["timeout-or-duplicate"]}""")
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue())
    }

    @Test
    fun `통과여도 다른 도메인에서 푼 토큰이면 거절한다`() {
        cloudflareAnswers("""{"success":true,"hostname":"localhost","error-codes":[]}""")
        assertRejected(400, "AUTH_BOT_CHECK_FAILED", issue())
    }

    // ── 확인 불가 503: Cloudflare나 우리 설정 문제 (fail-closed) ──

    @Test
    fun `우리 비밀키가 틀렸으면 사용자를 탓하지 않고 503으로 막는다`() {
        cloudflareAnswers("""{"success":false,"error-codes":["invalid-input-secret"]}""")
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `Cloudflare 내부 오류면 503으로 막는다`() {
        cloudflareAnswers("""{"success":false,"error-codes":["internal-error"]}""")
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `Cloudflare가 500을 주면 503으로 막는다`() {
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)))
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `Cloudflare가 시간 안에 답하지 않으면 503으로 막는다`() {
        cloudflare.stubFor(
            post(urlPathEqualTo(PATH)).willReturn(
                aResponse().withFixedDelay(2000).withHeader("Content-Type", "application/json")
                    .withBody("""{"success":true,"hostname":"ureka.magonjal.com"}"""),
            ),
        )
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `Cloudflare 연결이 끊기면 503으로 막는다`() {
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `Cloudflare 응답을 읽을 수 없으면 503으로 막는다`() {
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("<html>")))
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    // 답은 왔지만 이상한 경우. 사용자가 다시 풀어도 안 고쳐지니 400으로 탓하지 않는다 (docs#109 3-1)

    @Test
    fun `Cloudflare가 빈 응답을 주면 503으로 막는다`() {
        cloudflareAnswers("""{}""")
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `통과라면서 hostname이 없으면 503으로 막는다`() {
        cloudflareAnswers("""{"success":true,"error-codes":[]}""")
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    @Test
    fun `통과라면서 hostname이 빈 값이면 503으로 막는다`() {
        cloudflareAnswers("""{"success":true,"hostname":"","error-codes":[]}""")
        assertRejected(503, "COMMON_SERVICE_UNAVAILABLE", issue())
    }

    // ── 인증 메일 발송 (봇 가드 두 번째 자리) ───────────────

    private fun sendMail(token: String? = TOKEN) =
        call("POST", "/email-verifications", token?.let { """{"email":"a@example.com","turnstileToken":"$it"}""" } ?: """{"email":"a@example.com"}""")

    @Test
    fun `인증 메일 - 통과하고 우리 도메인이면 메일을 보낸다`() {
        cloudflareAnswers("""{"success":true,"hostname":"ureka.magonjal.com","error-codes":[]}""")
        assertEquals(202, sendMail().status)
        assertEquals(1, mail.sent.size)
        assertEquals(1, cloudflareCalls())
    }

    @Test
    fun `인증 메일 - 확인 토큰 없이 부르면 메일을 보내지 않는다`() {
        val r = sendMail(token = null)
        assertEquals(400, r.status)
        assertEquals("AUTH_BOT_CHECK_FAILED", r.errorCode())
        assertEquals(0, mail.sent.size)
        assertEquals(0, cloudflareCalls())
    }

    @Test
    fun `인증 메일 - Cloudflare가 실패라고 하면 메일을 보내지 않는다`() {
        cloudflareAnswers("""{"success":false,"error-codes":["invalid-input-response"]}""")
        val r = sendMail()
        assertEquals(400, r.status)
        assertEquals("AUTH_BOT_CHECK_FAILED", r.errorCode())
        assertEquals(0, mail.sent.size)
    }

    @Test
    fun `인증 메일 - Cloudflare 장애면 503이고 메일을 보내지 않는다`() {
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)))
        val r = sendMail()
        assertEquals(503, r.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", r.errorCode())
        assertEquals(0, mail.sent.size)
    }

    // ── 비밀값 ──────────────────────────────────────

    @Test
    fun `확인 토큰과 비밀키는 로그에 남지 않는다`(output: CapturedOutput) {
        cloudflare.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)))
        issue()
        cloudflareAnswers("""{"success":false,"error-codes":["invalid-input-secret"]}""")
        issue()
        assertFalse(output.all.contains(TOKEN))
        assertFalse(output.all.contains("test-turnstile-secret"))
    }
}
