package com.ureka.auth.token

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.ureka.auth.config.AuthProperties
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import java.net.http.HttpClient

/** Cloudflare siteverify 응답. https://developers.cloudflare.com/turnstile/get-started/server-side-validation/ */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SiteverifyReply(
    val success: Boolean = false,
    val hostname: String? = null,
    @JsonProperty("error-codes") val errorCodes: List<String> = emptyList(),
)

/** 봇 확인 결과. 거절(사용자 쪽 문제)과 확인 불가(Cloudflare나 우리 설정 문제)를 나눠 응답 코드를 다르게 준다. */
enum class BotCheck { PASSED, REJECTED, UNAVAILABLE }

/**
 * 비회원 신규 발급 전에 Turnstile 토큰을 Cloudflare에 확인한다 (auth#44).
 * 꺼져 있으면 아무것도 하지 않는다. 토큰과 비밀키는 로그에 남기지 않는다.
 */
@Component
class TurnstileVerifier(properties: AuthProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val config = properties.turnstile
    private val rest: RestClient

    init {
        val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(config.timeout).build()
        rest = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(http).apply { setReadTimeout(config.timeout) })
            .build()
    }

    /** 통과하지 못하면 예외를 던진다. 거절은 400 AUTH_BOT_CHECK_FAILED, 확인 불가는 503 COMMON_SERVICE_UNAVAILABLE. */
    fun requirePassed(token: String?) {
        if (!config.enabled) return
        val result = if (token.isNullOrBlank() || token.length > MAX_TOKEN_LENGTH) BotCheck.REJECTED else decide(siteverify(token))
        when (result) {
            BotCheck.PASSED -> return
            BotCheck.REJECTED -> throw ApiException(ErrorCode.AUTH_BOT_CHECK_FAILED)
            BotCheck.UNAVAILABLE -> throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
    }

    /** Cloudflare에 묻는다. 시간 초과, 연결 실패, 5xx, 읽을 수 없는 응답이면 null이다. */
    private fun siteverify(token: String): SiteverifyReply? = try {
        val form = LinkedMultiValueMap<String, String>().apply {
            add("secret", config.secretKey)
            add("response", token)
        }
        rest.post().uri(config.verifyUrl)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .retrieve()
            .body(SiteverifyReply::class.java)
    } catch (e: RestClientException) {
        // 예외 문구에 요청 본문이 섞일 수 있어 종류만 남긴다.
        log.warn("Turnstile 확인 호출 실패: {}", e.javaClass.simpleName)
        null
    }

    /**
     * Cloudflare 응답을 보고 통과·거절·확인 불가를 정한다.
     *
     * reply == null 이면 Cloudflare에 닿지 못했거나 응답을 읽지 못한 경우다.
     * 참고할 error-codes (공식 문서):
     *  - invalid-input-response, timeout-or-duplicate: 토큰이 틀렸거나 만료·재사용 → 사용자 쪽
     *  - missing-input-secret, invalid-input-secret: 우리 비밀키 설정 문제 → 사용자 잘못 아님
     *  - internal-error: Cloudflare 내부 오류
     * 허용 hostname 목록: config.allowedHostnames
     */
    internal fun decide(reply: SiteverifyReply?): BotCheck {
        // 11/23 규 결정. Cloudflare에 닿지 못하면 막되(fail-closed), 사용자 잘못이 아니니 503으로 다시 오게 한다.
        if (reply == null) return BotCheck.UNAVAILABLE
        // 답은 왔는데 이상하다 (빈 응답 {}, 통과인데 hostname 없음). 사용자가 다시 풀어도 안 고쳐지니 503.
        if (reply.success && reply.hostname.isNullOrBlank()) return BotCheck.UNAVAILABLE
        if (!reply.success && reply.errorCodes.isEmpty()) return BotCheck.UNAVAILABLE
        // success만 믿지 않는다. 다른 도메인(localhost 포함)에서 푼 토큰은 우리가 거른다.
        if (reply.success && reply.hostname in config.allowedHostnames) return BotCheck.PASSED
        // 우리 비밀키 설정이나 Cloudflare 내부 문제는 사용자가 다시 풀어도 안 고쳐진다. 503으로 알림이 울리게 한다.
        if (reply.errorCodes.any { it in OUR_FAULT }) return BotCheck.UNAVAILABLE
        return BotCheck.REJECTED
    }

    private companion object {
        val OUR_FAULT = setOf("missing-input-secret", "invalid-input-secret", "internal-error")

        /** 공식 문서의 토큰 최대 길이. 넘으면 Cloudflare에 묻지 않고 거절한다. */
        const val MAX_TOKEN_LENGTH = 2048
    }
}
