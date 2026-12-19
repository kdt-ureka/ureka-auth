package com.ureka.auth

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager

/** 빈 DB에 마이그레이션만 돌려도 가입에 필요한 약관이 들어 있어야 한다. 공용 테스트 DB는 TRUNCATE하므로 전용 DB를 쓴다. */
class TermsSeedMigrationTest {
    private val database = "ureka_auth_terms_seed_test"
    private val adminUrl = "jdbc:postgresql://127.0.0.1:54329/postgres"
    private val url = "jdbc:postgresql://127.0.0.1:54329/$database"

    private fun admin(sql: String) = DriverManager.getConnection(adminUrl, "postgres", "").use { it.createStatement().execute(sql) }

    private fun query(sql: String): List<List<String?>> = DriverManager.getConnection(url, "postgres", "").use { connection ->
        connection.createStatement().executeQuery(sql).use { rs ->
            val width = rs.metaData.columnCount
            generateSequence { if (rs.next()) (1..width).map { rs.getString(it) } else null }.toList()
        }
    }

    @BeforeEach
    fun createDatabase() = createDatabase(target = "latest")

    private fun createDatabase(target: String) {
        admin("drop database if exists $database with (force)")
        admin("create database $database")
        Flyway.configure().dataSource(url, "postgres", "").schemas("auth").createSchemas(true).target(target).load().migrate()
    }

    @AfterEach
    fun dropDatabase() {
        admin("drop database if exists $database with (force)")
    }

    @Test
    fun `마이그레이션만으로 필수 약관 3개와 선택 약관 1개가 들어간다`() {
        val rows = query("select term_code, required from auth.term_versions where version = '1' order by term_code")
        assertEquals(
            listOf(listOf("age14", "t"), listOf("marketing", "f"), listOf("privacy", "t"), listOf("service", "t")),
            rows,
        )
    }

    @Test
    fun `다시 migrate 해도 중복되지 않는다`() {
        Flyway.configure().dataSource(url, "postgres", "").schemas("auth").load().migrate()
        assertEquals(listOf(listOf("11")), query("select count(*) from auth.term_versions"))
    }

    @Test
    fun `2판은 서비스·개인정보·마케팅 본문을 채우고 제목·필수 여부와 변경 안내는 그대로 둔다`() {
        val rows = query(
            "select v2.term_code, v2.title = v1.title, v2.required = v1.required, v2.body <> '본문 확정 전', v2.change_summary is null " +
                "from auth.term_versions v2 join auth.term_versions v1 on v1.term_code = v2.term_code and v1.version = '1' " +
                "where v2.version = '2' and v2.effective_at < '2026-12-20T00:00:00Z' order by v2.term_code",
        )
        assertEquals(
            listOf(
                listOf("marketing", "t", "t", "t", "t"),
                listOf("privacy", "t", "t", "t", "t"),
                listOf("service", "t", "t", "t", "t"),
            ),
            rows,
        )
    }

    @Test
    fun `3판은 서비스·개인정보·마케팅을, 2판은 만 14세 확인을 더하고 바뀐 것만 변경 요약을 채운다`() {
        val rows = query(
            "select n.term_code, n.version, n.title = p.title, n.required = p.required, n.effective_at > p.effective_at, n.change_summary is not null " +
                "from auth.term_versions n join auth.term_versions p on p.term_code = n.term_code " +
                "and p.version = (n.version::int - 1)::text where n.effective_at = '2026-12-20T00:00:00Z' order by n.term_code",
        )
        assertEquals(
            listOf(
                listOf("age14", "2", "t", "t", "t", "f"),
                listOf("marketing", "3", "t", "t", "t", "t"),
                listOf("privacy", "3", "t", "t", "t", "t"),
                listOf("service", "3", "t", "t", "t", "t"),
            ),
            rows,
        )
    }

    @Test
    fun `새 약관 글에 정하지 않은 빈칸이 남아 있지 않다`() {
        val blanks = query(
            "select term_code, (regexp_matches(body, '【[^】]*】', 'g'))[1] from auth.term_versions " +
                "where effective_at = '2026-12-20T00:00:00Z' order by 1, 2",
        ).distinct()
        assertEquals(emptyList<List<String?>>(), blanks)
    }

    @Test
    fun `이미 1·2판이 있는 DB에 올려도 기존 약관 줄은 그대로다`() {
        val allRows = "select t::text from auth.term_versions t where effective_at < '2026-12-20T00:00:00Z' order by term_version_id"
        createDatabase(target = "8")
        val before = query(allRows)
        assertEquals(7, before.size)
        assertEquals(listOf(listOf("0")), query("select count(*) from auth.term_versions where effective_at = '2026-12-20T00:00:00Z'"))

        Flyway.configure().dataSource(url, "postgres", "").schemas("auth").load().migrate()

        assertEquals(before, query(allRows))
        assertEquals(listOf(listOf("4")), query("select count(*) from auth.term_versions where effective_at = '2026-12-20T00:00:00Z'"))
    }
}
