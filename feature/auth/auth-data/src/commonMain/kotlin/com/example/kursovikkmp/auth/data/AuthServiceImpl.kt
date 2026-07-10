package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.auth.domain.AuthError
import com.example.kursovikkmp.auth.domain.AuthPinDevice
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.auth.domain.SignUpData
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.auth.AuthApi
import com.example.kursovikkmp.network.auth.LoginRequest
import com.example.kursovikkmp.network.auth.LogoutRequest
import com.example.kursovikkmp.network.auth.PinChangeRequest
import com.example.kursovikkmp.network.auth.PinLoginRequest
import com.example.kursovikkmp.network.auth.PinSetRequest
import com.example.kursovikkmp.network.auth.RegisterRequest
import com.example.kursovikkmp.network.auth.TokenResponse
import com.example.kursovikkmp.remoteresult.RemoteResult

class AuthServiceImpl(
    private val authApi: AuthApi,
    private val backendSession: BackendSession,
) : AuthService {

    override fun hasConfiguredPin(): Boolean =
        backendSession.isPinConfigured

    override fun hasSavedSession(): Boolean =
        backendSession.accessToken.isNotBlank() || backendSession.refreshToken.isNotBlank()

    // M1: восстановление сессии — проверяет access token на сервере,
    // при 401 пытается refresh, при неудаче очищает токены.
    // Также актуализирует isPinConfigured из ответа сервера.
    override suspend fun restoreSession(): Boolean {
        if (!hasSavedSession()) return false
        return when (val response = authApi.getSession(backendSession.deviceId)) {
            is RemoteResult.Success -> {
                if (response.data.device.pinEnabled) {
                    backendSession.markPinConfigured(
                        backendSession.currentDeviceName()
                            .ifBlank { "Device ${backendSession.deviceId.take(8)}" }
                    )
                } else {
                    backendSession.clearPin()
                }
                true
            }
            is RemoteResult.Error -> {
                // M3: различаем transient-ошибки (сеть/таймаут) и подтверждённые auth-ошибки.
                // При NetworkError/TimeoutError токены валидны — сессию сохраняем, позволяем retry.
                // При ServerSignError/ServerError — RequestExecutor уже очистил токены; сессию не восстановить.
                when (response) {
                    is RemoteResult.Error.NetworkError,
                    is RemoteResult.Error.TimeoutError,
                    is RemoteResult.Error.SerializationError -> true
                    is RemoteResult.Error.ServerSignError,
                    is RemoteResult.Error.ServerError -> false
                }
            }
        }
    }

    override fun shouldCreatePinAfterPasswordLogin(): Boolean =
        !backendSession.isPinConfigured

    override suspend fun login(email: String, password: String): Result<Unit> =
        requestTokens(
            request = { authApi.login(LoginRequest(email = email, password = password)) },
            error = AuthError.InvalidCredentials,
        )

    override suspend fun signUp(data: SignUpData): Result<Unit> =
        requestTokens(
            request = {
                authApi.register(
                    RegisterRequest(
                        email = data.email,
                        password = data.password,
                        fullName = data.fullName,
                        phone = data.phone,
                    ),
                )
            },
            error = AuthError.InvalidData,
        )

    override suspend fun createPin(pin: String): Result<Unit> {
        val deviceName = backendSession.currentDeviceName()
            .ifBlank { "Device ${backendSession.deviceId.take(8)}" }
        return when (
            authApi.createPin(
                PinSetRequest(
                    deviceId = backendSession.deviceId,
                    deviceName = deviceName,
                    pin = pin,
                ),
            )
        ) {
            is RemoteResult.Success -> {
                backendSession.markPinConfigured(deviceName)
                Result.success(Unit)
            }

            is RemoteResult.Error -> Result.failure(AuthError.InvalidPin)
        }
    }

    override suspend fun changePin(currentPin: String, newPin: String): Result<Unit> =
        when (
            authApi.changePin(
                PinChangeRequest(
                    deviceId = backendSession.deviceId,
                    currentPin = currentPin,
                    newPin = newPin,
                ),
            )
        ) {
            is RemoteResult.Success -> Result.success(Unit)
            is RemoteResult.Error -> Result.failure(AuthError.InvalidPin)
        }

    override suspend fun loginByPin(pin: String): Result<Unit> {
        val response = authApi.loginByPin(PinLoginRequest(deviceId = backendSession.deviceId, pin = pin))
        return when (response) {
            is RemoteResult.Success -> {
                backendSession.saveTokens(
                    userId = response.data.userId,
                    accessToken = response.data.accessToken,
                    refreshToken = response.data.refreshToken,
                )
                backendSession.markPinUsed()
                Result.success(Unit)
            }
            is RemoteResult.Error -> {
                // M6: маппим errorCode и details в типизированные ошибки
                val error = when (response) {
                    is RemoteResult.Error.ServerError -> {
                        when (response.errorCode) {
                            "INVALID_PIN" -> {
                        val attemptsLeft = response.details?.get("attemptsLeft")?.toIntOrNull()
                        val lockedUntil = response.details?.get("lockedUntil")
                        if (attemptsLeft != null) {
                            AuthError.InvalidPinWithAttempts(attemptsLeft)
                        } else if (lockedUntil != null) {
                            AuthError.PinLocked(lockedUntil)
                        } else {
                            backendSession.clearPin()
                            AuthError.PinNotSet
                        }
                    }
                            "PIN_LOCKED" -> {
                                val lockedUntil = response.details?.get("lockedUntil")
                                if (lockedUntil != null) AuthError.PinLocked(lockedUntil)
                                else AuthError.InvalidPin
                            }
                            else -> AuthError.InvalidPin
                        }
                    }
                    else -> AuthError.InvalidPin
                }
                Result.failure(error)
            }
        }
    }

    override suspend fun getPinDevices(): List<AuthPinDevice> {
        if (!backendSession.isPinConfigured || backendSession.accessToken.isBlank()) {
            return emptyList()
        }

        return when (val response = authApi.getPinDevices()) {
            is RemoteResult.Success -> response.data.map {
                AuthPinDevice(
                    id = it.deviceId,
                    name = it.deviceName,
                    lastUsedText = it.lastUsedAt,
                    isCurrent = it.deviceId == backendSession.deviceId,
                )
            }

            is RemoteResult.Error -> emptyList()
        }
    }

    override suspend fun revokePinDevice(deviceId: String) {
        authApi.revokePinDevice(deviceId)
        if (deviceId == backendSession.deviceId) {
            backendSession.clearPin()
        }
    }

    override suspend fun logout() {
        authApi.logout(LogoutRequest(backendSession.refreshToken.takeIf { it.isNotBlank() }))
        backendSession.clearPin()
        backendSession.clearTokens()
    }

    private suspend fun requestTokens(
        request: suspend () -> RemoteResult<TokenResponse>,
        error: AuthError,
        onSuccess: () -> Unit = {},
    ): Result<Unit> =
        when (val response = request()) {
            is RemoteResult.Success -> {
                backendSession.saveTokens(
                    userId = response.data.userId,
                    accessToken = response.data.accessToken,
                    refreshToken = response.data.refreshToken,
                )
                onSuccess()
                Result.success(Unit)
            }

            is RemoteResult.Error -> Result.failure(error)
        }
}
