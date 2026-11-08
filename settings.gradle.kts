pluginManagement {
    // 플러그인 포털이 막힌 환경에서도 받을 수 있게 Maven Central을 먼저 본다. 플러그인 버전은 build.gradle.kts에 있다.
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            when (requested.id.id) {
                "org.jetbrains.kotlin.jvm" -> useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
                "org.jetbrains.kotlin.plugin.spring" -> useModule("org.jetbrains.kotlin:kotlin-allopen:${requested.version}")
                "org.jetbrains.kotlin.plugin.jpa" -> useModule("org.jetbrains.kotlin:kotlin-noarg:${requested.version}")
                "org.springframework.boot" -> useModule("org.springframework.boot:spring-boot-gradle-plugin:${requested.version}")
                "io.spring.dependency-management" -> useModule("io.spring.gradle:dependency-management-plugin:${requested.version}")
            }
        }
    }
}
rootProject.name = "ureka-auth"
