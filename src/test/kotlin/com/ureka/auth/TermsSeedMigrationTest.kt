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
        assertEquals(listOf(listOf("8")), query("select count(*) from auth.term_versions"))
    }

    @Test
    fun `2판은 서비스·개인정보·마케팅 본문을 채우고 제목·필수 여부와 변경 안내는 그대로 둔다`() {
        val rows = query(
            "select v2.term_code, v2.title = v1.title, v2.required = v1.required, v2.body <> '본문 확정 전', v2.change_summary is null " +
                "from auth.term_versions v2 join auth.term_versions v1 on v1.term_code = v2.term_code and v1.version = '1' " +
                "where v2.version = '2' order by v2.term_code",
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
    fun `3판은 개인정보 약관만 더하고 변경 요약을 채운다`() {
        val rows = query(
            "select v3.term_code, v3.title = v2.title, v3.required = v2.required, v3.effective_at > v2.effective_at, length(v3.change_summary) > 0 " +
                "from auth.term_versions v3 join auth.term_versions v2 on v2.term_code = v3.term_code and v2.version = '2' where v3.version = '3'",
        )
        assertEquals(listOf(listOf("privacy", "t", "t", "t", "t")), rows)
    }

    @Test
    fun `이미 1·2판이 있는 DB에 올려도 기존 약관 줄은 그대로다`() {
        val allRows = "select t::text from auth.term_versions t where version in ('1', '2') order by term_version_id"
        createDatabase(target = "8")
        val before = query(allRows)
        assertEquals(7, before.size)
        assertEquals(listOf(listOf("0")), query("select count(*) from auth.term_versions where version = '3'"))

        Flyway.configure().dataSource(url, "postgres", "").schemas("auth").load().migrate()

        assertEquals(before, query(allRows))
        assertEquals(listOf(listOf("1")), query("select count(*) from auth.term_versions where version = '3'"))
    }
}
