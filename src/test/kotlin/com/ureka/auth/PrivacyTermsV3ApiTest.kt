package com.ureka.auth

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PRIVACY_TERM
import com.ureka.auth.support.agreements
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/** 개인정보 약관 3판(#51). 공용 테스트 DB는 약관을 비우므로 실제 마이그레이션 파일을 다시 실행해 배포될 글 그대로 확인한다. */
class PrivacyTermsV3ApiTest : IntegrationTest() {
    private val v2At = "2026-11-27T00:00:00Z"
    private val v3At = "2026-12-17T00:00:00Z"
    private val v2Id = "00000000-0000-7000-8000-000000000012"
    private val v3Id = "00000000-0000-7000-8000-000000000022"

    @BeforeEach
    fun runTermMigrations() {
        for (file in listOf("V7__term_bodies_v2.sql", "V9__privacy_terms_v3.sql")) {
            jdbc.execute(ClassPathResource("db/migration/$file").getContentAsString(Charsets.UTF_8))
        }
    }

    private fun moveTo(instant: String) = clock.advance(Duration.between(clock.instant(), Instant.parse(instant)))
    private fun privacy(): JsonNode = call("GET", "/terms").body.path("data").path("items").first { it.path("code").asText() == "privacy" }
    private fun changes(after: String): List<JsonNode> = call("GET", "/terms/changes?after=$after").body.path("data").path("items").toList()

    @Test
    fun `적용 시각부터 약관 조회가 개인정보 3판을 돌려준다`() {
        moveTo(v3At)
        val term = privacy()
        assertEquals(v3Id, term.path("termId").asText())
        assertEquals("3", term.path("version").asText())
        assertTrue(term.path("required").asBoolean())
        for (word in listOf("작품 상세 보기", "보러 가기", "관심 없음", "맞춤 추천", "3개월", "탈퇴")) {
            assertTrue(term.path("body").asText().contains(word), word)
        }
    }

    @Test
    fun `적용 시각 전에는 2판이고 변경 안내도 없다`() {
        moveTo("2026-12-16T23:59:59Z")
        assertEquals(v2Id, privacy().path("termId").asText())
        assertEquals(emptyList<JsonNode>(), changes(after = v2At))
    }

    @Test
    fun `2판 시각 뒤의 변경을 물으면 3판만 나온다`() {
        moveTo(v3At)
        val item = changes(after = v2At).single()
        assertEquals(v3Id, item.path("termId").asText())
        assertEquals("3", item.path("version").asText())
        assertEquals(Instant.parse(v3At), OffsetDateTime.parse(item.path("changedAt").asText()).toInstant())
    }

    @Test
    fun `3판 적용 시각이나 그 뒤로 물으면 변경이 나오지 않는다`() {
        moveTo("2026-12-18T00:00:00Z")
        assertEquals(1, changes(after = "2026-12-16T23:59:59Z").size)
        assertEquals(emptyList<JsonNode>(), changes(after = v3At))
        assertEquals(emptyList<JsonNode>(), changes(after = "2026-12-17T00:00:01Z"))
    }

    @Test
    fun `적용 뒤에 이전 판 동의로는 가입할 수 없고 3판 동의로는 가입된다`() {
        moveTo(v3At)
        val service = "00000000-0000-7000-8000-000000000011"
        for (old in listOf(PRIVACY_TERM, v2Id)) {
            val r = call("POST", "/users", signupBody(proofFor("old@example.com"), email = "old@example.com", terms = agreements(service, old)))
            assertEquals(409, r.status, old)
            assertEquals("AUTH_TERM_VERSION_CHANGED", r.errorCode(), old)
            clock.advance(Duration.ofMinutes(2))
        }
        assertEquals(201, call("POST", "/users", signupBody(proofFor("new@example.com"), email = "new@example.com", terms = agreements(service, v3Id))).status)
    }
}
