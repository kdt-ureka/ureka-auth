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

/** 회원이 이미 있는 DB에 V8(관리자 계정)을 올려도 회원 행이 그대로인지 본다. 전용 DB를 만들고 지운다. */
class AdminAccountsMigrationTest {
    private val database = "ureka_auth_admin_migration_test"
    private val adminUrl = "jdbc:postgresql://127.0.0.1:54329/postgres"
    private val url = "jdbc:postgresql://127.0.0.1:54329/$database"

    private fun admin(sql: String) = DriverManager.getConnection(adminUrl, "postgres", "").use { it.createStatement().execute(sql) }

    private fun flyway(target: String) = Flyway.configure()
        .dataSource(url, "postgres", "")
        .schemas("auth")
        .createSchemas(true)
        .target(MigrationVersion.fromVersion(target))
        .load()

    private fun run(sql: String): Int = DriverManager.getConnection(url, "postgres", "").use { it.createStatement().executeUpdate(sql) }

    private fun text(sql: String): String? = DriverManager.getConnection(url, "postgres", "").use { connection ->
        connection.createStatement().executeQuery(sql).use { rs -> rs.next(); rs.getString(1) }
    }

    private val member = "019a4d2e-7c11-7a3b-9f10-0123456789ab"
    private val leaving = "019a4d2e-7c12-7a3b-9f10-0123456789ab"

    @BeforeEach
    fun createDatabase() {
        admin("drop database if exists $database")
        admin("create database $database")
        flyway("7").migrate()
        run(
            "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at, status) values " +
                "('$member', 'firstuser', 'first@example.com', 'x', 'first', now(), 'ACTIVE'), " +
                "('$leaving', 'seconduser', 'second@example.com', 'x', 'second', now(), 'WITHDRAWING')",
        )
        run("insert into auth.user_roles (user_id, role) values ('$member', 'USER'), ('$member', 'ADMIN'), ('$leaving', 'USER')")
    }

    @AfterEach
    fun dropDatabase() {
        admin("drop database if exists $database")
    }

    @Test
    fun `회원이 있어도 V8이 성공하고 회원 행과 역할은 그대로다`() {
        assertEquals(1, flyway("8").migrate().migrationsExecuted)

        assertEquals("2", text("select count(*) from auth.accounts where kind = 'MEMBER'"))
        assertEquals("0", text("select count(*) from auth.accounts where kind <> 'MEMBER'"))
        assertEquals("first@example.com|first|ACTIVE|false", text("select email || '|' || nickname || '|' || status || '|' || password_change_required from auth.accounts where user_id = '$member'"))
        assertEquals("WITHDRAWING", text("select status from auth.accounts where user_id = '$leaving'"))
        assertEquals("3", text("select count(*) from auth.user_roles"))
    }

    @Test
    fun `V8 뒤에는 관리자 계정과 SUPER_ADMIN 역할을 넣을 수 있다`() {
        flyway("8").migrate()
        // 운영에서 첫 슈퍼관리자를 넣는 것과 같은 모양이다.
        run(
            "insert into auth.accounts (user_id, username, password_hash, kind, name, status, password_change_required) " +
                "values ('019a4d2e-7c13-7a3b-9f10-0123456789ab', 'rootadmin', 'x', 'ADMIN', '첫 관리자', 'ACTIVE', true)",
        )
        run("insert into auth.user_roles (user_id, role) values ('019a4d2e-7c13-7a3b-9f10-0123456789ab', 'ADMIN'), ('019a4d2e-7c13-7a3b-9f10-0123456789ab', 'SUPER_ADMIN')")
        assertEquals(1, run("update auth.accounts set status = 'DISABLED' where username = 'rootadmin'"))
        // 회원 아이디와 겹치는 관리자 계정은 만들 수 없다.
        assertThrows(SQLException::class.java) {
            run("insert into auth.accounts (user_id, username, password_hash, kind, name, status) values (gen_random_uuid(), 'firstuser', 'x', 'ADMIN', '겹침', 'ACTIVE')")
        }
    }

    @Test
    fun `V8 뒤에도 회원에게 걸려 있던 필수 조건은 그대로 막는다`() {
        flyway("8").migrate()
        val rejected = listOf(
            // 회원인데 이메일이 없다.
            "insert into auth.accounts (user_id, username, password_hash, nickname, email_verified_at, status) values (gen_random_uuid(), 'thirduser', 'x', 'third', now(), 'ACTIVE')",
            // 회원인데 닉네임이 없다.
            "update auth.accounts set nickname = null where user_id = '$member'",
            // 회원은 끌 수 없다. 끄기는 관리자 계정만 있다.
            "update auth.accounts set status = 'DISABLED' where user_id = '$member'",
            // 관리자인데 이름이 없다.
            "insert into auth.accounts (user_id, username, password_hash, kind, status) values (gen_random_uuid(), 'opsadmin01', 'x', 'ADMIN', 'ACTIVE')",
            // 관리자는 이메일을 갖지 않는다.
            "insert into auth.accounts (user_id, username, email, password_hash, kind, name, status) values (gen_random_uuid(), 'opsadmin02', 'ops@example.com', 'x', 'ADMIN', '운영', 'ACTIVE')",
            // 관리자 계정은 가입 대기나 탈퇴 중이 될 수 없다.
            "insert into auth.accounts (user_id, username, password_hash, kind, name, status) values (gen_random_uuid(), 'opsadmin03', 'x', 'ADMIN', '운영', 'WITHDRAWING')",
            // 모르는 종류와 역할.
            "update auth.accounts set kind = 'ROOT' where user_id = '$member'",
            "insert into auth.user_roles (user_id, role) values ('$member', 'OWNER')",
        )
        rejected.forEach { sql -> assertThrows(SQLException::class.java, { run(sql) }, sql) }
    }
}
