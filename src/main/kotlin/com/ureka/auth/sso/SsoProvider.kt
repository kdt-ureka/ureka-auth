package com.ureka.auth.sso

import com.fasterxml.jackson.databind.JsonNode

/** 제공자가 알려준 사용자. subject는 제공자 안에서 바뀌지 않는 사용자 ID다. */
data class SsoUser(val subject: String, val email: String?)

/**
 * 제공자마다 다른 점만 여기에 둔다. 주소와 클라이언트 정보는 설정(SsoProperties)에 있다.
 * 이름(GOOGLE, NAVER)은 auth.accounts.provider에 그대로 저장한다.
 */
enum class SsoProvider(
    /** 경로와 설정 키에 쓰는 이름. */
    val key: String,
    /** 인가 코드를 가로채도 토큰으로 바꾸지 못하게 하는 PKCE를 쓰는지. 네이버는 지원하지 않는다. */
    val pkce: Boolean,
    /** 네이버는 토큰 요청에도 state를 받는다. */
    val stateOnTokenRequest: Boolean,
) {
    GOOGLE("google", pkce = true, stateOnTokenRequest = false) {
        override fun user(body: JsonNode) = user(body.path("sub"), body.path("email"))
    },
    NAVER("naver", pkce = false, stateOnTokenRequest = true) {
        // 성공이면 resultcode가 "00"이고 사용자 정보는 response 안에 있다.
        override fun user(body: JsonNode) =
            if (body.path("resultcode").asText() == "00") user(body.path("response").path("id"), body.path("response").path("email")) else null
    };

    /** 사용자 정보 응답에서 사용자를 꺼낸다. ID가 없으면 null이다. */
    abstract fun user(body: JsonNode): SsoUser?

    protected fun user(subject: JsonNode, email: JsonNode): SsoUser? {
        val id = subject.asText("").trim()
        return if (id.isEmpty()) null else SsoUser(id, email.asText("").takeIf { it.isNotBlank() })
    }

    companion object {
        fun of(key: String): SsoProvider? = entries.firstOrNull { it.key == key }
    }
}
