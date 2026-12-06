package com.ureka.auth

import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.MARKETING_TERM
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.PRIVACY_TERM
import com.ureka.auth.support.SERVICE_TERM
import com.ureka.auth.support.agreements
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@ExtendWith(OutputCaptureExtension::class)
class SignupApiTest : IntegrationTest() {
    private fun signup(email: String = "a@example.com", nickname: String = "규진") =
        call("POST", "/users", signupBody(proofFor(email), email = email, nickname = nickname))

    @Test
    fun `현재 약관 목록과 필수 여부를 돌려준다`() {
        val items = call("GET", "/terms").body.path("data").path("items")
        assertEquals(3, items.size())
        val marketing = items.first { it.path("code").asText() == "marketing" }
        assertEquals(MARKETING_TERM, marketing.path("termId").asText())
        assertEquals("마케팅 수신", marketing.path("title").asText())
        assertFalse(marketing.path("required").asBoolean())
        assertEquals("1", marketing.path("version").asText())
        assertEquals("본문", marketing.path("body").asText())
        assertTrue(marketing.has("contentUrl") && marketing.path("contentUrl").isNull)
        assertEquals(setOf("termId", "code", "title", "required", "version", "contentUrl", "body"), marketing.fieldNames().asSequence().toSet())
    }

    @Test
    fun `약관은 효력이 시작된 최신 버전만 현재 버전이다`() {
        jdbc.update(
            "insert into auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at) values " +
                "(gen_random_uuid(), 'service', '2', '새 약관', '본문', true, '2026-12-01T00:00:00Z')",
        )
        val service = call("GET", "/terms").body.path("data").path("items").first { it.path("code").asText() == "service" }
        assertEquals(SERVICE_TERM, service.path("termId").asText())
        assertEquals("1", service.path("version").asText())
    }

    @Test
    fun `가입하면 201, 사용자, 토큰, HttpOnly 리프레시 쿠키를 돌려주고 USER 역할을 준다`() {
        val r = signup()
        assertEquals(201, r.status)
        val data = r.body.path("data")
        assertEquals("a@example.com", data.path("user").path("email").asText())
        assertEquals("규진", data.path("user").path("nickname").asText())
        assertEquals("auser", data.path("user").path("username").asText())
        assertEquals(setOf("userId", "username", "nickname", "email"), data.path("user").fieldNames().asSequence().toSet())
        assertEquals("/", data.path("nextPath").asText())
        assertEquals(setOf("user", "accessToken", "expiresAt", "nextPath"), data.fieldNames().asSequence().toSet())
        assertTrue(data.path("accessToken").asText().isNotBlank())
        assertEquals("2026-11-04T09:15:00+09:00", data.path("expiresAt").asText())
        val cookie = r.cookies().single { it.startsWith("refreshToken=") }
        assertTrue(cookie.contains("HttpOnly"))
        assertTrue(cookie.contains("SameSite=Lax"))
        assertTrue(cookie.contains("Path=/api/auth/v1"))
        assertEquals("USER", jdbc.queryForObject("select role from auth.user_roles", String::class.java))
        assertEquals(2, jdbc.queryForObject("select count(*) from auth.user_consents", Int::class.java))
    }

    @Test
    fun `비밀번호 원문을 저장하지 않는다`() {
        val response = signup()
        val hash = jdbc.queryForObject("select password_hash from auth.accounts", String::class.java)!!
        assertTrue(hash.startsWith("$2"), hash)
        assertTrue(encoder.matches(PASSWORD, hash))
        assertFalse(response.body.toString().contains(PASSWORD))
    }

    @Test
    fun `입력 오류는 필드 위치와 함께 400이다`() {
        val proof = proofFor("a@example.com")
        val cases = mapOf(
            "password" to signupBody(proof, password = "short1"),
            "nickname" to signupBody(proof, nickname = "규 진"),
            "email" to signupBody(proof, email = "nope"),
            "username" to signupBody(proof, username = "Upper1"),
        )
        for ((field, body) in cases) {
            val r = call("POST", "/users", body)
            assertEquals(400, r.status, field)
            assertEquals(field, r.body.path("error").path("details").get(0).path("field").asText())
        }
    }

    @Test
    fun `필수 약관에 동의하지 않으면 400이고 중복 termId도 400이다`() {
        val proof = proofFor("a@example.com")
        val missing = """[{"termId":"$SERVICE_TERM","agreed":true}]"""
        val declined = """[{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$PRIVACY_TERM","agreed":false}]"""
        val duplicated = """[{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$PRIVACY_TERM","agreed":true}]"""
        for (terms in listOf(missing, declined, duplicated)) {
            assertEquals(400, call("POST", "/users", signupBody(proof, terms = terms)).status, terms)
        }
    }

    @Test
    fun `약관 버전이 바뀌었으면 이전 termId는 409 AUTH_TERM_VERSION_CHANGED다`() {
        val proof = proofFor("a@example.com")
        jdbc.update(
            "insert into auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at) values " +
                "(gen_random_uuid(), 'service', '2', '새 약관', '본문', true, '2026-11-01T00:00:00Z')",
        )
        val r = call("POST", "/users", signupBody(proof))
        assertEquals(409, r.status)
        assertEquals("AUTH_TERM_VERSION_CHANGED", r.errorCode())
    }

    @Test
    fun `약관 동의는 version을 받지 않고 termId 형식이 틀리면 400이다`() {
        val proof = proofFor("a@example.com")
        val versioned = """[{"termId":"$SERVICE_TERM","version":"1","agreed":true},{"termId":"$PRIVACY_TERM","agreed":true}]"""
        assertEquals("COMMON_INVALID_INPUT", call("POST", "/users", signupBody(proof, terms = versioned)).errorCode())
        val code = """[{"termId":"service","agreed":true},{"termId":"$PRIVACY_TERM","agreed":true}]"""
        assertEquals("COMMON_INVALID_INPUT", call("POST", "/users", signupBody(proof, terms = code)).errorCode())
    }

    @Test
    fun `선택 약관은 동의하지 않아도 가입할 수 있다`() {
        val terms = """[{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$PRIVACY_TERM","agreed":true},{"termId":"$MARKETING_TERM","agreed":false}]"""
        assertEquals(201, call("POST", "/users", signupBody(proofFor("a@example.com"), terms = terms)).status)
    }

    @Test
    fun `가입 증명은 한 번만 쓸 수 있다`() {
        val proof = proofFor("a@example.com")
        assertEquals(201, call("POST", "/users", signupBody(proof)).status)
        val r = call("POST", "/users", signupBody(proof, nickname = "다른이름", username = "other1"))
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", r.errorCode())
    }

    @Test
    fun `증명의 이메일이 다르거나 없거나 만료되면 400이다`() {
        val proof = proofFor("a@example.com")
        val other = call("POST", "/users", signupBody(proof, email = "b@example.com"))
        assertEquals(400, other.status)
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", other.errorCode())
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", call("POST", "/users", signupBody("nope")).errorCode())
        clock.advance(Duration.ofMinutes(5))
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", call("POST", "/users", signupBody(proof)).errorCode())
    }

    @Test
    fun `대소문자만 다른 이메일과 닉네임은 중복으로 409다`() {
        signup(nickname = "Gyu")
        clock.advance(Duration.ofMinutes(2))
        val dupEmail = call("POST", "/users", signupBody(proofFor("a@example.com"), nickname = "다른이름", username = "other1"))
        assertEquals("AUTH_DUPLICATED_VALUE", dupEmail.errorCode())
        assertEquals("email", dupEmail.body.path("error").path("details").get(0).path("field").asText())
        val dupNick = call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", nickname = "gyu"))
        assertEquals("nickname", dupNick.body.path("error").path("details").get(0).path("field").asText())
    }

    @Test
    fun `같은 아이디는 필드가 username인 409다`() {
        signup()
        clock.advance(Duration.ofMinutes(2))
        val r = call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", nickname = "다른이름", username = "auser"))
        assertEquals(409, r.status)
        assertEquals("AUTH_DUPLICATED_VALUE", r.errorCode())
        assertEquals("username", conflictField(r))
    }

    @Test
    fun `아이디가 없으면 400이다`() {
        val body = signupBody(proofFor("a@example.com")).replace(""""username":"auser",""", "")
        val r = call("POST", "/users", body)
        assertEquals("COMMON_INVALID_INPUT", r.errorCode())
        assertEquals("username", conflictField(r))
    }

    @Test
    fun `같은 닉네임으로 동시에 가입하면 한 건만 성공한다`() {
        val bodies = listOf("a@example.com", "b@example.com", "c@example.com").map { signupBody(proofFor(it), email = it, nickname = "동시") }
        val results = concurrently(bodies.map { body -> { call("POST", "/users", body) } })
        assertEquals(listOf(201, 409, 409), results.map { it.status }.sorted())
        assertEquals(setOf("AUTH_DUPLICATED_VALUE"), results.filter { it.status == 409 }.map { it.errorCode() }.toSet())
        assertEquals(1, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
    }

    @Test
    fun `같은 가입 증명으로 동시에 가입하면 한 건만 성공한다`() {
        val proof = proofFor("a@example.com")
        val results = concurrently(List(5) { n -> { call("POST", "/users", signupBody(proof, nickname = "동시$n", username = "race$n")) } })
        assertEquals(listOf(201, 400, 400, 400, 400), results.map { it.status }.sorted())
        assertEquals(setOf("AUTH_EMAIL_NOT_VERIFIED"), results.filter { it.status == 400 }.map { it.errorCode() }.toSet())
        assertEquals(1, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
    }

    /** 커밋되지 않은 행을 잡아 두면 사전 확인은 통과하고 INSERT가 유일 제약에서 기다리다 실패한다. */
    private fun signupHittingConstraint(
        email: String,
        nickname: String,
        heldEmail: String,
        heldNickname: String,
        username: String = "newcomer",
        heldUsername: String = "heldrow",
    ): ApiResult {
        val body = signupBody(proofFor(email), email = email, nickname = nickname, username = username)
        val pool = Executors.newSingleThreadExecutor()
        try {
            jdbc.dataSource!!.connection.use { held ->
                held.autoCommit = false
                held.prepareStatement("insert into auth.accounts (user_id, username, email, password_hash, nickname, email_verified_at) values (gen_random_uuid(), ?, ?, 'x', ?, now())").use {
                    it.setString(1, heldUsername)
                    it.setString(2, heldEmail)
                    it.setString(3, heldNickname)
                    it.executeUpdate()
                }
                val result = pool.submit(Callable { call("POST", "/users", body) })
                val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
                while (blockedBackends() == 0) {
                    assertTrue(System.nanoTime() < deadline, "가입 요청이 유일 제약에 도달하지 않았다")
                    Thread.sleep(10)
                }
                held.commit()
                return result.get(30, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun blockedBackends() = jdbc.queryForObject(
        "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'", Int::class.java,
    )!!

    private fun conflictField(r: ApiResult) = r.body.path("error").path("details").get(0).path("field").asText()

    @Test
    fun `유일 제약 충돌은 제약 이름으로 필드를 판단한다`() {
        val nickname = signupHittingConstraint("a@example.com", "email1", "held@example.com", "email1")
        assertEquals("AUTH_DUPLICATED_VALUE", nickname.errorCode())
        assertEquals("nickname", conflictField(nickname))
    }

    @Test
    fun `대소문자만 다른 닉네임의 제약 충돌도 닉네임이다`() {
        val r = signupHittingConstraint("a@example.com", "email1", "held@example.com", "EMAIL1")
        assertEquals("nickname", conflictField(r))
    }

    @Test
    fun `아이디 제약 충돌은 아이디다`() {
        val r = signupHittingConstraint("a@example.com", "다른이름", "held@example.com", "먼저온사람", username = "samename", heldUsername = "samename")
        assertEquals("AUTH_DUPLICATED_VALUE", r.errorCode())
        assertEquals("username", conflictField(r))
    }

    @Test
    fun `이메일 제약 충돌은 이메일이고 증명을 소비하지 않는다`(output: CapturedOutput) {
        val from = output.all.length
        val r = signupHittingConstraint("a@example.com", "다른이름", "a@example.com", "먼저온사람")
        assertEquals("AUTH_DUPLICATED_VALUE", r.errorCode())
        assertEquals("email", conflictField(r))
        // DB는 중복 오류 문구에 "Key (email)=(값)"을 넣는다. 그 문구가 로그로 나가면 안 된다.
        assertFalse(output.all.substring(from).contains("a@example.com"))
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.email_verifications where consumed_at is not null", Int::class.java))
    }

    @Test
    fun `현재 필수 약관이 없으면 503이고 가입 증명을 소비하지 않는다`() {
        val proof = proofFor("a@example.com")
        jdbc.update("update auth.term_versions set required = false")
        assertEquals("COMMON_SERVICE_UNAVAILABLE", call("POST", "/users", signupBody(proof)).errorCode())
        jdbc.update("delete from auth.term_versions")
        assertEquals("COMMON_SERVICE_UNAVAILABLE", call("POST", "/users", signupBody(proof, terms = "[]")).errorCode())
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.email_verifications where consumed_at is not null", Int::class.java))
    }

    @Test
    fun `약관 동의에 termId나 agreed가 없으면 400이다`() {
        val proof = proofFor("a@example.com")
        for (terms in listOf("""[{"agreed":true}]""", """[{"termId":"$SERVICE_TERM"}]""")) {
            assertEquals("COMMON_INVALID_INPUT", call("POST", "/users", signupBody(proof, terms = terms)).errorCode(), terms)
        }
    }

    @Test
    fun `증명이 틀리면 BCrypt를 돌리지 않는다`() {
        encoder.encodes.set(0)
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", call("POST", "/users", signupBody("nope")).errorCode())
        val proof = proofFor("a@example.com")
        assertEquals("AUTH_EMAIL_NOT_VERIFIED", call("POST", "/users", signupBody(proof, email = "b@example.com")).errorCode())
        assertEquals(0, encoder.encodes.get())
        assertEquals(201, call("POST", "/users", signupBody(proof)).status)
        assertEquals(1, encoder.encodes.get())
    }

    @Test
    fun `가입은 문자열 필드의 숫자와 불리언을 거부한다`() {
        for (value in listOf("123", "true")) {
            assertEquals("COMMON_INVALID_INPUT", call("POST", "/users", """{"email":$value}""").errorCode(), value)
        }
    }

    private fun available(field: String, value: String) = call("GET", "/account-availability?field=$field&value=$value")

    @Test
    fun `닉네임 사용 가능 여부를 대소문자 구분 없이 확인한다`() {
        signup(nickname = "Gyu")
        val taken = available("NICKNAME", "gyu")
        assertEquals("NICKNAME", taken.body.path("data").path("field").asText())
        assertFalse(taken.body.path("data").path("available").asBoolean())
        assertTrue(available("NICKNAME", "free1").body.path("data").path("available").asBoolean())
        assertEquals(400, available("NICKNAME", "a").status)
    }

    @Test
    fun `아이디 사용 가능 여부를 확인하고 형식이 틀리면 400이다`() {
        signup()
        val taken = available("USERNAME", "auser")
        assertEquals(200, taken.status)
        assertEquals("USERNAME", taken.body.path("data").path("field").asText())
        assertFalse(taken.body.path("data").path("available").asBoolean())
        assertTrue(available("USERNAME", "freeuser").body.path("data").path("available").asBoolean())
        for (value in listOf("abc", "Upper1", "a_bcd")) {
            val r = available("USERNAME", value)
            assertEquals("COMMON_INVALID_INPUT", r.errorCode(), value)
            assertEquals("value", conflictField(r))
        }
    }

    @Test
    fun `소문자 필드 이름과 모르는 필드는 400이다`() {
        assertEquals(400, available("nickname", "abcd").status)
        assertEquals(400, available("EMAIL", "abcd").status)
        assertEquals(400, call("GET", "/account-availability?value=abcd").status)
    }
}
