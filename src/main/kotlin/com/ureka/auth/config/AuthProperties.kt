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
    val turnstile: Turnstile = Turnstile(),
    val mailLimit: MailLimit = MailLimit(),
) {
    /**
     * 인증 메일 발송 제한 (auth#32, auth#33). 횟수는 Redis에 세서 파드가 여러 개여도 같은 숫자를 본다.
     * IP 한도는 같은 와이파이를 쓰는 여러 사람이 막히지 않게 넉넉하게 잡는다. 프로그램은 봇 확인이, 여러 IP는 하루 전체 상한이 막는다.
     */
    data class MailLimit(
        /** 같은 IP가 1분에 요청할 수 있는 횟수. 넘으면 429. */
        val ipPerMinute: Int = 10,
        /** 같은 IP가 하루(한국 날짜)에 요청할 수 있는 횟수. 넘으면 429. */
        val ipPerDay: Int = 100,
        /** 서비스 전체가 하루(한국 날짜)에 보낼 수 있는 메일 수. 넘으면 503. */
        val dailyTotal: Int = 1000,
    )

    /** 비회원 신규 발급 때 Cloudflare Turnstile 봇 확인. 기본은 꺼짐이라 프론트 위젯보다 먼저 배포해도 지금 흐름이 그대로다. */
    data class Turnstile(
        val enabled: Boolean = false,
        /** 서버 검증용 비밀키. 환경 변수(TURNSTILE_SECRET_KEY)로만 받는다. */
        val secretKey: String = "",
        val verifyUrl: String = "https://challenges.cloudflare.com/turnstile/v0/siteverify",
        /** 이 hostname에서 푼 토큰만 받는다. 다른 사이트에서 받은 토큰을 가져와 쓰는 것을 막는다. */
        val allowedHostnames: List<String> = emptyList(),
        val timeout: Duration = Duration.ofSeconds(3),
    ) {
        override fun toString() = "Turnstile(enabled=$enabled, secretKey=***, allowedHostnames=$allowedHostnames, timeout=$timeout)"
    }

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
        // 켰는데 키가 없으면 모든 신규 발급이 막힌다. 배포 때 바로 알아채도록 시작부터 실패시킨다.
        require(!turnstile.enabled || turnstile.secretKey.isNotBlank()) { "TURNSTILE_ENABLED=true면 TURNSTILE_SECRET_KEY가 필요합니다." }
        require(!turnstile.enabled || turnstile.allowedHostnames.isNotEmpty()) { "TURNSTILE_ENABLED=true면 TURNSTILE_ALLOWED_HOSTNAMES가 필요합니다." }
        // 0 이하면 모든 인증 메일이 막힌다. 설정 실수를 시작할 때 알아채도록 실패시킨다.
        require(mailLimit.ipPerMinute > 0 && mailLimit.ipPerDay > 0 && mailLimit.dailyTotal > 0) { "MAIL_LIMIT_* 값은 1 이상이어야 합니다." }
    }

    override fun toString() = "AuthProperties(jwtPrivateKey=***, codeSecret=***, mailFrom=$mailFrom)"
}
