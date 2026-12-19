package com.ureka.auth.support

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2
import com.github.tomakehurst.wiremock.http.ResponseDefinition
import com.github.tomakehurst.wiremock.stubbing.ServeEvent
import com.ureka.auth.email.EmailSender
import com.ureka.auth.withdrawal.WithdrawalWorker
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MutableClock(private var now: Instant = Instant.parse("2026-11-04T00:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
    fun advance(duration: Duration) { now = now.plus(duration) }
    fun reset() { now = Instant.parse("2026-11-04T00:00:00Z") }
}

class FakeEmailSender : EmailSender {
    val sent = mutableListOf<Pair<String, String>>()
    var failNext = false
    override fun sendVerificationCode(email: String, code: String) {
        if (failNext) { failNext = false; error("smtp down") }
        sent += email to code
    }
    fun lastCode(): String = sent.last().second
}

/** 가입 전 값싼 검사가 BCrypt보다 먼저 도는지 확인하려고 호출 수를 센다. */
class CountingPasswordEncoder : PasswordEncoder {
    private val delegate = BCryptPasswordEncoder()
    val encodes = AtomicInteger()
    val matches = AtomicInteger()
    override fun encode(rawPassword: CharSequence?): String? {
        encodes.incrementAndGet()
        return delegate.encode(rawPassword)
    }
    override fun matches(rawPassword: CharSequence?, encodedPassword: String?): Boolean {
        matches.incrementAndGet()
        return delegate.matches(rawPassword, encodedPassword)
    }
}

@TestConfiguration
class TestBeans {
    @Bean @Primary fun testClock(): MutableClock = MutableClock()
    @Bean @Primary fun fakeEmailSender(): FakeEmailSender = FakeEmailSender()
    @Bean @Primary fun countingPasswordEncoder(): CountingPasswordEncoder = CountingPasswordEncoder()
}

/** 탈퇴 정리 요청을 받는 채팅, 콘텐츠, ops 서비스 자리. 모든 테스트가 같은 컨텍스트를 쓰도록 포트를 고정해 둔다. */
object Upstreams {
    /** 응답을 보내기 전에 불린다. 호출 시점의 로컬 상태를 경쟁 없이 관찰할 때 쓴다. */
    @Volatile var onRequest: (() -> Unit)? = null

    private val probe = object : ResponseDefinitionTransformerV2 {
        override fun getName() = "request-probe"

        override fun transform(event: ServeEvent): ResponseDefinition {
            onRequest?.invoke()
            return event.responseDefinition
        }
    }

    val chat: WireMockServer = WireMockServer(options().dynamicPort().extensions(probe)).apply { start() }
    val content: WireMockServer = WireMockServer(options().dynamicPort().extensions(probe)).apply { start() }
    val ops: WireMockServer = WireMockServer(options().dynamicPort().extensions(probe)).apply { start() }
    const val CLEANUP_PATH = "/internal/v1/subject-cleanups/.*"

    /** 소셜 로그인 제공자(구글, 네이버) 자리. 경로 앞부분으로 제공자를 나눈다. */
    val sso: WireMockServer = WireMockServer(options().dynamicPort()).apply { start() }

    fun reset() {
        onRequest = null
        listOf(chat, content, ops).forEach {
            it.resetAll()
            it.stubFor(put(urlPathMatching(CLEANUP_PATH)).willReturn(aResponse().withStatus(204)))
        }
        sso.resetAll()
    }
}

class ApiResult(val status: Int, val body: JsonNode, val headers: Map<String, List<String>>) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
    fun cookies(): List<String> = headers.entries.firstOrNull { it.key.equals("set-cookie", true) }?.value ?: emptyList()
    fun errorCode(): String = body.path("error").path("code").asText()
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestBeans::class)
abstract class IntegrationTest {
    @LocalServerPort private var port: Int = 0
    @Autowired protected lateinit var jdbc: JdbcTemplate
    @Autowired protected lateinit var redis: StringRedisTemplate
    @Autowired protected lateinit var clock: MutableClock
    @Autowired protected lateinit var mail: FakeEmailSender
    @Autowired protected lateinit var encoder: CountingPasswordEncoder
    @Autowired protected lateinit var worker: WithdrawalWorker

    protected val json: JsonMapper = JsonMapper.builder().build()

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun upstreamUrls(registry: DynamicPropertyRegistry) {
            registry.add("ureka.auth.chat-service-url") { Upstreams.chat.baseUrl() }
            registry.add("ureka.auth.content-service-url") { Upstreams.content.baseUrl() }
            for (provider in listOf("google", "naver")) {
                val prefix = "ureka.auth.sso.providers.$provider"
                registry.add("$prefix.authorize-uri") { "${Upstreams.sso.baseUrl()}/$provider/authorize" }
                registry.add("$prefix.token-uri") { "${Upstreams.sso.baseUrl()}/$provider/token" }
                registry.add("$prefix.user-info-uri") { "${Upstreams.sso.baseUrl()}/$provider/userinfo" }
            }
        }
    }
    private val client: HttpClient = HttpClient.newHttpClient()

    @BeforeEach
    fun resetState() {
        jdbc.execute("TRUNCATE auth.accounts, auth.actors, auth.email_verifications, auth.user_consents, auth.user_roles, auth.term_versions, auth.withdrawal_requests, auth.withdrawal_targets CASCADE")
        jdbc.update(
            "INSERT INTO auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at) VALUES " +
                "('$SERVICE_TERM', 'service', '1', '서비스 이용약관', '본문', true, '2026-01-01T00:00:00Z'), " +
                "('$PRIVACY_TERM', 'privacy', '1', '개인정보 처리방침', '본문', true, '2026-01-01T00:00:00Z'), " +
                "('$MARKETING_TERM', 'marketing', '1', '마케팅 수신', '본문', false, '2026-01-01T00:00:00Z')",
        )
        resetRedis()
        clock.reset()
        mail.sent.clear()
        mail.failNext = false
        encoder.matches.set(0)
        Upstreams.reset()
    }

    protected open fun resetRedis() {
        redis.execute { c -> c.serverCommands().flushDb(); null }
    }

    protected fun page(path: String): Pair<Int, String> {
        val response = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    protected fun call(
        method: String,
        path: String,
        body: String? = null,
        bearer: String? = null,
        cookie: String? = null,
        authorization: String? = null,
        requestId: String? = null,
        forwardedFor: String? = null,
    ): ApiResult {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/auth/v1$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) builder.header("Content-Type", "application/json")
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        authorization?.let { builder.header("Authorization", it) }
        cookie?.let { builder.header("Cookie", it) }
        requestId?.let { builder.header("X-Request-Id", it) }
        // 프록시(ALB, nginx)가 붙여 주는 헤더. 테스트 요청은 127.0.0.1에서 나가므로 이 값이 요청한 IP가 된다.
        forwardedFor?.let { builder.header("X-Forwarded-For", it) }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val parsed = if (response.body().isBlank()) json.readTree("{}") else json.readTree(response.body())
        return ApiResult(response.statusCode(), parsed, response.headers().map())
    }

    protected fun callRaw(path: String, method: String = "GET", bearer: String? = null): Int = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).method(method, HttpRequest.BodyPublishers.noBody())
            .apply { bearer?.let { header("Authorization", "Bearer $it") } }.build(),
        HttpResponse.BodyHandlers.discarding(),
    ).statusCode()

    /** 모든 작업이 준비된 뒤 동시에 출발시켜 실제 경쟁을 만든다. */
    protected fun <T> concurrently(tasks: List<() -> T>): List<T> {
        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(tasks.size)
        try {
            val results = tasks.map { task ->
                pool.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        task()
                    },
                )
            }
            ready.await()
            start.countDown()
            return results.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** 가짜 시계만 넘기면 Redis 키가 그대로 살아 있으므로 TTL도 같은 시간만큼 줄인다. */
    protected fun elapse(duration: Duration) {
        clock.advance(duration)
        redis.keys("auth:*").forEach { key ->
            val left = redis.getExpire(key, TimeUnit.MILLISECONDS) ?: -1
            if (left >= 0) {
                if (left <= duration.toMillis()) redis.delete(key) else redis.expire(key, Duration.ofMillis(left - duration.toMillis()))
            }
        }
    }

    protected fun requestCode(email: String): String =
        call("POST", "/email-verifications", """{"email":"$email"}""").body.path("data").path("verificationId").asText()

    protected open fun proofFor(email: String): String {
        val id = requestCode(email)
        return call("POST", "/email-verifications/$id/confirmation", """{"code":"${mail.lastCode()}"}""")
            .body.path("data").path("emailVerificationToken").asText()
    }
}

const val PASSWORD = "abcde12345"
const val SERVICE_TERM = "00000000-0000-7000-8000-000000000001"
const val PRIVACY_TERM = "00000000-0000-7000-8000-000000000002"
const val MARKETING_TERM = "00000000-0000-7000-8000-000000000003"

fun agreements(service: String = SERVICE_TERM, privacy: String = PRIVACY_TERM): String =
    """[{"termId":"$service","agreed":true},{"termId":"$privacy","agreed":true}]"""

fun signupBody(
    proof: String,
    email: String = "a@example.com",
    nickname: String = "규진",
    password: String = PASSWORD,
    terms: String = agreements(),
    username: String = email.substringBefore("@").filter { it.isLetterOrDigit() } + "user",
): String =
    """{"username":"$username","email":"$email","password":"$password","nickname":"$nickname","emailVerificationToken":"$proof","agreements":$terms}"""

/** 탈퇴 본인 확인 값. 로그인한 계정의 이메일과 비밀번호가 모두 맞아야 접수된다. */
fun withdrawalBody(email: String = "a@example.com", password: String = PASSWORD): String = """{"email":"$email","password":"$password"}"""

fun refreshCookie(result: ApiResult): String =
    result.cookies().first { it.startsWith("refreshToken=") }.substringBefore(";")
