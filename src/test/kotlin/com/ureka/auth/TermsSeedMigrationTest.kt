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
        assertEquals(listOf(listOf("13")), query("select count(*) from auth.term_versions"))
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
    fun `4판은 서비스·개인정보에 구글 가입 내용만 더하고 나머지 줄은 3판 그대로다`() {
        fun lines(code: String, version: String) =
            query("select body from auth.term_versions where term_code = '$code' and version = '$version'").single().single()!!.lines()
        fun added(code: String) = lines(code, "4") - lines(code, "3").toSet()
        fun removed(code: String) = lines(code, "3") - lines(code, "4").toSet()

        assertEquals(
            listOf(
                "구글로 가입하는 경우: 아이디와 비밀번호 대신 구글 계정 식별값(구글이 계정마다 정한 고유 번호)을 받습니다. 이메일은 구글이 제공하는 경우에만 받습니다. 구글 로그인을 마치면 닉네임 입력과 약관 동의 전에도 이 값을 임시로 저장합니다",
                "목적: 회원 확인, 로그인, 서비스 이용에 필요한 안내. 이메일 인증과 아이디·비밀번호 찾기는 이메일로 가입한 경우에만 씁니다. 구글로 가입하는 경우에는 구글 계정 확인과 가입 진행(닉네임 입력, 약관 동의)에 씁니다",
                "보유 기간: 탈퇴할 때까지. 구글 로그인만 하고 가입을 끝내지 않으면 7일이 지난 뒤 삭제합니다. 삭제는 정해진 주기로 하므로 7일이 지난 직후가 아닐 수 있습니다",
            ),
            added("privacy"),
        )
        assertEquals(
            listOf("목적: 회원 확인, 로그인, 이메일 인증, 아이디·비밀번호 찾기, 서비스 이용에 필요한 안내", "보유 기간: 탈퇴할 때까지"),
            removed("privacy"),
        )
        // 정확히 7일째 같은 시각에 지운다고 쓰지 않는다
        assertEquals(false, lines("privacy", "4").any { it.contains("정확히") })
        val service = added("service")
        assertEquals(1, service.size)
        assertEquals(true, service[0].endsWith("구글 계정으로 가입할 때는 구글 로그인을 한 뒤 닉네임을 입력하고 이 약관에 동의하면 완료됩니다."))
        assertEquals(1, removed("service").size)

        val rows = query(
            "select n.term_code, n.title = p.title, n.required = p.required, n.change_summary is not null " +
                "from auth.term_versions n join auth.term_versions p on p.term_code = n.term_code and p.version = '3' " +
                "where n.version = '4' order by n.term_code",
        )
        assertEquals(listOf(listOf("privacy", "t", "t", "t"), listOf("service", "t", "t", "t")), rows)
        // 시행 시각은 3판 뒤이며, 마이그레이션이 돈 때(배포 시점)를 넘지 않는다
        assertEquals(
            listOf(listOf("2", "t", "t")),
            query(
                "select count(*), min(effective_at) >= '2026-12-20T00:00:01Z', max(effective_at) <= now() or max(effective_at) = '2026-12-20T00:00:01Z' " +
                    "from auth.term_versions where version = '4'",
            ),
        )
        // TermService.current()와 같은 조건: 적용 뒤에는 3판이 아니라 4판이 나와야 한다
        val current = query(
            "select distinct on (term_code) term_code, version from auth.term_versions " +
                "where effective_at <= (select max(effective_at) from auth.term_versions) order by term_code, effective_at desc",
        )
        assertEquals(listOf(listOf("age14", "2"), listOf("marketing", "3"), listOf("privacy", "4"), listOf("service", "4")), current)
    }

    @Test
    fun `새 약관 글에 정하지 않은 빈칸이 남아 있지 않다`() {
        val blanks = query(
            "select term_code, (regexp_matches(body, '【[^】]*】', 'g'))[1] from auth.term_versions " +
                "where effective_at >= '2026-12-20T00:00:00Z' order by 1, 2",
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
