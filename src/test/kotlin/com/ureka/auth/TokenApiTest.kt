package com.ureka.auth

import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import com.fasterxml.jackson.databind.JsonNode
import com.ureka.common.Secrets
import java.time.Duration
import java.util.Base64
import java.util.UUID

class TokenApiTest : IntegrationTest() {
    @BeforeEach
    fun createUser() {
        assertEquals(201, call("POST", "/users", signupBody(proofFor("a@example.com"))).status)
    }

    private fun login(loginId: String = "a@example.com", password: String = PASSWORD) =
        call("POST", "/login", """{"loginId":"$loginId","password":"$password"}""")

    private fun access(r: ApiResult) = r.body.path("data").path("accessToken").asText()

    private fun refresh(cookie: String) = call("POST", "/token/refresh", cookie = cookie)

    private fun me(token: String) = call("GET", "/users/me", bearer = token)

    private fun claims(token: String): JsonNode = json.readTree(Base64.getUrlDecoder().decode(token.split(".")[1]))

    private fun memberActorId(): String =
        jdbc.queryForObject("select actor_id::text from auth.actors where kind = 'MEMBER'", String::class.java)!!

    @Test
    fun `로그인 토큰에는 계약대로 actor_id와 roles가 들어 있다`() {
        val claims = claims(access(login()))
        assertEquals(setOf("iss", "sub", "actor_id", "typ", "fid", "roles", "iat", "exp"), claims.fieldNames().asSequence().toSet())
        assertEquals(memberActorId(), claims.path("actor_id").asText())
        assertNotEquals(claims.path("sub").asText(), claims.path("actor_id").asText())
        assertEquals(listOf("USER"), claims.path("roles").map { it.asText() })
        assertEquals(900, claims.path("exp").asLong() - claims.path("iat").asLong())
    }

    @Test
    fun `회원가입 응답의 토큰에도 같은 actor_id가 들어 있다`() {
        jdbc.execute("TRUNCATE auth.accounts CASCADE")
        val signup = call("POST", "/users", signupBody(proofFor("a@example.com")))
        assertEquals(201, signup.status)
        assertEquals(memberActorId(), claims(access(signup)).path("actor_id").asText())
    }

    @Test
    fun `갱신한 토큰은 같은 actor_id를 쓰고 바뀐 역할을 반영한다`() {
        val session = login()
        jdbc.update("insert into auth.user_roles (user_id, role) select user_id, 'ADMIN' from auth.accounts")
        val claims = claims(access(refresh(refreshCookie(session))))
        assertEquals(memberActorId(), claims.path("actor_id").asText())
        assertEquals(setOf("USER", "ADMIN"), claims.path("roles").map { it.asText() }.toSet())
    }

    @Test
    fun `봇 확인이 꺼져 있으면 토큰을 보내도 안 보내도 지금처럼 발급한다`() {
        assertEquals(201, call("POST", "/guest-tokens").status)
        assertEquals(201, call("POST", "/guest-tokens", """{"turnstileToken":"anything"}""").status)
        assertEquals(201, call("POST", "/guest-tokens", "{}").status)
    }

    @Test
    fun `비회원 토큰은 actor_id가 sub와 같고 auth actors에 GUEST 행을 남긴다`() {
        val r = call("POST", "/guest-tokens")
        assertEquals(201, r.status)
        val token = access(r)
        val claims = claims(token)
        assertEquals(setOf("iss", "sub", "actor_id", "typ", "iat", "exp"), claims.fieldNames().asSequence().toSet())
        assertEquals(claims.path("sub").asText(), claims.path("actor_id").asText())
        val row = jdbc.queryForMap("select kind, guest_token_hash, extract(epoch from expires_at)::bigint as exp from auth.actors where actor_id = ?", UUID.fromString(claims.path("actor_id").asText()))
        assertEquals("GUEST", row["kind"])
        assertEquals(Secrets.sha256(token), row["guest_token_hash"])
        assertEquals(claims.path("exp").asLong(), row["exp"])
    }

    @Test
    fun `유효한 비회원 토큰을 다시 보내면 actor를 새로 만들지 않는다`() {
        val token = access(call("POST", "/guest-tokens"))
        assertEquals(token, access(call("POST", "/guest-tokens", bearer = token)))
        assertEquals(1, jdbc.queryForObject("select count(*) from auth.actors where kind = 'GUEST'", Int::class.java))
    }

    @Test
    fun `이메일과 비밀번호로 로그인하면 200과 사용자, 토큰, 쿠키를 돌려준다`() {
        val r = login("  A@Example.com ")
        assertEquals(200, r.status)
        assertTrue(access(r).isNotBlank())
        assertTrue(refreshCookie(r).length > "refreshToken=".length)
        val data = r.body.path("data")
        assertEquals(setOf("user", "accessToken", "expiresAt", "nextPath"), data.fieldNames().asSequence().toSet())
        assertEquals("auser", data.path("user").path("username").asText())
        assertEquals("2026-11-04T09:15:00+09:00", data.path("expiresAt").asText())
        assertEquals("/", data.path("nextPath").asText())
    }

    @Test
    fun `아이디로 로그인하고 앞뒤 공백은 지운다`() {
        assertEquals(200, login("auser").status)
        assertEquals(200, login("  auser ").status)
    }

    @Test
    fun `아이디는 대소문자를 바꾸지 않고 조회한다`() {
        assertEquals("AUTH_INVALID_CREDENTIALS", login("AUSER").errorCode())
    }

    @Test
    fun `로그인 실패 메시지는 무엇이 틀렸는지 드러내지 않는다`() {
        for (r in listOf(login("auser", "wrongpass12"), login("noneuser"), login("none@example.com"))) {
            assertEquals("로그인 정보를 확인해 주세요", r.body.path("error").path("message").asText())
        }
    }

    @Test
    fun `없는 계정과 형식이 틀린 값도 비밀번호 해시 비교를 거친다`() {
        for (loginId in listOf("noneuser", "none@example.com", "Upper Case!", "a@", "a\\u0000b", "\\ud83d")) {
            encoder.matches.set(0)
            assertEquals("AUTH_INVALID_CREDENTIALS", login(loginId).errorCode(), loginId)
            assertEquals(1, encoder.matches.get(), loginId)
        }
    }

    @Test
    fun `틀린 비밀번호, 없는 계정, 없는 아이디는 같은 401이다`() {
        for (r in listOf(login(password = "wrongpass12"), login("none@example.com"), login("plainid"))) {
            assertEquals(401, r.status)
            assertEquals("AUTH_INVALID_CREDENTIALS", r.errorCode())
        }
    }

    @Test
    fun `로그인 ID에 DB가 받지 못하는 문자가 있어도 같은 401이다`() {
        assertEquals("AUTH_INVALID_CREDENTIALS", login("a\\u0000b@example.com").errorCode())
        assertEquals("AUTH_INVALID_CREDENTIALS", login("a\\u0000b").errorCode())
        assertEquals("AUTH_INVALID_CREDENTIALS", login("a\\ud83db").errorCode())
    }

    @Test
    fun `빈 값은 400이다`() {
        assertEquals(400, login("   ").status)
        assertEquals(400, login(password = "").status)
        assertEquals(400, call("POST", "/login", "{}").status)
    }

    @Test
    fun `액세스 토큰으로 내 정보를 조회한다`() {
        val r = me(access(login()))
        assertEquals(200, r.status)
        assertEquals("a@example.com", r.body.path("data").path("user").path("email").asText())
    }

    @Test
    fun `토큰이 없거나 위조되면 401 AUTH_UNAUTHORIZED다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("GET", "/users/me").errorCode())
        assertEquals("AUTH_UNAUTHORIZED", me("garbage").errorCode())
        val tampered = access(login()).dropLast(3) + "abc"
        assertEquals("AUTH_UNAUTHORIZED", me(tampered).errorCode())
    }

    @Test
    fun `액세스 토큰은 15분 뒤 AUTH_TOKEN_EXPIRED다`() {
        val token = access(login())
        clock.advance(Duration.ofMinutes(14))
        assertEquals(200, me(token).status)
        clock.advance(Duration.ofMinutes(1))
        assertEquals("AUTH_TOKEN_EXPIRED", me(token).errorCode())
    }

    @Test
    fun `갱신하면 새 토큰과 새 쿠키를 주고 이전 액세스 토큰은 만료까지 유효하다`() {
        val first = login()
        val second = refresh(refreshCookie(first))
        assertEquals(200, second.status)
        assertEquals(setOf("accessToken", "expiresAt"), second.body.path("data").fieldNames().asSequence().toSet())
        assertEquals("2026-11-04T09:15:00+09:00", second.body.path("data").path("expiresAt").asText())
        assertNotEquals(refreshCookie(first), refreshCookie(second))
        assertEquals(200, me(access(first)).status)
        assertEquals(200, me(access(second)).status)
    }

    @Test
    fun `쿠키 없이 갱신하면 AUTH_UNAUTHORIZED이고 잘못된 값은 AUTH_REFRESH_TOKEN_INVALID다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("POST", "/token/refresh").errorCode())
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh("refreshToken=garbage").errorCode())
    }

    @Test
    fun `소비된 리프레시 토큰을 다시 쓰면 계열 전체를 폐기한다`() {
        val first = login()
        val second = refresh(refreshCookie(first))
        clock.advance(Duration.ofSeconds(11))
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh(refreshCookie(first)).errorCode())
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh(refreshCookie(second)).errorCode())
        assertEquals("AUTH_UNAUTHORIZED", me(access(second)).errorCode())
    }

    @Test
    fun `같은 쿠키로 동시에 갱신하면 한 건만 성공하고 나머지는 409이며 계열은 살아 있다`() {
        val first = login()
        val cookie = refreshCookie(first)
        val results = concurrently(List(30) { { refresh(cookie) } })
        val winners = results.filter { it.status == 200 }
        assertEquals(1, winners.size, results.map { it.status }.toString())
        assertEquals(setOf("AUTH_REFRESH_IN_PROGRESS"), results.filter { it.status != 200 }.map { it.errorCode() }.toSet())
        assertTrue(results.filter { it.status != 200 }.all { it.status == 409 })
        assertEquals(200, me(access(first)).status)
        assertEquals(200, me(access(winners.single())).status)
        assertEquals(200, refresh(refreshCookie(winners.single())).status)
    }

    @Test
    fun `소비 후 10초까지는 409이고 계열을 폐기하지 않는다`() {
        val first = login()
        val second = refresh(refreshCookie(first))
        clock.advance(Duration.ofSeconds(10))
        val r = refresh(refreshCookie(first))
        assertEquals(409, r.status)
        assertEquals("AUTH_REFRESH_IN_PROGRESS", r.errorCode())
        assertEquals(200, refresh(refreshCookie(second)).status)
    }

    @Test
    fun `소비 후 10초가 지나면 재사용으로 보고 폐기한다`() {
        val first = login()
        val second = refresh(refreshCookie(first))
        clock.advance(Duration.ofSeconds(10).plusMillis(1))
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh(refreshCookie(first)).errorCode())
        assertEquals("AUTH_UNAUTHORIZED", me(access(second)).errorCode())
    }

    @Test
    fun `폐기된 계열의 소비된 토큰은 유예 시간 안에도 AUTH_REFRESH_TOKEN_INVALID다`() {
        val first = login()
        val second = refresh(refreshCookie(first))
        assertEquals(204, call("POST", "/logout", bearer = access(second)).status)
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh(refreshCookie(first)).errorCode())
    }

    @Test
    fun `만료된 토큰은 소비하지 않아서 다시 보내도 AUTH_REFRESH_TOKEN_EXPIRED이고 계열을 폐기하지 않는다`() {
        val first = login()
        val other = refresh(refreshCookie(login()))
        clock.advance(Duration.ofDays(7))
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(first)).errorCode())
        clock.advance(Duration.ofMinutes(1))
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(first)).errorCode())
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(other)).errorCode())
    }

    @Test
    fun `계정이 사라졌으면 갱신은 401이고 계열을 폐기한다`() {
        val first = login()
        jdbc.update("delete from auth.accounts")
        val r = refresh(refreshCookie(first))
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", r.errorCode())
        assertEquals("AUTH_UNAUTHORIZED", me(access(first)).errorCode())
    }

    @Test
    fun `Redis 키가 실제로 줄어도 미사용 만료는 AUTH_REFRESH_TOKEN_EXPIRED로 판단한다`() {
        val first = login()
        elapse(Duration.ofDays(8))
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(first)).errorCode())
    }

    @Test
    fun `리프레시 키는 절대 만료까지, 계열 키는 액세스 토큰 수명만큼 더 남는다`() {
        val first = login()
        val ttl = { key: String -> Duration.ofSeconds(redis.getExpire(key)!!) }
        assertTrue(redis.keys("auth:refresh:*").all { ttl(it) > Duration.ofDays(29) })
        assertTrue(redis.keys("auth:family:*").all { ttl(it) >= Duration.ofDays(30).plusMinutes(15) })
        elapse(Duration.ofDays(6))
        assertEquals(200, refresh(refreshCookie(first)).status)
        assertTrue(redis.keys("auth:refresh:*").all { ttl(it) > Duration.ofDays(23) })
    }

    @Test
    fun `절대 만료 직전에 받은 액세스 토큰은 계열 키가 남아 끝까지 쓸 수 있다`() {
        var current = login()
        repeat(4) {
            elapse(Duration.ofDays(7).minusHours(1))
            current = refresh(refreshCookie(current))
            assertEquals(200, current.status)
        }
        elapse(Duration.ofDays(2).plusHours(3).plusMinutes(59))
        current = refresh(refreshCookie(current))
        assertEquals(200, current.status)
        elapse(Duration.ofMinutes(10))
        assertEquals(200, me(access(current)).status)
    }

    @Test
    fun `리프레시 토큰은 7일 미사용이면 만료되고 갱신하면 미사용 기간이 다시 시작된다`() {
        val first = login()
        clock.advance(Duration.ofDays(6))
        val second = refresh(refreshCookie(first))
        assertEquals(200, second.status)
        clock.advance(Duration.ofDays(6))
        val third = refresh(refreshCookie(second))
        assertEquals(200, third.status)
        clock.advance(Duration.ofDays(7))
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(third)).errorCode())
    }

    @Test
    fun `리프레시 토큰은 최초 로그인부터 30일을 넘지 못한다`() {
        var current = login()
        repeat(4) {
            clock.advance(Duration.ofDays(7).minusHours(1))
            current = refresh(refreshCookie(current))
            assertEquals(200, current.status)
        }
        clock.advance(Duration.ofDays(3))
        assertEquals("AUTH_REFRESH_TOKEN_EXPIRED", refresh(refreshCookie(current)).errorCode())
    }

    @Test
    fun `로그아웃하면 204, 쿠키 삭제, 해당 계열만 즉시 폐기한다`() {
        val a = login()
        val b = login()
        val out = call("POST", "/logout", bearer = access(a), cookie = refreshCookie(a))
        assertEquals(204, out.status)
        assertTrue(out.cookies().single { it.startsWith("refreshToken=") }.contains("Max-Age=0"))
        assertEquals("AUTH_UNAUTHORIZED", me(access(a)).errorCode())
        assertEquals("AUTH_REFRESH_TOKEN_INVALID", refresh(refreshCookie(a)).errorCode())
        assertEquals(200, me(access(b)).status)
    }

    @Test
    fun `로그아웃은 쿠키만으로, 액세스 토큰만으로도 가능하고 재요청은 204다`() {
        val a = login()
        assertEquals(204, call("POST", "/logout", cookie = refreshCookie(a)).status)
        assertEquals(204, call("POST", "/logout", cookie = refreshCookie(a)).status)
        val b = login()
        assertEquals(204, call("POST", "/logout", bearer = access(b)).status)
        assertEquals("AUTH_UNAUTHORIZED", me(access(b)).errorCode())
    }

    @Test
    fun `자격 정보 없이 로그아웃하면 401이고 만료된 액세스 토큰도 로그아웃할 수 있다`() {
        assertEquals("AUTH_UNAUTHORIZED", call("POST", "/logout").errorCode())
        val a = login()
        clock.advance(Duration.ofMinutes(20))
        assertEquals(204, call("POST", "/logout", bearer = access(a)).status)
    }

    private fun logout(cookie: String? = null, bearer: String? = null, authorization: String? = null) =
        call("POST", "/logout", bearer = bearer, cookie = cookie, authorization = authorization)

    private fun assertAlive(session: ApiResult) {
        assertEquals(200, me(access(session)).status)
        assertEquals(200, refresh(refreshCookie(session)).status)
    }

    @Test
    fun `다른 계열의 쿠키와 토큰으로 로그아웃하면 401이고 둘 다 살아 있다`() {
        val a = login()
        val b = login()
        val r = logout(cookie = refreshCookie(a), bearer = access(b))
        assertEquals("AUTH_UNAUTHORIZED", r.errorCode())
        assertAlive(a)
        assertAlive(b)
    }

    @Test
    fun `잘못된 Bearer나 Bearer가 아닌 인증 헤더와 함께 보낸 쿠키는 폐기하지 않는다`() {
        val a = login()
        assertEquals("AUTH_UNAUTHORIZED", logout(cookie = refreshCookie(a), bearer = "garbage").errorCode())
        assertEquals("AUTH_UNAUTHORIZED", logout(cookie = refreshCookie(a), authorization = "Basic dTpw").errorCode())
        assertAlive(a)
    }

    @Test
    fun `비회원 토큰으로는 로그아웃할 수 없고 쿠키도 폐기하지 않는다`() {
        val a = login()
        val guest = call("POST", "/guest-tokens").body.path("data").path("accessToken").asText()
        assertEquals("AUTH_UNAUTHORIZED", logout(cookie = refreshCookie(a), bearer = guest).errorCode())
        assertAlive(a)
    }

    @Test
    fun `모르는 쿠키만 보내면 401이고 쿠키를 지운다`() {
        val r = logout(cookie = "refreshToken=garbage")
        assertEquals("AUTH_UNAUTHORIZED", r.errorCode())
        assertTrue(r.cookies().single { it.startsWith("refreshToken=") }.contains("Max-Age=0"))
    }

    @Test
    fun `같은 계열의 소비된 쿠키나 모르는 쿠키에 유효한 토큰이면 로그아웃한다`() {
        val a = login()
        val rotated = refresh(refreshCookie(a))
        assertEquals(204, logout(cookie = refreshCookie(a), bearer = access(rotated)).status)
        assertEquals("AUTH_UNAUTHORIZED", me(access(rotated)).errorCode())
        val b = login()
        assertEquals(204, logout(cookie = "refreshToken=garbage", bearer = access(b)).status)
        assertEquals("AUTH_UNAUTHORIZED", me(access(b)).errorCode())
    }
}
