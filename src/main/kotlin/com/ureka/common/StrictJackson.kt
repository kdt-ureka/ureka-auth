package com.ureka.common

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.type.LogicalType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder

/** 타입이 다른 JSON 값을 조용히 바꾸지 않고 거부한다. 모든 서비스가 자동 구성으로 받는다. */
object StrictJackson {
    fun apply(builder: Jackson2ObjectMapperBuilder): Jackson2ObjectMapperBuilder = builder
        .featuresToDisable(MapperFeature.ALLOW_COERCION_OF_SCALARS, DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .postConfigurer { mapper ->
            val config = mapper.coercionConfigFor(LogicalType.Textual)
            listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)
                .forEach { config.setCoercion(it, CoercionAction.Fail) }
        }
}
