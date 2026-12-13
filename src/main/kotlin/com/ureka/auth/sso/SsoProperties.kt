package com.ureka.auth.sso

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** 값을 바꾸는 방법은 docs/sso-integration-guide.md에 있다. */
@ConfigurationProperties("ureka.auth.sso")
data class SsoProperties(
    /** 브라우저가 보는 이 서비스의 주소. 제공자 콘솔에 등록한 콜백 주소의 앞부분이다. */
    val redirectBaseUrl: String,
    /** 로그인이 끝나거나 실패했을 때 브라우저를 돌려보낼 프론트 화면. */
    val frontendCallbackUrl: String,
    val stateTtl: Duration,
    val signupTicketTtl: Duration,
    val callTimeout: Duration,
    val providers: Map<String, Client> = emptyMap(),
) {
    data class Client(
        val clientId: String = "",
        val clientSecret: String = "",
        val authorizeUri: String = "",
        val tokenUri: String = "",
        val userInfoUri: String = "",
        val scope: String = "",
    ) {
        /** 클라이언트 ID나 시크릿이 비어 있으면 그 제공자는 꺼진 것으로 본다. */
        val enabled: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank()

        override fun toString() = "Client(clientId=$clientId, clientSecret=***)"
    }
}
