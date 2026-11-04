package com.ureka.common

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** API 명세의 시간 형식(ISO 8601, +09:00)을 모든 서비스가 자동 구성으로 받는다. DB와 코드는 Instant 그대로 둔다. */
object KstInstants {
    private val FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.of("Asia/Seoul"))

    private object Serializer : StdSerializer<Instant>(Instant::class.java) {
        private fun readResolve(): Any = Serializer
        override fun serialize(value: Instant, generator: JsonGenerator, provider: SerializerProvider) {
            generator.writeString(FORMAT.format(value))
        }
    }

    fun apply(builder: Jackson2ObjectMapperBuilder): Jackson2ObjectMapperBuilder =
        builder.serializerByType(Instant::class.java, Serializer)
}
