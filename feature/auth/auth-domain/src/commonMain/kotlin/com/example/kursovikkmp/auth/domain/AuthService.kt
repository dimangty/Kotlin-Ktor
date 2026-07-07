package com.example.kursovikkmp.auth.domain

data class SignUpData(
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val password: String = "",
)

data class AuthPinDevice(
    val id: String,
    val name: String,
    val lastUsedText: String,
    val isCurrent: Boolean,
)

sealed class AuthError : Throwable() {
    data object InvalidCredentials : AuthError()
    data object InvalidData : AuthError()
    data object InvalidPin : AuthError()
    // M6: детальные ошибки PIN с сервера
    data class InvalidPinWithAttempts(val attemptsLeft: Int) : AuthError()
    data class PinLocked(val lockedUntil: String) : AuthError()
}

interface AuthService {
    fun hasConfiguredPin(): Boolean
    fun hasSavedSession(): Boolean
    suspend fun restoreSession(): Boolean
    suspend fun login(email: String, password: String): Result<Unit>
    suspend fun signUp(data: SignUpData): Result<Unit>
    fun shouldCreatePinAfterPasswordLogin(): Boolean
    suspend fun createPin(pin: String): Result<Unit>
    suspend fun changePin(currentPin: String, newPin: String): Result<Unit>
    suspend fun loginByPin(pin: String): Result<Unit>
    suspend fun getPinDevices(): List<AuthPinDevice>
    suspend fun revokePinDevice(deviceId: String)
    suspend fun logout()
}
