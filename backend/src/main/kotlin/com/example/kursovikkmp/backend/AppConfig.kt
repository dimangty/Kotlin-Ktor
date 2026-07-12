package com.example.kursovikkmp.backend

/**
 * Конфигурация приложения, собираемая из переменных окружения и системных свойств.
 *
 * @property isTest         режим тестов (system property shopkmp.test)
 * @property authBackend    "keycloak" или "local" (AUTH_BACKEND)
 * @property adminEmails    email'ы, которым при первой регистрации даётся роль admin (ADMIN_EMAILS)
 * @property webhookSecret  секрет HMAC-подписи платёжных вебхуков (PAYMENT_WEBHOOK_SECRET)
 * @property appEnv         имя окружения: local / test / prod и т.п. (APP_ENV)
 * @property rateLimitEnabled включение ограничителя частоты запросов (RATE_LIMIT_ENABLED)
 */
internal data class AppConfig(
    val isTest: Boolean = false,
    val authBackend: String = "keycloak",
    val adminEmails: Set<String> = emptySet(),
    val webhookSecret: String? = null,
    val appEnv: String = "",
    val rateLimitEnabled: Boolean = true,
) {
    companion object {
        /** Читает конфигурацию: системные свойства имеют приоритет над переменными окружения. */
        fun fromEnvironment(): AppConfig {
            val isTest = System.getProperty("shopkmp.test") == "true"
            val authBackend = System.getProperty("shopkmp.auth.backend")
                ?: System.getenv("AUTH_BACKEND")
                ?: "keycloak"
            val adminEmailsRaw = System.getProperty("shopkmp.admin.emails")
                ?: System.getenv("ADMIN_EMAILS")
                ?: ""
            val adminEmails = adminEmailsRaw.split(",").map { it.trim().lowercase() }
                .filter { it.isNotBlank() }.toSet()
            val webhookSecret = System.getenv("PAYMENT_WEBHOOK_SECRET")?.takeIf { it.isNotBlank() }
                ?: System.getProperty("PAYMENT_WEBHOOK_SECRET")?.takeIf { it.isNotBlank() }
            val appEnv = (System.getenv("APP_ENV") ?: System.getProperty("app.env") ?: "").trim().lowercase()
            val rateLimitEnabled = System.getProperty("shopkmp.rateLimit.enabled")?.toBoolean()
                ?: (System.getenv("RATE_LIMIT_ENABLED")?.toBoolean() ?: !isTest)
            return AppConfig(
                isTest = isTest,
                authBackend = authBackend.trim().lowercase(),
                adminEmails = adminEmails,
                webhookSecret = webhookSecret,
                appEnv = appEnv,
                rateLimitEnabled = rateLimitEnabled,
            )
        }
    }
}
