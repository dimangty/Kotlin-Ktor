package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.selectAll

internal object AuthSupport {

    fun requireUser(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "User not found")

    fun requireConfiguredAuthBackend(keycloak: KeycloakAuthBackend?, localAuthEnabled: Boolean) {
        if (keycloak == null && !localAuthEnabled) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "KEYCLOAK_NOT_CONFIGURED",
                "Keycloak is required unless AUTH_BACKEND=local is set",
            )
        }
    }

    fun isAdminEmail(config: AppConfig, email: String): Boolean {
        return config.adminEmails.contains(email.trim().lowercase())
    }

    fun anyAdminExistsInDb(config: AppConfig): Boolean {
        if (config.isTest) return false
        return UsersTable.selectAll().where { UsersTable.isAdmin eq true }.any()
    }
}
