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
 *
 * 호출부가 실수해도 덜 새게 세 가지를 막는다.
 * - 추가 칸은 [EXTRA_KEYS]에 적은 이름만 싣는다. 새 칸이 필요하면 여기에 더하고 리뷰를 받는다.
 * - 문장과 글자 값에서 이메일, 토큰, `password=…` 같은 모양을 찾아 가린다.
 *   모양으로 찾는 것이라 이름 없이 적힌 비밀번호나 인증 코드는 못 찾는다. 그런 값은 처음부터 로그에 넘기지 않는다.
 * - 칸마다 UTF-8 바이트 상한을 둔다. 컨테이너는 16KiB가 넘는 줄을 잘라서 넘기고, 잘린 줄은 JSON으로 읽히지 않는다.
 */
class JsonLogFormatter(environment: Environment) : StructuredLogFormatter<ILoggingEvent> {
    private val writer = JsonWriter.standard<Map<String, Any?>>().withNewLineAtEnd()
    private val text = JsonWriter.standard<String>()
    private val service = fit(environment.getProperty("spring.application.name", "ureka"), MAX_FIELD_BYTES)

    override fun format(event: ILoggingEvent): String {
        val line = LinkedHashMap<String, Any?>()
        line["timestamp"] = TIMESTAMP.format(Instant.ofEpochMilli(event.timeStamp))
        line["level"] = event.level.toString()
        line["service"] = service
        // MDC는 정해 둔 칸만 꺼낸다. 라이브러리가 넣은 다른 값이 따라 나오지 않게 한다.
        MDC_KEYS.forEach { key -> event.mdcPropertyMap[key]?.let { line[key] = safe(it, MAX_FIELD_BYTES) } }
        line["message"] = safe(event.formattedMessage.orEmpty(), MAX_MESSAGE_BYTES)
        line["logger"] = fit(event.loggerName.orEmpty(), MAX_FIELD_BYTES)
        event.keyValuePairs?.forEach { pair ->
            if (pair.key in EXTRA_KEYS && pair.key !in line) line[pair.key] = if (pair.value is Number) pair.value else safe(pair.value.toString(), MAX_FIELD_BYTES)
        }
        event.throwableProxy?.let { line["error"] = fit(describe(it), MAX_ERROR_BYTES) }
        return writer.writeToString(line)
    }

    private fun describe(error: IThrowableProxy): String {
        val text = StringBuilder()
        var current: IThrowableProxy? = error
        while (current != null && text.length < MAX_ERROR_BYTES) {
            if (text.isNotEmpty()) text.append("\nCaused by: ")
            text.append(current.className)
            // 원인 예외가 뒤에 오므로, 앞 예외의 스택이 자리를 다 쓰지 않게 예외마다 위쪽 몇 줄만 남긴다.
            current.stackTraceElementProxyArray?.take(MAX_FRAMES)?.forEach { text.append("\n\tat ").append(it.stackTraceElement) }
            current = current.cause
        }
        return text.toString()
    }

    private fun safe(value: String, maxBytes: Int): String = fit(mask(value), maxBytes)

    private fun mask(value: String): String = MASKS.fold(value) { masked, (pattern, replacement) -> pattern.replace(masked, replacement) }

    /** JSON에 실렸을 때의 UTF-8 바이트가 [maxBytes]를 넘지 않게 뒤를 자른다. 한글은 3바이트, 이모지는 4바이트, 제어 문자는 6바이트가 된다. */
    private fun fit(value: String, maxBytes: Int): String {
        if (value.length * MAX_BYTES_PER_CHAR <= maxBytes || written(value) <= maxBytes) return value
        val room = maxBytes - CUT_MARK.toByteArray(Charsets.UTF_8).size
        var low = 0
        var high = minOf(value.length, room)
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (written(value.substring(0, mid)) <= room) low = mid else high = mid - 1
        }
        // 이모지는 두 칸짜리 글자다. 앞 반쪽만 남으면 깨진 글자가 된다.
        if (low > 0 && value[low - 1].isHighSurrogate()) low--
        return value.substring(0, low) + CUT_MARK
    }

    /** 따옴표와 줄바꿈 같은 글자가 JSON에서 몇 바이트로 늘어나는지는 실제로 써 보고 센다. 앞뒤 따옴표 2바이트는 뺀다. */
    private fun written(value: String): Int = text.writeToString(value).toByteArray(Charsets.UTF_8).size - 2

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        val MDC_KEYS = listOf(REQUEST_ID_KEY, ACTOR_ID_KEY)
        val EXTRA_KEYS = setOf("method", "path", "status", "durationMs")

        // 모든 칸이 상한까지 차도 한 줄은 16KiB(16,384바이트)보다 작다: 4,000 + 8,000 + 256×8 + 칸 이름.
        const val MAX_MESSAGE_BYTES = 4_000
        const val MAX_ERROR_BYTES = 8_000
        const val MAX_FIELD_BYTES = 256
        const val MAX_BYTES_PER_CHAR = 6
        const val MAX_FRAMES = 12
        const val CUT_MARK = "…"
        const val MASK = "[가림]"

        // 긴 글에서도 느려지지 않게 반복 횟수에 상한을 둔다. 순서가 뜻이 있다: 헤더 한 줄 → Bearer → 이름=값 → JWT → 이메일.
        val MASKS: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)\b((?:set-)?cookie|authorization)\s{0,4}[=:][^\r\n]{0,4096}""") to "$1: $MASK",
            Regex("""(?i)\b(bearer|basic)\s{1,4}[A-Za-z0-9._~+/=-]{1,4096}""") to "$1 $MASK",
            Regex(
                """(?i)((?:[A-Za-z0-9_-]{0,32}(?:password|passwd|secret|token|api[_-]?key|(?:verification|auth|email)[_-]?code)|비밀번호|인증 ?코드|토큰)""" +
                    """["']?\s{0,4}[=:]\s{0,4}["']?)[^\s,;&"'}\]]{1,4096}""",
            ) to "$1$MASK",
            Regex("""eyJ[A-Za-z0-9_-]{5,2048}\.[A-Za-z0-9_-]{5,4096}\.[A-Za-z0-9_-]{0,1024}""") to MASK,
            Regex("""[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\.[A-Za-z0-9-]{1,63}){1,8}""") to MASK,
        )
    }
}
