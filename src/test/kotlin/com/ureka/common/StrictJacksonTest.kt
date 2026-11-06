package com.ureka.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import com.fasterxml.jackson.module.kotlin.kotlinModule

private data class Typed(
    val text: String? = null,
    val count: Int? = null,
    val total: Long? = null,
    val ratio: Double? = null,
    val flag: Boolean? = null,
    val names: List<String>? = null,
)

class StrictJacksonTest {
    private val mapper: ObjectMapper = StrictJackson.apply(Jackson2ObjectMapperBuilder.json().modulesToInstall(kotlinModule())).build()

    private fun read(json: String) = mapper.readValue(json, Typed::class.java)

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"text":123}""", """{"text":1.5}""", """{"text":true}""",
            """{"count":"30"}""", """{"count":30.5}""", """{"count":true}""", """{"count":""}""",
            """{"total":"30"}""", """{"total":30.5}""",
            """{"ratio":"1.5"}""", """{"ratio":true}""",
            """{"flag":"true"}""", """{"flag":1}""", """{"flag":""}""",
            """{"names":[1]}""", """{"names":[true]}""", """{"names":"a"}""",
        ],
    )
    fun `타입이 다른 값은 변환하지 않고 거부한다`(json: String) {
        assertThrows(JacksonException::class.java) { read(json) }
    }

    @Test
    fun `타입이 맞는 값과 null은 통과한다`() {
        assertEquals(Typed("a", 30, 5, 1.5, true, listOf("x")), read("""{"text":"a","count":30,"total":5,"ratio":1.5,"flag":true,"names":["x"]}"""))
        assertEquals(Typed(), read("""{"text":null,"count":null,"flag":null}"""))
        assertEquals(Typed(ratio = 30.0), read("""{"ratio":30}"""))
    }
}
