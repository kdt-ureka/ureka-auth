package com.ureka.auth.email

import com.ureka.auth.token.TurnstileVerifier
import com.ureka.common.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** turnstileToken: 봇 확인(Cloudflare Turnstile) 위젯이 준 1회용 값. 봇 확인이 켜져 있을 때만 필요하다 (auth#44) */
data class IssueRequest(val email: String? = null, val turnstileToken: String? = null) {
    override fun toString() = "IssueRequest(email=$email, turnstileToken=${if (turnstileToken == null) null else "***"})"
}
data class ConfirmRequest(val code: String? = null) {
    override fun toString() = "ConfirmRequest(code=***)"
}

@RestController
@RequestMapping("/api/auth/v1/email-verifications")
class EmailVerificationController(
    private val service: EmailVerificationService,
    private val turnstile: TurnstileVerifier,
) {
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun issue(@RequestBody request: IssueRequest, http: HttpServletRequest): ApiResponse<IssuedVerification> {
        // 봇 가드: 메일을 보내기 전에 사람인지 확인한다. 회원 대량 생성과 메일 남용을 막는다
        turnstile.requirePassed(request.turnstileToken)
        // remoteAddr: 프록시(ALB, nginx) 뒤에서는 Tomcat이 X-Forwarded-For로 실제 요청자 IP를 넣어 준다 (application.yml server.forward-headers-strategy)
        return ApiResponse(service.issue(request.email, http.remoteAddr))
    }

    @PostMapping("/{verificationId}/confirmation")
    fun confirm(@PathVariable verificationId: String, @RequestBody request: ConfirmRequest) =
        ApiResponse(service.confirm(verificationId, request.code))
}
