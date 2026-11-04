package com.ureka.common

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.HttpMediaTypeException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.resource.NoResourceFoundException

@RestControllerAdvice
class GlobalExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun handle(e: ApiException) = respond(e.code, e.details)

    @ExceptionHandler(HttpMessageNotReadableException::class, HttpMediaTypeException::class)
    fun unreadable() = respond(ErrorCode.COMMON_INVALID_INPUT, listOf(ErrorDetail("body", "UNREADABLE")))

    @ExceptionHandler(MissingRequestHeaderException::class)
    fun missingHeader(e: MissingRequestHeaderException) =
        respond(ErrorCode.COMMON_INVALID_INPUT, listOf(ErrorDetail(e.headerName, "REQUIRED")))

    @ExceptionHandler(MissingServletRequestParameterException::class)
    fun missingParameter(e: MissingServletRequestParameterException) =
        respond(ErrorCode.COMMON_INVALID_INPUT, listOf(ErrorDetail(e.parameterName, "REQUIRED")))

    /** 경로 값이 틀리면 없는 자원이고, 쿼리나 헤더 값이 틀리면 입력 오류다. */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun typeMismatch(e: MethodArgumentTypeMismatchException) =
        if (e.parameter.hasParameterAnnotation(PathVariable::class.java)) respond(ErrorCode.COMMON_NOT_FOUND)
        else respond(ErrorCode.COMMON_INVALID_INPUT, listOf(ErrorDetail(e.name, "INVALID_FORMAT")))

    @ExceptionHandler(NoResourceFoundException::class)
    fun notFound() = respond(ErrorCode.COMMON_NOT_FOUND)

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun method() = respond(ErrorCode.COMMON_METHOD_NOT_ALLOWED)

    @ExceptionHandler(DataAccessException::class, CannotCreateTransactionException::class)
    fun unavailable(e: Exception): ResponseEntity<ErrorResponse> {
        log.error("저장소 장애", e)
        return respond(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
    }

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ErrorResponse> {
        log.error("처리되지 않은 오류", e)
        return respond(ErrorCode.INTERNAL_ERROR)
    }

    /** 타입을 고정해야 Accept: text/event-stream 요청에서도 내용 협상이 실패하지 않는다. */
    private fun respond(code: ErrorCode, details: List<ErrorDetail> = emptyList()) =
        ResponseEntity.status(code.status).contentType(MediaType.APPLICATION_JSON).body(ErrorResponse.of(code, details))
}
