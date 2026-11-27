package com.ureka.auth.withdrawal

import com.ureka.auth.config.AuthProperties
import com.ureka.common.INTERNAL_TOKEN_HEADER
import com.ureka.common.REQUEST_ID_HEADER
import com.ureka.common.SecurityProperties
import com.ureka.common.currentRequestId
import com.ureka.common.newRequestId
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import java.net.http.HttpClient
import java.util.UUID

/**
 * 탈퇴한 회원의 데이터를 지워 달라고 다른 서비스에 요청한다 (INT-USER-001).
 * 받는 쪽은 같은 cleanupRequestId가 다시 와도 삭제를 반복하지 않고 204를 돌려준다. 그래서 실패하면 같은 값으로 다시 보낸다.
 */
@Component
class SubjectCleanupClient(properties: AuthProperties, security: SecurityProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rest: RestClient

    init {
        // 리다이렉트를 따라가지 않는다. 3xx는 정리 완료가 아니다.
        val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(properties.internalCallTimeout).build()
        rest = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(http).apply { setReadTimeout(properties.internalCallTimeout) })
            .defaultHeaders { headers -> security.internalToken?.takeIf { it.isNotBlank() }?.let { headers.set(INTERNAL_TOKEN_HEADER, it) } }
            .build()
    }

    /** 성공하면 null, 실패하면 장부에 남길 짧은 오류 코드를 돌려준다. 응답 본문이나 예외 문구는 남기지 않는다. */
    fun cleanup(service: String, baseUrl: String, requestId: UUID, userId: UUID, actorId: UUID): String? {
        val body = mapOf("subjectKind" to "MEMBER", "subjectId" to userId.toString(), "actorId" to actorId.toString())
        val error = try {
            val status = rest.put().uri("$baseUrl/internal/v1/subject-cleanups/{id}", requestId)
                .contentType(MediaType.APPLICATION_JSON)
                .header(REQUEST_ID_HEADER, currentRequestId() ?: newRequestId())
                .body(body)
                .retrieve().toBodilessEntity().statusCode
            // 계약에서 정리 완료는 204뿐이다. 202 같은 "접수만 함"을 완료로 보면 데이터가 남은 채 계정이 지워진다.
            if (status.value() == 204) null else "HTTP_${status.value()}"
        } catch (e: RestClientResponseException) {
            "HTTP_${e.statusCode.value()}"
        } catch (e: RestClientException) {
            "CALL_FAILED"
        }
        if (error != null) log.warn("{} 탈퇴 정리 요청 실패: {}", service, error)
        return error
    }
}
