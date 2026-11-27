package com.ureka.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource

/**
 * LOG_FORMAT 스위치가 application.yml에서 어떤 로그 형식으로 풀리는지 본다.
 * 서버를 띄워 확인하지 않는 까닭: 로그 설정은 JVM에 하나라, 텍스트로 띄운 서버가 다른 시험의 로그 모양까지 바꾼다.
 */
class LogFormatSwitchTest {
    private fun consoleFormat(logFormat: String?): String? {
        val environment = StandardEnvironment()
        environment.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
        logFormat?.let { environment.propertySources.addFirst(MapPropertySource("switch", mapOf("LOG_FORMAT" to it))) }
        YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).forEach(environment.propertySources::addLast)
        return environment.getProperty("logging.structured.format.console")
    }

    @Test
    fun `스위치가 없으면 JSON이다`() {
        assertEquals("com.ureka.common.JsonLogFormatter", consoleFormat(null))
        assertEquals("com.ureka.common.JsonLogFormatter", consoleFormat("json"))
    }

    @Test
    fun `text면 구조화 형식을 비워 Spring 기본 텍스트 로그가 된다`() {
        assertEquals("", consoleFormat("text"))
    }

    @Test
    fun `모르는 값이면 조용히 텍스트로 떨어지지 않고 실패한다`() {
        assertThrows(IllegalArgumentException::class.java) { consoleFormat("txt") }
    }
}
