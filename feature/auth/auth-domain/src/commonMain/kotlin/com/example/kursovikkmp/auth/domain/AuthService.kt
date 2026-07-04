package com.example.kursovikkmp.auth.domain

data class SignUpData(
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val password: String = "",
)

sealed class AuthError : Throwable() {
    data object InvalidCredentials : AuthError()
    data object InvalidData : AuthError()
    data object InvalidPin : AuthError()
}

interface AuthService {
    fun hasConfiguredPin(): Boolean
    suspend fun login(email: String, password: String): Result<Unit>
    suspend fun signUp(data: SignUpData): Result<Unit>
    suspend fun createPin(pin: String): Result<Unit>
    suspend fun loginByPin(pin: String): Result<Unit>
    suspend fun logout()
}
