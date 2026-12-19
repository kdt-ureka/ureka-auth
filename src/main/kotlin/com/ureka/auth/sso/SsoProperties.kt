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
        /** 켜기/끄기 스위치. 키를 넣어도 이 값이 true가 아니면 꺼져 있다. 배포가 끝나기 전에 소셜 계정이 생기는 것을 막는다. */
        val enabled: Boolean = false,
        val clientId: String = "",
        val clientSecret: String = "",
        val authorizeUri: String = "",
        val tokenUri: String = "",
        val userInfoUri: String = "",
        val scope: String = "",
    ) {
        /** 스위치가 켜져 있고 클라이언트 ID와 시크릿이 모두 있을 때만 쓸 수 있다. */
        val usable: Boolean get() = enabled && clientId.isNotBlank() && clientSecret.isNotBlank()

        override fun toString() = "Client(enabled=$enabled, clientId=$clientId, clientSecret=***)"
    }
}
