package com.ureka.common

import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ResponseBody

/**
 * API 명세서가 정한 구현 문서 화면은 Scalar(`/scalar`)다.
 * springdoc 2에는 Scalar가 없으므로 `/v3/api-docs`를 읽는 정적 페이지를 직접 제공한다.
 *
 * 빈은 항상 만든다. 조건부로 빈을 없애면 경로 자체가 사라져 404가 아니라 401로 보일 수 있다.
 * 문서를 끄면(`API_DOCS_ENABLED=false`) 요청 시점에 COMMON_NOT_FOUND로 답한다.
 */
@Controller
class ScalarDocsController(private val title: String, private val enabled: Boolean) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostConstruct
    fun announce() = log.info("Scalar 문서 화면을 /scalar 에 등록했습니다 (enabled={})", enabled)

    @GetMapping("/scalar", produces = [MediaType.TEXT_HTML_VALUE])
    @ResponseBody
    fun page(): String {
        if (!enabled) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        return """
            <!doctype html>
            <html lang="ko">
              <head>
                <meta charset="utf-8" />
                <meta name="viewport" content="width=device-width, initial-scale=1" />
                <title>$title API</title>
              </head>
              <body>
                <script id="api-reference" data-url="/v3/api-docs"></script>
                <!-- 화면 스크립트는 CDN에서 받는다. 망이 막힌 환경에서는 /swagger-ui/index.html 을 쓴다. -->
                <script src="https://cdn.jsdelivr.net/npm/@scalar/api-reference@1.76.0/dist/browser/standalone.js"></script>
              </body>
            </html>
        """.trimIndent()
    }
}
