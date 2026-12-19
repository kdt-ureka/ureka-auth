package com.ureka.auth

import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.signupBody
import com.ureka.auth.support.withdrawalBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/** ops 주소를 넣으면 ops도 정리 대상이 되고, ops까지 끝나야 계정을 지운다. */
class WithdrawalOpsTargetTest : IntegrationTest() {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun opsUrl(registry: DynamicPropertyRegistry) {
            registry.add("ureka.auth.ops-service-url") { Upstreams.ops.baseUrl() }
        }
    }

    @Test
    fun `ops 주소가 있으면 ops에도 같은 정리 요청을 보내고 ops가 끝나야 계정을 지운다`() {
        val joined = call("POST", "/users", signupBody(proofFor("a@example.com")))
        val userId = joined.body.path("data").path("user").path("userId").asText()
        Upstreams.ops.resetAll()
        assertEquals(202, call("DELETE", "/users/me", withdrawalBody(), bearer = joined.body.path("data").path("accessToken").asText()).status)
        val requestId = jdbc.queryForObject("select request_id::text from auth.withdrawal_requests", String::class.java)
        val actorId = jdbc.queryForObject("select actor_id::text from auth.actors", String::class.java)
        assertEquals(4, jdbc.queryForObject("select count(*) from auth.withdrawal_targets", Int::class.java))

        // ops가 답하지 않으면(스텁 없음 → 404) 채팅·콘텐츠가 끝나도 계정은 남는다.
        worker.runOnce()
        assertEquals(1, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
        assertEquals("HTTP_404", jdbc.queryForObject("select last_error_code from auth.withdrawal_targets where target_service = 'OPS'", String::class.java))

        Upstreams.reset()
        clock.advance(java.time.Duration.ofSeconds(10))
        worker.runOnce()
        Upstreams.ops.verify(
            1,
            putRequestedFor(urlPathEqualTo("/internal/v1/subject-cleanups/$requestId"))
                .withRequestBody(equalToJson("""{"subjectKind":"MEMBER","subjectId":"$userId","actorId":"$actorId"}""")),
        )
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
    }
}
