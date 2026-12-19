package com.ureka.auth.sso

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import java.net.http.HttpClient

/** 제공자 서버를 호출한다. 실패는 모두 PROVIDER_ERROR로 묶고, 코드·토큰·응답 본문은 로그에 남기지 않는다. */
@Component
class SsoClient(properties: SsoProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rest: RestClient

    init {
        val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(properties.callTimeout).build()
        rest = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(http).apply { setReadTimeout(properties.callTimeout) })
            .build()
    }

    /** 인가 코드를 제공자의 액세스 토큰으로 바꾼다. */
    fun accessToken(provider: SsoProvider, client: SsoProperties.Client, code: String, redirectUri: String, state: String, codeVerifier: String?): String {
        val form = LinkedMultiValueMap<String, String>().apply {
            add("grant_type", "authorization_code")
            add("code", code)
            add("redirect_uri", redirectUri)
            add("client_id", client.clientId)
            add("client_secret", client.clientSecret)
            if (provider.stateOnTokenRequest) add("state", state)
            codeVerifier?.let { add("code_verifier", it) }
        }
        val body = call(provider, "토큰 교환") {
            rest.post().uri(client.tokenUri).contentType(MediaType.APPLICATION_FORM_URLENCODED).accept(MediaType.APPLICATION_JSON)
                .body(form).retrieve().body(JsonNode::class.java)
        }
        // 네이버는 실패도 200으로 주고 본문에 error를 담는다.
        return body?.path("access_token")?.asText("")?.takeIf { it.isNotBlank() } ?: throw failed(provider, "토큰 교환", "토큰 없음")
    }

    fun user(provider: SsoProvider, client: SsoProperties.Client, accessToken: String): SsoUser {
        val body = call(provider, "사용자 조회") {
            rest.get().uri(client.userInfoUri).headers { it.setBearerAuth(accessToken) }.accept(MediaType.APPLICATION_JSON)
                .retrieve().body(JsonNode::class.java)
        }
        return body?.let(provider::user) ?: throw failed(provider, "사용자 조회", "사용자 ID 없음")
    }

    private fun <T> call(provider: SsoProvider, step: String, request: () -> T): T = try {
        request()
    } catch (e: RestClientException) {
        throw failed(provider, step, e.javaClass.simpleName)
    }

    private fun failed(provider: SsoProvider, step: String, reason: String): SsoException {
        log.warn("{} {} 실패: {}", provider.key, step, reason)
        return SsoException(SsoError.SSO_PROVIDER_ERROR)
    }
}
