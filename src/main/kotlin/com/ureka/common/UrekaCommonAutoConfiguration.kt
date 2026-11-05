package com.ureka.common

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Clock

@ConfigurationProperties("ureka.security")
data class SecurityProperties(
    val jwtPublicKey: String,
    val skipPaths: Set<String> = emptySet(),
    val internalToken: String? = null,
) {
    init {
        require(jwtPublicKey.isNotBlank()) { "JWT_PUBLIC_KEY가 필요합니다." }
    }

    override fun toString() = "SecurityProperties(skipPaths=$skipPaths, internalToken=***)"
}

@AutoConfiguration
@EnableConfigurationProperties(SecurityProperties::class)
@Import(GlobalExceptionHandler::class, RequestIdFilter::class)
class UrekaCommonAutoConfiguration {
    @Bean @ConditionalOnMissingBean fun clock(): Clock = Clock.systemUTC()

    /** Swagger 화면에서 토큰을 넣어 호출할 수 있게 Bearer 인증을 문서에 넣는다. */
    @Bean
    fun openApi(@Value("\${spring.application.name:ureka}") name: String): OpenAPI = OpenAPI()
        .info(Info().title(name).version("v1"))
        .components(
            Components().addSecuritySchemes(
                "bearer",
                SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"),
            ),
        )
        .addSecurityItem(SecurityRequirement().addList("bearer"))

    @Bean fun tokenVerifier(properties: SecurityProperties, clock: Clock) = TokenVerifier(properties.jwtPublicKey, clock)

    @Bean fun tokenRevocationChecker(redis: StringRedisTemplate) = TokenRevocationChecker(redis)

    @Bean fun errorWriter(mapper: ObjectMapper) = ErrorWriter(mapper)

    @Bean
    fun accessTokenFilter(verifier: TokenVerifier, revocation: TokenRevocationChecker, errors: ErrorWriter, properties: SecurityProperties) =
        AccessTokenFilter(verifier, revocation, errors, properties.skipPaths)

    /** 서블릿 필터로 중복 등록되지 않게 막고 보안 체인에서만 실행한다. */
    @Bean
    fun accessTokenFilterRegistration(filter: AccessTokenFilter) = FilterRegistrationBean(filter).apply { isEnabled = false }

    @Bean fun internalTokenFilter(properties: SecurityProperties, errors: ErrorWriter) = InternalTokenFilter(properties.internalToken, errors)

    /** 서비스가 urekaInternalApi로 켤 때만 보안 체인에서 실행한다. */
    @Bean
    fun internalTokenFilterRegistration(filter: InternalTokenFilter) = FilterRegistrationBean(filter).apply { isEnabled = false }

    @Bean fun strictJackson() = Jackson2ObjectMapperBuilderCustomizer { StrictJackson.apply(it) }

    @Bean fun kstInstants() = Jackson2ObjectMapperBuilderCustomizer { KstInstants.apply(it) }

    @Bean fun userDetailsService() = UserDetailsService { throw UsernameNotFoundException("not used") }

    // API 명세서 기준 문서 화면. 문서를 끄면 빈을 만들지 않으므로 /scalar도 404가 된다.
    @Bean
    @ConditionalOnProperty(prefix = "springdoc.api-docs", name = ["enabled"], havingValue = "true")
    fun scalarDocsController(@Value("\${spring.application.name:ureka}") name: String) = ScalarDocsController(name)
}
