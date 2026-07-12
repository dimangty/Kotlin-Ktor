package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.selectAll

/** Общие вспомогательные проверки аутентификации, используемые сервисами. */
internal object AuthSupport {

    /** Пользователь по id из БД; отсутствие записи означает недействительный токен (401). */
    fun requireUser(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "User not found")

    /** Гарантирует, что настроен хотя бы один backend аутентификации (Keycloak или local). */
    fun requireConfiguredAuthBackend(keycloak: KeycloakAuthBackend?, localAuthEnabled: Boolean) {
        if (keycloak == null && !localAuthEnabled) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "KEYCLOAK_NOT_CONFIGURED",
                "Keycloak is required unless AUTH_BACKEND=local is set",
            )
        }
    }

    /** Входит ли email в список административных (ADMIN_EMAILS). */
    fun isAdminEmail(config: AppConfig, email: String): Boolean {
        return config.adminEmails.contains(email.trim().lowercase())
    }

    /** Есть ли уже администратор в БД: роль admin выдаётся только первому подходящему пользователю. */
    fun anyAdminExistsInDb(config: AppConfig): Boolean {
        if (config.isTest) return false
        return UsersTable.selectAll().where { UsersTable.isAdmin eq true }.any()
    }
}
