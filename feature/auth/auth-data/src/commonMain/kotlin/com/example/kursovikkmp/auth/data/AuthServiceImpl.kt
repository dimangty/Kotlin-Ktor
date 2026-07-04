package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.auth.domain.AuthError
import com.example.kursovikkmp.auth.domain.AuthPinDevice
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.auth.domain.SignUpData
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.NetworkSettings
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

class AuthServiceImpl(
    private val httpClient: HttpClient,
    private val networkSettings: NetworkSettings,
    private val backendSession: BackendSession,
) : AuthService {

    override fun hasConfiguredPin(): Boolean =
        backendSession.isPinConfigured

    override suspend fun login(email: String, password: String): Result<Unit> =
        requestTokens(
            url = "${networkSettings.authUrl}/login",
            body = LoginRequest(email = email, password = password),
            error = AuthError.InvalidCredentials,
        )

    override suspend fun signUp(data: SignUpData): Result<Unit> =
        requestTokens(
            url = "${networkSettings.authUrl}/register",
            body = RegisterRequest(
                email = data.email,
                password = data.password,
                fullName = data.fullName,
                phone = data.phone,
            ),
            error = AuthError.InvalidData,
        )

    override suspend fun createPin(pin: String): Result<Unit> =
        runCatching {
            val deviceName = backendSession.currentDeviceName()
            val response = httpClient.post("${networkSettings.authUrl}/pin") {
                bearer()
                contentType(ContentType.Application.Json)
                setBody(
                    PinSetRequest(
                        deviceId = backendSession.deviceId,
                        deviceName = deviceName,
                        pin = pin,
                    ),
                )
            }
            if (response.status.value !in 200..299) {
                throw AuthError.InvalidPin
            }
            backendSession.markPinConfigured(deviceName)
        }.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { Result.failure(AuthError.InvalidPin) },
        )

    override suspend fun loginByPin(pin: String): Result<Unit> =
        requestTokens(
            url = "${networkSettings.authUrl}/pin/login",
            body = PinLoginRequest(deviceId = backendSession.deviceId, pin = pin),
            error = AuthError.InvalidPin,
            onSuccess = { backendSession.markPinUsed() },
        )

    override fun getPinDevices(): List<AuthPinDevice> {
        if (!backendSession.isPinConfigured || backendSession.accessToken.isBlank()) {
            return emptyList()
        }

        return runCatching {
            runBlocking {
                val response = httpClient.get("${networkSettings.authUrl}/pin/devices") {
                    bearer()
                }
                if (response.status.value !in 200..299) {
                    return@runBlocking localPinDevices()
                }
                response.body<List<DevicePinResponse>>().map {
                    AuthPinDevice(
                        id = it.deviceId,
                        name = it.deviceName,
                        lastUsedText = it.lastUsedAt,
                        isCurrent = it.deviceId == backendSession.deviceId,
                    )
                }
            }
        }.getOrElse { localPinDevices() }
    }

    override fun revokePinDevice(deviceId: String) {
        runCatching {
            runBlocking {
                httpClient.delete("${networkSettings.authUrl}/pin/devices/$deviceId") {
                    bearer()
                }
            }
        }
        if (deviceId == backendSession.deviceId) {
            backendSession.clearPin()
        }
    }

    override suspend fun logout() {
        runCatching {
            httpClient.post("${networkSettings.authUrl}/logout") {
                bearer()
                contentType(ContentType.Application.Json)
                setBody(LogoutRequest(backendSession.refreshToken.takeIf { it.isNotBlank() }))
            }
        }
        backendSession.clearPin()
        backendSession.clearTokens()
    }

    private suspend inline fun <reified T : Any> requestTokens(
        url: String,
        body: T,
        error: AuthError,
        crossinline onSuccess: () -> Unit = {},
    ): Result<Unit> =
        runCatching {
            val response = httpClient.post(url) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            if (response.status.value !in 200..299) {
                throw error
            }
            val tokens = response.body<TokenResponse>()
            backendSession.saveTokens(
                userId = tokens.userId,
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken,
            )
            onSuccess()
        }.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { Result.failure(error) },
        )

    private fun localPinDevices(): List<AuthPinDevice> =
        listOf(
            AuthPinDevice(
                id = backendSession.deviceId,
                name = backendSession.currentDeviceName(),
                lastUsedText = backendSession.currentDeviceLastUsed(),
                isCurrent = true,
            ),
        )

    private fun io.ktor.client.request.HttpRequestBuilder.bearer() {
        header(HttpHeaders.Authorization, "Bearer ${backendSession.accessToken}")
    }
}

@Serializable
private data class RegisterRequest(
    val email: String,
    val password: String,
    val fullName: String,
    val phone: String,
)

@Serializable
private data class LoginRequest(val email: String, val password: String)

@Serializable
private data class LogoutRequest(val refreshToken: String? = null)

@Serializable
private data class PinSetRequest(val deviceId: String, val deviceName: String, val pin: String)

@Serializable
private data class PinLoginRequest(val deviceId: String, val pin: String)

@Serializable
private data class TokenResponse(
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Int,
)

@Serializable
private data class DevicePinResponse(
    val deviceId: String,
    val deviceName: String,
    val createdAt: String,
    val lastUsedAt: String,
    val lockedUntil: String? = null,
)
