package com.ureka.auth

import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import com.ureka.auth.support.withdrawalBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountApiTest : IntegrationTest() {
    private fun signup() = call("POST", "/users", signupBody(proofFor("a@example.com")))
    private fun access(r: com.ureka.auth.support.ApiResult) = r.body.path("data").path("accessToken").asText()

    @Test
    fun `공개 API도 보낸 토큰이 잘못되면 401이다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("GET", "/terms", bearer = "garbage").errorCode())
    }

    @Test
    fun `인증 상태 API는 없고 이전 경로도 없다`() {
        val token = access(signup())
        assertEquals(404, callRaw("/api/auth/v1/auth/status", bearer = token))
        assertEquals(404, callRaw("/api/v1/users/me", bearer = token))
        assertEquals(404, callRaw("/api/v1/auth/tokens", method = "POST", bearer = token))
    }

    @Test
    fun `탈퇴하면 202, 정리가 끝나면 계정과 연결 데이터 삭제, 모든 토큰 폐기다`() {
        val joined = signup()
        val second = call("POST", "/login", """{"loginId":"a@example.com","password":"$PASSWORD"}""")
        val r = call("DELETE", "/users/me", withdrawalBody(), bearer = access(joined))
        assertEquals(202, r.status)
        worker.runOnce()
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.user_consents", Int::class.java))
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.email_verifications", Int::class.java))
        assertEquals(401, call("GET", "/users/me", bearer = access(second)).status)
        assertEquals(401, call("POST", "/token/refresh", cookie = refreshCookie(second)).status)
        assertEquals(401, call("POST", "/login", """{"loginId":"a@example.com","password":"$PASSWORD"}""").status)
    }

    @Test
    fun `탈퇴한 이메일로 다시 가입할 수 있다`() {
        call("DELETE", "/users/me", withdrawalBody(), bearer = access(signup()))
        worker.runOnce()
        assertEquals(201, call("POST", "/users", signupBody(proofFor("a@example.com"))).status)
    }

    private fun guest(bearer: String? = null) = call("POST", "/guest-tokens", bearer = bearer)
    private fun guestToken(r: com.ureka.auth.support.ApiResult) = r.body.path("data").path("accessToken").asText()

    @Test
    fun `비회원 토큰을 발급하고 7일 뒤 만료한다`() {
        val r = guest()
        assertEquals(201, r.status)
        assertEquals(setOf("accessToken", "expiresAt"), r.body.path("data").fieldNames().asSequence().toSet())
        assertEquals("2026-11-11T09:00:00+09:00", r.body.path("data").path("expiresAt").asText())
        assertEquals(200, call("GET", "/terms", bearer = guestToken(r)).status)
        clock.advance(java.time.Duration.ofDays(7))
        assertEquals("AUTH_TOKEN_EXPIRED", call("GET", "/terms", bearer = guestToken(r)).errorCode())
    }

    @Test
    fun `유효한 비회원 토큰을 재사용하면 200과 같은 토큰을 돌려주고 만료를 연장하지 않는다`() {
        val first = guest()
        clock.advance(java.time.Duration.ofDays(1))
        val again = guest(guestToken(first))
        assertEquals(200, again.status)
        assertEquals(guestToken(first), guestToken(again))
        assertEquals(setOf("accessToken", "expiresAt"), again.body.path("data").fieldNames().asSequence().toSet())
        assertEquals("2026-11-11T09:00:00+09:00", again.body.path("data").path("expiresAt").asText())
    }

    @Test
    fun `비회원 발급에 회원 토큰이나 잘못된 토큰을 보내면 401이다`() {
        assertEquals("AUTH_UNAUTHORIZED", guest(access(signup())).errorCode())
        assertEquals("AUTH_UNAUTHORIZED", guest("garbage").errorCode())
    }

    @Test
    fun `비회원 토큰으로 회원 API를 호출하면 401이다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("GET", "/users/me", bearer = guestToken(guest())).errorCode())
    }

    @Test
    fun `닉네임을 수정하고 가입과 같은 규칙을 적용한다`() {
        val token = access(signup())
        val r = call("PATCH", "/users/me", """{"nickname":"새이름"}""", bearer = token)
        assertEquals(200, r.status)
        assertEquals("새이름", r.body.path("data").path("user").path("nickname").asText())
        assertEquals("auser", r.body.path("data").path("user").path("username").asText())
        assertEquals("새이름", call("GET", "/users/me", bearer = token).body.path("data").path("user").path("nickname").asText())
        assertEquals(400, call("PATCH", "/users/me", """{"nickname":"가 나"}""", bearer = token).status)
        assertEquals(400, call("PATCH", "/users/me", "{}", bearer = token).status)
        assertEquals(400, call("PATCH", "/users/me", """{"email":"x@example.com"}""", bearer = token).status)
        assertEquals(200, call("PATCH", "/users/me", """{"nickname":"새이름"}""", bearer = token).status)
    }

    @Test
    fun `다른 회원의 닉네임으로는 바꿀 수 없다`() {
        val first = signup()
        call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", nickname = "Taken"))
        val r = call("PATCH", "/users/me", """{"nickname":"taken"}""", bearer = access(first))
        assertEquals(409, r.status)
        assertEquals("USER_NICKNAME_DUPLICATED", r.errorCode())
        assertEquals(0, r.body.path("error").path("details").size())
    }

    @Test
    fun `약관 변경 안내는 변경 요약이 있는 효력 발생 버전만 돌려준다`() {
        jdbc.update(
            "insert into auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at, change_summary) values " +
                "('$idA', 'service', '2', '새 약관', '본문', true, '2026-11-01T00:00:00Z', '제3조 변경'), " +
                "(gen_random_uuid(), 'service', '3', '약관', '본문', true, '2026-12-01T00:00:00Z', '미래 변경')",
        )
        val items = call("GET", "/terms/changes").body.path("data").path("items")
        assertEquals(1, items.size())
        val item = items.get(0)
        assertEquals(idA, item.path("termId").asText())
        assertEquals(setOf("termId", "title", "version", "changedAt"), item.fieldNames().asSequence().toSet())
        assertEquals("새 약관", item.path("title").asText())
        assertEquals("2", item.path("version").asText())
        assertEquals("2026-11-01T09:00:00+09:00", item.path("changedAt").asText())
    }

    private fun change(term: String, version: String, id: String, at: String) = jdbc.update(
        "insert into auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at, change_summary) values " +
            "(?::uuid, ?, ?, '약관', '본문', true, ?::timestamptz, '변경')",
        id, term, version, at,
    )

    private fun changeIds(query: String = "") = call("GET", "/terms/changes$query").body.path("data").path("items").toList().map { it.path("termId").asText() }

    private val idA = "00000000-0000-7000-8000-00000000000a"
    private val idB = "00000000-0000-7000-8000-00000000000b"
    private val idC = "00000000-0000-7000-8000-00000000000c"

    @Test
    fun `약관 변경은 효력일 내림차순이고 같으면 termId 오름차순이다`() {
        change("service", "2", idB, "2026-10-01T00:00:00Z")
        change("privacy", "2", idC, "2026-10-01T00:00:00Z")
        change("marketing", "2", idA, "2026-09-01T00:00:00Z")
        change("zzz", "1", idA.dropLast(1) + "9", "2026-10-01T00:00:00Z")
        assertEquals(listOf(idA.dropLast(1) + "9", idB, idC, idA), changeIds())
    }

    @Test
    fun `after를 주면 그 시각 뒤에 효력이 생긴 변경만 돌려준다`() {
        change("service", "2", idA, "2026-09-01T00:00:00Z")
        change("privacy", "2", idB, "2026-10-01T00:00:00Z")
        assertEquals(listOf(idB), changeIds("?after=2026-09-01T00:00:00Z"))
        assertEquals(listOf(idB, idA), changeIds("?after=2026-08-31T23:59:59Z"))
        assertEquals(listOf(idB), changeIds("?after=2026-09-01T09:00:00%2B09:00"))
        assertEquals(emptyList<String>(), changeIds("?after=2026-10-01T00:00:00Z"))
    }

    @Test
    fun `after 형식이 틀리면 400이다`() {
        for (value in listOf("yesterday", "2026-13-01T00:00:00Z", "2026-09-01", "")) {
            val r = call("GET", "/terms/changes?after=$value")
            assertEquals("COMMON_INVALID_INPUT", r.errorCode(), value)
            assertEquals("after", r.body.path("error").path("details").get(0).path("field").asText())
        }
    }

    @Test
    fun `헬스 체크는 인증 없이 접근할 수 있다`() {
        assertEquals(200, callRaw("/actuator/health"))
        assertEquals(200, callRaw("/actuator/health/liveness"))
        assertEquals(200, callRaw("/actuator/health/readiness"))
        // 레포 공통 프로브 경로(k8s)
        assertEquals(200, callRaw("/healthz"))
        assertEquals(200, callRaw("/readyz"))
    }

    @Test
    fun `공개 API도 Bearer가 아닌 Authorization은 401이고 소문자 bearer는 받는다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("GET", "/terms", authorization = "Basic dTpw").errorCode())
        val token = access(signup())
        assertEquals(200, call("GET", "/users/me", authorization = "bearer $token").status)
    }

    @Test
    fun `내 정보는 아이디까지 돌려주고 나머지 사용자 필드는 없다`() {
        val token = access(signup())
        val user = call("GET", "/users/me", bearer = token).body.path("data").path("user")
        assertEquals(setOf("userId", "username", "nickname", "email"), user.fieldNames().asSequence().toSet())
        assertEquals("auser", user.path("username").asText())
    }

    @Test
    fun `바깥에서 보낸 요청 ID는 쓰지 않고 서버가 만든 값을 응답 헤더와 meta에 쓴다`() {
        val r = call("GET", "/terms", requestId = "req_from-outside.1")
        val issued = r.header("X-Request-Id")!!
        assertNotEquals("req_from-outside.1", issued)
        assertTrue(issued.startsWith("req_"), issued)
        assertEquals(issued, r.body.path("meta").path("requestId").asText())
    }
}
