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
) {
    init {
        require(codeSecret.isNotBlank()) { "EMAIL_CODE_SECRET이 필요합니다." }
    }

    override fun toString() = "AuthProperties(jwtPrivateKey=***, codeSecret=***, mailFrom=$mailFrom)"
}
