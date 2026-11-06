package com.ureka.auth

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.delete
import com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.http.Fault
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class WithdrawalApiTest : IntegrationTest() {
    private val joined: ApiResult by lazy { call("POST", "/users", signupBody(proofFor("a@example.com"))) }
    private val token by lazy { joined.body.path("data").path("accessToken").asText() }
    private val userId by lazy { joined.body.path("data").path("user").path("userId").asText() }

    private fun withdraw(requestId: String? = null) = call("DELETE", "/users/me", bearer = token, requestId = requestId)

    private fun accounts() = jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java)

    private fun failing(server: WireMockServer, status: Int) {
        server.stubFor(delete(urlPathMatching("/internal/v1/actors/.*")).willReturn(aResponse().withStatus(status)))
    }

    /** 첫 삭제는 성공하고 두 번째 삭제만 주어진 응답을 받는다. */
    private fun failingOnRetry(server: WireMockServer, response: com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder) {
        val path = urlPathMatching("/internal/v1/actors/.*")
        server.stubFor(delete(path).inScenario("retry").whenScenarioStateIs(Scenario.STARTED).willReturn(aResponse().withStatus(204)).willSetStateTo("deleted"))
        server.stubFor(delete(path).inScenario("retry").whenScenarioStateIs("deleted").willReturn(response))
    }

    private fun assertKept(r: ApiResult) {
        assertEquals(503, r.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", r.errorCode())
        assertEquals(1, accounts())
        assertEquals(2, jdbc.queryForObject("select count(*) from auth.user_consents", Int::class.java))
        assertTrue(r.cookies().isEmpty(), r.cookies().toString())
        assertEquals(200, call("GET", "/users/me", bearer = token).status)
        assertEquals(200, call("POST", "/token/refresh", cookie = refreshCookie(joined)).status)
    }

    @Test
    fun `탈퇴하면 채팅과 콘텐츠의 사용자 데이터를 지우라고 내부 토큰과 요청 ID를 실어 호출한다`() {
        val r = withdraw("req_withdraw-1")
        assertEquals(204, r.status)
        assertEquals(0, accounts())
        for (server in listOf(Upstreams.chat, Upstreams.content)) {
            server.verify(
                2,
                deleteRequestedFor(urlPathEqualTo("/internal/v1/actors/$userId"))
                    .withHeader("X-Internal-Token", equalTo("test-internal-token"))
                    .withHeader("X-Request-Id", equalTo("req_withdraw-1")),
            )
        }
    }

    @Test
    fun `로컬 삭제와 토큰 폐기가 끝난 뒤 같은 삭제를 한 번 더 보낸다`() {
        assertEquals(201, joined.status)
        val seen = CopyOnWriteArrayList<Pair<Int?, Int>>()
        Upstreams.onRequest = { seen.add(accounts() to redis.keys("auth:family:*").size) }
        assertEquals(204, withdraw().status)
        // 채팅, 콘텐츠 순서의 호출이 두 차례다. 앞 두 번은 지우기 전, 뒤 두 번은 커밋과 폐기 뒤다.
        assertEquals(listOf(1 to 1, 1 to 1, 0 to 0, 0 to 0), seen.toList())
    }

    @Test
    fun `두 번째 삭제가 오류를 받아도 204이고 남은 서비스까지 보낸다`() {
        assertEquals(201, joined.status)
        failingOnRetry(Upstreams.chat, aResponse().withStatus(500))
        assertEquals(204, withdraw().status)
        assertEquals(0, accounts())
        Upstreams.content.verify(2, deleteRequestedFor(urlPathEqualTo("/internal/v1/actors/$userId")))
    }

    @Test
    fun `두 번째 삭제의 연결이 끊겨도 204다`() {
        assertEquals(201, joined.status)
        failingOnRetry(Upstreams.content, aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        assertEquals(204, withdraw().status)
        assertEquals(0, accounts())
        Upstreams.chat.verify(2, deleteRequestedFor(urlPathEqualTo("/internal/v1/actors/$userId")))
    }

    @Test
    fun `요청 ID를 보내지 않아도 응답과 같은 값을 내부 호출에 전달한다`() {
        val r = withdraw()
        Upstreams.chat.verify(deleteRequestedFor(urlPathEqualTo("/internal/v1/actors/$userId")).withHeader("X-Request-Id", equalTo(r.header("X-Request-Id")!!)))
    }

    @Test
    fun `채팅 삭제가 실패하면 503이고 로컬 데이터를 유지한다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.chat, 500)
        assertKept(withdraw())
    }

    @Test
    fun `콘텐츠 삭제가 실패하면 503이고 로컬 데이터를 유지한다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.content, 503)
        assertKept(withdraw())
    }

    @Test
    fun `내부 토큰이 거부되어도 완료로 처리하지 않는다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.content, 401)
        assertKept(withdraw())
    }

    @Test
    fun `리다이렉트 응답은 삭제 성공이 아니다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.chat, 302)
        assertKept(withdraw())
    }

    @Test
    fun `응답이 3초 안에 오지 않으면 503이고 제한 시간 안에 끝난다`() {
        assertEquals(201, joined.status)
        Upstreams.content.stubFor(delete(urlPathMatching("/internal/v1/actors/.*")).willReturn(aResponse().withStatus(204).withFixedDelay(6000)))
        val started = System.nanoTime()
        val r = withdraw()
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(elapsed >= Duration.ofMillis(2900) && elapsed < Duration.ofMillis(5000), elapsed.toString())
        assertKept(r)
    }

    @Test
    fun `실패한 뒤 다시 시도하면 탈퇴가 끝난다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.content, 500)
        assertEquals(503, withdraw().status)
        Upstreams.reset()
        assertEquals(204, withdraw().status)
        assertEquals(0, accounts())
    }

    @Test
    fun `없는 계정의 토큰이면 내부 호출을 하지 않는다`() {
        assertEquals(201, joined.status)
        jdbc.update("delete from auth.accounts")
        assertEquals("AUTH_UNAUTHORIZED", withdraw().errorCode())
        Upstreams.chat.verify(0, anyRequestedFor(urlPathMatching(".*")))
        Upstreams.content.verify(0, anyRequestedFor(urlPathMatching(".*")))
    }

    @Test
    fun `비회원은 탈퇴할 수 없고 내부 호출을 하지 않는다`() {
        val guest = call("POST", "/guest-tokens").body.path("data").path("accessToken").asText()
        assertEquals("AUTH_UNAUTHORIZED", call("DELETE", "/users/me", bearer = guest).errorCode())
        Upstreams.chat.verify(0, anyRequestedFor(urlPathMatching(".*")))
    }
}
