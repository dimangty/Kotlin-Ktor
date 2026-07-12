import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Сборочный скрипт backend-приложения ShopKMP на Ktor + Exposed + PostgreSQL
plugins {
    alias(libs.plugins.jetbrains.kotlin.jvm)    // Kotlin JVM-компилятор
    alias(libs.plugins.serialization)           // Плагин kotlinx.serialization
    alias(libs.plugins.detekt)                   // Статический анализатор кода
    application                                  // Плагин application для указания main-класса
}

group = "com.example.kursovikkmp"
version = "1.0.0"

application {
    // Точка входа приложения
    mainClass.set("com.example.kursovikkmp.backend.ApplicationKt")
}

kotlin {
    compilerOptions {
        // Целевая версия JVM для компиляции
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

java {
    toolchain {
        // Используем JDK 21 для сборки и запуска
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    // --- Сериализация и асинхронность ---
    implementation(libs.kotlinx.serialization)       // kotlinx.serialization JSON
    implementation(libs.kotlinx.coroutines.core)     // Корутины Kotlin

    // --- Ktor: HTTP-фреймворк ---
    implementation(libs.ktor.serialization.kotlinx.json)  // JSON-сериализация в Ktor
    implementation(libs.ktor.server.call.logging)         // Логирование вызовов
    implementation(libs.ktor.server.content.negotiation)  // Content Negotiation (JSON)
    implementation(libs.ktor.server.core)                 // Ядро Ktor
    implementation(libs.ktor.server.cors)                 // CORS-заголовки
    implementation(libs.ktor.server.netty)                // Netty Engine
    implementation(libs.ktor.server.status.pages)         // Кастомные страницы ошибок
    implementation(libs.ktor.server.auth)                 // Аутентификация
    implementation(libs.ktor.server.auth.jwt)             // JWT-аутентификация
    implementation(libs.ktor.server.swagger)              // Swagger UI

    // --- Exposed: ORM для Kotlin ---
    implementation(libs.exposed.core)       // Ядро Exposed
    implementation(libs.exposed.dao)        // DAO-расширение
    implementation(libs.exposed.jdbc)       // JDBC-драйвер
    implementation(libs.exposed.java.time)  // Поддержка java.time

    // --- Миграции БД ---
    implementation(libs.flyway.core)                // Flyway: версионирование схемы БД
    implementation(libs.flyway.database.postgresql) // Flyway + PostgreSQL

    // --- Пул соединений и БД ---
    implementation(libs.hikari)      // HikariCP: пул соединений JDBC
    implementation(libs.postgresql)   // PostgreSQL JDBC-драйвер

    // --- Хеширование паролей и PIN ---
    implementation(libs.password4j)     // Password4j: Argon2/PBKDF2 хеширование

    // --- Keycloak / JWT ---
    implementation(libs.jwks.rsa)    // JWKS: провайдер RSA-ключей
    implementation(libs.java.jwt)    // java-jwt: верификация JWT

    // --- Redis (rate limiter) ---
    implementation(libs.jedis)       // Jedis: клиент Redis

    // --- Логирование ---
    implementation(libs.logback.classic)          // Logback: фреймворк логирования
    implementation(libs.logstash.logback.encoder) // Logstash encoder: JSON-логи

    // H2 in-memory БД для fallback при локальном запуске без PostgreSQL
    implementation("com.h2database:h2:2.3.232")

    // --- Тестовые зависимости ---
    testImplementation(libs.kotlin.test)                   // Kotest / базовые утверждения
    testImplementation(libs.ktor.server.test.host)         // Ktor test host
    testImplementation(libs.testcontainers.postgresql)     // Testcontainers PostgreSQL
    testImplementation(libs.testcontainers.junit.jupiter)  // Testcontainers JUnit5
    testImplementation("com.h2database:h2:2.3.232")        // H2 для тестов
}
