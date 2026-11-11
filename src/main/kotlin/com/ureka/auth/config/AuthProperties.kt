package com.ureka.auth.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("ureka.auth")
data class AuthProperties(
    val jwtPrivateKey: String,
    val codeSecret: String,
    val accessTokenTtl: Duration,
    val guestTokenTtl: Duration,
    val refreshIdleTtl: Duration,
    val refreshAbsoluteTtl: Duration,
    val cookieSecure: Boolean,
    val mailFrom: String,
    val chatServiceUrl: String,
    val contentServiceUrl: String,
    val internalCallTimeout: Duration,
    /** 비어 있으면 탈퇴 정리 대상에서 ops를 뺀다. ops에 정리 요청을 받는 API가 생기면 채운다. */
    val opsServiceUrl: String = "",
    val withdrawal: Withdrawal = Withdrawal(),
) {
    /** 탈퇴 정리 작업자 설정. 계약에 숫자가 없어 여기서 정한다. */
    data class Withdrawal(
        /** false면 작업자가 스스로 돌지 않는다. 테스트가 직접 돌릴 때 쓴다. */
        val workerEnabled: Boolean = true,
        val pollInterval: Duration = Duration.ofSeconds(5),
        /** 작업자가 멈췄다고 보고 다른 실행이 이어받는 시간. 한 번의 호출보다 충분히 길어야 한다. */
        val lease: Duration = Duration.ofSeconds(60),
        val retryBase: Duration = Duration.ofSeconds(10),
        val retryMax: Duration = Duration.ofMinutes(10),
        val batchSize: Int = 20,
    )

    init {
        require(codeSecret.isNotBlank()) { "EMAIL_CODE_SECRET이 필요합니다." }
    }

    override fun toString() = "AuthProperties(jwtPrivateKey=***, codeSecret=***, mailFrom=$mailFrom)"
}
