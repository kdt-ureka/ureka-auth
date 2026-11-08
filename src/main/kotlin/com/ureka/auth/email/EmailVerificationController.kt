package com.ureka.auth.email

import com.ureka.common.ApiResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

data class IssueRequest(val email: String? = null)
data class ConfirmRequest(val code: String? = null) {
    override fun toString() = "ConfirmRequest(code=***)"
}

@RestController
@RequestMapping("/api/auth/v1/email-verifications")
class EmailVerificationController(private val service: EmailVerificationService) {
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun issue(@RequestBody request: IssueRequest) = ApiResponse(service.issue(request.email))

    @PostMapping("/{verificationId}/confirmation")
    fun confirm(@PathVariable verificationId: String, @RequestBody request: ConfirmRequest) =
        ApiResponse(service.confirm(verificationId, request.code))
}
