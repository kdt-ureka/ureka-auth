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
    /** 제공자 로그인만 하고 가입을 끝내지 않은 계정을 두는 기간. 지나면 이메일을 포함해 행을 지운다. */
    val pendingRetention: Duration = Duration.ofDays(7),
    val limit: Limit = Limit(),
    val providers: Map<String, Client> = emptyMap(),
) {
    /** 같은 IP의 요청 제한. 로그인 시작과 가입 완료를 따로 센다. 같은 와이파이를 쓰는 여러 사람이 막히지 않게 넉넉하게 잡는다. */
    data class Limit(val ipPerMinute: Int = 30, val ipPerDay: Int = 500)

    init {
        require(limit.ipPerMinute > 0 && limit.ipPerDay > 0) { "SSO_LIMIT_* 값은 1 이상이어야 합니다." }
        // 가입 티켓이 살아 있는 동안 계정을 지우면 안 된다. 0이나 음수면 방금 만든 계정까지 지운다.
        require(pendingRetention > signupTicketTtl) { "pending-retention은 signup-ticket-ttl보다 길어야 합니다." }
    }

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
