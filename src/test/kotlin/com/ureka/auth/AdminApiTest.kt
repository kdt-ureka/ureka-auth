package com.ureka.auth

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import com.ureka.common.Secrets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

/** 관리자 전용 계정과 회원 목록 (API-AUTH-016~023). */
class AdminApiTest : IntegrationTest() {
    private lateinit var rootId: UUID

    /** 첫 슈퍼관리자는 API가 없다. 운영과 같은 방식으로 DB에 직접 넣는다. */
    @BeforeEach
    fun seedSuperAdmin() {
        rootId = seedAdmin("rootadmin", "첫 관리자", superAdmin = true)
    }

    private fun seedAdmin(username: String, name: String, superAdmin: Boolean = false, password: String = PASSWORD): UUID {
        val id = Secrets.uuidV7()
        // 만든 시각은 시험용 시계에 맞춘다. DB 기본값(진짜 지금)을 쓰면 API로 만든 계정보다 늦게 만든 것처럼 보인다.
        val now = java.sql.Timestamp.from(clock.instant().minusSeconds(60))
        jdbc.update(
            "insert into auth.accounts (user_id, username, password_hash, kind, name, status, created_at, updated_at) values (?, ?, ?, 'ADMIN', ?, 'ACTIVE', ?, ?)",
            id, username, encoder.encode(password), name, now, now,
        )
        jdbc.update("insert into auth.user_roles (user_id, role) values (?, 'ADMIN')", id)
        if (superAdmin) jdbc.update("insert into auth.user_roles (user_id, role) values (?, 'SUPER_ADMIN')", id)
        jdbc.update("insert into auth.actors (actor_id, kind, user_id, created_at) values (?, 'MEMBER', ?, ?)", Secrets.uuidV7(), id, now)
        return id
    }

    private fun signup(email: String, nickname: String = "규진"): ApiResult =
        call("POST", "/users", signupBody(proofFor(email), email = email, nickname = nickname)).also { assertEquals(201, it.status) }

    private fun adminLogin(username: String = "rootadmin", password: String = PASSWORD) =
        call("POST", "/admin/login", """{"username":"$username","password":"$password"}""")

    private fun access(r: ApiResult) = r.body.path("data").path("accessToken").asText()
    private fun rootToken() = access(adminLogin().also { assertEquals(200, it.status) })
    private fun claims(token: String): JsonNode = json.readTree(Base64.getUrlDecoder().decode(token.split(".")[1]))

    private fun create(token: String, username: String, name: String = "운영 담당", temporaryPassword: String? = null): ApiResult {
        val password = temporaryPassword?.let { ""","temporaryPassword":"$it"""" }.orEmpty()
        return call("POST", "/admin/accounts", """{"username":"$username","name":"$name"$password}""", bearer = token)
    }

    private fun column(name: String, id: Any): String? =
        jdbc.queryForObject("select $name::text from auth.accounts where user_id = ?::uuid", String::class.java, id.toString())

    // --- 로그인 (API-AUTH-016) ---

    @Test
    fun `관리자 로그인은 관리자 정보와 토큰과 쿠키를 주고 토큰에 관리자 아이디를 싣는다`() {
        val login = adminLogin()
        assertEquals(200, login.status)
        val admin = login.body.path("data").path("admin")
        assertEquals(rootId.toString(), admin.path("accountId").asText())
        assertEquals("rootadmin", admin.path("username").asText())
        assertEquals("첫 관리자", admin.path("name").asText())
        assertEquals("SUPER_ADMIN", admin.path("role").asText())
        assertFalse(login.body.path("data").path("passwordChangeRequired").asBoolean())
        assertTrue(refreshCookie(login).startsWith("refreshToken="))

        val claims = claims(access(login))
        // 회원 토큰과 같은 모양에 username 하나만 더 있다. ops가 이 모양으로 검사한다.
        assertEquals(setOf("iss", "sub", "actor_id", "typ", "fid", "roles", "username", "iat", "exp"), claims.fieldNames().asSequence().toSet())
        assertEquals(rootId.toString(), claims.path("sub").asText())
        assertNotEquals(claims.path("sub").asText(), claims.path("actor_id").asText())
        assertEquals(listOf("ADMIN", "SUPER_ADMIN"), claims.path("roles").map { it.asText() })
        assertEquals("rootadmin", claims.path("username").asText())
        assertNotNull(column("last_login_at", rootId))
    }

    @Test
    fun `재발급한 토큰에도 관리자 아이디가 그대로 있다`() {
        val refreshed = call("POST", "/token/refresh", cookie = refreshCookie(adminLogin()))
        assertEquals(200, refreshed.status)
        assertEquals("rootadmin", claims(access(refreshed)).path("username").asText())
    }

    @Test
    fun `관리자 로그인과 일반 로그인은 서로의 계정을 받지 않는다`() {
        signup("a@example.com")
        // 관리자 계정 → 관리자 로그인만 된다.
        assertEquals(200, adminLogin().status)
        val adminOnMember = call("POST", "/login", """{"loginId":"rootadmin","password":"$PASSWORD"}""")
        assertEquals(401, adminOnMember.status)
        assertEquals("AUTH_INVALID_CREDENTIALS", adminOnMember.errorCode())
        // 회원 계정 → 일반 로그인만 된다.
        assertEquals(200, call("POST", "/login", """{"loginId":"auser","password":"$PASSWORD"}""").status)
        val memberOnAdmin = adminLogin("auser")
        assertEquals(401, memberOnAdmin.status)
        assertEquals("AUTH_INVALID_CREDENTIALS", memberOnAdmin.errorCode())
    }

    @Test
    fun `비밀번호가 틀리거나 없는 계정이거나 꺼진 계정이면 같은 401이다`() {
        val disabled = seedAdmin("offadmin", "꺼진 계정")
        jdbc.update("update auth.accounts set status = 'DISABLED' where user_id = ?", disabled)
        for (attempt in listOf(adminLogin(password = "wrong-pass-1"), adminLogin("nosuchadmin"), adminLogin("offadmin"), adminLogin("ROOT ADMIN"))) {
            assertEquals(401, attempt.status)
            assertEquals("AUTH_INVALID_CREDENTIALS", attempt.errorCode())
            assertTrue(attempt.cookies().isEmpty())
        }
        assertNull(column("last_login_at", disabled))
    }

    @Test
    fun `아이디나 비밀번호를 비우면 400이다`() {
        assertEquals(400, call("POST", "/admin/login", """{"password":"$PASSWORD"}""").status)
        assertEquals(400, call("POST", "/admin/login", """{"username":"rootadmin"}""").status)
    }

    // --- 내 정보 (API-AUTH-017) ---

    @Test
    fun `내 관리자 정보는 관리자 계정만 볼 수 있다`() {
        val me = call("GET", "/admin/me", bearer = rootToken())
        assertEquals(200, me.status)
        assertEquals("rootadmin", me.body.path("data").path("admin").path("username").asText())
        assertEquals("SUPER_ADMIN", me.body.path("data").path("admin").path("role").asText())
        assertFalse(me.body.path("data").path("passwordChangeRequired").asBoolean())

        assertEquals(401, call("GET", "/admin/me").status)
        val member = access(signup("a@example.com"))
        assertEquals(403, call("GET", "/admin/me", bearer = member).status)
        // 회원에게 ADMIN 역할이 붙어 있어도 관리자 전용 계정이 아니면 막는다.
        jdbc.update("insert into auth.user_roles (user_id, role) select user_id, 'ADMIN' from auth.accounts where kind = 'MEMBER'")
        val memberWithRole = access(call("POST", "/login", """{"loginId":"auser","password":"$PASSWORD"}"""))
        assertEquals("AUTH_FORBIDDEN", call("GET", "/admin/me", bearer = memberWithRole).errorCode())
        val guest = access(call("POST", "/guest-tokens"))
        assertEquals(403, call("GET", "/admin/me", bearer = guest).status)
    }

    @Test
    fun `관리자 토큰으로 회원의 내 정보는 볼 수 없다`() {
        assertEquals(401, call("GET", "/users/me", bearer = rootToken()).status)
    }

    // --- 계정 만들기 (API-AUTH-020) ---

    @Test
    fun `슈퍼관리자가 만든 계정은 ADMIN이고 임시 비밀번호로 로그인하면 변경이 필요하다고 나온다`() {
        val created = create(rootToken(), "opsadmin01")
        assertEquals(201, created.status)
        val account = created.body.path("data").path("account")
        assertEquals("opsadmin01", account.path("username").asText())
        assertEquals("운영 담당", account.path("name").asText())
        assertEquals("ADMIN", account.path("role").asText())
        assertEquals("ACTIVE", account.path("status").asText())
        assertTrue(account.path("lastLoginAt").isNull)
        val temporary = created.body.path("data").path("temporaryPassword").asText()
        assertEquals(16, temporary.length)
        // 임시 비밀번호는 응답에만 있다. DB에는 해시만 남는다.
        assertNotEquals(temporary, column("password_hash", account.path("accountId").asText()))

        val login = adminLogin("opsadmin01", temporary)
        assertEquals(200, login.status)
        assertTrue(login.body.path("data").path("passwordChangeRequired").asBoolean())
        assertEquals("ADMIN", login.body.path("data").path("admin").path("role").asText())
        assertEquals(listOf("ADMIN"), claims(access(login)).path("roles").map { it.asText() })
    }

    @Test
    fun `임시 비밀번호를 직접 정할 수 있고 규칙에 안 맞으면 400이다`() {
        val token = rootToken()
        val created = create(token, "opsadmin02", temporaryPassword = "first-pass-01")
        assertEquals(201, created.status)
        assertEquals("first-pass-01", created.body.path("data").path("temporaryPassword").asText())
        assertEquals(200, adminLogin("opsadmin02", "first-pass-01").status)
        assertEquals(400, create(token, "opsadmin03", temporaryPassword = "short").status)
    }

    @Test
    fun `아이디가 관리자나 회원과 겹치면 409이고 형식이 틀리면 400이다`() {
        signup("a@example.com")
        val token = rootToken()
        for (taken in listOf("rootadmin", "auser")) {
            val duplicate = create(token, taken)
            assertEquals(409, duplicate.status)
            assertEquals("AUTH_DUPLICATED_VALUE", duplicate.errorCode())
        }
        for (invalid in listOf("ops-admin-01", "Ops01", "abc")) assertEquals(400, create(token, invalid).status)
        assertEquals(400, call("POST", "/admin/accounts", """{"username":"opsadmin04"}""", bearer = token).status)
        assertEquals(400, create(token, "opsadmin04", name = " ").status)
        assertEquals(400, create(token, "opsadmin04", name = "가".repeat(31)).status)
    }

    @Test
    fun `회원은 관리자 아이디로 가입할 수 없고 사용 가능 확인에서도 쓸 수 없다고 나온다`() {
        val available = call("GET", "/account-availability?field=USERNAME&value=rootadmin")
        assertFalse(available.body.path("data").path("available").asBoolean())
        val taken = call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", username = "rootadmin"))
        assertEquals(409, taken.status)
    }

    // --- 권한 (API-AUTH-019~022) ---

    @Test
    fun `계정 목록 만들기 끄기 지우기는 슈퍼관리자만 한다`() {
        val root = rootToken()
        val temporary = create(root, "opsadmin01").body.path("data").path("temporaryPassword").asText()
        val admin = access(adminLogin("opsadmin01", temporary))
        val member = access(signup("a@example.com"))
        for (token in listOf(admin, member)) {
            assertEquals(403, call("GET", "/admin/accounts", bearer = token).status)
            assertEquals(403, create(token, "another01").status)
            assertEquals(403, call("PATCH", "/admin/accounts/$rootId", """{"status":"DISABLED"}""", bearer = token).status)
            assertEquals(403, call("DELETE", "/admin/accounts/$rootId", bearer = token).status)
        }
        assertEquals(401, call("GET", "/admin/accounts").status)
        assertEquals("ACTIVE", column("status", rootId))

        val list = call("GET", "/admin/accounts", bearer = root)
        assertEquals(200, list.status)
        assertEquals(listOf("rootadmin", "opsadmin01"), list.body.path("data").path("items").map { it.path("username").asText() })
        assertEquals(listOf("SUPER_ADMIN", "ADMIN"), list.body.path("data").path("items").map { it.path("role").asText() })
        // 방금 로그인한 계정은 마지막 로그인 시각이 있다.
        assertFalse(list.body.path("data").path("items")[1].path("lastLoginAt").isNull)
    }

    // --- 끄기·켜기 (API-AUTH-021) ---

    @Test
    fun `끈 계정은 로그인도 재발급도 쓰던 토큰도 바로 막히고 다시 켜면 로그인된다`() {
        val root = rootToken()
        val created = create(root, "opsadmin01", temporaryPassword = "first-pass-01")
        val id = created.body.path("data").path("account").path("accountId").asText()
        val session = adminLogin("opsadmin01", "first-pass-01")
        assertEquals(200, call("GET", "/admin/me", bearer = access(session)).status)

        val off = call("PATCH", "/admin/accounts/$id", """{"status":"DISABLED"}""", bearer = root)
        assertEquals(200, off.status)
        assertEquals("DISABLED", off.body.path("data").path("account").path("status").asText())

        assertEquals(401, adminLogin("opsadmin01", "first-pass-01").status)
        assertEquals(401, call("POST", "/token/refresh", cookie = refreshCookie(session)).status)
        assertEquals(401, call("GET", "/admin/me", bearer = access(session)).status)

        val on = call("PATCH", "/admin/accounts/$id", """{"status":"ACTIVE"}""", bearer = root)
        assertEquals("ACTIVE", on.body.path("data").path("account").path("status").asText())
        assertEquals(200, adminLogin("opsadmin01", "first-pass-01").status)
    }

    @Test
    fun `본인 계정은 끄거나 지울 수 없다`() {
        val root = rootToken()
        val off = call("PATCH", "/admin/accounts/$rootId", """{"status":"DISABLED"}""", bearer = root)
        assertEquals(409, off.status)
        assertEquals("AUTH_ADMIN_ACCOUNT_PROTECTED", off.errorCode())
        val delete = call("DELETE", "/admin/accounts/$rootId", bearer = root)
        assertEquals(409, delete.status)
        assertEquals("AUTH_ADMIN_ACCOUNT_PROTECTED", delete.errorCode())
        assertEquals("ACTIVE", column("status", rootId))
        // 막힌 뒤에도 쓰던 세션은 그대로다.
        assertEquals(200, call("GET", "/admin/me", bearer = root).status)
    }

    @Test
    fun `다른 슈퍼관리자는 끌 수 있다`() {
        val second = seedAdmin("rootadmin2", "둘째 관리자", superAdmin = true)
        assertEquals(200, call("PATCH", "/admin/accounts/$second", """{"status":"DISABLED"}""", bearer = rootToken()).status)
        assertEquals("DISABLED", column("status", second))
    }

    @Test
    fun `없는 계정이나 회원 계정이나 틀린 상태값은 바꾸지 못한다`() {
        val root = rootToken()
        signup("a@example.com")
        val memberId = jdbc.queryForObject("select user_id::text from auth.accounts where kind = 'MEMBER'", String::class.java)
        for (id in listOf(UUID.randomUUID().toString(), memberId, "not-a-uuid")) {
            assertEquals(404, call("PATCH", "/admin/accounts/$id", """{"status":"DISABLED"}""", bearer = root).status)
            assertEquals(404, call("DELETE", "/admin/accounts/$id", bearer = root).status)
        }
        assertEquals("ACTIVE", column("status", memberId!!))
        val id = create(root, "opsadmin01").body.path("data").path("account").path("accountId").asText()
        for (body in listOf("""{"status":"WITHDRAWING"}""", """{"status":null}""", "{}"))
            assertEquals(400, call("PATCH", "/admin/accounts/$id", body, bearer = root).status)
    }

    // --- 지우기 (API-AUTH-022) ---

    @Test
    fun `지운 계정은 사라지고 쓰던 토큰도 막힌다`() {
        val root = rootToken()
        val id = create(root, "opsadmin01", temporaryPassword = "first-pass-01").body.path("data").path("account").path("accountId").asText()
        val session = adminLogin("opsadmin01", "first-pass-01")

        assertEquals(204, call("DELETE", "/admin/accounts/$id", bearer = root).status)
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.accounts where user_id = ?::uuid", Int::class.java, id))
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.actors where user_id = ?::uuid", Int::class.java, id))
        assertEquals(401, call("GET", "/admin/me", bearer = access(session)).status)
        assertEquals(401, adminLogin("opsadmin01", "first-pass-01").status)
        assertEquals(404, call("DELETE", "/admin/accounts/$id", bearer = root).status)
        // 지운 아이디는 다시 쓸 수 있다.
        assertEquals(201, create(root, "opsadmin01").status)
    }

    // --- 비밀번호 바꾸기 (API-AUTH-018) ---

    @Test
    fun `비밀번호를 바꾸면 변경 필요 표시가 꺼지고 쓰던 세션은 그대로다`() {
        val temporary = create(rootToken(), "opsadmin01").body.path("data").path("temporaryPassword").asText()
        val session = adminLogin("opsadmin01", temporary)
        val token = access(session)
        assertTrue(call("GET", "/admin/me", bearer = token).body.path("data").path("passwordChangeRequired").asBoolean())

        val changed = call("POST", "/admin/password", """{"newPassword":"new-pass-0001"}""", bearer = token)
        assertEquals(204, changed.status)
        // 다시 로그인하지 않아도 쓰던 토큰과 쿠키가 그대로 된다.
        assertFalse(call("GET", "/admin/me", bearer = token).body.path("data").path("passwordChangeRequired").asBoolean())
        assertEquals(200, call("POST", "/token/refresh", cookie = refreshCookie(session)).status)
        assertEquals(401, adminLogin("opsadmin01", temporary).status)
        val relogin = adminLogin("opsadmin01", "new-pass-0001")
        assertEquals(200, relogin.status)
        assertFalse(relogin.body.path("data").path("passwordChangeRequired").asBoolean())
    }

    @Test
    fun `비밀번호 규칙에 안 맞으면 400이고 바뀌지 않으며 회원 토큰은 403이다`() {
        val token = rootToken()
        for (body in listOf("""{"newPassword":"short1"}""", """{"newPassword":"onlyletters"}""", "{}")) {
            val rejected = call("POST", "/admin/password", body, bearer = token)
            assertEquals(400, rejected.status)
            assertEquals("newPassword", rejected.body.path("error").path("details")[0].path("field").asText())
        }
        assertEquals(200, adminLogin().status)
        val member = access(signup("a@example.com"))
        assertEquals(403, call("POST", "/admin/password", """{"newPassword":"new-pass-0001"}""", bearer = member).status)
        assertEquals(401, call("POST", "/admin/password", """{"newPassword":"new-pass-0001"}""").status)
    }

    // --- 회원 목록 (API-AUTH-023) ---

    @Test
    fun `회원 목록에는 회원만 나오고 이메일은 가려지며 전체 수는 조건과 상관없다`() {
        signup("alpha@example.com", "가나다")
        signup("bravo@example.com", "라마바")
        signup("c@example.com", "사아자")
        jdbc.update("update auth.accounts set status = 'WITHDRAWING' where username = 'bravouser'")
        val token = rootToken()

        val all = call("GET", "/admin/users", bearer = token)
        assertEquals(200, all.status)
        val items = all.body.path("data").path("items")
        assertEquals(setOf("alphauser", "bravouser", "cuser"), items.map { it.path("username").asText() }.toSet())
        assertEquals(3, all.body.path("data").path("counts").path("total").asInt())
        assertTrue(all.body.path("data").path("nextCursor").isNull)
        val alpha = items.first { it.path("username").asText() == "alphauser" }
        assertEquals("al***@example.com", alpha.path("emailMasked").asText())
        assertEquals("가나다", alpha.path("nickname").asText())
        assertEquals("LOCAL", alpha.path("provider").asText())
        assertEquals("ACTIVE", alpha.path("status").asText())
        assertFalse(alpha.has("email"))
        // 한 글자짜리 이메일은 그만큼만 보인다.
        assertEquals("c***@example.com", items.first { it.path("username").asText() == "cuser" }.path("emailMasked").asText())

        val withdrawing = call("GET", "/admin/users?status=WITHDRAWING", bearer = token).body.path("data")
        assertEquals(listOf("bravouser"), withdrawing.path("items").map { it.path("username").asText() })
        assertEquals(3, withdrawing.path("counts").path("total").asInt())

        // 아이디 일부와 닉네임 일부 둘 다로 찾는다.
        assertEquals(listOf("alphauser"), call("GET", "/admin/users?query=ALPHA", bearer = token).body.path("data").path("items").map { it.path("username").asText() })
        assertEquals(listOf("bravouser"), call("GET", "/admin/users?query=%EB%A7%88", bearer = token).body.path("data").path("items").map { it.path("username").asText() })
        // %는 글자 그대로 찾는다. 전부 나오면 안 된다.
        assertEquals(0, call("GET", "/admin/users?query=%25", bearer = token).body.path("data").path("items").size())
    }

    @Test
    fun `회원 목록은 나눠서 받을 수 있다`() {
        signup("alpha@example.com", "가나다")
        signup("bravo@example.com", "라마바")
        val token = rootToken()
        val first = call("GET", "/admin/users?limit=1", bearer = token).body.path("data")
        assertEquals(1, first.path("items").size())
        val cursor = first.path("nextCursor").asText()
        assertTrue(cursor.isNotEmpty())
        val second = call("GET", "/admin/users?limit=1&cursor=$cursor", bearer = token).body.path("data")
        assertEquals(1, second.path("items").size())
        assertTrue(second.path("nextCursor").isNull)
        assertNotEquals(first.path("items")[0].path("userId").asText(), second.path("items")[0].path("userId").asText())
        // 다른 조건의 목록에서 받은 위치는 쓸 수 없다.
        assertEquals(400, call("GET", "/admin/users?limit=1&status=ACTIVE&cursor=$cursor", bearer = token).status)
    }

    @Test
    fun `회원 목록은 관리자만 보고 틀린 조건은 400이다`() {
        val member = access(signup("a@example.com"))
        assertEquals(403, call("GET", "/admin/users", bearer = member).status)
        assertEquals(401, call("GET", "/admin/users").status)
        val token = rootToken()
        assertEquals(400, call("GET", "/admin/users?status=DISABLED", bearer = token).status)
        assertEquals(400, call("GET", "/admin/users?limit=0", bearer = token).status)
        assertEquals(400, call("GET", "/admin/users?query=${"a".repeat(51)}", bearer = token).status)
        // 일반 관리자도 볼 수 있다.
        val temporary = create(token, "opsadmin01").body.path("data").path("temporaryPassword").asText()
        assertEquals(200, call("GET", "/admin/users", bearer = access(adminLogin("opsadmin01", temporary))).status)
    }

    // --- 세션 ---

    @Test
    fun `관리자 로그아웃은 회원과 같은 API를 쓴다`() {
        val session = adminLogin()
        assertEquals(204, call("POST", "/logout", bearer = access(session), cookie = refreshCookie(session)).status)
        assertEquals(401, call("GET", "/admin/me", bearer = access(session)).status)
    }
}
