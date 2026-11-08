package com.ureka.auth.account

import com.ureka.auth.config.AuthProperties
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.INTERNAL_TOKEN_HEADER
import com.ureka.common.REQUEST_ID_HEADER
import com.ureka.common.SecurityProperties
import com.ureka.common.currentRequestId
import org.slf4j.LoggerFactory
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import java.net.http.HttpClient
import java.util.UUID

/** 탈퇴한 회원의 데이터를 채팅과 콘텐츠에서 지운다. 두 API 모두 같은 호출을 다시 받아도 된다. */
@Component
class ActorDataClient(properties: AuthProperties, security: SecurityProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val services = mapOf("chat" to properties.chatServiceUrl, "content" to properties.contentServiceUrl)
    private val rest: RestClient

    init {
        val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(properties.internalCallTimeout).build()
        rest = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(http).apply { setReadTimeout(properties.internalCallTimeout) })
            .defaultHeaders { headers -> security.internalToken?.takeIf { it.isNotBlank() }?.let { headers.set(INTERNAL_TOKEN_HEADER, it) } }
            .build()
    }

    fun delete(actorId: UUID) = services.forEach { (name, url) -> delete(name, url, actorId) }

    /** 탈퇴가 확정된 뒤의 정리라 결과가 응답을 바꾸지 않는다. 한쪽이 실패해도 다른 쪽에 보낸다. */
    fun deleteBestEffort(actorId: UUID) = services.forEach { (name, url) ->
        try {
            delete(name, url, actorId)
        } catch (e: RuntimeException) {
            log.warn("{} 사용자 데이터 재삭제 실패: {}", name, e.javaClass.simpleName)
        }
    }

    private fun delete(name: String, url: String, actorId: UUID) {
        val status = try {
            rest.delete().uri("$url/internal/v1/actors/{actorId}", actorId)
                .headers { headers -> currentRequestId()?.let { headers.set(REQUEST_ID_HEADER, it) } }
                .retrieve().toBodilessEntity().statusCode
        } catch (e: RestClientException) {
            log.warn("{} 사용자 데이터 삭제 실패: {}", name, e.javaClass.simpleName)
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
        if (!status.is2xxSuccessful) {
            log.warn("{} 사용자 데이터 삭제 실패: {}", name, status.value())
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
    }
}
