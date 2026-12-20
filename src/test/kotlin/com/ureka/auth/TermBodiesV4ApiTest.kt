package com.ureka.auth

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.auth.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * 약관 본문 4판(구글 로그인, AUTH-004)의 시행 시각과 변경 안내.
 * 4판은 마이그레이션이 도는 때(배포 시점)에 적용된다. 그래서 4판 적용 시각 뒤에 배포돼도
 * 그 전에 접속해 기준 시각을 남긴 회원이 변경 안내를 받아야 한다.
 */
class TermBodiesV4ApiTest : IntegrationTest() {
    private val floor = Instant.parse("2026-12-20T00:00:01Z")
    private lateinit var deployedAt: Instant

    @BeforeEach
    fun runTermMigrations() {
        for (file in listOf("V7__term_bodies_v2.sql", "V9__term_bodies_v3.sql", "V11__term_bodies_v4_social_login.sql")) {
            jdbc.execute(ClassPathResource("db/migration/$file").getContentAsString(Charsets.UTF_8))
        }
        deployedAt = jdbc.queryForObject("select max(effective_at) from auth.term_versions", java.sql.Timestamp::class.java)!!.toInstant()
    }

    private fun moveTo(instant: Instant) = clock.advance(Duration.between(clock.instant(), instant))
    private fun terms(): Map<String, JsonNode> = call("GET", "/terms").body.path("data").path("items").associateBy { it.path("code").asText() }
    private fun changes(after: Instant): List<JsonNode> = call("GET", "/terms/changes?after=$after").body.path("data").path("items").toList()

    @Test
    fun `4판의 적용 시각은 배포 시점이고 3판보다 뒤다`() {
        assertTrue(deployedAt >= floor)
        // 배포 시점 = 지금 도는 시각. 하한(12/20 00:00:01Z)이 더 늦은 경우를 빼면 이 시험 시작 이후일 수 없다
        assertTrue(deployedAt <= maxOf(Instant.now(), floor))
        assertEquals(2, jdbc.queryForObject("select count(*) from auth.term_versions where version = '4' and effective_at = ?", Int::class.java, java.sql.Timestamp.from(deployedAt)))
    }

    @Test
    fun `적용 전에는 3판이 나오고 적용 시각부터 서비스·개인정보만 4판이 된다`() {
        moveTo(deployedAt.minusSeconds(1))
        assertEquals(mapOf("service" to "3", "privacy" to "3"), terms().filterKeys { it in setOf("service", "privacy") }.mapValues { it.value.path("version").asText() })
        moveTo(deployedAt)
        val now = terms()
        assertEquals(mapOf("age14" to "2", "service" to "4", "privacy" to "4", "marketing" to "3"), now.mapValues { it.value.path("version").asText() })
        assertTrue(now.getValue("service").path("body").asText().contains("구글 계정으로 가입할 때는"))
    }

    @Test
    fun `시행 시각 뒤에 배포돼도 그 전에 기준 시각을 남긴 회원은 4판 변경 안내를 받는다`() {
        // 예전 고정 시각(12/20 00:00:01Z)이었다면, 그 뒤에 접속해 기준 시각을 남긴 회원은 안내를 놓쳤다.
        val cursorAfterOldFixedTime = floor.plusSeconds(30)
        assumeTrue(deployedAt > cursorAfterOldFixedTime, "이 시험은 배포가 고정 시각 뒤인 경우를 본다")
        moveTo(deployedAt)
        val items = changes(after = cursorAfterOldFixedTime)
        assertEquals(setOf("service", "privacy"), items.map { it.path("title").asText() }.map { if (it.contains("약관")) "service" else "privacy" }.toSet())
        assertTrue(items.all { it.path("version").asText() == "4" })
        assertTrue(items.all { OffsetDateTime.parse(it.path("changedAt").asText()).toInstant() == deployedAt })
    }

    @Test
    fun `안내를 확인해 기준 시각을 올린 뒤에는 같은 안내가 다시 나오지 않는다`() {
        moveTo(deployedAt.plusSeconds(60))
        assertEquals(emptyList<JsonNode>(), changes(after = deployedAt))
        assertEquals(2, changes(after = deployedAt.minusMillis(1)).size)
    }

    @Test
    fun `적용 시각 전에는 변경 안내가 나오지 않는다`() {
        moveTo(deployedAt.minusSeconds(1))
        assertTrue(changes(after = floor.minusSeconds(1)).none { it.path("version").asText() == "4" })
    }
}
