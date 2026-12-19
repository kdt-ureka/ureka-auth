package com.ureka.auth

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.matching
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.http.Fault
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import com.ureka.auth.support.withdrawalBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * 탈퇴는 접수(202)와 정리(작업자)로 나뉜다. 테스트는 작업자를 직접 돌려 순서를 정한다(worker-enabled=false).
 */
class WithdrawalApiTest : IntegrationTest() {
    private val joined: ApiResult by lazy { call("POST", "/users", signupBody(proofFor("a@example.com"))) }
    private val token by lazy { joined.body.path("data").path("accessToken").asText() }
    private val userId by lazy { joined.body.path("data").path("user").path("userId").asText() }
    private val login = """{"loginId":"a@example.com","password":"$PASSWORD"}"""

    private fun withdraw(body: String? = withdrawalBody()) = call("DELETE", "/users/me", body, bearer = token)

    private fun count(sql: String) = jdbc.queryForObject(sql, Int::class.java)!!
    private fun accounts() = count("select count(*) from auth.accounts")
    private fun requestId(): String = jdbc.queryForObject("select request_id::text from auth.withdrawal_requests", String::class.java)!!
    private fun actorId(): String = jdbc.queryForObject("select actor_id::text from auth.actors where user_id = ?::uuid", String::class.java, userId)!!
    private fun target(service: String) =
        jdbc.queryForMap("select status, attempt_count, next_attempt_at, lease_until, last_error_code from auth.withdrawal_targets where target_service = ?", service)

    private fun failing(server: WireMockServer, status: Int) {
        server.stubFor(put(urlPathMatching(Upstreams.CLEANUP_PATH)).willReturn(aResponse().withStatus(status)))
    }

    private fun cleanupsTo(server: WireMockServer) = server.findAll(putRequestedFor(urlPathMatching(Upstreams.CLEANUP_PATH))).size

    @Test
    fun `탈퇴를 접수하면 202이고 계정을 지우지 않고 잠근다`() {
        assertEquals(201, joined.status)
        val r = withdraw()
        assertEquals(202, r.status)
        assertEquals("PROCESSING", r.body.path("data").path("withdrawal").path("status").asText())
        assertTrue(r.cookies().any { it.startsWith("refreshToken=;") && "Max-Age=0" in it }, r.cookies().toString())
        assertEquals("WITHDRAWING", jdbc.queryForObject("select status from auth.accounts", String::class.java))
        assertEquals(2L, jdbc.queryForObject("select auth_version from auth.accounts", Long::class.java))
        assertEquals("PROCESSING", jdbc.queryForObject("select status from auth.withdrawal_requests where user_id = ?::uuid", String::class.java, userId))
        // 접수만으로는 다른 서비스를 부르지 않는다. 토큰 차단만 접수 안에서 끝낸다.
        assertEquals("COMPLETED", target("AUTH_REDIS")["status"])
        assertEquals("PENDING", target("CHAT")["status"])
        assertEquals("PENDING", target("CONTENT")["status"])
        assertEquals(0, cleanupsTo(Upstreams.chat))
    }

    /** 거절된 탈퇴는 계정, 로그인, 장부, 다른 서비스 어디에도 흔적을 남기지 않아야 한다. */
    private fun assertNotWithdrawn(r: ApiResult, vararg details: Pair<String, String>) {
        assertEquals(400, r.status)
        assertEquals("COMMON_INVALID_INPUT", r.errorCode())
        assertEquals(details.toList(), r.body.path("error").path("details").map { it.path("field").asText() to it.path("reason").asText() })
        assertTrue(r.cookies().none { it.startsWith("refreshToken=") }, r.cookies().toString())
        assertEquals("ACTIVE", jdbc.queryForObject("select status from auth.accounts where user_id = ?::uuid", String::class.java, userId))
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
        assertEquals(200, call("GET", "/users/me", bearer = token).status)
        worker.runOnce()
        assertEquals(0, cleanupsTo(Upstreams.chat))
        assertEquals(0, cleanupsTo(Upstreams.content))
    }

    @Test
    fun `비밀번호가 틀리면 탈퇴를 접수하지 않고 로그인도 그대로다`() {
        assertEquals(201, joined.status)
        assertNotWithdrawn(withdraw(withdrawalBody(password = "wrong-password-1")), "password" to "MISMATCH")
        // 거절된 뒤 바르게 넣으면 접수된다.
        assertEquals(202, withdraw().status)
    }

    @Test
    fun `이메일이 내 계정과 다르면 비밀번호가 맞아도 접수하지 않는다`() {
        assertEquals(201, joined.status)
        val other = call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", nickname = "다른이"))
        assertEquals(201, other.status)
        // 실제로 있는 다른 회원의 이메일이어도 그 계정을 건드리지 않는다.
        assertNotWithdrawn(withdraw(withdrawalBody(email = "b@example.com")), "email" to "MISMATCH")
        assertNotWithdrawn(withdraw(withdrawalBody(email = "someone-else@example.com")), "email" to "MISMATCH")
        assertEquals(2, count("select count(*) from auth.accounts where status = 'ACTIVE'"))
    }

    @Test
    fun `둘 다 틀리면 두 칸을 모두 알려 준다`() {
        assertEquals(201, joined.status)
        assertNotWithdrawn(
            withdraw(withdrawalBody("someone-else@example.com", "wrong-password-1")),
            "email" to "MISMATCH", "password" to "MISMATCH",
        )
    }

    @Test
    fun `본인 확인 값을 보내지 않으면 접수하지 않는다`() {
        assertEquals(201, joined.status)
        assertNotWithdrawn(withdraw(null), "email" to "REQUIRED", "password" to "REQUIRED")
        assertNotWithdrawn(withdraw("{}"), "email" to "REQUIRED", "password" to "REQUIRED")
        assertNotWithdrawn(withdraw("""{"email":"a@example.com"}"""), "password" to "REQUIRED")
        assertNotWithdrawn(withdraw("""{"email":" ","password":"$PASSWORD"}"""), "email" to "REQUIRED")
        assertNotWithdrawn(withdraw("""{"email":"a@example.com","password":""}"""), "password" to "REQUIRED")
    }

    @Test
    fun `빠진 칸과 틀린 칸이 섞여 있어도 모두 알려 주고 접수하지 않는다`() {
        assertEquals(201, joined.status)
        assertNotWithdrawn(withdraw("""{"email":"","password":"wrong-password-1"}"""), "email" to "REQUIRED", "password" to "MISMATCH")
        assertNotWithdrawn(withdraw("""{"password":"wrong-password-1"}"""), "email" to "REQUIRED", "password" to "MISMATCH")
        assertNotWithdrawn(withdraw("""{"email":"someone-else@example.com","password":""}"""), "email" to "MISMATCH", "password" to "REQUIRED")
        assertNotWithdrawn(withdraw("""{"email":"someone-else@example.com"}"""), "email" to "MISMATCH", "password" to "REQUIRED")
    }

    @Test
    fun `이메일은 가입할 때처럼 앞뒤 공백과 대소문자를 맞춰서 비교한다`() {
        assertEquals(201, joined.status)
        assertEquals(202, withdraw(withdrawalBody(email = " A@Example.com ")).status)
    }

    @Test
    fun `ops 주소가 비어 있으면 ops는 정리 대상이 아니다`() {
        withdraw()
        assertEquals(0, count("select count(*) from auth.withdrawal_targets where target_service = 'OPS'"))
        assertEquals(3, count("select count(*) from auth.withdrawal_targets"))
    }

    @Test
    fun `접수 뒤에는 로그인, 재발급, 내 정보 조회, 같은 값 재가입이 모두 막힌다`() {
        assertEquals(201, joined.status)
        val second = call("POST", "/login", login)
        assertEquals(202, withdraw().status)
        assertEquals("AUTH_INVALID_CREDENTIALS", call("POST", "/login", login).errorCode())
        assertEquals(401, call("POST", "/token/refresh", cookie = refreshCookie(joined)).status)
        assertEquals(401, call("POST", "/token/refresh", cookie = refreshCookie(second)).status)
        assertEquals(401, call("GET", "/users/me", bearer = token).status)
        assertEquals(401, call("GET", "/users/me", bearer = second.body.path("data").path("accessToken").asText()).status)
        assertEquals(0, redis.keys("auth:family:*").size)
        // 삭제가 끝나기 전에는 같은 이메일·아이디로 다시 가입할 수 없다(MYPAGE-007).
        clock.advance(Duration.ofMinutes(2))
        assertEquals("AUTH_DUPLICATED_VALUE", call("POST", "/users", signupBody(proofFor("a@example.com"))).errorCode())
        // 이미 접수된 탈퇴를 같은 토큰으로 다시 요청하면 토큰이 끊겨 401이고 장부는 하나다.
        assertEquals(401, withdraw().status)
        assertEquals(1, count("select count(*) from auth.withdrawal_requests"))
    }

    @Test
    fun `작업자가 채팅과 콘텐츠에 같은 정리 요청을 보내고 모두 끝나면 계정과 장부를 지운다`() {
        assertEquals(201, joined.status)
        withdraw()
        val requestId = requestId()
        val actorId = actorId()
        worker.runOnce()
        for (server in listOf(Upstreams.chat, Upstreams.content)) {
            server.verify(
                1,
                putRequestedFor(urlPathEqualTo("/internal/v1/subject-cleanups/$requestId"))
                    .withHeader("X-Internal-Token", equalTo("test-internal-token"))
                    .withHeader("X-Request-Id", matching("req_.+"))
                    .withHeader("Content-Type", matching("application/json.*"))
                    .withRequestBody(equalToJson("""{"subjectKind":"MEMBER","subjectId":"$userId","actorId":"$actorId"}""")),
            )
        }
        Upstreams.ops.verify(0, anyRequestedFor(urlPathMatching(".*")))
        assertEquals(0, accounts())
        assertEquals(0, count("select count(*) from auth.actors"))
        assertEquals(0, count("select count(*) from auth.user_consents"))
        assertEquals(0, count("select count(*) from auth.user_roles"))
        assertEquals(0, count("select count(*) from auth.email_verifications"))
        // 끝난 장부는 남기지 않는다.
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
        assertEquals(0, count("select count(*) from auth.withdrawal_targets"))
        // 지워진 뒤에는 같은 값으로 다시 가입할 수 있다.
        clock.advance(Duration.ofMinutes(2))
        assertEquals(201, call("POST", "/users", signupBody(proofFor("a@example.com"))).status)
    }

    @Test
    fun `한 서비스가 실패하면 계정을 남기고 그 대상만 재시도 대기로 둔다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.chat, 500)
        withdraw()
        worker.runOnce()
        assertEquals(1, accounts())
        assertEquals("WITHDRAWING", jdbc.queryForObject("select status from auth.accounts", String::class.java))
        val chat = target("CHAT")
        assertEquals("RETRY_WAIT", chat["status"])
        assertEquals(1, chat["attempt_count"])
        assertEquals("HTTP_500", chat["last_error_code"])
        assertNotNull(chat["next_attempt_at"])
        assertNull(chat["lease_until"])
        assertEquals("COMPLETED", target("CONTENT")["status"])
        assertEquals("PROCESSING", jdbc.queryForObject("select status from auth.withdrawal_requests", String::class.java))
    }

    @Test
    fun `재시도 시각 전에는 다시 보내지 않고, 시각이 되면 같은 요청 ID로 다시 보내 끝낸다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.chat, 503)
        withdraw()
        val requestId = requestId()
        worker.runOnce()
        assertEquals(1, cleanupsTo(Upstreams.chat))

        clock.advance(Duration.ofSeconds(9))
        worker.runOnce()
        assertEquals(1, cleanupsTo(Upstreams.chat))

        Upstreams.reset()
        clock.advance(Duration.ofSeconds(1))
        worker.runOnce()
        Upstreams.chat.verify(1, putRequestedFor(urlPathEqualTo("/internal/v1/subject-cleanups/$requestId")))
        // 이미 끝난 콘텐츠에는 다시 보내지 않는다.
        assertEquals(0, cleanupsTo(Upstreams.content))
        assertEquals(0, accounts())
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
    }

    @Test
    fun `재시도 간격은 두 배씩 늘고 상한에서 멈춘다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.content, 500)
        withdraw()
        fun waitSeconds(): Long {
            worker.runOnce()
            val next = (target("CONTENT")["next_attempt_at"] as java.sql.Timestamp).toInstant()
            val seconds = Duration.between(clock.instant(), next).seconds
            clock.advance(Duration.ofSeconds(seconds))
            return seconds
        }
        assertEquals(listOf(10L, 20L, 40L, 80L, 160L, 320L, 600L, 600L), (1..8).map { waitSeconds() })
        assertEquals(8, target("CONTENT")["attempt_count"])
    }

    @Test
    fun `연결이 끊기거나 내부 토큰이 거부되거나 리다이렉트가 와도 완료로 처리하지 않는다`() {
        assertEquals(201, joined.status)
        Upstreams.chat.stubFor(put(urlPathMatching(Upstreams.CLEANUP_PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
        failing(Upstreams.content, 401)
        withdraw()
        worker.runOnce()
        assertEquals("CALL_FAILED", target("CHAT")["last_error_code"])
        assertEquals("HTTP_401", target("CONTENT")["last_error_code"])
        assertEquals(1, accounts())

        Upstreams.reset()
        failing(Upstreams.chat, 302)
        clock.advance(Duration.ofSeconds(10))
        worker.runOnce()
        assertEquals("HTTP_302", target("CHAT")["last_error_code"])
        assertEquals("COMPLETED", target("CONTENT")["status"])
        assertEquals(1, accounts())
    }

    @Test
    fun `204가 아닌 2xx는 정리 완료로 보지 않는다`() {
        assertEquals(201, joined.status)
        withdraw()
        // 계약(INT-USER-001)에서 정리 완료는 204뿐이다. 202 같은 "접수만 함"을 완료로 보면 데이터가 남은 채 계정이 지워진다.
        for (status in listOf(200, 201, 202)) {
            failing(Upstreams.chat, status)
            worker.runOnce()
            assertEquals("RETRY_WAIT", target("CHAT")["status"])
            assertEquals("HTTP_$status", target("CHAT")["last_error_code"])
            assertEquals(1, accounts())
            clock.advance(Duration.ofMinutes(10))
        }
        Upstreams.reset()
        worker.runOnce()
        assertEquals(0, accounts())
    }

    /** 호출 도중 lease가 끝나 다른 작업자가 CHAT 대상을 다시 집은 상황을 만든다. */
    private fun reclaimChatDuringCall() {
        var done = false
        Upstreams.onRequest = {
            if (!done) {
                done = true
                jdbc.update(
                    "update auth.withdrawal_targets set status = 'PROCESSING', attempt_count = attempt_count + 1, lease_until = ? where target_service = 'CHAT'",
                    java.sql.Timestamp.from(clock.instant().plusSeconds(60)),
                )
            }
        }
    }

    @Test
    fun `늦게 돌아온 작업자의 성공 결과는 다시 집은 작업자의 상태를 덮지 않는다`() {
        assertEquals(201, joined.status)
        withdraw()
        reclaimChatDuringCall()
        worker.runOnce()
        val chat = target("CHAT")
        assertEquals("PROCESSING", chat["status"])
        assertEquals(2, chat["attempt_count"])
        assertNotNull(chat["lease_until"])
        assertEquals(1, accounts())

        // 다시 집은 쪽이 끝내지 못하면 lease가 지난 뒤 이어받아 끝낸다.
        Upstreams.onRequest = null
        clock.advance(Duration.ofSeconds(60))
        worker.runOnce()
        assertEquals(0, accounts())
    }

    @Test
    fun `늦게 돌아온 작업자의 실패 결과도 다시 집은 작업자의 상태를 덮지 않는다`() {
        assertEquals(201, joined.status)
        failing(Upstreams.chat, 500)
        withdraw()
        reclaimChatDuringCall()
        worker.runOnce()
        val chat = target("CHAT")
        assertEquals("PROCESSING", chat["status"])
        assertEquals(2, chat["attempt_count"])
        assertNull(chat["last_error_code"])
        assertNull(chat["next_attempt_at"])
    }

    @Test
    fun `보내기 전에 이미 다른 작업자가 다시 집은 대상에는 요청을 보내지 않는다`() {
        assertEquals(201, joined.status)
        withdraw()
        // 한 번에 집은 묶음을 차례로 보내는 동안, 아직 보내지 않은 뒤쪽 대상을 다른 작업자가 가져간 상황이다.
        var done = false
        Upstreams.onRequest = {
            if (!done) {
                done = true
                jdbc.update(
                    "update auth.withdrawal_targets set attempt_count = attempt_count + 1, lease_until = ? where status = 'PROCESSING'",
                    java.sql.Timestamp.from(clock.instant().plusSeconds(60)),
                )
            }
        }
        worker.runOnce()
        assertEquals(1, cleanupsTo(Upstreams.chat) + cleanupsTo(Upstreams.content))
        assertEquals("PROCESSING", target("CHAT")["status"])
        assertEquals("PROCESSING", target("CONTENT")["status"])
        assertEquals(1, accounts())
    }

    @Test
    fun `묶음에서 차례를 기다린 대상도 보내는 순간부터 lease를 새로 받는다`() {
        assertEquals(201, joined.status)
        withdraw()
        val leases = mutableListOf<java.time.Instant>()
        Upstreams.onRequest = {
            // 앞 대상을 처리하는 데 50초가 걸렸다고 친다. 뒤 대상은 보내는 시점 기준으로 60초를 받아야 한다.
            leases += jdbc.queryForList("select lease_until from auth.withdrawal_targets where status = 'PROCESSING'", java.sql.Timestamp::class.java)
                .maxOf { it.toInstant() }
            clock.advance(Duration.ofSeconds(50))
        }
        val started = clock.instant()
        worker.runOnce()
        assertEquals(listOf(started.plusSeconds(60), started.plusSeconds(110)), leases)
        assertEquals(0, accounts())
    }

    @Test
    fun `응답이 3초 안에 오지 않으면 실패로 두고 제한 시간 안에 끝난다`() {
        assertEquals(201, joined.status)
        Upstreams.content.stubFor(put(urlPathMatching(Upstreams.CLEANUP_PATH)).willReturn(aResponse().withStatus(204).withFixedDelay(6000)))
        withdraw()
        val started = System.nanoTime()
        worker.runOnce()
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(elapsed >= Duration.ofMillis(2900) && elapsed < Duration.ofMillis(5000), elapsed.toString())
        assertEquals("RETRY_WAIT", target("CONTENT")["status"])
        assertEquals("CALL_FAILED", target("CONTENT")["last_error_code"])
        assertEquals(1, accounts())
    }

    @Test
    fun `작업자가 보내다 멈추면 lease가 지난 뒤 다른 실행이 이어받는다`() {
        assertEquals(201, joined.status)
        withdraw()
        // 보내는 도중 멈춘 작업자를 흉내 낸다: 집기만 하고 결과를 남기지 못했다.
        jdbc.update(
            "update auth.withdrawal_targets set status = 'PROCESSING', attempt_count = 1, lease_until = ? where target_service = 'CHAT'",
            java.sql.Timestamp.from(clock.instant().plusSeconds(60)),
        )
        worker.runOnce()
        assertEquals(0, cleanupsTo(Upstreams.chat))
        assertEquals("PROCESSING", target("CHAT")["status"])
        assertEquals(1, accounts())

        clock.advance(Duration.ofSeconds(60))
        worker.runOnce()
        assertEquals(1, cleanupsTo(Upstreams.chat))
        assertEquals(0, accounts())
    }

    @Test
    fun `다른 서비스를 부르는 동안 DB 잠금을 잡지 않는다`() {
        assertEquals(201, joined.status)
        withdraw()
        val seen = mutableListOf<Int>()
        // 정리 요청이 처리되는 동안 다른 연결에서 같은 장부 행을 바로 잠글 수 있어야 한다.
        Upstreams.onRequest = {
            seen += jdbc.queryForList("select 1 from auth.withdrawal_targets for update nowait").size
        }
        worker.runOnce()
        assertEquals(listOf(3, 3), seen)
        assertEquals(0, accounts())
    }

    @Test
    fun `토큰을 끊지 못하면 503이지만 장부가 남아 작업자가 마저 끊고 끝낸다`() {
        assertEquals(201, joined.status)
        // 접수 안의 토큰 차단이 끝나지 못한 상태를 흉내 낸다.
        withdraw()
        jdbc.update("update auth.withdrawal_targets set status = 'PENDING', completed_at = null where target_service = 'AUTH_REDIS'")
        redis.opsForValue().set("auth:family:left-over", "1")
        worker.runOnce()
        assertEquals(0, accounts())
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
    }

    @Test
    fun `여러 회원의 탈퇴를 한 번에 처리하고 서로 섞이지 않는다`() {
        assertEquals(201, joined.status)
        val other = call("POST", "/users", signupBody(proofFor("b@example.com"), email = "b@example.com", nickname = "다른이"))
        assertEquals(201, other.status)
        withdraw()
        worker.runOnce()
        assertEquals(1, accounts())
        assertEquals("b@example.com", jdbc.queryForObject("select email from auth.accounts", String::class.java))
        assertEquals(200, call("GET", "/users/me", bearer = other.body.path("data").path("accessToken").asText()).status)
    }

    @Test
    fun `없는 계정의 토큰이면 접수하지 않고 내부 호출도 하지 않는다`() {
        assertEquals(201, joined.status)
        jdbc.update("delete from auth.accounts")
        assertEquals("AUTH_UNAUTHORIZED", withdraw().errorCode())
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
        worker.runOnce()
        Upstreams.chat.verify(0, anyRequestedFor(urlPathMatching(".*")))
        Upstreams.content.verify(0, anyRequestedFor(urlPathMatching(".*")))
    }

    @Test
    fun `비회원은 탈퇴할 수 없고 장부도 생기지 않는다`() {
        val guest = call("POST", "/guest-tokens").body.path("data").path("accessToken").asText()
        assertEquals("AUTH_UNAUTHORIZED", call("DELETE", "/users/me", bearer = guest).errorCode())
        assertEquals(0, count("select count(*) from auth.withdrawal_requests"))
    }
}
