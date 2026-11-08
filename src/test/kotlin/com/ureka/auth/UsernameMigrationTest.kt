package com.ureka.auth

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException

/** 이미 V1로 운영 중인 DB를 흉내 낸다. 공용 테스트 DB를 건드리지 않으려고 전용 DB를 만들고 지운다. */
class UsernameMigrationTest {
    private val database = "ureka_auth_migration_test"
    private val adminUrl = "jdbc:postgresql://127.0.0.1:54329/postgres"
    private val url = "jdbc:postgresql://127.0.0.1:54329/$database"

    private fun admin(sql: String) = DriverManager.getConnection(adminUrl, "postgres", "").use { it.createStatement().execute(sql) }

    private fun flyway(target: String) = Flyway.configure()
        .dataSource(url, "postgres", "")
        .schemas("auth")
        .createSchemas(true)
        .target(MigrationVersion.fromVersion(target))
        .load()

    private fun update(sql: String, vararg values: String) = DriverManager.getConnection(url, "postgres", "").use { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeUpdate()
        }
    }

    private fun username(userId: String): String? = DriverManager.getConnection(url, "postgres", "").use { connection ->
        connection.prepareStatement("select username from auth.accounts where user_id = ?::uuid").use { statement ->
            statement.setString(1, userId)
            statement.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }

    private fun insertV1(userId: String, name: String) = update(
        "insert into auth.accounts (user_id, email, password_hash, nickname, email_verified_at) values (?::uuid, ?, 'x', ?, now())",
        userId, "$name@example.com", name,
    )

    private fun insertV2(username: String, name: String) = update(
        "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at) values (gen_random_uuid(), ?, ?, 'x', ?, now())",
        username, "$name@example.com", name,
    )

    @BeforeEach
    fun createDatabase() {
        admin("drop database if exists $database")
        admin("create database $database")
    }

    @AfterEach
    fun dropDatabase() {
        admin("drop database if exists $database")
    }

    @Test
    fun `기존 계정이 있어도 V2가 성공하고 규칙에 맞는 아이디를 채운다`() {
        flyway("1").migrate()
        insertV1("019a4d2e-7c11-7a3b-9f10-0123456789ab", "first")
        insertV1("019a4d2e-7c12-7a3b-9f10-0123456789ab", "second")

        assertEquals(1, flyway("2").migrate().migrationsExecuted)

        assertEquals("u019a4d2e7c117a3b9f1", username("019a4d2e-7c11-7a3b-9f10-0123456789ab"))
        assertEquals("u019a4d2e7c127a3b9f1", username("019a4d2e-7c12-7a3b-9f10-0123456789ab"))
    }

    @Test
    fun `V2 뒤에는 비어 있거나 규칙에 어긋나거나 중복된 아이디를 DB가 거부한다`() {
        flyway("2").migrate()
        insertV2("abcd", "first")
        val rejected = listOf("Upper1", "abc", "a".repeat(21), "ab_cd", "abcd")
        rejected.forEach { value -> assertThrows(SQLException::class.java, { insertV2(value, "other") }, value) }
        assertThrows(SQLException::class.java) { insertV1("019a4d2e-7c11-7a3b-9f10-0123456789ab", "other") }
    }
}
