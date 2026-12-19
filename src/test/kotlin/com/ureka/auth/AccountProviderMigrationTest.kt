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

/** V9(약관 3판)까지 운영하던 DB에 V10을 올리는 상황을 흉내 낸다. 공용 테스트 DB를 건드리지 않으려고 전용 DB를 쓴다. */
class AccountProviderMigrationTest {
    private val database = "ureka_auth_provider_migration_test"
    private val adminUrl = "jdbc:postgresql://127.0.0.1:54329/postgres"
    private val url = "jdbc:postgresql://127.0.0.1:54329/$database"

    private fun admin(sql: String) = DriverManager.getConnection(adminUrl, "postgres", "").use { it.createStatement().execute(sql) }

    private fun flyway(target: String) = Flyway.configure()
        .dataSource(url, "postgres", "")
        .schemas("auth")
        .createSchemas(true)
        .target(MigrationVersion.fromVersion(target))
        .load()

    private fun update(sql: String) = DriverManager.getConnection(url, "postgres", "").use { it.createStatement().executeUpdate(sql) }

    private fun row(sql: String): List<String?> = DriverManager.getConnection(url, "postgres", "").use { connection ->
        connection.createStatement().executeQuery(sql).use { rs ->
            rs.next()
            (1..rs.metaData.columnCount).map(rs::getString)
        }
    }

    private fun insertSocial(subject: String, extra: String = "", values: String = "") = update(
        "insert into auth.accounts (user_id, provider, provider_subject$extra) values (gen_random_uuid(), 'GOOGLE', '$subject'$values)",
    )

    private fun insertAdminWithoutProvider(username: String) = update(
        "insert into auth.accounts (user_id, username, password_hash, kind, name, status) values (gen_random_uuid(), '$username', 'x', 'ADMIN', '첫 관리자', 'ACTIVE')",
    )

    private fun insertLocal(username: String, email: String, nickname: String) = update(
        "insert into auth.accounts (user_id, provider, provider_subject, username, email, password_hash, nickname, email_verified_at, status) " +
            "values (gen_random_uuid(), 'LOCAL', '$username', '$username', '$email', 'x', '$nickname', now(), 'ACTIVE')",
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
    fun `기존 계정은 일반 계정이 되고 가입 상태는 그대로다`() {
        flyway("9").migrate()
        update(
            "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at, status) " +
                "values (gen_random_uuid(), 'olduser', 'old@example.com', 'x', '옛회원', now(), 'ACTIVE')",
        )
        insertAdminWithoutProvider("rootadmin")

        assertEquals(1, flyway("10").migrate().migrationsExecuted)

        assertEquals(
            listOf("LOCAL", "olduser", "ACTIVE"),
            row("select provider, provider_subject, status from auth.accounts where username = 'olduser'"),
        )
        assertEquals(
            listOf("LOCAL", "rootadmin", "ADMIN", "첫 관리자"),
            row("select provider, provider_subject, kind, name from auth.accounts where username = 'rootadmin'"),
        )
    }

    @Test
    fun `provider를 모르는 이전 버전이 넣은 회원도 일반 계정으로 들어간다`() {
        flyway("10").migrate()
        // 배포 중에는 이전 버전 서버가 V10이 적용된 DB에 이 모양으로 회원을 넣는다.
        update(
            "insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at, status) " +
                "values (gen_random_uuid(), 'olduser', 'old@example.com', 'x', '옛회원', now(), 'ACTIVE')",
        )
        assertEquals(listOf("LOCAL", "olduser"), row("select provider, provider_subject from auth.accounts"))
        assertThrows(SQLException::class.java) { insertLocal("newuser", "old@example.com", "새회원") }
    }

    /** SQL은 ureka-docs guides/첫-슈퍼관리자-만들기.md의 3-2를 그대로 옮긴 것이다. psql 변수 자리만 값으로 바꿨다. */
    @Test
    fun `첫 슈퍼관리자 안내의 SQL을 고치지 않고 쓸 수 있다`() {
        flyway("10").migrate()
        val guide = """
            WITH account AS (
                INSERT INTO auth.accounts (user_id, username, password_hash, kind, name, status, password_change_required)
                SELECT gen_random_uuid(), 'rootadmin', 'x', 'ADMIN', '첫 관리자', 'ACTIVE', TRUE
                 WHERE NOT EXISTS (SELECT 1 FROM auth.user_roles WHERE role = 'SUPER_ADMIN')
                RETURNING user_id
            ), roles AS (
                INSERT INTO auth.user_roles (user_id, role)
                SELECT user_id, role FROM account, unnest(ARRAY['ADMIN', 'SUPER_ADMIN']) AS role
            ), actor AS (
                INSERT INTO auth.actors (actor_id, kind, user_id)
                SELECT gen_random_uuid(), 'MEMBER', user_id FROM account
            )
            SELECT count(*) AS 만든_계정_수 FROM account
        """.trimIndent()
        assertEquals(listOf("1"), row(guide))
        assertEquals(listOf("0"), row(guide))
        assertEquals(
            listOf("LOCAL", "rootadmin", "{ADMIN,SUPER_ADMIN}"),
            row("select c.provider, c.provider_subject, array_agg(r.role order by r.role)::text from auth.accounts c join auth.user_roles r using (user_id) group by c.user_id"),
        )
    }

    @Test
    fun `소셜 계정은 아이디와 비밀번호 없이 가입 대기 상태로 만들어진다`() {
        flyway("10").migrate()
        insertSocial("g-1")
        assertEquals(
            listOf("PENDING_SIGNUP", null, null, null),
            row("select status, username, nickname, email_verified_at::text from auth.accounts where provider_subject = 'g-1'"),
        )
    }

    @Test
    fun `같은 제공자의 같은 사용자는 계정을 하나만 가진다`() {
        flyway("10").migrate()
        insertSocial("g-1")
        assertThrows(SQLException::class.java) { insertSocial("g-1") }
        update("insert into auth.accounts (user_id, provider, provider_subject) values (gen_random_uuid(), 'NAVER', 'g-1')")
    }

    @Test
    fun `이메일 중복은 일반 계정끼리만 막는다`() {
        flyway("10").migrate()
        insertLocal("localuser", "same@example.com", "일반")
        insertSocial("g-1", ", email", ", 'same@example.com'")
        insertSocial("g-2", ", email", ", 'same@example.com'")
        assertThrows(SQLException::class.java) { insertLocal("otheruser", "same@example.com", "다른") }
    }

    /** 그래서 소셜 계정이 하나라도 생긴 뒤에는 V10 이전 이미지로 되돌리지 않는다(docs/sso-integration-guide.md 8장). */
    @Test
    fun `이메일로만 찾는 이전 버전의 조회에는 같은 이메일의 계정이 둘 나온다`() {
        flyway("10").migrate()
        insertLocal("localuser", "same@example.com", "일반")
        insertSocial("g-1", ", email", ", 'same@example.com'")
        assertEquals("2", row("select count(*) from auth.accounts where email = 'same@example.com' and kind = 'MEMBER'").single())
        assertEquals("1", row("select count(*) from auth.accounts where email = 'same@example.com' and provider = 'LOCAL'").single())
    }

    @Test
    fun `규칙에 어긋난 계정은 DB가 거부한다`() {
        flyway("10").migrate()
        val rejected = mapOf(
            "모르는 제공자" to "insert into auth.accounts (user_id, provider, provider_subject) values (gen_random_uuid(), 'KAKAO', 'k-1')",
            "모르는 상태" to "insert into auth.accounts (user_id, provider, provider_subject, status) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'BLOCKED')",
            "빈 제공자 ID" to "insert into auth.accounts (user_id, provider, provider_subject) values (gen_random_uuid(), 'GOOGLE', '  ')",
            "소셜 계정의 아이디" to "insert into auth.accounts (user_id, provider, provider_subject, username) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'someuser')",
            "소셜 계정의 비밀번호" to "insert into auth.accounts (user_id, provider, provider_subject, password_hash) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'x')",
            "닉네임 없는 활성 계정" to "insert into auth.accounts (user_id, provider, provider_subject, status) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'ACTIVE')",
            "비밀번호 없는 일반 계정" to "insert into auth.accounts (user_id, provider, provider_subject, username, email) values (gen_random_uuid(), 'LOCAL', 'someuser', 'someuser', 'a@example.com')",
            "아이디와 다른 일반 계정의 제공자 ID" to "insert into auth.accounts (user_id, provider, provider_subject, username, email, password_hash) " +
                "values (gen_random_uuid(), 'LOCAL', 'another', 'someuser', 'a@example.com', 'x')",
            "이메일 없는 일반 회원" to "insert into auth.accounts (user_id, username, password_hash, nickname, status) values (gen_random_uuid(), 'someuser', 'x', '닉네임', 'WITHDRAWING')",
            "소셜 관리자" to "insert into auth.accounts (user_id, provider, provider_subject, kind, name, status) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'ADMIN', '운영', 'ACTIVE')",
            "이메일 있는 관리자" to "insert into auth.accounts (user_id, username, email, password_hash, kind, name, status) " +
                "values (gen_random_uuid(), 'opsadmin', 'ops@example.com', 'x', 'ADMIN', '운영', 'ACTIVE')",
            "이름 있는 소셜 회원" to "insert into auth.accounts (user_id, provider, provider_subject, name) values (gen_random_uuid(), 'GOOGLE', 'g-1', '이름')",
            "꺼진 소셜 회원" to "insert into auth.accounts (user_id, provider, provider_subject, status) values (gen_random_uuid(), 'GOOGLE', 'g-1', 'DISABLED')",
            "아이디 없이 provider도 안 적은 계정" to "insert into auth.accounts (user_id, email, password_hash) values (gen_random_uuid(), 'a@example.com', 'x')",
            "이메일 인증 없는 활성 일반 계정" to "insert into auth.accounts (user_id, provider, provider_subject, username, email, password_hash, nickname, status) " +
                "values (gen_random_uuid(), 'LOCAL', 'someuser', 'someuser', 'a@example.com', 'x', '닉네임', 'ACTIVE')",
        )
        rejected.forEach { (name, sql) -> assertThrows(SQLException::class.java, { update(sql) }, name) }
    }
}
