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
    fun createDatabase() {
        admin("drop database if exists $database with (force)")
        admin("create database $database")
        Flyway.configure().dataSource(url, "postgres", "").schemas("auth").createSchemas(true).load().migrate()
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
        assertEquals(listOf(listOf("4")), query("select count(*) from auth.term_versions"))
    }
}
