package com.ureka.auth

import com.fasterxml.jackson.databind.JsonNode
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PRIVACY_TERM
import com.ureka.auth.support.SERVICE_TERM
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/** 약관 본문 3판(#51). 공용 테스트 DB는 약관을 비우므로 실제 마이그레이션 파일을 다시 실행해 배포될 글 그대로 확인한다. */
class TermBodiesV3ApiTest : IntegrationTest() {
    private val v2At = "2026-11-27T00:00:00Z"
    private val v3At = "2026-12-20T00:00:00Z"
    private val v2Ids = mapOf("service" to "00000000-0000-7000-8000-000000000011", "privacy" to "00000000-0000-7000-8000-000000000012")
    private val v3Ids = mapOf(
        "age14" to "00000000-0000-7000-8000-000000000014",
        "service" to "00000000-0000-7000-8000-000000000021",
        "privacy" to "00000000-0000-7000-8000-000000000022",
        "marketing" to "00000000-0000-7000-8000-000000000023",
    )

    @BeforeEach
    fun runTermMigrations() {
        for (file in listOf("V7__term_bodies_v2.sql", "V9__term_bodies_v3.sql")) {
            jdbc.execute(ClassPathResource("db/migration/$file").getContentAsString(Charsets.UTF_8))
        }
    }

    private fun moveTo(instant: String) = clock.advance(Duration.between(clock.instant(), Instant.parse(instant)))
    private fun terms(): Map<String, JsonNode> =
        call("GET", "/terms").body.path("data").path("items").associateBy { it.path("code").asText() }
    private fun changes(after: String): List<JsonNode> = call("GET", "/terms/changes?after=$after").body.path("data").path("items").toList()
    private fun agreements(ids: Collection<String>) = ids.joinToString(",", "[", "]") { """{"termId":"$it","agreed":true}""" }

    @Test
    fun `적용 시각부터 약관 조회가 새 판 네 개를 돌려준다`() {
        moveTo(v3At)
        val terms = terms()
        assertEquals(v3Ids, terms.mapValues { it.value.path("termId").asText() })
        assertEquals(mapOf("age14" to "2", "service" to "3", "privacy" to "3", "marketing" to "3"), terms.mapValues { it.value.path("version").asText() })
        assertFalse(terms.getValue("marketing").path("required").asBoolean())
        val privacy = terms.getValue("privacy").path("body").asText()
        for (word in listOf("작품 상세 보기", "보러 가기", "관심 없음", "맞춤", "3개월", "탈퇴")) assertTrue(privacy.contains(word), word)
        // 둘러보는 동안의 추천 제안(agent): 방문 기록과 외부 AI 전송 범위를 적는다
        for (word in listOf("5. 둘러보는 동안의 추천 제안", "브라우저 탭을 닫을 때까지", "회원의 아이디, 이메일, 검색어, 작품 제목은 이때 전송하지 않습니다")) {
            assertTrue(privacy.contains(word), word)
        }
        val service = terms.getValue("service").path("body").asText()
        assertTrue(service.contains("제1조(목적)") && service.contains("하루에 질문을 30회까지") && service.contains("JustWatch"))
        assertFalse(service.contains("소셜") || service.contains("찜"))
        assertFalse(terms.values.any { it.path("body").asText().contains("찜") }, "찜은 없는 기능이다")
        assertTrue(service.contains("\n"), "줄바꿈을 그대로 둔다")
    }

    @Test
    fun `적용 시각 전에는 이전 판이고 변경 안내도 없다`() {
        moveTo("2026-12-19T23:59:59Z")
        val terms = terms()
        assertEquals(v2Ids.getValue("service"), terms.getValue("service").path("termId").asText())
        assertEquals(v2Ids.getValue("privacy"), terms.getValue("privacy").path("termId").asText())
        assertEquals(emptyList<JsonNode>(), changes(after = v2At))
    }

    @Test
    fun `2판 시각 뒤의 변경을 물으면 서비스·개인정보·마케팅 3판만 나오고 만 14세 확인은 나오지 않는다`() {
        moveTo(v3At)
        val items = changes(after = v2At)
        assertEquals(v3Ids.filterKeys { it != "age14" }.values.toSet(), items.map { it.path("termId").asText() }.toSet())
        assertTrue(items.all { it.path("version").asText() == "3" })
        assertTrue(items.all { OffsetDateTime.parse(it.path("changedAt").asText()).toInstant() == Instant.parse(v3At) })
    }

    @Test
    fun `적용 시각이나 그 뒤로 물으면 변경이 나오지 않는다`() {
        moveTo("2026-12-21T00:00:00Z")
        assertEquals(3, changes(after = "2026-12-19T23:59:59Z").size)
        assertEquals(emptyList<JsonNode>(), changes(after = v3At))
        assertEquals(emptyList<JsonNode>(), changes(after = "2026-12-20T00:00:01Z"))
    }

    @Test
    fun `적용 뒤에 이전 판 동의로는 가입할 수 없고 새 판 동의로는 가입된다`() {
        moveTo(v3At)
        val age14 = v3Ids.getValue("age14")
        for (old in listOf(listOf(age14, SERVICE_TERM, PRIVACY_TERM), listOf(age14) + v2Ids.values)) {
            val r = call("POST", "/users", signupBody(proofFor("old@example.com"), email = "old@example.com", terms = agreements(old)))
            assertEquals(409, r.status, old.toString())
            assertEquals("AUTH_TERM_VERSION_CHANGED", r.errorCode(), old.toString())
            clock.advance(Duration.ofMinutes(2))
        }
        val required = v3Ids.filterKeys { it != "marketing" }.values
        val missingAge14 = call("POST", "/users", signupBody(proofFor("no14@example.com"), email = "no14@example.com", terms = agreements(required - age14)))
        assertEquals(400, missingAge14.status)
        assertEquals(201, call("POST", "/users", signupBody(proofFor("new@example.com"), email = "new@example.com", terms = agreements(required))).status)
    }

    @Test
    fun `적용 뒤에는 소셜 가입도 새 판의 필수 약관에 모두 동의해야 끝난다`() {
        moveTo(v3At)
        Upstreams.sso.stubFor(post(urlPathEqualTo("/google/token")).willReturn(okJson("""{"access_token":"google-at"}""")))
        Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(okJson("""{"sub":"g-terms"}""")))
        val state = call("GET", "/sso/google/authorize").cookies().first { it.startsWith("ssoState=") }.substringBefore(";")
        val arrived = call("GET", "/sso/google/callback?code=c&state=${state.substringAfter("=")}", cookie = state)
        val ticket = arrived.cookies().first { it.startsWith("ssoSignup=") }.substringBefore(";")
        fun complete(ids: Collection<String>) =
            call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements(ids)}}""", cookie = ticket)

        val required = v3Ids.filterKeys { it != "marketing" }.values
        assertEquals("AUTH_TERM_VERSION_CHANGED", complete(listOf(v3Ids.getValue("age14")) + v2Ids.values).errorCode())
        assertEquals(400, complete(required - v3Ids.getValue("age14")).status)
        assertEquals(201, complete(required).status)
    }
}
