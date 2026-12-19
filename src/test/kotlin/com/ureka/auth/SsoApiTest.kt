package com.ureka.auth

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.http.Fault
import com.ureka.auth.support.ApiResult
import com.ureka.auth.support.IntegrationTest
import com.ureka.auth.support.MARKETING_TERM
import com.ureka.auth.support.PASSWORD
import com.ureka.auth.support.PRIVACY_TERM
import com.ureka.auth.support.SERVICE_TERM
import com.ureka.auth.support.Upstreams
import com.ureka.auth.support.agreements
import com.ureka.auth.support.refreshCookie
import com.ureka.auth.support.signupBody
import com.ureka.auth.sso.PendingLogin
import com.ureka.auth.sso.SsoProperties
import com.ureka.auth.sso.SsoProvider
import com.ureka.auth.sso.SsoStore
import com.ureka.common.Secrets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.io.FileSystemResource
import org.springframework.test.context.TestPropertySource
import org.springframework.web.util.UriComponentsBuilder
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.UUID

class SsoApiTest : IntegrationTest() {
    private class Started(val state: String, val cookie: String, val query: Map<String, String>, val location: String)

    private fun query(location: String): Map<String, String> =
        UriComponentsBuilder.fromUriString(location).build().queryParams.toSingleValueMap()
            .mapValues { java.net.URLDecoder.decode(it.value, Charsets.UTF_8) }

    private fun cookie(result: ApiResult, name: String): String? =
        result.cookies().firstOrNull { it.startsWith("$name=") }?.substringBefore(";")

    private fun start(provider: String = "google"): Started {
        val r = call("GET", "/sso/$provider/authorize")
        assertEquals(302, r.status)
        val location = r.header("Location")!!
        val query = query(location)
        return Started(query.getValue("state"), cookie(r, "ssoState")!!, query, location)
    }

    private fun stubGoogle(subject: String = "g-123", email: String? = "User@Example.com") {
        Upstreams.sso.stubFor(post(urlPathEqualTo("/google/token")).willReturn(okJson("""{"access_token":"google-at","token_type":"Bearer","id_token":"ignored"}""")))
        val emailField = email?.let { ""","email":"$it","email_verified":true""" }.orEmpty()
        Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(okJson("""{"sub":"$subject"$emailField}""")))
    }

    private fun stubNaver(subject: String = "n-123", email: String = "naver@example.com") {
        Upstreams.sso.stubFor(post(urlPathEqualTo("/naver/token")).willReturn(okJson("""{"access_token":"naver-at","token_type":"bearer"}""")))
        Upstreams.sso.stubFor(
            get(urlPathEqualTo("/naver/userinfo"))
                .willReturn(okJson("""{"resultcode":"00","message":"success","response":{"id":"$subject","email":"$email"}}""")),
        )
    }

    private fun callback(started: Started, provider: String = "google", params: String = "code=code-1", cookie: String? = started.cookie, state: String = started.state) =
        call("GET", "/sso/$provider/callback?$params&state=${URLEncoder.encode(state, Charsets.UTF_8)}", cookie = cookie)

    /** 제공자 로그인까지 마치고 돌아온 결과. */
    private fun arrive(provider: String = "google") = callback(start(provider), provider)

    private fun complete(ticketCookie: String?, nickname: String = "소셜회원", terms: String = agreements()) =
        call("POST", "/sso/signup", """{"nickname":"$nickname","agreements":$terms}""", cookie = ticketCookie)

    /** 가입을 끝낸 구글 회원. */
    private fun join(subject: String = "g-123", nickname: String = "소셜회원"): ApiResult {
        stubGoogle(subject)
        return complete(cookie(arrive(), "ssoSignup"), nickname).also { assertEquals(201, it.status) }
    }

    private fun assertFailure(r: ApiResult, error: String, provider: String = "google") {
        assertEquals(302, r.status)
        assertEquals(mapOf("result" to "ERROR", "provider" to provider, "error" to error), query(r.header("Location")!!))
        assertTrue(r.header("Location")!!.startsWith("http://front.test/sso/callback?"))
        assertNull(cookie(r, "refreshToken"))
        assertNull(cookie(r, "ssoSignup"))
    }

    private fun count(sql: String) = jdbc.queryForObject(sql, Int::class.java)

    private fun providerCalls() = Upstreams.sso.findAll(anyRequestedFor(urlPathMatching(".*"))).size

    @Test
    fun `구글 로그인을 시작하면 state와 PKCE를 실어 제공자 화면으로 보낸다`() {
        val r = call("GET", "/sso/google/authorize")

        assertEquals(302, r.status)
        val location = r.header("Location")!!
        assertTrue(location.startsWith("${Upstreams.sso.baseUrl()}/google/authorize?"), location)
        val query = query(location)
        assertEquals("code", query["response_type"])
        assertEquals("google-client", query["client_id"])
        assertEquals("http://auth.test/api/auth/v1/sso/google/callback", query["redirect_uri"])
        assertEquals("openid email", query["scope"])
        assertEquals("S256", query["code_challenge_method"])
        assertTrue(query.getValue("code_challenge").length >= 43)
        assertTrue(query.getValue("state").length >= 43)
        assertEquals("no-store", r.header("Cache-Control"))

        val stateCookie = r.cookies().single()
        assertTrue(stateCookie.startsWith("ssoState=${query["state"]};"), stateCookie)
        listOf("HttpOnly", "SameSite=Lax", "Path=/api/auth/v1/sso", "Max-Age=600").forEach { assertTrue(stateCookie.contains(it), stateCookie) }
    }

    @Test
    fun `state는 Redis에 해시로만 남는다`() {
        val started = start()
        val keys = redis.keys("auth:sso:state:*")
        assertEquals(1, keys.size)
        assertFalse(keys.single().contains(started.state))
    }

    @Test
    fun `네이버는 PKCE와 scope 없이 보낸다`() {
        val query = start("naver").query
        assertEquals("naver-client", query["client_id"])
        assertEquals("http://auth.test/api/auth/v1/sso/naver/callback", query["redirect_uri"])
        assertFalse(query.containsKey("code_challenge"))
        assertFalse(query.containsKey("scope"))
    }

    @Test
    fun `없는 제공자는 404다`() {
        for (path in listOf("/sso/kakao/authorize", "/sso/kakao/callback?code=a&state=b", "/sso/GOOGLE/authorize")) {
            val r = call("GET", path)
            assertEquals(404, r.status, path)
            assertEquals("COMMON_NOT_FOUND", r.errorCode())
        }
    }

    @Test
    fun `처음 온 사용자는 가입 대기 계정이 만들어지고 가입 화면으로 간다`() {
        stubGoogle()
        val started = start()

        val r = callback(started)

        assertEquals(302, r.status)
        assertEquals("http://front.test/sso/callback?result=SIGNUP_REQUIRED&provider=google", r.header("Location"))
        assertNull(cookie(r, "refreshToken"))
        val ticket = r.cookies().first { it.startsWith("ssoSignup=") }
        listOf("HttpOnly", "SameSite=Lax", "Path=/api/auth/v1/sso", "Max-Age=1800").forEach { assertTrue(ticket.contains(it), ticket) }
        assertTrue(r.cookies().any { it.startsWith("ssoState=;") && it.contains("Max-Age=0") }, r.cookies().toString())

        val account = jdbc.queryForMap("select * from auth.accounts")
        assertEquals("GOOGLE", account["provider"])
        assertEquals("g-123", account["provider_subject"])
        assertEquals("PENDING_SIGNUP", account["status"])
        assertEquals("user@example.com", account["email"])
        listOf("username", "password_hash", "nickname", "email_verified_at").forEach { assertNull(account[it], it) }
        assertEquals(0, count("select count(*) from auth.user_roles"))
    }

    @Test
    fun `토큰 교환에는 코드, 시크릿, 콜백 주소, challenge와 맞는 verifier를 보낸다`() {
        stubGoogle()
        val started = start()
        callback(started, params = "code=the-code")

        val form = Upstreams.sso.findAll(postRequestedFor(urlPathEqualTo("/google/token"))).single().bodyAsString
            .split("&").associate { it.substringBefore("=") to java.net.URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("the-code", form["code"])
        assertEquals("google-client", form["client_id"])
        assertEquals("google-secret", form["client_secret"])
        assertEquals("http://auth.test/api/auth/v1/sso/google/callback", form["redirect_uri"])
        assertFalse(form.containsKey("state"))
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray()))
        assertEquals(started.query["code_challenge"], challenge)
        Upstreams.sso.verify(getRequestedFor(urlPathEqualTo("/google/userinfo")).withHeader("Authorization", equalTo("Bearer google-at")))
    }

    @Test
    fun `닉네임과 약관 동의로 가입을 끝내면 일반 가입과 같은 201을 받는다`() {
        stubGoogle()
        val ticket = cookie(arrive(), "ssoSignup")

        val r = complete(ticket, terms = """[{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$PRIVACY_TERM","agreed":true},{"termId":"$MARKETING_TERM","agreed":false}]""")

        assertEquals(201, r.status)
        val data = r.body.path("data")
        assertEquals(setOf("user", "accessToken", "expiresAt", "nextPath"), data.fieldNames().asSequence().toSet())
        val user = data.path("user")
        assertEquals(setOf("userId", "username", "nickname", "email"), user.fieldNames().asSequence().toSet())
        assertTrue(user.path("username").isNull)
        assertEquals("소셜회원", user.path("nickname").asText())
        assertEquals("user@example.com", user.path("email").asText())
        assertEquals("/", data.path("nextPath").asText())
        assertTrue(r.cookies().any { it.startsWith("refreshToken=") && it.contains("HttpOnly") && !it.startsWith("refreshToken=;") })
        assertTrue(r.cookies().any { it.startsWith("ssoSignup=;") && it.contains("Max-Age=0") }, r.cookies().toString())

        assertEquals("ACTIVE", jdbc.queryForObject("select status from auth.accounts", String::class.java))
        assertNull(jdbc.queryForObject("select email_verified_at from auth.accounts", java.sql.Timestamp::class.java))
        assertEquals("USER", jdbc.queryForObject("select role from auth.user_roles", String::class.java))
        assertEquals(3, count("select count(*) from auth.user_consents"))
        assertEquals(1, count("select count(*) from auth.user_consents where term_version_id = '$MARKETING_TERM' and not agreed"))

        val me = call("GET", "/users/me", bearer = data.path("accessToken").asText())
        assertEquals(200, me.status)
        assertEquals(user.path("userId").asText(), me.body.path("data").path("user").path("userId").asText())
        assertEquals(200, call("POST", "/token/refresh", cookie = refreshCookie(r)).status)
    }

    @Test
    fun `가입을 끝낸 티켓은 다시 쓸 수 없다`() {
        stubGoogle()
        val ticket = cookie(arrive(), "ssoSignup")
        assertEquals(201, complete(ticket).status)

        val again = complete(ticket, nickname = "다른이름")
        assertEquals(401, again.status)
        assertEquals("AUTH_UNAUTHORIZED", again.errorCode())
        assertEquals(1, count("select count(*) from auth.user_roles"))
    }

    @Test
    fun `같은 티켓으로 동시에 가입을 끝내도 한 번만 된다`() {
        stubGoogle()
        val ticket = cookie(arrive(), "ssoSignup")
        val statuses = concurrently(listOf("하나", "둘둘").map { name -> { complete(ticket, nickname = name).status } })
        assertEquals(listOf(201, 401), statuses.sorted())
        assertEquals(1, count("select count(*) from auth.user_roles"))
        assertEquals(2, count("select count(*) from auth.user_consents"))
    }

    @Test
    fun `가입한 회원이 다시 로그인하면 리프레시 쿠키를 받고 재발급으로 액세스 토큰을 얻는다`() {
        val userId = join().body.path("data").path("user").path("userId").asText()

        val r = arrive()

        assertEquals(302, r.status)
        assertEquals("http://front.test/sso/callback?result=LOGIN&provider=google", r.header("Location"))
        assertNull(cookie(r, "ssoSignup"))
        val refresh = r.cookies().first { it.startsWith("refreshToken=") }
        listOf("HttpOnly", "SameSite=Lax", "Path=/api/auth/v1").forEach { assertTrue(refresh.contains(it), refresh) }
        assertFalse(r.header("Location")!!.contains("oken"), "토큰을 주소에 싣지 않는다")

        val refreshed = call("POST", "/token/refresh", cookie = refreshCookie(r))
        assertEquals(200, refreshed.status)
        val me = call("GET", "/users/me", bearer = refreshed.body.path("data").path("accessToken").asText())
        assertEquals(userId, me.body.path("data").path("user").path("userId").asText())
        assertEquals(1, count("select count(*) from auth.accounts"))
    }

    @Test
    fun `가입을 끝내지 않고 다시 오면 같은 계정으로 가입을 이어 간다`() {
        stubGoogle()
        val first = cookie(arrive(), "ssoSignup")
        val second = cookie(arrive(), "ssoSignup")

        assertNotEquals(first, second)
        assertEquals(1, count("select count(*) from auth.accounts"))
        assertEquals(201, complete(second).status)
        assertEquals(401, complete(first).status)
    }

    @Test
    fun `네이버로 가입하고 로그인한다`() {
        stubNaver()
        val started = start("naver")
        val arrived = callback(started, "naver")

        assertEquals("http://front.test/sso/callback?result=SIGNUP_REQUIRED&provider=naver", arrived.header("Location"))
        Upstreams.sso.verify(
            postRequestedFor(urlPathEqualTo("/naver/token"))
                .withRequestBody(containing("state=${started.state}"))
                .withRequestBody(containing("client_secret=naver-secret")),
        )
        assertEquals(0, Upstreams.sso.findAll(postRequestedFor(urlPathEqualTo("/naver/token")).withRequestBody(containing("code_verifier"))).size)
        Upstreams.sso.verify(getRequestedFor(urlPathEqualTo("/naver/userinfo")).withHeader("Authorization", equalTo("Bearer naver-at")))
        assertEquals(
            mapOf("provider" to "NAVER", "provider_subject" to "n-123", "email" to "naver@example.com"),
            jdbc.queryForMap("select provider, provider_subject, email from auth.accounts"),
        )

        assertEquals(201, complete(cookie(arrived, "ssoSignup")).status)
        assertEquals("http://front.test/sso/callback?result=LOGIN&provider=naver", arrive("naver").header("Location"))
    }

    @Test
    fun `제공자가 달라 ID가 같아도 다른 계정이다`() {
        stubGoogle(subject = "same-id")
        stubNaver(subject = "same-id")
        arrive("google")
        arrive("naver")
        assertEquals(2, count("select count(*) from auth.accounts where provider_subject = 'same-id'"))
    }

    @Test
    fun `이메일을 주지 않거나 형식이 틀리면 이메일 없이 가입한다`() {
        stubGoogle(subject = "g-none", email = null)
        assertEquals(201, complete(cookie(arrive(), "ssoSignup"), nickname = "이메일없음").also {
            assertTrue(it.body.path("data").path("user").path("email").isNull)
        }.status)
        stubGoogle(subject = "g-bad", email = "not-an-email")
        arrive()
        assertEquals(2, count("select count(*) from auth.accounts where email is null"))
    }

    @Test
    fun `같은 이메일의 일반 계정과 합치지 않고, 서로의 가입과 로그인을 막지 않는다`() {
        assertEquals(201, call("POST", "/users", signupBody(proofFor("user@example.com"), email = "user@example.com", nickname = "일반회원")).status)

        val social = join(nickname = "소셜회원")

        assertEquals(2, count("select count(*) from auth.accounts where email = 'user@example.com'"))
        val login = call("POST", "/login", """{"loginId":"user@example.com","password":"$PASSWORD"}""")
        assertEquals(200, login.status)
        assertEquals("일반회원", login.body.path("data").path("user").path("nickname").asText())
        assertNotEquals(login.body.path("data").path("user").path("userId").asText(), social.body.path("data").path("user").path("userId").asText())
    }

    @Test
    fun `소셜 계정이 쓰는 이메일로도 일반 가입을 할 수 있다`() {
        join()
        assertEquals(201, call("POST", "/users", signupBody(proofFor("user@example.com"), email = "user@example.com", nickname = "일반회원")).status)
    }

    @Test
    fun `소셜 계정의 이메일로는 비밀번호 로그인을 할 수 없다`() {
        join()
        val r = call("POST", "/login", """{"loginId":"user@example.com","password":"$PASSWORD"}""")
        assertEquals(401, r.status)
        assertEquals("AUTH_INVALID_CREDENTIALS", r.errorCode())
    }

    @Test
    fun `state 쿠키가 없거나 값이 다르면 제공자를 부르지 않고 실패로 돌려보낸다`() {
        stubGoogle()
        val started = start()
        val other = start()

        assertFailure(callback(started, cookie = null), "SSO_INVALID_STATE")
        assertFailure(callback(started, cookie = other.cookie), "SSO_INVALID_STATE")
        assertFailure(callback(started, state = "made-up", cookie = "ssoState=made-up"), "SSO_INVALID_STATE")
        assertFailure(call("GET", "/sso/google/callback?code=code-1", cookie = started.cookie), "SSO_INVALID_STATE")
        assertEquals(0, providerCalls())
        assertEquals(0, count("select count(*) from auth.accounts"))
    }

    @Test
    fun `state는 한 번만 쓸 수 있다`() {
        stubGoogle()
        val started = start()
        assertEquals("SIGNUP_REQUIRED", query(callback(started).header("Location")!!)["result"])
        assertFailure(callback(started), "SSO_INVALID_STATE")
    }

    @Test
    fun `다른 제공자에서 시작한 state는 받지 않는다`() {
        stubNaver()
        assertFailure(callback(start("google"), "naver"), "SSO_INVALID_STATE", provider = "naver")
        assertEquals(0, providerCalls())
    }

    @Test
    fun `state는 10분 뒤 만료된다`() {
        stubGoogle()
        val started = start()
        elapse(Duration.ofMinutes(10).plusSeconds(1))
        assertFailure(callback(started), "SSO_INVALID_STATE")
    }

    @Test
    fun `사용자가 제공자 화면에서 취소하면 취소로 알린다`() {
        val r = callback(start(), params = "error=access_denied")
        assertFailure(r, "SSO_ACCESS_DENIED")
        assertTrue(r.cookies().any { it.startsWith("ssoState=;") })
        assertEquals(0, providerCalls())
    }

    @Test
    fun `제공자가 다른 오류를 주거나 코드가 없으면 제공자 오류다`() {
        assertFailure(callback(start(), params = "error=server_error"), "SSO_PROVIDER_ERROR")
        assertFailure(callback(start(), params = "code="), "SSO_PROVIDER_ERROR")
    }

    @Test
    fun `토큰 교환이 실패하면 제공자 오류이고 계정을 만들지 않는다`() {
        val failures = listOf(
            aResponse().withStatus(400).withHeader("Content-Type", "application/json").withBody("""{"error":"invalid_grant"}"""),
            aResponse().withStatus(500),
            okJson("""{"error":"invalid_request","error_description":"네이버는 실패도 200이다"}"""),
            aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER),
        )
        for (failure in failures) {
            Upstreams.sso.stubFor(post(urlPathEqualTo("/google/token")).willReturn(failure))
            assertFailure(arrive(), "SSO_PROVIDER_ERROR")
        }
        assertEquals(0, count("select count(*) from auth.accounts"))
    }

    @Test
    fun `사용자 조회가 실패하거나 ID가 없으면 제공자 오류다`() {
        stubGoogle()
        for (failure in listOf(aResponse().withStatus(401), okJson("""{"email":"a@example.com"}"""), okJson("""{"sub":"  "}"""))) {
            Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(failure))
            assertFailure(arrive(), "SSO_PROVIDER_ERROR")
        }
        stubNaver()
        Upstreams.sso.stubFor(get(urlPathEqualTo("/naver/userinfo")).willReturn(okJson("""{"resultcode":"024","message":"Authentication failed"}""")))
        assertFailure(arrive("naver"), "SSO_PROVIDER_ERROR", provider = "naver")
        assertEquals(0, count("select count(*) from auth.accounts"))
    }

    @Test
    fun `탈퇴 처리 중인 계정은 로그인시키지 않는다`() {
        join()
        jdbc.update("update auth.accounts set status = 'WITHDRAWING'")
        assertFailure(arrive(), "SSO_ACCOUNT_UNAVAILABLE")
    }

    @Test
    fun `티켓이 없거나 모르는 값이거나 만료됐으면 가입을 끝낼 수 없다`() {
        stubGoogle()
        val ticket = cookie(arrive(), "ssoSignup")

        for (bad in listOf(null, "ssoSignup=", "ssoSignup=unknown")) {
            val r = complete(bad)
            assertEquals(401, r.status, bad)
            assertEquals("AUTH_UNAUTHORIZED", r.errorCode())
        }
        elapse(Duration.ofMinutes(30).plusSeconds(1))
        assertEquals(401, complete(ticket).status)
        assertEquals("PENDING_SIGNUP", jdbc.queryForObject("select status from auth.accounts", String::class.java))
    }

    @Test
    fun `가입 완료의 입력 오류는 400이고 고쳐서 다시 보낼 수 있다`() {
        stubGoogle()
        val ticket = cookie(arrive(), "ssoSignup")
        val onlyService = """[{"termId":"$SERVICE_TERM","agreed":true}]"""
        val bodies = mapOf(
            """{"agreements":${agreements()}}""" to "nickname",
            """{"nickname":"a","agreements":${agreements()}}""" to "nickname",
            """{"nickname":"공백 포함","agreements":${agreements()}}""" to "nickname",
            """{"nickname":"소셜회원"}""" to "agreements",
            """{"nickname":"소셜회원","agreements":$onlyService}""" to "agreements",
            """{"nickname":"소셜회원","agreements":[{"termId":"$SERVICE_TERM","agreed":true},{"termId":"$SERVICE_TERM","agreed":true}]}""" to "agreements",
        )
        for ((body, field) in bodies) {
            val r = call("POST", "/sso/signup", body, cookie = ticket)
            assertEquals(400, r.status, body)
            assertEquals("COMMON_INVALID_INPUT", r.errorCode())
            assertEquals(field, r.body.path("error").path("details").path(0).path("field").asText(), body)
        }
        assertEquals(400, call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()},"username":"hacker"}""", cookie = ticket).status)
        assertEquals("PENDING_SIGNUP", jdbc.queryForObject("select status from auth.accounts", String::class.java))

        assertEquals(201, complete(ticket).status)
    }

    @Test
    fun `이미 쓰는 닉네임이면 409이고 다른 닉네임으로 다시 보낼 수 있다`() {
        join(subject = "g-first", nickname = "Taken")
        stubGoogle(subject = "g-second")
        val ticket = cookie(arrive(), "ssoSignup")

        val r = complete(ticket, nickname = "taken")
        assertEquals(409, r.status)
        assertEquals("AUTH_DUPLICATED_VALUE", r.errorCode())
        assertEquals("nickname", r.body.path("error").path("details").path(0).path("field").asText())

        assertEquals(201, complete(ticket, nickname = "새이름").status)
    }

    @Test
    fun `모르는 약관 버전이면 409다`() {
        stubGoogle()
        val r = complete(cookie(arrive(), "ssoSignup"), terms = agreements(service = "00000000-0000-7000-8000-00000000ffff"))
        assertEquals(409, r.status)
        assertEquals("AUTH_TERM_VERSION_CHANGED", r.errorCode())
    }

    @Test
    fun `가입 대기 계정은 닉네임 중복 확인에 걸리지 않는다`() {
        stubGoogle()
        arrive()
        assertTrue(call("GET", "/account-availability?field=NICKNAME&value=소셜회원").body.path("data").path("available").asBoolean())
    }

    @Test
    fun `소셜 회원이 탈퇴해도 같은 이메일로 진행 중인 일반 가입의 이메일 인증은 남는다`() {
        val social = join()
        val proof = proofFor("user@example.com")

        assertEquals(202, call("DELETE", "/users/me", bearer = social.body.path("data").path("accessToken").asText()).status)
        worker.runOnce()

        assertEquals(0, count("select count(*) from auth.accounts"))
        assertEquals(201, call("POST", "/users", signupBody(proof, email = "user@example.com")).status)
    }

    @Test
    fun `소셜 계정만 있는 이메일로는 아이디 찾기와 비밀번호 재설정을 할 수 없다`() {
        join()
        val proof = proofFor("user@example.com")
        val body = """{"email":"user@example.com","emailVerificationToken":"$proof"}"""

        assertEquals(404, call("POST", "/username-lookups", body).status)
        assertEquals(404, call("POST", "/password-resets", body.dropLast(1) + ""","newPassword":"newpass9876"}""").status)
        assertEquals(0, count("select count(*) from auth.accounts where password_hash is not null"))
    }

    @Test
    fun `소셜 회원도 토큰에 쓸 actor를 받는다`() {
        join()
        assertEquals(1, count("select count(*) from auth.actors a join auth.accounts u on u.user_id = a.user_id where a.kind = 'MEMBER' and u.provider = 'GOOGLE'"))
    }

    @Test
    fun `관리자의 회원 목록에 소셜 회원이 제공자와 함께 나온다`() {
        join(subject = "g-joined", nickname = "소셜회원")
        stubNaver()
        arrive("naver")
        stubGoogle(subject = "g-none", email = null)
        arrive()
        val adminId = Secrets.uuidV7()
        jdbc.update(
            "insert into auth.accounts (user_id, username, password_hash, kind, name, status) values (?, 'rootadmin', ?, 'ADMIN', '첫 관리자', 'ACTIVE')",
            adminId, encoder.encode(PASSWORD),
        )
        jdbc.update("insert into auth.user_roles (user_id, role) values (?, 'ADMIN')", adminId)
        jdbc.update("insert into auth.actors (actor_id, kind, user_id) values (?, 'MEMBER', ?)", Secrets.uuidV7(), adminId)
        val token = call("POST", "/admin/login", """{"username":"rootadmin","password":"$PASSWORD"}""").body.path("data").path("accessToken").asText()

        val r = call("GET", "/admin/users", bearer = token)

        assertEquals(200, r.status)
        val items = r.body.path("data").path("items").associateBy { "${it.path("provider").asText()}/${it.path("status").asText()}/${it.path("emailMasked").asText()}" }
        assertEquals(setOf("GOOGLE/ACTIVE/us***@example.com", "NAVER/PENDING_SIGNUP/na***@example.com", "GOOGLE/PENDING_SIGNUP/null"), items.keys)
        assertEquals("소셜회원", items.getValue("GOOGLE/ACTIVE/us***@example.com").path("nickname").asText())
        items.values.forEach { assertTrue(it.path("username").isNull) }
        assertTrue(items.getValue("GOOGLE/PENDING_SIGNUP/null").path("nickname").isNull)
        assertTrue(items.getValue("GOOGLE/PENDING_SIGNUP/null").path("emailMasked").isNull)
    }

    @Test
    fun `탈퇴한 뒤 같은 소셜 계정으로 오면 처음부터 다시 가입한다`() {
        val social = join()
        // 프론트는 소셜 회원에게 입력칸을 보이지 않고 빈 값을 보낸다.
        assertEquals(202, call("DELETE", "/users/me", """{"email":"","password":""}""", bearer = social.body.path("data").path("accessToken").asText()).status)
        worker.runOnce()
        assertEquals("SIGNUP_REQUIRED", query(arrive().header("Location")!!)["result"])
    }
}

/** 성공과 실패 어느 쪽에서도 비밀값이 로그, 주소, 응답에 나오지 않는다. */
@ExtendWith(OutputCaptureExtension::class)
class SsoSecretLeakTest : IntegrationTest() {
    private fun value(r: ApiResult, name: String) = r.cookies().first { it.startsWith("$name=") }.substringBefore(";").substringAfter("=")

    @Test
    fun `비밀값은 로그와 주소와 본문에 남지 않는다`(output: CapturedOutput) {
        val from = output.all.length
        val secrets = mutableSetOf("google-secret", "leak-code", "leak-access-token", "leak-id-token", "leak-subject", "leak@example.com")
        val responses = mutableListOf<ApiResult>()
        fun arrive(): ApiResult {
            val started = call("GET", "/sso/google/authorize")
            val state = value(started, "ssoState")
            secrets += state
            return call("GET", "/sso/google/callback?code=leak-code&state=$state", cookie = "ssoState=$state").also { responses += it }
        }
        val token = okJson("""{"access_token":"leak-access-token","id_token":"leak-id-token"}""")
        val user = okJson("""{"sub":"leak-subject","email":"leak@example.com"}""")

        // 토큰 교환 실패, 사용자 조회 실패, DB에 넣을 수 없는 값, 성공을 차례로 겪는다.
        Upstreams.sso.stubFor(post(urlPathEqualTo("/google/token")).willReturn(aResponse().withStatus(400).withBody("""{"error":"leak-code google-secret"}""")))
        arrive()
        Upstreams.sso.stubFor(post(urlPathEqualTo("/google/token")).willReturn(token))
        Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(aResponse().withStatus(401).withBody("leak-access-token")))
        arrive()
        Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(okJson("""{"sub":"leak-subject\u0000","email":"leak@example.com"}""")))
        val broken = arrive()
        assertTrue(broken.header("Location")!!.contains("result=ERROR"), broken.header("Location"))
        Upstreams.sso.stubFor(get(urlPathEqualTo("/google/userinfo")).willReturn(user))
        val arrived = arrive()
        assertTrue(arrived.header("Location")!!.contains("result=SIGNUP_REQUIRED"))
        val ticket = value(arrived, "ssoSignup").also { secrets += it }
        val signup = call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()}}""", cookie = "ssoSignup=$ticket")
        assertEquals(201, signup.status)
        secrets += refreshCookie(signup).substringAfter("=")

        val logs = output.all.substring(from)
        assertTrue(logs.contains("google 토큰 교환 실패"), "실패 로그가 실제로 남아야 이 시험이 뜻이 있다")
        val locations = responses.joinToString("\n") { it.header("Location").orEmpty() }
        for (secret in secrets) {
            assertFalse(logs.contains(secret), "로그에 남았다: $secret")
            assertFalse(locations.contains(secret), "주소에 남았다: $secret")
        }
        // 본인의 이메일은 가입 응답에 나가는 것이 맞다. 나머지는 본문에 없어야 한다.
        (secrets - "leak@example.com").forEach { assertFalse(signup.body.toString().contains(it), "본문에 남았다: $it") }
    }
}

/** 클라이언트 ID가 없는 제공자는 꺼진다. 설정이 다른 별도 컨텍스트다. */
@TestPropertySource(properties = ["ureka.auth.sso.providers.naver.client-id="])
class SsoDisabledProviderTest : IntegrationTest() {
    @Test
    fun `꺼진 제공자로 시작하면 제공자 화면 대신 실패로 돌려보낸다`() {
        val r = call("GET", "/sso/naver/authorize")
        assertEquals(302, r.status)
        assertEquals("http://front.test/sso/callback?result=ERROR&provider=naver&error=SSO_PROVIDER_UNAVAILABLE", r.header("Location"))
        assertEquals(0, redis.keys("auth:sso:*").size)
    }

    @Test
    fun `켜진 제공자는 그대로 동작한다`() {
        assertTrue(call("GET", "/sso/google/authorize").header("Location")!!.contains("/google/authorize?"))
    }
}

/** 키는 있지만 스위치가 꺼진 상태. 배포 중과 긴급 차단 때가 이렇다. 그 전에 만들어진 소셜 계정은 DB에 남아 있다. */
@TestPropertySource(properties = ["ureka.auth.sso.providers.google.enabled=false"])
class SsoSwitchedOffTest : IntegrationTest() {
    @Autowired private lateinit var store: SsoStore

    private val unavailable = "http://front.test/sso/callback?result=ERROR&provider=google&error=SSO_PROVIDER_UNAVAILABLE"

    private fun insertGoogle(status: String, nickname: String?): UUID = Secrets.uuidV7().also {
        jdbc.update(
            "insert into auth.accounts (user_id, provider, provider_subject, email, nickname, status) values (?, 'GOOGLE', ?, 'user@example.com', ?, ?)",
            it, "g-$it", nickname, status,
        )
    }

    private fun data(r: ApiResult) = r.body.path("data")

    @Test
    fun `키가 있어도 스위치가 꺼져 있으면 시작하지 못한다`() {
        assertEquals(unavailable, call("GET", "/sso/google/authorize").header("Location"))
        assertEquals(0, redis.keys("auth:sso:*").size)
    }

    @Test
    fun `끄기 전에 시작한 로그인이 돌아와도 구글을 부르지 않고 계정을 만들지 않는다`() {
        store.saveState("state-1", PendingLogin(SsoProvider.GOOGLE, "verifier"))

        val r = call("GET", "/sso/google/callback?code=code-1&state=state-1", cookie = "ssoState=state-1")

        assertEquals(unavailable, r.header("Location"))
        assertEquals(0, Upstreams.sso.findAll(anyRequestedFor(urlPathMatching(".*"))).size)
        assertEquals(0, jdbc.queryForObject("select count(*) from auth.accounts", Int::class.java))
    }

    @Test
    fun `끄기 전에 받은 티켓으로도 가입을 끝내지 못한다`() {
        val userId = insertGoogle("PENDING_SIGNUP", null)
        store.saveTicket("ticket-1", userId)

        val r = call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()}}""", cookie = "ssoSignup=ticket-1")

        assertEquals(503, r.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", r.errorCode())
        assertEquals("PENDING_SIGNUP", jdbc.queryForObject("select status from auth.accounts where user_id = ?", String::class.java, userId))
    }

    /** 문제가 생겼을 때 소셜 계정을 모르는 이전 이미지로 되돌리지 않고, 이 버전에서 스위치만 끈다. 그때 일반 회원의 기능이 모두 되는지 본다. */
    @Test
    fun `같은 이메일의 소셜 계정이 남아 있어도 일반 회원의 가입, 로그인, 아이디 찾기, 비밀번호 재설정이 된다`() {
        insertGoogle("ACTIVE", "소셜회원")
        insertGoogle("PENDING_SIGNUP", null)

        assertEquals(201, call("POST", "/users", signupBody(proofFor("user@example.com"), email = "user@example.com", nickname = "일반회원")).status)
        val username = jdbc.queryForObject("select username from auth.accounts where provider = 'LOCAL'", String::class.java)!!
        for (loginId in listOf("user@example.com", username)) {
            val login = call("POST", "/login", """{"loginId":"$loginId","password":"$PASSWORD"}""")
            assertEquals(200, login.status, loginId)
            assertEquals("일반회원", data(login).path("user").path("nickname").asText())
        }
        // 같은 이메일로 코드를 다시 받으려면 재발송 제한 시간이 지나야 한다.
        clock.advance(Duration.ofMinutes(2))
        assertEquals(200, call("POST", "/username-lookups", """{"email":"user@example.com","emailVerificationToken":"${proofFor("user@example.com")}"}""").status)
        clock.advance(Duration.ofMinutes(2))
        val reset = call("POST", "/password-resets", """{"email":"user@example.com","emailVerificationToken":"${proofFor("user@example.com")}","newPassword":"newpass9876"}""")
        assertTrue(reset.status in 200..299, "${reset.status} ${reset.body}")
        assertEquals(200, call("POST", "/login", """{"loginId":"user@example.com","password":"newpass9876"}""").status)
    }
}

/** 스위치의 기본값. 배포 설정에서 빠뜨렸을 때 켜지면 안 된다. */
class SsoDefaultOffTest {
    @Test
    fun `스위치를 적지 않으면 키가 있어도 꺼져 있다`() {
        assertFalse(SsoProperties.Client(clientId = "id", clientSecret = "secret").usable)
        assertTrue(SsoProperties.Client(enabled = true, clientId = "id", clientSecret = "secret").usable)
        assertFalse(SsoProperties.Client(enabled = true, clientId = "id").usable)

        val yml = YamlPropertySourceLoader().load("main", FileSystemResource("src/main/resources/application.yml"))
        val value = { key: String -> yml.firstNotNullOf { it.getProperty("ureka.auth.sso.providers.$key.enabled") }.toString() }
        assertEquals("\${SSO_GOOGLE_ENABLED:false}", value("google"))
        assertEquals("\${SSO_NAVER_ENABLED:false}", value("naver"))
    }
}

/** 닫힌 포트를 쓰는 별도 컨텍스트라 다른 테스트의 Redis에 영향을 주지 않는다. */
@TestPropertySource(properties = ["spring.data.redis.port=1"])
class SsoRedisDownTest : IntegrationTest() {
    override fun resetRedis() = Unit

    @Test
    fun `Redis가 죽으면 시작과 콜백 모두 일시 장애로 돌려보낸다`() {
        val expected = "http://front.test/sso/callback?result=ERROR&provider=google&error=SSO_TEMPORARILY_UNAVAILABLE"
        assertEquals(expected, call("GET", "/sso/google/authorize").header("Location"))
        assertEquals(expected, call("GET", "/sso/google/callback?code=a&state=s", cookie = "ssoState=s").header("Location"))
    }

    @Test
    fun `Redis가 죽으면 가입 완료는 503이다`() {
        val r = call("POST", "/sso/signup", """{"nickname":"소셜회원","agreements":${agreements()}}""", cookie = "ssoSignup=abc")
        assertEquals(503, r.status)
        assertEquals("COMMON_SERVICE_UNAVAILABLE", r.errorCode())
    }
}
