package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** API 명세 공통 오류와 서비스 탭의 코드와 상태를 맞춘다. 프론트는 이 이름으로 분기한다. */
class ErrorCodeTest {
    @ParameterizedTest
    @CsvSource(
        "COMMON_INVALID_INPUT, 400",
        "COMMON_INVALID_CURSOR, 400",
        "AUTH_EMAIL_NOT_VERIFIED, 400",
        "AUTH_UNAUTHORIZED, 401",
        "AUTH_TOKEN_EXPIRED, 401",
        "AUTH_REFRESH_TOKEN_EXPIRED, 401",
        "AUTH_REFRESH_TOKEN_INVALID, 401",
        "AUTH_INVALID_CREDENTIALS, 401",
        "AUTH_FORBIDDEN, 403",
        "COMMON_NOT_FOUND, 404",
        "COMMON_METHOD_NOT_ALLOWED, 405",
        "AUTH_DUPLICATED_VALUE, 409",
        "AUTH_ADMIN_ACCOUNT_PROTECTED, 409",
        "USER_NICKNAME_DUPLICATED, 409",
        "AUTH_TERM_VERSION_CHANGED, 409",
        "PERSONA_CUSTOM_EXISTS, 409",
        "COMMON_IDEMPOTENCY_CONFLICT, 409",
        "CHAT_REQUEST_IN_PROGRESS, 409",
        "AUTH_REFRESH_IN_PROGRESS, 409",
        "CHAT_DAILY_LIMIT_EXCEEDED, 429",
        "RATE_LIMITED, 429",
        "INTERNAL_ERROR, 500",
        "AI_UPSTREAM_ERROR, 502",
        "AI_UNAVAILABLE, 503",
        "COMMON_SERVICE_UNAVAILABLE, 503",
        "AI_TIMEOUT, 504",
    )
    fun `문서의 오류 코드는 문서의 상태로 나간다`(name: String, status: Int) {
        assertEquals(status, ErrorCode.valueOf(name).status.value())
    }
}
