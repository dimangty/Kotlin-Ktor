package com.example.kursovikkmp.backend

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import org.slf4j.LoggerFactory
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwk.JwkException
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.RSAKeyProvider
import com.password4j.Password
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Локальный сервис выпуска и проверки токенов (режим без Keycloak — тесты и разработка).
 * Выпускает access-токены HS256, подписанные секретом LOCAL_JWT_SECRET,
 * и одноразовые refresh-токены, хранящиеся в памяти процесса.
 */
internal class TokenService {
    private val logger = LoggerFactory.getLogger(TokenService::class.java)
    // Отозванные jti (после logout) с моментом, когда запись можно удалить.
    private val revokedJtis = java.util.concurrent.ConcurrentHashMap<String, Instant>()
    // Активные jti каждого пользователя — чтобы при logout отозвать все его access-токены.
    private val userJtis = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap.KeySetView<String, Boolean>>()
    private val refreshTokens = java.util.concurrent.ConcurrentHashMap<String, TokenRecord>()
    private val accessTtlSeconds = AppConstants.ACCESS_TOKEN_TTL_SECONDS
    private val refreshTtlSeconds = AppConstants.REFRESH_TOKEN_TTL_SECONDS
    private val localJwtSecret = (System.getenv("LOCAL_JWT_SECRET")?.takeIf { it.isNotBlank() } ?: uuid())
        .toByteArray(Charsets.UTF_8)
    private val jwtJson = Json { ignoreUnknownKeys = true }

    init {
        // Без явного секрета токены не переживут перезапуск; вне local/test это ошибка конфигурации.
        if (System.getenv("LOCAL_JWT_SECRET")?.isNotBlank() != true) {
            val appEnv = (System.getenv("APP_ENV") ?: "").trim().lowercase()
            val isTest = System.getProperty("shopkmp.test") == "true"
            if (appEnv != "local" && appEnv != "test" && !isTest && appEnv.isNotEmpty()) {
                throw IllegalStateException(
                    "LOCAL_JWT_SECRET must be set when APP_ENV is not local/test (current: '$appEnv'). " +
                        "Set LOCAL_JWT_SECRET for stable local sessions."
                )
            }
            logger.warn("LOCAL_JWT_SECRET is not set; using random secret. Tokens survive restart only if LOCAL_JWT_SECRET is set. Set LOCAL_JWT_SECRET for stable local sessions.")
        }
        // Фоновый таймер удаляет протухшие отозванные jti и refresh-токены из памяти.
        val cleanupInterval = accessTtlSeconds * 1000
        val timer = java.util.Timer("TokenService-cleanup", true)
        timer.scheduleAtFixedRate(
            object : java.util.TimerTask() {
                override fun run() {
                    runCatching {
                        val now = Instant.now()
                        revokedJtis.entries.removeIf { it.value.isBefore(now) }
                        refreshTokens.entries.removeIf { it.value.expiresAt.isBefore(now) }
                    }.onFailure { error ->
                        logger.error("TokenService cleanup failed: ${error.message}", error)
                    }
                }
            },
            cleanupInterval,
            cleanupInterval,
        )
    }

    /** Выпускает пару access/refresh токенов для пользователя. Access — JWT HS256 с jti. */
    fun issue(userId: String): IssuedToken {
        val now = Instant.now()
        val jti = uuid()
        val accessHeader = base64UrlEncode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray())
        val accessPayload = base64UrlEncode(
            buildJsonObject {
                put("sub", userId)
                put("iat", now.epochSecond)
                put("exp", now.plusSeconds(accessTtlSeconds).epochSecond)
                put("jti", jti)
            }.toString().encodeToByteArray()
        )
        val accessSigningInput = "$accessHeader.$accessPayload"
        val accessSignature = base64UrlEncode(hmacSha256(localJwtSecret, accessSigningInput))
        val access = "$accessSigningInput.$accessSignature"
        val refresh = "test-refresh-${uuid()}"
        userJtis.computeIfAbsent(userId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(jti)
        refreshTokens[refresh] = TokenRecord(userId, now.plusSeconds(refreshTtlSeconds))
        return IssuedToken(access, refresh, accessTtlSeconds.toInt())
    }

    /**
     * Проверяет access-токен (подпись, срок действия, отзыв по jti)
     * и возвращает id пользователя из claim "sub".
     * Подпись сверяется через MessageDigest.isEqual — сравнение за постоянное время.
     */
    suspend fun userId(accessToken: String): String {
        val parts = accessToken.split(".")
        if (parts.size != 3) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
        }
        val header = parts[0]
        val payload = parts[1]
        val signature = parts[2]
        val expectedSig = base64UrlEncode(hmacSha256(localJwtSecret, "$header.$payload"))
        if (!java.security.MessageDigest.isEqual(expectedSig.toByteArray(), signature.toByteArray())) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
        }
        val payloadJson = jwtJson.parseToJsonElement(
            Base64.getUrlDecoder().decode(payload).decodeToString()
        ).jsonObject
        val exp = payloadJson["exp"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token expiration is missing")
        if (Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
        }
        val jti = payloadJson["jti"]?.jsonPrimitive?.content
        if (jti != null && revokedJtis.containsKey(jti)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token revoked")
        }
        return payloadJson["sub"]?.jsonPrimitive?.content
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
    }

    /**
     * Обменивает refresh-токен на id пользователя. Токен одноразовый:
     * удаляется из хранилища сразу при использовании (защита от повторного применения).
     */
    suspend fun refresh(refreshToken: String): String {
        val record = refreshTokens.remove(refreshToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_REFRESH_TOKEN", "Invalid refresh token")
        if (record.expiresAt.isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "REFRESH_TOKEN_EXPIRED", "Refresh token expired")
        }
        return record.userId
    }

    /**
     * Завершает сессию: удаляет refresh-токен (или все токены пользователя)
     * и отзывает все выданные access-токены по их jti до истечения их TTL.
     */
    suspend fun logout(userId: String, refreshToken: String?) {
        if (refreshToken != null) {
            refreshTokens.remove(refreshToken)
        } else {
            refreshTokens.entries.removeIf { it.value.userId == userId }
        }
        val jtis = userJtis.remove(userId)
        if (jtis != null) {
            val revokeExpiry = Instant.now().plusSeconds(accessTtlSeconds)
            jtis.forEach { revokedJtis[it] = revokeExpiry }
        }
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Интеграция с Keycloak: вход/выход, обновление токенов, token exchange для PIN-входа,
 * административные операции (создание/удаление пользователей, смена пароля) через Admin API.
 * Создаётся из переменных окружения (см. [fromEnvironment]); при отсутствии
 * KEYCLOAK_URL приложение работает в локальном режиме без Keycloak.
 */
internal class KeycloakAuthBackend private constructor(
    private val baseUrl: String,
    private val realm: String,
    internal val clientId: String,
    private val clientSecret: String?,
    private val exchangeClientId: String?,
    private val exchangeClientSecret: String?,
) {
    private val logger = LoggerFactory.getLogger(KeycloakAuthBackend::class.java)
    internal val issuer = "$baseUrl/realms/$realm"
    // Провайдер публичных ключей realm'а (JWKS) с кэшированием и ограничением частоты запросов.
    private var jwkProvider: JwkProvider = JwkProviderBuilder(
        java.net.URI.create("$issuer/protocol/openid-connect/certs").toURL()
    )
        .cached(10, 24, java.util.concurrent.TimeUnit.HOURS)
        .rateLimited(10, 1, java.util.concurrent.TimeUnit.MINUTES)
        .build()

    private var rsaKeyProvider: RSAKeyProvider = object : RSAKeyProvider {
        override fun getPublicKeyById(keyId: String): java.security.interfaces.RSAPublicKey {
            val jwk = jwkProvider.get(keyId)
            return jwk.publicKey as java.security.interfaces.RSAPublicKey
        }
        override fun getPrivateKey(): java.security.interfaces.RSAPrivateKey? = null
        override fun getPrivateKeyId(): String? = null
    }

    // Конструктор для тестов: позволяет подменить источник RSA-ключей вместо реального JWKS.
    internal constructor(
        baseUrl: String,
        realm: String,
        clientId: String,
        clientSecret: String?,
        exchangeClientId: String?,
        exchangeClientSecret: String?,
        rsaKeyProviderOverride: RSAKeyProvider,
    ) : this(baseUrl, realm, clientId, clientSecret, exchangeClientId, exchangeClientSecret) {
        this.rsaKeyProvider = rsaKeyProviderOverride
    }
    private val httpClient = java.net.http.HttpClient.newHttpClient()
    private val kcJson = Json { ignoreUnknownKeys = true }

    /**
     * Вход по email/паролю через grant password. Если Keycloak вернул INVALID_CREDENTIALS,
     * дополнительно проверяется, не заблокирован ли аккаунт (тогда возвращается 423 ACCOUNT_LOCKED).
     */
    suspend fun login(request: LoginRequest, fallbackUserId: String): TokenResponse {
        return try {
            val payload = tokenRequest(
                mapOf(
                    "grant_type" to "password",
                    "client_id" to clientId,
                    "username" to request.email,
                    "password" to request.password,
                ).withClientSecret(),
            )
            val userId = jwtSubject(payload.accessToken) ?: fallbackUserId
            payload.toResponse(userId)
        } catch (e: ApiException) {
            if (e.code == "INVALID_CREDENTIALS") {
                val enabled = userEnabled(request.email)
                if (enabled == false) {
                    throw ApiException(HttpStatusCode(423, "Locked"), "ACCOUNT_LOCKED", "Account is locked or disabled")
                }
            }
            throw e
        }
    }

    /** Обновляет пару токенов по refresh-токену (grant refresh_token). */
    suspend fun refresh(refreshToken: String): TokenResponse {
        val payload = tokenRequest(
            mapOf(
                "grant_type" to "refresh_token",
                "client_id" to clientId,
                "refresh_token" to refreshToken,
            ).withClientSecret(),
        )
        val userId = jwtSubject(payload.accessToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
        return payload.toResponse(userId)
    }

    /** Инвалидирует сессию в Keycloak по refresh-токену. */
    suspend fun logout(refreshToken: String) {
        postForm(
            "$issuer/protocol/openid-connect/logout",
            mapOf(
                "client_id" to clientId,
                "refresh_token" to refreshToken,
            ).withClientSecret(),
            expected = setOf(200, 204),
        )
    }

    /**
     * Token exchange (RFC 8693): выпускает токены от имени пользователя без его пароля —
     * используется при входе по PIN-коду. Для администраторов запрещён,
     * чтобы PIN-вход не давал привилегированный доступ.
     */
    suspend fun tokenExchange(userId: String): TokenResponse {
        try {
            val adminToken = adminAccessToken()
            val rolesResponse = httpGet("$baseUrl/admin/realms/$realm/users/$userId/role-mappings/realm", adminToken)
            val roles = kcJson.parseToJsonElement(rolesResponse).jsonArray
            if (roles.any { it.jsonObject["name"]?.jsonPrimitive?.content == "admin" }) {
                throw ApiException(HttpStatusCode.Forbidden, "TOKEN_EXCHANGE_FORBIDDEN", "Token exchange is not allowed for admin users")
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not verify admin role for user=$userId during token exchange: ${e.message}", e)
        }
        val exchangeId = exchangeClientId ?: clientId
        val exchangeSecret = exchangeClientSecret ?: clientSecret
        val params = mutableMapOf(
            "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
            "client_id" to exchangeId,
            "requested_subject" to userId,
            "requested_token_type" to "urn:ietf:params:oauth:token-type:refresh_token",
            "audience" to clientId,
        )
        if (!exchangeSecret.isNullOrBlank()) {
            params["client_secret"] = exchangeSecret
        }
        val payload = tokenRequest(params)
        return payload.toResponse(userId)
    }

    private suspend fun httpGet(url: String, bearerToken: String): String = withContext(Dispatchers.IO) {
        val response = httpClient.send(
            HttpRequest.newBuilder(URI.create(url))
                .header(HttpHeaders.Authorization, "Bearer $bearerToken")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() != 200) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Admin API call failed: ${response.body()}")
        }
        response.body()
    }

    /** Возвращает id пользователя из проверенного access-токена. */
    suspend fun userId(accessToken: String): String {
        return principal(accessToken).userId
    }

    /**
     * Декодирует JWT, выданный Keycloak, криптографически проверяет его подпись
     * по ключам JWKS realm'а (через [JwkProvider]) и извлекает данные пользователя.
     * Токен с подписью, не совпадающей с ключами издателя, отклоняется с 401 INVALID_TOKEN.
     *
     * **Важно:** вызывающий код не должен обходить эту проверку, минуя
     * `authenticate("keycloak-jwt")` — метод `principal()` сам выполняет проверку подписи.
     */
    suspend fun principal(accessToken: String): AuthenticatedPrincipal {
        val parts = accessToken.split(".")
        if (parts.size != 3) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid JWT")
        }
        try {
            withContext(Dispatchers.IO) {
                    JWT.require(Algorithm.RSA256(rsaKeyProvider))
                    .withIssuer(issuer)
                    .build()
                    .verify(accessToken)
            }
        } catch (e: JWTVerificationException) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token verification failed")
        } catch (e: JwkException) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token verification failed")
        }
        val payload = decodeJwtJson(parts[1])
        val exp = payload["exp"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token expiration is missing")
        if (Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
        }
        val userId = payload["sub"]?.jsonPrimitive?.content
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
        val email = payload["email"]?.jsonPrimitive?.content
            ?: payload["preferred_username"]?.jsonPrimitive?.content
        val fullName = payload["name"]?.jsonPrimitive?.content
            ?: payload["given_name"]?.jsonPrimitive?.content
            ?: email
            ?: userId
        val roles = extractRoles(payload)
        return AuthenticatedPrincipal(userId, email, fullName, roles)
    }

    /** Меняет пароль пользователя через Keycloak Admin API (reset-password). */
    suspend fun changePassword(userId: String, newPassword: String) {
        val token = adminAccessToken()
        val body = buildJsonObject {
            put("type", "password")
            put("value", newPassword)
            put("temporary", false)
        }.toString()
        val response = httpClient.send(
            HttpRequest.newBuilder(URI.create("$baseUrl/admin/realms/$realm/users/$userId/reset-password"))
                .header(HttpHeaders.Authorization, "Bearer $token")
                .header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() !in setOf(200, 204)) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Failed to change password: ${response.body()}")
        }
    }

    /** Завершает все сессии пользователя в Keycloak (например, после смены пароля). Ошибки не критичны. */
    suspend fun logoutAllSessions(userId: String) {
        val token = adminAccessToken()
        runCatching {
            httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/admin/realms/$realm/users/$userId/logout"))
                    .header(HttpHeaders.Authorization, "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        }.onFailure { e ->
            logger.warn("Failed to logout all Keycloak sessions for user=$userId: ${e.message}", e)
        }
    }

    /** Собирает роли пользователя из claim'ов realm_access и resource_access токена. */
    private fun extractRoles(payload: JsonObject): Set<String> {
        val roles = mutableSetOf<String>()
        payload["realm_access"]?.jsonObject?.get("roles")?.jsonArray?.forEach { role ->
            roles.add(role.jsonPrimitive.content)
        }
        payload["resource_access"]?.jsonObject?.forEach { (_, access) ->
            access.jsonObject["roles"]?.jsonArray?.forEach { role ->
                roles.add(role.jsonPrimitive.content)
            }
        }
        return roles
    }

    /**
     * Создаёт пользователя в Keycloak при регистрации. Возвращает фактический id,
     * присвоенный Keycloak (берётся из заголовка Location, при его отсутствии —
     * через поиск по username), который может отличаться от запрошенного.
     */
    internal suspend fun createKeycloakUser(request: RegisterRequest, userId: String): String {
        val token = adminAccessToken()
        val fullName = request.fullName.trim()
        val parts = fullName.split(" ").filter { it.isNotBlank() }
        val firstName = parts.dropLast(1).joinToString(" ").ifBlank { parts.firstOrNull() ?: fullName }
        val lastName = parts.lastOrNull()?.takeIf { parts.size > 1 }
        val body = buildJsonObject {
            put("id", userId)
            put("username", request.email.trim().lowercase())
            put("email", request.email.trim().lowercase())
            put("firstName", firstName)
            if (!lastName.isNullOrBlank()) put("lastName", lastName)
            put("enabled", true)
            put("emailVerified", false)
            put("credentials", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject {
                    put("type", "password")
                    put("value", request.password)
                    put("temporary", false)
                })
            })
        }.toString()
        val response = httpClient.send(
            HttpRequest.newBuilder(URI.create("$baseUrl/admin/realms/$realm/users"))
                .header(HttpHeaders.Authorization, "Bearer $token")
                .header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() == 409) {
            throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
        }
        if (response.statusCode() != 201) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Failed to create Keycloak user: ${response.body()}")
        }
        val locationHeader = response.headers().firstValue("Location").orElse("")
        val realUserId = if (locationHeader.isNotBlank()) {
            locationHeader.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() } ?: userId
        } else {
            runCatching {
                val lookupResp = httpClient.send(
                    HttpRequest.newBuilder(
                        URI.create("$baseUrl/admin/realms/$realm/users?username=${request.email.trim().lowercase().urlEncode()}&exact=true")
                    ).header(HttpHeaders.Authorization, "Bearer $token").GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                if (lookupResp.statusCode() == 200) {
                    val array = kcJson.decodeFromString<kotlinx.serialization.json.JsonArray>(lookupResp.body())
                    array.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content ?: userId
                } else userId
            }.getOrDefault(userId)
        }
        if (realUserId != userId) {
            logger.warn("Keycloak returned id=$realUserId instead of requested id=$userId")
        }
        return realUserId
    }

    /** Проверяет флаг enabled у пользователя Keycloak; null — если определить не удалось. */
    private suspend fun userEnabled(username: String): Boolean? {
        return runCatching {
            val token = adminAccessToken()
            val email = username.trim().lowercase()
            val resp = httpClient.send(
                HttpRequest.newBuilder(
                    URI.create("$baseUrl/admin/realms/$realm/users?username=${email.urlEncode()}&exact=true")
                ).header(HttpHeaders.Authorization, "Bearer $token").GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (resp.statusCode() != 200) {
                logger.warn("Failed to query Keycloak user enabled status for user=$email, status=${resp.statusCode()}")
                return null
            }
            val arr = kcJson.parseToJsonElement(resp.body()).jsonArray
            if (arr.isEmpty()) null
            else arr.first().jsonObject["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
        }.onFailure { e ->
            logger.warn("Failed to query Keycloak user enabled status for user=$username: ${e.message}", e)
        }.getOrNull()
    }

    /** Удаляет пользователя из Keycloak (компенсация при неудачной регистрации). */
    internal suspend fun deleteKeycloakUser(userId: String) {
        val token = adminAccessToken()
        runCatching {
            httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/admin/realms/$realm/users/$userId"))
                    .header(HttpHeaders.Authorization, "Bearer $token")
                    .DELETE()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        }.onFailure { e ->
            logger.warn("Failed to delete Keycloak user id=$userId: ${e.message}", e)
        }
    }

    /** Получает сервисный токен для Admin API по grant client_credentials. */
    private suspend fun adminAccessToken(): String {
        val secret = clientSecret ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_NOT_CONFIGURED", "KEYCLOAK_CLIENT_SECRET is required")
        val response = postForm(
            "$issuer/protocol/openid-connect/token",
            mapOf(
                "grant_type" to "client_credentials",
                "client_id" to clientId,
                "client_secret" to secret,
            ),
        )
        return kcJson.parseToJsonElement(response).jsonObject["access_token"]?.jsonPrimitive?.content
            ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Admin token is missing")
    }

    private suspend fun tokenRequest(params: Map<String, String>): KeycloakTokenPayload {
        val (status, response) = postFormRaw("$issuer/protocol/openid-connect/token", params)
        if (status != 200) {
            val isRefresh = params["grant_type"] == "refresh_token"
            throw mapKeycloakTokenError(status, response, isRefresh)
        }
        val body = kcJson.parseToJsonElement(response).jsonObject
        return KeycloakTokenPayload(
            accessToken = body["access_token"]?.jsonPrimitive?.content
                ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Access token is missing"),
            refreshToken = body["refresh_token"]?.jsonPrimitive?.content
                ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Refresh token is missing"),
            expiresIn = body["expires_in"]?.jsonPrimitive?.content?.toIntOrNull() ?: 300,
        )
    }

    /** Преобразует ошибки token-эндпоинта Keycloak в доменные коды ошибок API. */
    private fun mapKeycloakTokenError(status: Int, body: String, isRefresh: Boolean = false): ApiException {
        val parsed = runCatching { kcJson.parseToJsonElement(body).jsonObject }.getOrNull()
        val errorCode = parsed?.get("error")?.jsonPrimitive?.content
        return when {
            status in 400..401 && errorCode == "invalid_grant" && isRefresh ->
                ApiException(HttpStatusCode.Unauthorized, "INVALID_REFRESH_TOKEN", "Invalid refresh token")
            status in 400..401 && errorCode == "invalid_grant" ->
                ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
            status in 400..401 && errorCode == "invalid_client" ->
                ApiException(HttpStatusCode.Unauthorized, "INVALID_CLIENT", "Invalid client credentials")
            else ->
                ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", body)
        }
    }

    private suspend fun postFormRaw(url: String, params: Map<String, String>): Pair<Int, String> = withContext(Dispatchers.IO) {
        val response = httpClient.send(
            HttpRequest.newBuilder(URI.create(url))
                .header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(params.toFormBody()))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        response.statusCode() to response.body()
    }

    private suspend fun postForm(url: String, params: Map<String, String>, expected: Set<Int> = setOf(200)): String {
        val (status, body) = postFormRaw(url, params)
        if (status !in expected) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", body)
        }
        return body
    }

    private fun jwtSubject(token: String): String? =
        runCatching { decodeJwtJson(token.split(".")[1])["sub"]?.jsonPrimitive?.content }.getOrNull()

    private fun decodeJwtJson(value: String): JsonObject =
        kcJson.parseToJsonElement(Base64.getUrlDecoder().decode(value).decodeToString()).jsonObject

    private fun Map<String, String>.withClientSecret(): Map<String, String> =
        if (clientSecret.isNullOrBlank()) this else this + ("client_secret" to clientSecret)

    private fun Map<String, String>.toFormBody(): String =
        entries.joinToString("&") { (key, value) ->
            "${key.urlEncode()}=${value.urlEncode()}"
        }

    private fun String.urlEncode(): String =
        URLEncoder.encode(this, Charsets.UTF_8.name())

    private data class KeycloakTokenPayload(
        val accessToken: String,
        val refreshToken: String,
        val expiresIn: Int,
    ) {
        fun toResponse(userId: String) = TokenResponse(userId, accessToken, refreshToken, expiresIn)
    }

    companion object {
        /** Создаёт backend по переменным окружения KEYCLOAK_*; null, если KEYCLOAK_URL не задан. */
        fun fromEnvironment(): KeycloakAuthBackend? {
            val url = System.getenv("KEYCLOAK_URL")?.trimEnd('/') ?: return null
            val realm = System.getenv("KEYCLOAK_REALM") ?: "shopkmp"
            return KeycloakAuthBackend(
                baseUrl = url,
                realm = realm,
                clientId = System.getenv("KEYCLOAK_CLIENT_ID") ?: "shopkmp-backend",
                clientSecret = System.getenv("KEYCLOAK_CLIENT_SECRET")?.takeIf { it.isNotBlank() },
                exchangeClientId = System.getenv("KEYCLOAK_PIN_EXCHANGE_CLIENT_ID")?.takeIf { it.isNotBlank() },
                exchangeClientSecret = System.getenv("KEYCLOAK_PIN_EXCHANGE_SECRET")?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/** Данные аутентифицированного пользователя, извлечённые из проверенного JWT. */
internal data class AuthenticatedPrincipal(val userId: String, val email: String?, val fullName: String, val roles: Set<String> = emptySet())

/**
 * Хеширование паролей. Новые пароли хешируются Argon2;
 * для старых записей формата "salt:hash" поддерживается проверка PBKDF2.
 */
internal object Passwords {
    private val random = SecureRandom()

    fun hash(value: String): String =
        Password.hash(value).addRandomSalt().withArgon2().result

    fun verify(value: String, stored: String): Boolean {
        // Наличие ":" в записи — признак старого формата PBKDF2 (salt:hash в Base64).
        if (stored.contains(":")) return verifyPbkdf(value, stored)
        return Password.check(value, stored).withArgon2()
    }

    private fun verifyPbkdf(value: String, stored: String): Boolean {
        val parts = stored.split(":")
        if (parts.size != 2) return false
        val salt = Base64.getDecoder().decode(parts[0])
        val expected = Base64.getDecoder().decode(parts[1])
        val actual = pbkdf(value, salt)
        return java.security.MessageDigest.isEqual(expected, actual)
    }

    private fun pbkdf(value: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(value.toCharArray(), salt, AppConstants.PBKDF2_ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

/** Хеширование PIN-кодов устройств (Argon2). */
internal object PinHashes {
    fun hash(pin: String): String =
        Password.hash(pin).addRandomSalt().withArgon2().result

    fun verify(pin: String, stored: String): Boolean =
        Password.check(pin, stored).withArgon2()
}

/** Запись refresh-токена в памяти: владелец и срок действия. */
internal data class TokenRecord(val userId: String, val expiresAt: Instant)

/** Пара токенов, выпущенная локальным [TokenService]. */
internal data class IssuedToken(val accessToken: String, val refreshToken: String, val expiresIn: Int) {
    fun toResponse(userId: String) = TokenResponse(userId, accessToken, refreshToken, expiresIn)
}
