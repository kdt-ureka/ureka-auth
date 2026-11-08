package com.ureka.common

data class ErrorDetail(val field: String, val reason: String)

class ApiException(val code: ErrorCode, val details: List<ErrorDetail> = emptyList()) : RuntimeException(code.name) {
    companion object {
        fun invalid(field: String, reason: String) = ApiException(ErrorCode.COMMON_INVALID_INPUT, listOf(ErrorDetail(field, reason)))
    }
}
