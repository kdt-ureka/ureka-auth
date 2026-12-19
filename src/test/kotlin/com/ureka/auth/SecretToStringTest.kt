package com.ureka.auth

import com.ureka.auth.admin.AdminAccountView
import com.ureka.auth.admin.AdminCreateRequest
import com.ureka.auth.admin.AdminCreatedResponse
import com.ureka.auth.admin.AdminLoginRequest
import com.ureka.auth.admin.AdminLoginResponse
import com.ureka.auth.admin.AdminPasswordRequest
import com.ureka.auth.admin.AdminView
import com.ureka.auth.account.AuthResponse
import com.ureka.auth.account.LoginRequest
import com.ureka.auth.account.SignupRequest
import com.ureka.auth.account.UserView
import com.ureka.auth.account.WithdrawalRequest
import com.ureka.auth.config.AuthProperties
import com.ureka.auth.email.ConfirmRequest
import com.ureka.auth.email.IssueRequest
import com.ureka.auth.email.SignupProof
import com.ureka.auth.token.IssuedTokens
import com.ureka.auth.token.TokenResponse
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class SecretToStringTest {
    private val secret = "s3cret-value"
    private val at = Instant.parse("2026-11-04T00:00:00Z")

    @Test
    fun `비밀번호와 토큰을 담은 객체는 toString에 값을 드러내지 않는다`() {
        val objects = listOf(
            LoginRequest("a@example.com", secret),
            WithdrawalRequest("a@example.com", secret),
            SignupRequest("auser", "규진", secret, "a@example.com", secret, emptyList()),
            ConfirmRequest(secret),
            IssueRequest("a@example.com", secret),
            SignupProof(secret, at),
            TokenResponse(secret, at),
            AdminLoginRequest("opsadmin01", secret),
            AdminPasswordRequest(secret),
            AdminCreateRequest("opsadmin01", "운영 담당", secret),
            AdminLoginResponse(AdminView("id", "opsadmin01", "운영 담당", "ADMIN"), secret, at, false),
            AdminCreatedResponse(AdminAccountView("id", "opsadmin01", "운영 담당", "ADMIN", "ACTIVE", at, null), secret),
            IssuedTokens(secret, at, secret, at),
            AuthResponse(UserView("id", "auser", "규진", "a@example.com"), secret, at, "/"),
            AuthProperties(
                secret, secret, Duration.ZERO, Duration.ZERO, Duration.ZERO, Duration.ZERO, true, "from@example.com",
                "http://chat", "http://content", Duration.ZERO,
            ),
        )
        objects.forEach { assertFalse(it.toString().contains(secret), it.javaClass.simpleName) }
    }

    @Test
    fun `탈퇴 본인 확인 요청은 이메일도 드러내지 않는다`() {
        assertFalse(WithdrawalRequest("a@example.com", secret).toString().contains("a@example.com"))
    }
}
