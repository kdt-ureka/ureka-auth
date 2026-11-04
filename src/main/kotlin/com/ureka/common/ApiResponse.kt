package com.ureka.common

import org.slf4j.MDC

data class Meta(val requestId: String?)

data class ApiResponse<T>(val data: T, val meta: Meta = Meta(MDC.get(REQUEST_ID_KEY)))

data class ErrorBody(val code: String, val message: String, val details: List<ErrorDetail>)

data class ErrorResponse(val error: ErrorBody, val meta: Meta = Meta(MDC.get(REQUEST_ID_KEY))) {
    companion object {
        fun of(code: ErrorCode, details: List<ErrorDetail> = emptyList()) =
            ErrorResponse(ErrorBody(code.name, code.message, details))
    }
}

const val REQUEST_ID_KEY = "requestId"

data class Page<T>(val items: List<T>, val nextCursor: String?)
