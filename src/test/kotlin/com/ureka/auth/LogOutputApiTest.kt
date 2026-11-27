package com.ureka.auth

import com.fasterxml.jackson.databind.JsonNode
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.util.UUID

/** 로그 기준(ureka-docs guides/로그-기준.md): 한 줄이 JSON 한 개이고, 넣으면 안 되는 값이 실패 경로에서도 나오지 않는다. */
@ExtendWith(OutputCaptureExtension::class)
class LogOutputApiTest : IntegrationTest() {
    private fun access(r: ApiResult) = r.body.path("data").path("accessToken").asText()

    /** 이 시험이 시작된 뒤에 찍힌 줄만 본다. 그 전에는 서버를 띄우며 찍힌 줄이 섞여 있을 수 있다. */
    private fun linesSince(output: CapturedOutput, from: Int): List<String> = output.all.substring(from).lines().filter { it.isNotBlank() }

    private fun requestLine(output: CapturedOutput, requestId: String): JsonNode =
        output.all.lines().filter { it.startsWith("{") }.map(json::readTree)
            .single { it.path("requestId").asText() == requestId && it.path("message").asText() == "요청 처리" }

    @Test
    fun `로그 한 줄은 JSON 한 개이고 공통 칸을 가진다`(output: CapturedOutput) {
        val from = output.all.length
        call("POST", "/login", """{"loginId":"nobody","password":"abcde12345"}""")
        call("GET", "/terms")
        mail.failNext = true
        call("POST", "/email-verifications", """{"email":"a@example.com"}""")
        val lines = linesSince(output, from)
        assertTrue(lines.size >= 3, "요청 줄이 남아야 한다")
        lines.forEach { line ->
            val node = json.readTree(line)
            assertTrue(node.isObject, line)
            listOf("timestamp", "level", "service", "message").forEach { assertTrue(node.hasNonNull(it), "$it 없음: $line") }
            assertEquals("ureka-auth", node["service"].asText())
            assertTrue(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""").matches(node["timestamp"].asText()), line)
        }
    }

    @Test
    fun `요청이 끝나면 요청 ID, 메서드, 경로 틀, 상태 코드, 걸린 시간을 한 줄로 남긴다`(output: CapturedOutput) {
        val r = call("POST", "/login", """{"loginId":"nobody","password":"abcde12345"}""", requestId = "req_log_login")
        assertEquals(401, r.status)
        val line = requestLine(output, "req_log_login")
        assertEquals("INFO", line["level"].asText())
        assertEquals("POST", line["method"].asText())
        assertEquals("/api/auth/v1/login", line["path"].asText())
        assertTrue(line["status"].isInt)
        assertEquals(401, line["status"].asInt())
        assertTrue(line["durationMs"].isNumber)
        assertFalse(line.has("actorId"))
    }

    @Test
    fun `경로의 값은 남기지 않고 경로 틀을 남긴다`(output: CapturedOutput) {
        val from = output.all.length
        val id = UUID.randomUUID().toString()
        call("POST", "/email-verifications/$id/confirmation", """{"code":"123456"}""", requestId = "req_log_template")
        assertEquals("/api/auth/v1/email-verifications/{verificationId}/confirmation", requestLine(output, "req_log_template")["path"].asText())
        assertFalse(output.all.substring(from).contains(id))
    }

    @Test
    fun `보안 필터가 거절한 요청도 경로 틀과 401을 남긴다`(output: CapturedOutput) {
        assertEquals(401, call("GET", "/users/me", requestId = "req_log_denied").status)
        val line = requestLine(output, "req_log_denied")
        assertEquals("/api/auth/v1/users/me", line["path"].asText())
        assertEquals(401, line["status"].asInt())
    }

    @Test
    fun `없는 경로는 path 칸을 빼고 상태 코드만 남긴다`(output: CapturedOutput) {
        val token = access(call("POST", "/users", signupBody(proofFor("a@example.com"))))
        val from = output.all.length
        // 토큰이 없으면 보안 필터가 먼저 401로 막고, 있으면 404다. 어느 쪽이든 누가 친 경로와 쿼리는 남지 않는다.
        assertEquals(401, call("GET", "/nope/leak-path-marker?token=leak-query-marker", requestId = "req_log_missing_401").status)
        assertEquals(404, call("GET", "/nope/leak-path-marker?token=leak-query-marker", bearer = token, requestId = "req_log_missing_404").status)
        listOf("req_log_missing_401" to 401, "req_log_missing_404" to 404).forEach { (id, status) ->
            val line = requestLine(output, id)
            assertFalse(line.has("path"))
            assertEquals(status, line["status"].asInt())
        }
        assertFalse(output.all.substring(from).contains("leak-"))
    }

    @Test
    fun `헬스체크는 요청 줄을 남기지 않는다`(output: CapturedOutput) {
        val from = output.all.length
        assertEquals(200, callRaw("/healthz"))
        assertEquals(200, callRaw("/readyz"))
        assertEquals(200, callRaw("/actuator/health"))
        assertTrue(linesSince(output, from).none { it.contains("요청 처리") })
    }

    @Test
    fun `로그인한 요청에는 actorId가 남고 다음 요청으로 새지 않는다`(output: CapturedOutput) {
        val joined = call("POST", "/users", signupBody(proofFor("a@example.com")))
        val actorId = jdbc.queryForObject("select actor_id::text from auth.actors where kind = 'MEMBER'", String::class.java)!!
        call("GET", "/users/me", bearer = access(joined), requestId = "req_log_actor")
        assertEquals(actorId, requestLine(output, "req_log_actor")["actorId"].asText())
        // 같은 스레드가 다음 요청을 받아도 앞 요청의 주체가 남아 있으면 안 된다.
        repeat(5) { n ->
            call("GET", "/terms", requestId = "req_log_anon_$n")
            assertFalse(requestLine(output, "req_log_anon_$n").has("actorId"))
        }
    }

    @Test
    fun `비밀번호, 토큰, 쿠키, 인증 코드, 이메일, 아이디는 성공과 실패 경로 어디에도 남지 않는다`(output: CapturedOutput) {
        val from = output.all.length
        val email = "leak-email@example.com"
        val username = "leakusername"
        val password = "leakpw12345"

        // 인증 코드: 틀린 코드, 맞는 코드, 메일 발송 실패
        val verificationId = requestCode(email)
        val code = mail.lastCode()
        call("POST", "/email-verifications/$verificationId/confirmation", """{"code":"000000"}""")
        val proof = call("POST", "/email-verifications/$verificationId/confirmation", """{"code":"$code"}""")
            .body.path("data").path("emailVerificationToken").asText()
        mail.failNext = true
        call("POST", "/email-verifications", """{"email":"$email"}""")

        // 가입: 성공, 같은 값으로 다시(중복), 읽을 수 없는 본문, 모르는 필드
        val joined = call("POST", "/users", signupBody(proof, email = email, username = username, password = password))
        assertEquals(201, joined.status)
        call("POST", "/users", signupBody(proofFor("leak-second@example.com"), email = "leak-second@example.com", username = username, password = password))
        call("POST", "/users", """{"username":"$username","password":"$password",""")
        call("POST", "/users", """{"username":"$username","password":"$password","leakField":"leak-unknown-field"}""")

        // 로그인: 성공, 틀린 비밀번호, 없는 계정
        assertEquals(200, call("POST", "/login", """{"loginId":"$username","password":"$password"}""").status)
        assertEquals(401, call("POST", "/login", """{"loginId":"$username","password":"leak-wrong-pw1"}""").status)
        call("POST", "/login", """{"loginId":"$email","password":"leak-wrong-pw2"}""")

        // 토큰과 쿠키: 정상, 깨진 토큰, Bearer가 아닌 헤더, 틀린 리프레시 쿠키
        val token = access(joined)
        val cookie = refreshCookie(joined)
        assertEquals(200, call("GET", "/users/me", bearer = token).status)
        assertEquals(401, call("GET", "/users/me", bearer = "leak-bad-bearer").status)
        assertEquals(401, call("GET", "/users/me", authorization = "Basic leak-basic-auth").status)
        call("POST", "/token/refresh", cookie = cookie)
        call("POST", "/token/refresh", cookie = "refreshToken=leak-bad-cookie")
        call("POST", "/logout", cookie = "refreshToken=leak-bad-cookie")

        // 쿼리와 계정 찾기·비밀번호 재설정 실패
        call("GET", "/account-availability?field=USERNAME&value=$username")
        call("POST", "/username-lookups", """{"email":"$email","emailVerificationToken":"leak-bad-proof"}""")
        call("POST", "/password-resets", """{"email":"$email","emailVerificationToken":"leak-bad-proof","newPassword":"leak-new-pw12"}""")

        // 탈퇴와 다른 서비스 정리 실패
        Upstreams.chat.stubFor(put(urlPathMatching(Upstreams.CLEANUP_PATH)).willReturn(aResponse().withStatus(500).withBody("leak-upstream-body")))
        call("DELETE", "/users/me", bearer = token)
        worker.runOnce()

        val logged = output.all.substring(from)
        assertTrue(logged.contains("요청 처리"), "로그가 잡혀야 한다")
        val refreshValue = cookie.substringAfter("=")
        listOf("leak", password, token, refreshValue, proof, "test-internal-token", "test-only-email-code-secret").forEach {
            assertFalse(logged.contains(it), "로그에 남으면 안 되는 값: ${it.take(12)}")
        }
        // 인증 코드는 숫자 6자리라 UUID 안의 숫자와 우연히 겹칠 수 있다. 앞뒤가 16진수나 '-'가 아닐 때만 센다.
        assertFalse(Regex("(?<![0-9a-f-])$code(?![0-9a-f-])").containsMatchIn(logged), "로그에 인증 코드가 남았다")
    }

    @Test
    fun `DB 오류 문구를 그대로 찍는 로거는 꺼져 있다`() {
        assertFalse(LoggerFactory.getLogger("org.hibernate.engine.jdbc.spi.SqlExceptionHelper").isErrorEnabled)
    }

    @Test
    fun `내부 호출에는 지금 요청의 ID를 그대로 넘긴다`() {
        val joined = call("POST", "/users", signupBody(proofFor("a@example.com")))
        call("DELETE", "/users/me", bearer = access(joined))
        MDC.put("requestId", "req_log_propagate")
        try {
            worker.runOnce()
        } finally {
            MDC.remove("requestId")
        }
        Upstreams.chat.verify(putRequestedFor(urlPathMatching(Upstreams.CLEANUP_PATH)).withHeader("X-Request-Id", equalTo("req_log_propagate")))
        Upstreams.content.verify(putRequestedFor(urlPathMatching(Upstreams.CLEANUP_PATH)).withHeader("X-Request-Id", equalTo("req_log_propagate")))
    }
}
