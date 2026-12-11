package com.ureka.common

import org.springframework.http.HttpStatus

enum class ErrorCode(val status: HttpStatus, val message: String) {
    COMMON_INVALID_INPUT(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
    COMMON_INVALID_CURSOR(HttpStatus.BAD_REQUEST, "목록 위치가 올바르지 않습니다."),
    COMMON_NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 대상을 찾을 수 없습니다."),
    COMMON_METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청입니다."),
    COMMON_IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "같은 요청 키에 다른 내용이 전달되었습니다."),
    COMMON_SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "잠시 후 다시 시도해 주세요."),
    AUTH_INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "로그인 정보를 확인해 주세요"),
    AUTH_UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
    AUTH_TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "만료된 토큰입니다."),
    AUTH_REFRESH_TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."),
    AUTH_REFRESH_TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."),
    AUTH_REFRESH_IN_PROGRESS(HttpStatus.CONFLICT, "로그인 연장을 처리하고 있습니다. 잠시 후 다시 시도해 주세요."),
    AUTH_FORBIDDEN(HttpStatus.FORBIDDEN, "권한이 없습니다."),
    AUTH_DUPLICATED_VALUE(HttpStatus.CONFLICT, "이미 사용 중인 값입니다."),
    AUTH_ADMIN_ACCOUNT_PROTECTED(HttpStatus.CONFLICT, "이 계정은 바꿀 수 없습니다."),
    AUTH_EMAIL_NOT_VERIFIED(HttpStatus.BAD_REQUEST, "이메일 인증을 확인해 주세요."),
    AUTH_BOT_CHECK_FAILED(HttpStatus.BAD_REQUEST, "사람 확인을 다시 진행해 주세요."),
    AUTH_TERM_VERSION_CHANGED(HttpStatus.CONFLICT, "약관이 변경되었습니다. 다시 확인해 주세요."),
    USER_NICKNAME_DUPLICATED(HttpStatus.CONFLICT, "이미 사용 중인 닉네임입니다."),
    PERSONA_CUSTOM_EXISTS(HttpStatus.CONFLICT, "이미 나만의 페르소나가 있습니다."),
    CHAT_REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "처리 중인 요청이 있습니다."),
    CHAT_DAILY_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "오늘 사용할 수 있는 메시지를 모두 사용했습니다."),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "잠시 후 다시 시도해 주세요."),
    AI_UPSTREAM_ERROR(HttpStatus.BAD_GATEWAY, "추천을 가져오지 못했습니다."),
    AI_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "추천 서비스를 사용할 수 없습니다."),
    AI_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "추천 응답이 지연되고 있습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다."),
}
