package com.ureka.common

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import org.springframework.boot.json.JsonWriter
import org.springframework.boot.logging.structured.StructuredLogFormatter
import org.springframework.core.env.Environment
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

const val ACTOR_ID_KEY = "actorId"

/**
 * 로그 한 건을 JSON 한 줄로 만든다. 칸 이름과 뜻은 ureka-docs `guides/로그-기준.md`를 따른다.
 * 예외는 종류와 코드 위치만 남긴다. 예외 문구에는 DB 같은 바깥 도구가 입력값(이메일 등)을 넣기 때문이다.
 */
class JsonLogFormatter(environment: Environment) : StructuredLogFormatter<ILoggingEvent> {
    private val service = environment.getProperty("spring.application.name", "ureka")
    private val writer = JsonWriter.standard<Map<String, Any?>>().withNewLineAtEnd()

    override fun format(event: ILoggingEvent): String {
        val line = LinkedHashMap<String, Any?>()
        line["timestamp"] = TIMESTAMP.format(Instant.ofEpochMilli(event.timeStamp))
        line["level"] = event.level.toString()
        line["service"] = service
        // MDC는 정해 둔 칸만 꺼낸다. 라이브러리가 넣은 다른 값이 따라 나오지 않게 한다.
        MDC_KEYS.forEach { key -> event.mdcPropertyMap[key]?.let { line[key] = it } }
        line["message"] = event.formattedMessage.orEmpty().take(MAX_MESSAGE)
        line["logger"] = event.loggerName
        event.keyValuePairs?.forEach { pair -> if (pair.key !in line) line[pair.key] = pair.value }
        event.throwableProxy?.let { line["error"] = describe(it) }
        return writer.writeToString(line)
    }

    private fun describe(error: IThrowableProxy): String {
        val text = StringBuilder()
        var current: IThrowableProxy? = error
        while (current != null && text.length < MAX_ERROR) {
            if (text.isNotEmpty()) text.append("\nCaused by: ")
            text.append(current.className)
            // 원인 예외가 뒤에 오므로, 앞 예외의 스택이 자리를 다 쓰지 않게 예외마다 위쪽 몇 줄만 남긴다.
            current.stackTraceElementProxyArray?.take(MAX_FRAMES)?.forEach { text.append("\n\tat ").append(it.stackTraceElement) }
            current = current.cause
        }
        return text.take(MAX_ERROR).toString()
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        val MDC_KEYS = listOf(REQUEST_ID_KEY, ACTOR_ID_KEY)

        // 컨테이너는 16KB가 넘는 줄을 잘라서 넘긴다. 잘리면 JSON으로 읽히지 않으므로 긴 칸에 상한을 둔다.
        const val MAX_MESSAGE = 2_000
        const val MAX_ERROR = 8_000
        const val MAX_FRAMES = 12
    }
}
