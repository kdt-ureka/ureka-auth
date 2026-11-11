package com.ureka.auth.account

import com.ureka.common.ApiResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

data class UsernameResponse(val username: String)

@RestController
@RequestMapping("/api/auth/v1")
class AccountRecoveryController(private val recovery: AccountRecoveryService) {
    /** 아이디 찾기(API-AUTH-014). 조회지만 증명 토큰을 주소에 싣지 않으려고 POST로 받는다. */
    @PostMapping("/username-lookups")
    fun findUsername(@RequestBody request: UsernameLookupRequest) =
        ApiResponse(UsernameResponse(recovery.findUsername(request)))

    /** 비밀번호 재설정(API-AUTH-015). 성공하면 그 계정의 로그인을 모두 끊는다. */
    @PostMapping("/password-resets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resetPassword(@RequestBody request: PasswordResetRequest) = recovery.resetPassword(request)
}
