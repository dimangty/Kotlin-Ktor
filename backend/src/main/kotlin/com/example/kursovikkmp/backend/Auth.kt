package com.example.kursovikkmp.backend

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import com.password4j.Password
import java.math.BigInteger
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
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

internal class TokenService {
    private val accessTokens = java.util.concurrent.ConcurrentHashMap<String, TokenRecord>()
    private val refreshTokens = java.util.concurrent.ConcurrentHashMap<String, TokenRecord>()
    private val accessTtlSeconds = 300L
    private val refreshTtlSeconds = 2_592_000L
    private val localJwtSecret = (System.getenv("LOCAL_JWT_SECRET")?.takeIf { it.isNotBlank() } ?: uuid())
        .toByteArray(Charsets.UTF_8)
    private val jwtJson = Json { ignoreUnknownKeys = true }

    init {
        if (System.getenv("LOCAL_JWT_SECRET")?.isNotBlank() != true) {
            val appEnv = (System.getenv("APP_ENV") ?: "").trim().lowercase()
            val isTest = System.getProperty("shopkmp.test") == "true"
            if (appEnv != "local" && appEnv != "test" && !isTest && appEnv.isNotEmpty()) {
                throw IllegalStateException(
                    "LOCAL_JWT_SECRET must be set when APP_ENV is not local/test (current: '$appEnv'). " +
                        "Set LOCAL_JWT_SECRET for stable local sessions."
                )
            }
            System.err.println("WARNING: LOCAL_JWT_SECRET is not set; using random secret. All tokens will be invalidated on restart. Set LOCAL_JWT_SECRET for stable local sessions.")
        }
        val cleanupInterval = accessTtlSeconds * 1000
        val timer = java.util.Timer("TokenService-cleanup", true)
        timer.scheduleAtFixedRate(
            object : java.util.TimerTask() {
                override fun run() {
                    runCatching {
                        val now = Instant.now()
                        accessTokens.entries.removeIf { it.value.expiresAt.isBefore(now) }
                        refreshTokens.entries.removeIf { it.value.expiresAt.isBefore(now) }
                    }.onFailure { error ->
                        System.err.println("TokenService cleanup failed: ${error.message}")
                    }
                }
            },
            cleanupInterval,
            cleanupInterval,
        )
    }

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
        accessTokens[jti] = TokenRecord(userId, now.plusSeconds(accessTtlSeconds))
        refreshTokens[refresh] = TokenRecord(userId, now.plusSeconds(refreshTtlSeconds))
        return IssuedToken(access, refresh, accessTtlSeconds.toInt())
    }

    suspend fun userId(accessToken: String): String {
        val parts = accessToken.split(".")
        if (parts.size != 3) {
            val record = accessTokens[accessToken]
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
            if (record.expiresAt.isBefore(Instant.now())) {
                accessTokens.remove(accessToken)
                throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
            }
            return record.userId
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
        if (jti != null && !accessTokens.containsKey(jti)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token revoked")
        }
        return payloadJson["sub"]?.jsonPrimitive?.content
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
    }

    suspend fun refresh(refreshToken: String): String {
        val record = refreshTokens.remove(refreshToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_REFRESH_TOKEN", "Invalid refresh token")
        if (record.expiresAt.isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "REFRESH_TOKEN_EXPIRED", "Refresh token expired")
        }
        return record.userId
    }

    suspend fun logout(userId: String, refreshToken: String?) {
        if (refreshToken != null) {
            refreshTokens.remove(refreshToken)
        } else {
            refreshTokens.entries.removeIf { it.value.userId == userId }
        }
        accessTokens.entries.removeIf { it.value.userId == userId }
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal class KeycloakAuthBackend private constructor(
    private val baseUrl: String,
    private val realm: String,
    internal val clientId: String,
    private val clientSecret: String?,
    private val exchangeClientId: String?,
    private val exchangeClientSecret: String?,
    private val adminUser: String?,
    private val adminPassword: String?,
) {
    internal val issuer = "$baseUrl/realms/$realm"
    private val httpClient = java.net.http.HttpClient.newHttpClient()
    private val kcJson = Json { ignoreUnknownKeys = true }
    private val jwksLock = Any()
    private val jwksCache = HashMap<String, RSAPublicKey>()
    private var jwksExpiresAt: Instant = Instant.EPOCH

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

    suspend fun tokenExchange(userId: String): TokenResponse {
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

    suspend fun userId(accessToken: String): String {
        return principal(accessToken).userId
    }

    suspend fun principal(accessToken: String): AuthenticatedPrincipal {
        verifyJwt(accessToken)
        val payload = decodeJwtJson(accessToken.split(".")[1])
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

    suspend fun changePassword(userId: String, newPassword: String) {
        val token = adminAccessToken()
        val body = """{"type":"password","value":"${json(newPassword)}","temporary":false}"""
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
        }
    }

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

    internal suspend fun createKeycloakUser(request: RegisterRequest, userId: String): String {
        val token = adminAccessToken()
        val fullName = request.fullName.trim()
        val parts = fullName.split(" ").filter { it.isNotBlank() }
        val firstName = parts.dropLast(1).joinToString(" ").ifBlank { parts.firstOrNull() ?: fullName }
        val lastName = parts.lastOrNull()?.takeIf { parts.size > 1 } ?: ""
        val jsonLastName = if (lastName.isNotBlank()) """"lastName": "${json(lastName)}",""" else ""
        val body = """
            {
              "id": "${json(userId)}",
              "username": "${json(request.email.trim().lowercase())}",
              "email": "${json(request.email.trim().lowercase())}",
              "firstName": "${json(firstName)}",
              $jsonLastName
              "enabled": true,
              "emailVerified": false,
              "credentials": [
                {
                  "type": "password",
                  "value": "${json(request.password)}",
                  "temporary": false
                }
              ]
            }
        """.trimIndent()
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
            System.err.println("WARNING: Keycloak returned id=$realUserId instead of requested id=$userId")
        }
        return realUserId
    }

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
            if (resp.statusCode() != 200) return null
            val arr = kcJson.parseToJsonElement(resp.body()).jsonArray
            if (arr.isEmpty()) null
            else arr.first().jsonObject["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
        }.getOrNull()
    }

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
        }
    }

    private suspend fun adminAccessToken(): String {
        val user = adminUser ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_NOT_CONFIGURED", "KEYCLOAK_ADMIN is required")
        val password = adminPassword ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_NOT_CONFIGURED", "KEYCLOAK_ADMIN_PASSWORD is required")
        val response = postForm(
            "$baseUrl/realms/master/protocol/openid-connect/token",
            mapOf(
                "grant_type" to "password",
                "client_id" to "admin-cli",
                "username" to user,
                "password" to password,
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

    private suspend fun verifyJwt(token: String) {
        val parts = token.split(".")
        if (parts.size != 3) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid JWT")
        }
        val header = decodeJwtJson(parts[0])
        val payload = decodeJwtJson(parts[1])
        if (header["alg"]?.jsonPrimitive?.content != "RS256") {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Unsupported token algorithm")
        }
        if (payload["iss"]?.jsonPrimitive?.content != issuer) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid issuer")
        }
        val typ = header["typ"]?.jsonPrimitive?.content
        if (typ != null && typ != "JWT" && typ != "at+jwt") {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token type")
        }
        val nbfClaim = payload["nbf"]?.jsonPrimitive?.content?.toLongOrNull()
        if (nbfClaim != null && Instant.ofEpochSecond(nbfClaim).isAfter(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token not yet valid")
        }
        val audValues = payload["aud"]?.let { aud ->
            when (aud) {
                is kotlinx.serialization.json.JsonPrimitive -> listOf(aud.content)
                is kotlinx.serialization.json.JsonArray -> aud.map { it.jsonPrimitive.content }
                else -> emptyList()
            }
        } ?: emptyList()
        val azpValue = payload["azp"]?.jsonPrimitive?.content
        if (clientId !in audValues && clientId != azpValue) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid audience")
        }
        val exp = payload["exp"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token expiration is missing")
        if (Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
        }
        val key = publicKey(header["kid"]?.jsonPrimitive?.content)
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(key)
        signature.update("${parts[0]}.${parts[1]}".encodeToByteArray())
        if (!signature.verify(Base64.getUrlDecoder().decode(parts[2]))) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid signature")
        }
    }

    // Публичные ключи JWKS кэшируются (TTL 1 час), чтобы не ходить в Keycloak на каждый запрос.
    // Кэш обновляется, если истёк TTL или запрошен неизвестный kid (ротация ключей).
    private suspend fun publicKey(kid: String?): RSAPublicKey {
        val (needsReload, cachedValue) = synchronized(jwksLock) {
            val now = Instant.now()
            if (kid != null) {
                val cached = jwksCache[kid]
                if (cached != null && now.isBefore(jwksExpiresAt)) false to cached
                else true to null
            } else {
                val cached = jwksCache.values.firstOrNull()
                if (cached != null && now.isBefore(jwksExpiresAt)) false to cached
                else true to null
            }
        }
        if (!needsReload && cachedValue != null) {
            return cachedValue
        }
        val keys = fetchJwks()
        return synchronized(jwksLock) {
            jwksCache.clear()
            jwksCache.putAll(keys)
            jwksExpiresAt = Instant.now().plusSeconds(3600)
            (kid?.let { jwksCache[it] } ?: jwksCache.values.firstOrNull())
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "JWT key is missing")
        }
    }

    private suspend fun fetchJwks(): Map<String, RSAPublicKey> = withContext(Dispatchers.IO) {
        val response = httpClient.send(
            HttpRequest.newBuilder(URI.create("$issuer/protocol/openid-connect/certs")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() != 200) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "JWKS is unavailable")
        }
        val keys = kcJson.parseToJsonElement(response.body()).jsonObject["keys"]?.jsonArray
            ?.map { it.jsonObject }
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "JWT key is missing")
        keys.associate { key ->
            val kid = key["kid"]?.jsonPrimitive?.content ?: ""
            val modulus = BigInteger(1, Base64.getUrlDecoder().decode(key["n"]!!.jsonPrimitive.content))
            val exponent = BigInteger(1, Base64.getUrlDecoder().decode(key["e"]!!.jsonPrimitive.content))
            kid to (KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey)
        }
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
        fun fromEnvironment(): KeycloakAuthBackend? {
            val url = System.getenv("KEYCLOAK_URL")?.trimEnd('/') ?: return null
            val realm = System.getenv("KEYCLOAK_REALM") ?: "shopkmp"
            return KeycloakAuthBackend(
                baseUrl = url,
                realm = realm,
                clientId = System.getenv("KEYCLOAK_CLIENT_ID") ?: "shopkmp-mobile",
                clientSecret = System.getenv("KEYCLOAK_CLIENT_SECRET")?.takeIf { it.isNotBlank() },
                exchangeClientId = System.getenv("KEYCLOAK_PIN_EXCHANGE_CLIENT_ID")?.takeIf { it.isNotBlank() },
                exchangeClientSecret = System.getenv("KEYCLOAK_PIN_EXCHANGE_SECRET")?.takeIf { it.isNotBlank() },
                adminUser = System.getenv("KEYCLOAK_ADMIN"),
                adminPassword = System.getenv("KEYCLOAK_ADMIN_PASSWORD"),
            )
        }
    }
}

internal data class AuthenticatedPrincipal(val userId: String, val email: String?, val fullName: String, val roles: Set<String> = emptySet())

internal object Passwords {
    private val random = SecureRandom()

    fun hash(value: String): String =
        Password.hash(value).addRandomSalt().withArgon2().result

    fun verify(value: String, stored: String): Boolean {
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
        val spec = PBEKeySpec(value.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

internal object PinHashes {
    fun hash(pin: String): String =
        Password.hash(pin).addRandomSalt().withArgon2().result

    fun verify(pin: String, stored: String): Boolean =
        Password.check(pin, stored).withArgon2()
}

internal data class TokenRecord(val userId: String, val expiresAt: Instant)

internal data class IssuedToken(val accessToken: String, val refreshToken: String, val expiresIn: Int) {
    fun toResponse(userId: String) = TokenResponse(userId, accessToken, refreshToken, expiresIn)
}
