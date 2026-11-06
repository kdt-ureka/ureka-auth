package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import com.fasterxml.jackson.module.kotlin.kotlinModule
import java.time.Instant

private data class Stamped(val at: Instant?)

class KstInstantsTest {
    private val builder = Jackson2ObjectMapperBuilder.json().modulesToInstall(kotlinModule())
    private val mapper: ObjectMapper = builder.also { UrekaCommonAutoConfiguration().kstInstants().customize(it) }.build()

    private fun write(value: String?) = mapper.writeValueAsString(Stamped(value?.let(Instant::parse)))

    @Test
    fun `Instant는 KST 오프셋으로 나간다`() {
        assertEquals("""{"at":"2026-11-04T21:45:00+09:00"}""", write("2026-11-04T12:45:00Z"))
    }

    @Test
    fun `UTC 자정을 넘는 시각은 KST 날짜로 나간다`() {
        assertEquals("""{"at":"2026-11-05T08:59:59+09:00"}""", write("2026-11-04T23:59:59Z"))
    }

    @Test
    fun `초 아래 값은 버리지 않는다`() {
        assertEquals("""{"at":"2026-11-04T21:45:00.123+09:00"}""", write("2026-11-04T12:45:00.123Z"))
    }

    @Test
    fun `null은 null로 나간다`() {
        assertEquals("""{"at":null}""", write(null))
    }

    @Test
    fun `오프셋이 붙은 값을 읽으면 같은 시각이다`() {
        val read = mapper.readValue("""{"at":"2026-11-04T21:45:00+09:00"}""", Stamped::class.java)
        assertEquals(Instant.parse("2026-11-04T12:45:00Z"), read.at)
    }
}
