package com.ureka.auth

import com.ureka.auth.config.AuthProperties
import com.ureka.auth.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.time.Duration

class EmailVerificationApiTest : IntegrationTest() {
    @Autowired private lateinit var mailSender: JavaMailSenderImpl
    @Autowired private lateinit var properties: AuthProperties

    @Test
    fun `발송 제한 기본값은 같은 IP 1분 10번, 하루 100번, 하루 전체 1000통이다`() {
        assertEquals(AuthProperties.MailLimit(ipPerMinute = 10, ipPerDay = 100, dailyTotal = 1000), properties.mailLimit)
    }

    @Test
    fun `기본값에서 같은 IP의 10번째까지 나가고 11번째는 429다`() {
        repeat(10) { n -> assertEquals(202, call("POST", "/email-verifications", """{"email":"u$n@example.com"}""").status) }
        assertEquals(429, call("POST", "/email-verifications", """{"email":"u10@example.com"}""").status)
        assertEquals(10, mail.sent.size)
    }

    private fun confirm(id: String, code: String) =
        call("POST", "/email-verifications/$id/confirmation", """{"code":"$code"}""")

    private fun wrongCode(): String = if (mail.lastCode() == "000000") "111111" else "000000"

    @Test
    fun `유효한 이메일이면 202와 6자리 코드 메일을 보낸다`() {
        val r = call("POST", "/email-verifications", """{"email":"  User@Example.com "}""")
        assertEquals(202, r.status)
        assertTrue(r.body.path("data").path("verificationId").asText().isNotBlank())
        assertEquals("2026-11-04T09:05:00+09:00", r.body.path("data").path("expiresAt").asText())
        assertEquals("user@example.com", mail.sent.single().first)
        assertTrue(Regex("^[0-9]{6}$").matches(mail.lastCode()))
    }

    @Test
    fun `봇 확인이 꺼져 있으면 turnstileToken이 있어도 그대로 메일을 보낸다`() {
        val r = call("POST", "/email-verifications", """{"email":"a@example.com","turnstileToken":"anything"}""")
        assertEquals(202, r.status)
        assertEquals(1, mail.sent.size)
    }

    @Test
    fun `응답 헤더의 요청 ID는 meta와 같고 no-store다`() {
        val r = call("POST", "/email-verifications", """{"email":"a@example.com"}""")
        assertEquals(r.header("X-Request-Id"), r.body.path("meta").path("requestId").asText())
        assertTrue(r.header("Cache-Control")!!.contains("no-store"))
    }

    @Test
    fun `이메일 형식 오류는 400과 필드 위치를 돌려준다`() {
        val r = call("POST", "/email-verifications", """{"email":"nope"}""")
        assertEquals(400, r.status)
        assertEquals("COMMON_INVALID_INPUT", r.errorCode())
        assertEquals("email", r.body.path("error").path("details").get(0).path("field").asText())
        assertEquals(r.header("X-Request-Id"), r.body.path("meta").path("requestId").asText())
    }

    @Test
    fun `필드 누락, 미등록 필드, 깨진 JSON은 500이 아니라 400이다`() {
        for (body in listOf("{}", """{"email":"a@example.com","x":1}""", "{broken")) {
            assertEquals("COMMON_INVALID_INPUT", call("POST", "/email-verifications", body).errorCode(), body)
        }
    }

    @Test
    fun `60초 안에 재발송하면 429이고 60초 뒤에는 허용하며 이전 코드는 무효가 된다`() {
        val first = requestCode("a@example.com")
        val oldCode = mail.lastCode()
        assertEquals(429, call("POST", "/email-verifications", """{"email":"a@example.com"}""").status)
        clock.advance(Duration.ofSeconds(60))
        assertEquals(202, call("POST", "/email-verifications", """{"email":"a@example.com"}""").status)
        assertEquals(400, confirm(first, oldCode).status)
    }

    @Test
    fun `올바른 코드는 일회성 가입 증명을 돌려주고 만료를 연장하지 않는다`() {
        val id = requestCode("a@example.com")
        clock.advance(Duration.ofMinutes(1))
        val r = confirm(id, mail.lastCode())
        assertEquals(200, r.status)
        assertTrue(r.body.path("data").path("emailVerificationToken").asText().isNotBlank())
        assertEquals("2026-11-04T09:05:00+09:00", r.body.path("data").path("expiresAt").asText())
    }

    @Test
    fun `틀린 코드는 400이고 5회 틀리면 올바른 코드도 거부한다`() {
        val id = requestCode("a@example.com")
        repeat(5) {
            val r = confirm(id, wrongCode())
            assertEquals(400, r.status)
            assertEquals("AUTH_EMAIL_NOT_VERIFIED", r.errorCode())
        }
        assertEquals(400, confirm(id, mail.lastCode()).status)
        assertEquals("INVALIDATED", jdbc.queryForObject("select status from auth.email_verifications", String::class.java))
    }

    @Test
    fun `4회 틀려도 올바른 코드는 통과한다`() {
        val id = requestCode("a@example.com")
        repeat(4) { confirm(id, wrongCode()) }
        assertEquals(200, confirm(id, mail.lastCode()).status)
    }

    @Test
    fun `5분이 지나면 코드는 만료된다`() {
        val id = requestCode("a@example.com")
        clock.advance(Duration.ofMinutes(5))
        assertEquals(400, confirm(id, mail.lastCode()).status)
    }

    @Test
    fun `코드 형식 오류는 400이고 없는 인증 ID와 형식이 틀린 ID는 404다`() {
        val id = requestCode("a@example.com")
        assertEquals(400, confirm(id, "12345").status)
        assertEquals("COMMON_NOT_FOUND", confirm("00000000-0000-0000-0000-000000000000", "123456").errorCode())
        assertEquals(404, confirm("not-a-uuid", "123456").status)
    }

    @Test
    fun `코드 원문은 DB에 저장하지 않는다`() {
        requestCode("a@example.com")
        val digest = jdbc.queryForObject("select code_digest from auth.email_verifications", String::class.java)!!
        assertFalse(digest.contains(mail.lastCode()))
    }

    @Test
    fun `발송에 실패한 요청은 60초 제한에 넣지 않는다`() {
        mail.failNext = true
        assertEquals(503, call("POST", "/email-verifications", """{"email":"a@example.com"}""").status)
        assertEquals(202, call("POST", "/email-verifications", """{"email":"a@example.com"}""").status)
        assertEquals(429, call("POST", "/email-verifications", """{"email":"a@example.com"}""").status)
    }

    @Test
    fun `비정규 UUID 인증 ID는 404다`() {
        assertEquals("COMMON_NOT_FOUND", confirm("1-1-1-1-1", "123456").errorCode())
    }

    @Test
    fun `이메일에 제어 문자가 있으면 400이다`() {
        val r = call("POST", "/email-verifications", """{"email":"a\u0000b@example.com"}""")
        assertEquals("COMMON_INVALID_INPUT", r.errorCode())
    }

    @Test
    fun `메일은 제한 시간과 STARTTLS를 설정한다`() {
        val properties = mailSender.javaMailProperties
        assertEquals("true", properties["mail.smtp.starttls.enable"])
        assertEquals("true", properties["mail.smtp.starttls.required"])
        assertEquals("true", properties["mail.smtp.auth"])
        assertEquals("5000", properties["mail.smtp.connectiontimeout"])
        assertEquals("5000", properties["mail.smtp.timeout"])
        assertEquals("5000", properties["mail.smtp.writetimeout"])
    }

    @Test
    fun `메일 발송에 실패하면 503이고 FAILED로 남긴다`() {
        mail.failNext = true
        val r = call("POST", "/email-verifications", """{"email":"a@example.com"}""")
        assertEquals(503, r.status)
        assertEquals("FAILED", jdbc.queryForObject("select status from auth.email_verifications", String::class.java))
    }
}
